package co.shaypunter.worldexplorer.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import co.shaypunter.worldexplorer.data.ExploredPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Draws a translucent dark veil over the entire map, then "cuts out" a circle
 * around every explored point and a round-ended stroke of the same width
 * between neighbouring points of a trip, so a trail is one smooth ribbon
 * (#6140). The edge is plain, not faded: a fade per circle showed up as
 * beads along the ribbon.
 *
 * Per frame (#5674) it looks up only the points near the view in a
 * [FogIndex] (built off the main thread), and allocates nothing: positions go
 * into reused arrays, drawn in one drawLines call. Zoomed out, where a circle is under [DOT_RADIUS_PX], each pixel-sized
 * cell of the index gives one round dot and all the dots go out in a single
 * drawPoints call, so the cost stays flat however long the history gets.
 *
 * Assumes the map isn't rotated (the app has no rotation gesture).
 */
class FogOverlay : Overlay() {

    @Volatile
    private var scene: FogScene = FogScene.EMPTY

    private val fogPaint = Paint().apply {
        color = Color.argb(FOG_ALPHA, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    /** Dots (drawPoints) and the ribbon between points (drawLines). */
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Dot positions for drawPoints; grows (rarely) and is reused. */
    private var dots = FloatArray(4096)
    private var dotCount = 0

    /** Line ends (x0, y0, x1, y1) for drawLines, all [linesRadiusPx] wide either side. */
    private var lines = FloatArray(4096)
    private var lineCount = 0
    private var linesRadiusPx = 0f

    // Per-frame mapping from normalised Mercator to screen pixels.
    private var worldPx = 0.0
    private var offsetX = 0.0
    private var offsetY = 0.0
    private var metersPerPixel = 0f
    private var viewWidth = 0
    private var viewHeight = 0

    /** Drawn from the next frame on. Build it off the main thread ([FogIndexBuilder]). */
    fun setScene(newScene: FogScene) {
        scene = newScene
    }

    /** Builds the index here and now: for tests and small lists. */
    fun setPoints(newPoints: List<ExploredPoint>) = setScene(FogScene.of(newPoints))

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return

        val width = mapView.width
        val height = mapView.height
        if (width == 0 || height == 0) return

        val projection = mapView.projection
        val centerLat = projection.boundingBox.centerLatitude
        worldPx = projection.worldMapSize
        if (worldPx <= 0.0) return
        // Ground resolution from the map's real size in pixels. Not from the
        // zoom level: that assumes 256 px tiles, but tiles are scaled to the
        // screen's density, and circles came out 2-3 times too small, a row of
        // separate spots instead of a trail (#6140).
        metersPerPixel = (EARTH_CIRCUMFERENCE_M * cos(Math.toRadians(centerLat)) / worldPx).toFloat()
        if (metersPerPixel <= 0f) return

        val current = scene
        if (current.size == 0) {
            // Fully fogged map.
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fogPaint)
            return
        }

        // Screen pixel of a Mercator position, the way osmdroid's
        // Projection.toPixels does it: floor(x * world size) plus the
        // projection's offset, which the map's centre gives us.
        val centerLon = projection.boundingBox.centerLongitude
        offsetX = projection.getLongPixelXFromLongitude(centerLon, false) -
            floor((centerLon + 180.0) / 360.0 * worldPx)
        offsetY = projection.getLongPixelYFromLatitude(centerLat, false) -
            floor(FogIndex.mercatorY(centerLat) * worldPx)
        viewWidth = width
        viewHeight = height

        // The view in Mercator, padded so circles centred off screen, and
        // links that start there, still show.
        val maxRadiusPx = max(current.maxRadiusMeters / metersPerPixel, 1f)
        val pad = (maxRadiusPx + 2.0) / worldPx + max(current.base.maxLink, current.recent.maxLink)
        val x0 = -offsetX / worldPx - pad
        val x1 = (width - offsetX) / worldPx + pad
        val y0 = (-offsetY / worldPx - pad).coerceAtLeast(0.0)
        val y1 = ((height - offsetY) / worldPx + pad).coerceAtMost(1.0)
        // A level whose cells are about the view's size: a handful of lookups.
        val span = max(x1 - x0, y1 - y0)
        val cellLevel = floor(-ln(span) / LN2).toInt().coerceIn(0, FogIndex.LEVELS)
        // Zoomed out, one dot per cell that's at most a pixel across.
        val dotLevel = if (maxRadiusPx < DOT_RADIUS_PX) {
            ceil(ln(worldPx) / LN2).toInt().coerceAtMost(FogIndex.LEVELS)
        } else {
            FogIndex.LEVELS
        }
        val asDots = maxRadiusPx < DOT_RADIUS_PX

        val layerId = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fogPaint)
        dotCount = 0
        lineCount = 0
        // The world repeats sideways when zoomed out: draw the copies in view too.
        val firstCopy = floor(x0).toInt()
        val lastCopy = floor(x1).toInt()
        for (copy in firstCopy..lastCopy) {
            val from = max(x0 - copy, 0.0)
            val to = minOf(x1 - copy, 1.0)
            drawIndex(canvas, current.base, copy.toDouble(), from, to, y0, y1, cellLevel, dotLevel, asDots)
            drawIndex(canvas, current.recent, copy.toDouble(), from, to, y0, y1, cellLevel, dotLevel, asDots)
        }
        if (dotCount > 0) {
            strokePaint.strokeWidth = 2f * maxRadiusPx
            canvas.drawPoints(dots, 0, dotCount * 2, strokePaint)
        }
        flushLines(canvas)
        canvas.restoreToCount(layerId)
    }

    private fun drawIndex(
        canvas: Canvas, index: FogIndex, copy: Double,
        x0: Double, x1: Double, y0: Double, y1: Double,
        cellLevel: Int, dotLevel: Int, asDots: Boolean
    ) {
        index.forEachIn(x0, x1, y0, y1, cellLevel, dotLevel) { i ->
            // Strokes already cover the way between recorded points.
            if (!asDots && index.filler[i]) return@forEachIn
            val sx = (offsetX + floor((index.x[i] + copy) * worldPx)).toFloat()
            val sy = (offsetY + floor(index.y[i] * worldPx)).toFloat()
            val radiusPx = max(index.radiusMeters[i] / metersPerPixel, 1f)
            // Zoomed out, the index's points are close enough together
            // (TrailJoiner.STEP_M) for the dots alone to make a ribbon.
            val linked = !asDots && !index.linkDx[i].isNaN()
            // The other end of the link; the point itself when there's none.
            val px = if (linked) sx + (index.linkDx[i] * worldPx).toFloat() else sx
            val py = if (linked) sy + (index.linkDy[i] * worldPx).toFloat() else sy
            // Quick reject if it's fully outside the screen.
            if (max(sx, px) + radiusPx >= 0 && min(sx, px) - radiusPx <= viewWidth &&
                max(sy, py) + radiusPx >= 0 && min(sy, py) - radiusPx <= viewHeight
            ) {
                when {
                    asDots -> addDot(sx, sy)
                    // The stroke's round ends are the circles at both points.
                    linked -> addLine(canvas, sx, sy, px, py, radiusPx)
                    else -> canvas.drawCircle(sx, sy, radiusPx, discPaint)
                }
            }
        }
    }

    private fun addLine(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, radiusPx: Float) {
        // One batch per width. In practice every point has the same radius.
        if (radiusPx != linesRadiusPx) {
            flushLines(canvas)
            linesRadiusPx = radiusPx
        }
        val at = lineCount * 4
        if (at + 4 > lines.size) lines = lines.copyOf(lines.size * 2)
        lines[at] = x0
        lines[at + 1] = y0
        lines[at + 2] = x1
        lines[at + 3] = y1
        lineCount++
    }

    private fun flushLines(canvas: Canvas) {
        if (lineCount == 0) return
        strokePaint.strokeWidth = 2f * linesRadiusPx
        canvas.drawLines(lines, 0, lineCount * 4, strokePaint)
        lineCount = 0
    }

    private fun addDot(sx: Float, sy: Float) {
        if (dotCount * 2 + 2 > dots.size) dots = dots.copyOf(dots.size * 2)
        dots[dotCount * 2] = sx
        dots[dotCount * 2 + 1] = sy
        dotCount++
    }

    companion object {
        private const val FOG_ALPHA = 242
        /**
         * Below this radius the ribbon is drawn as round dots, one per
         * pixel-sized cell: with points at most half a radius apart, the
         * edge between two of them dips at most a pixel. Dots are cheap by
         * the thousand; strokes are for close up, where few are in view.
         */
        const val DOT_RADIUS_PX = 32f

        /** Web Mercator's equator (WGS 84 radius 6 378 137 m). */
        private const val EARTH_CIRCUMFERENCE_M = 40_075_016.686
        private val LN2 = ln(2.0)
    }
}
