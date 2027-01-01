package co.shaypunter.worldexplorer.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.RenderNode
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import co.shaypunter.worldexplorer.assumeEmulator
import co.shaypunter.worldexplorer.data.DAY_MS
import co.shaypunter.worldexplorer.data.ExploredPoint
import co.shaypunter.worldexplorer.data.withTrailStarts
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * The fog overlay with 10,000 points (#5674): it must clear what the old one
 * did ([LegacyFogOverlay]), draw faster, and allocate nothing per frame. And
 * trails are one smooth ribbon at the map's real scale (#6140).
 * Numbers go to logcat (tag FogOverlayTest) for the PR.
 */
@RunWith(AndroidJUnit4::class)
class FogOverlayTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val points = trail(10_000)
    private lateinit var mapView: MapView

    @Before
    fun setUp() {
        assumeEmulator()
        instrumentation.runOnMainSync {
            mapView = MapView(ApplicationProvider.getApplicationContext()).apply {
                setTileSource(TileSourceFactory.MAPNIK)
                isTilesScaledToDpi = true
                setUseDataConnection(false)
                measure(
                    View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY)
                )
                layout(0, 0, WIDTH, HEIGHT)
            }
        }
    }

    @Test
    fun clearsWhatTheOldFogDidAndLittleMore() {
        val legacy = LegacyFogOverlay().apply { setPoints(points) }
        val fog = FogOverlay().apply { setPoints(points) }
        val problems = mutableListOf<String>()
        for (zoom in ZOOMS) {
            val before = render(legacy, zoom)
            val after = render(fog, zoom)
            save(before, "fog-before-z${zoom.toInt()}.png")
            save(after, "fog-after-z${zoom.toInt()}.png")
            val (darker, lighter) = compare(before, after)
            Log.i(TAG, "zoom $zoom: ${"%.3f".format(darker * 100)} % of pixels darker, " +
                "${"%.3f".format(lighter * 100)} % lighter by > $TOLERANCE")
            // The dents between circles and the faded edges are clear now; nothing got foggier.
            if (darker >= 0.002) problems += "zoom $zoom: ${darker * 100} % of pixels got darker"
            if (lighter >= 0.03) problems += "zoom $zoom: ${lighter * 100} % of pixels got lighter"
            if (clearedShare(after) == 0.0) problems += "zoom $zoom: no explored area shows"
        }
        assertTrue(problems.joinToString(), problems.isEmpty())
    }

    @Test
    fun aCircleIsAsBigOnTheMapAsOnTheGround() {
        val fog = FogOverlay().apply { setPoints(listOf(point(1, 0.0, 0.0, 0L))) }
        // A 200 m circle is wider than the screen from zoom 16.
        for (zoom in listOf(15.0, 14.0, 12.0)) {
            val bitmap = render(fog, zoom)
            val inside = pixelOf(RADIUS_M - 200 * 0.05, 0.0)
            val outside = pixelOf(RADIUS_M + 200 * 0.05 + 2 * metresPerPixel(), 0.0)
            assertTrue("zoom $zoom: fog inside 200 m", isClear(bitmap, inside))
            assertTrue("zoom $zoom: clear outside 200 m", !isClear(bitmap, outside))
        }
    }

    @Test
    fun aDriveIsOneSmoothRibbon() {
        // A fix every 30 s, 290 m apart: just too close for GapFiller to add
        // points, so the widest spacing a trail can have.
        val drive = (0..12).map { point(it + 1L, (it - 6) * 290.0, 0.0, it * 30_000L) }.withTrailStarts()
        val fog = FogOverlay().apply { setPoints(drive) }
        for (zoom in listOf(17.0, 15.0, 14.0, 12.0, 11.0)) {
            val bitmap = render(fog, zoom)
            save(bitmap, "drive-z${zoom.toInt()}.png")
            // Along the middle and near both edges. Circles alone leave dents
            // there: halfway between two of them only 138 m is clear.
            val edge = RADIUS_M - max(10.0, 1.5 * metresPerPixel())
            var checked = 0
            for (side in listOf(-edge, 0.0, edge)) {
                var east = -6 * 290.0
                while (east <= 6 * 290.0) {
                    val px = pixelOf(east, side)
                    if (px.x in 0 until WIDTH && px.y in 0 until HEIGHT) {
                        checked++
                        assertTrue("zoom $zoom: fog at $east m along, $side m aside", isClear(bitmap, px))
                    }
                    east += 10.0
                }
            }
            // Zoom 17 shows about 300 m: 30 places on each line.
            assertTrue("zoom $zoom: only $checked places on screen", checked > 60)
        }
    }

    @Test
    fun separateTripsArentJoined() {
        val cases = mapOf(
            "ten minutes apart" to listOf(point(1, -240.0, 0.0, 0L), point(2, 240.0, 0.0, 600_000L)),
            "a kilometre apart" to listOf(point(1, -500.0, 0.0, 0L), point(2, 500.0, 0.0, 30_000L))
        )
        for ((name, points) in cases) {
            val bitmap = render(FogOverlay().apply { setPoints(points.withTrailStarts()) }, 14.0)
            assertTrue("$name: joined", !isClear(bitmap, pixelOf(0.0, 0.0)))
            assertTrue("$name: no circle", isClear(bitmap, pixelOf(if (name.startsWith("ten")) 240.0 else 500.0, 0.0)))
        }
    }

    /** Ten trips that cross each other, before and after their times become days (#7621). */
    @Test
    fun theMapLooksTheSameWithoutTheExactTimes() {
        val exact = points.take(2_000)
            .map { it.copy(timestamp = it.timestamp + (it.id / 200) * 3 * DAY_MS) }.withTrailStarts()
        assertEquals(11, exact.count { it.startsTrail })
        val daysOnly = exact.map { it.copy(timestamp = it.timestamp - it.timestamp % DAY_MS) }
        for (zoom in listOf(16.0, 14.0, 12.0)) {
            val before = render(FogOverlay().apply { setPoints(exact) }, zoom)
            val after = render(FogOverlay().apply { setPoints(daysOnly) }, zoom)
            save(before, "times-before-z${zoom.toInt()}.png")
            save(after, "times-after-z${zoom.toInt()}.png")
            assertTrue("zoom $zoom: the map changed", before.sameAs(after))
        }
    }

    @Test
    fun drawsFasterThanTheOldFogAndAllocatesNothing() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val legacy = LegacyFogOverlay().apply { setPoints(points) }
        val fog = FogOverlay().apply { setPoints(points) }
        for (zoom in ZOOMS) {
            val old = time(legacy, zoom)
            val new = time(fog, zoom)
            report("zoom $zoom, 10k points: record ${ms(old.recordNs)} -> ${ms(new.recordNs)} ms/frame, " +
                "software raster ${ms(old.rasterNs)} -> ${ms(new.rasterNs)} ms/frame, " +
                "allocations ${old.allocations} -> ${new.allocations} per frame")
            assertEquals("zoom $zoom: allocations per frame", 0L, new.allocations)
            assertTrue("zoom $zoom: no faster to record, ${ms(new.recordNs)} ms against ${ms(old.recordNs)} ms",
                new.recordNs < old.recordNs)
        }
    }

    // --- helpers -------------------------------------------------------------

    private class Timing(val recordNs: Long, val rasterNs: Long, val allocations: Long)

    private fun time(overlay: Overlay, zoom: Double): Timing {
        moveTo(zoom)
        val node = RenderNode("fog").apply { setPosition(0, 0, WIDTH, HEIGHT) }
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        var record = LongArray(FRAMES)
        var raster = LongArray(FRAMES)
        var allocations = 0L
        instrumentation.runOnMainSync {
            repeat(WARM_UP) {
                node.beginRecording().also { overlay.draw(it, mapView, false) }
                node.endRecording()
            }
            @Suppress("DEPRECATION") // still counts on ART
            Debug.startAllocCounting()
            for (f in 0 until FRAMES) {
                val recording = node.beginRecording()
                @Suppress("DEPRECATION")
                Debug.resetThreadAllocCount()
                val t0 = SystemClock.elapsedRealtimeNanos()
                overlay.draw(recording, mapView, false)
                record[f] = SystemClock.elapsedRealtimeNanos() - t0
                @Suppress("DEPRECATION")
                allocations = maxOf(allocations, Debug.getThreadAllocCount().toLong())
                node.endRecording()
            }
            @Suppress("DEPRECATION")
            Debug.stopAllocCounting()
            for (f in 0 until FRAMES) {
                bitmap.eraseColor(BACKGROUND)
                val t0 = SystemClock.elapsedRealtimeNanos()
                overlay.draw(canvas, mapView, false)
                raster[f] = SystemClock.elapsedRealtimeNanos() - t0
            }
        }
        node.discardDisplayList()
        bitmap.recycle()
        record.sort()
        raster.sort()
        return Timing(record[FRAMES / 2], raster[FRAMES / 2], allocations)
    }

    private fun render(overlay: Overlay, zoom: Double): Bitmap {
        moveTo(zoom)
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(BACKGROUND)
        instrumentation.runOnMainSync { overlay.draw(Canvas(bitmap), mapView, false) }
        return bitmap
    }

    private fun moveTo(zoom: Double) {
        instrumentation.runOnMainSync {
            mapView.controller.setZoom(zoom)
            mapView.controller.setCenter(GeoPoint(CENTER_LAT, CENTER_LON))
        }
    }

    /** Shares of pixels that are darker (foggier) and lighter in [b] by more than [TOLERANCE]. */
    private fun compare(a: Bitmap, b: Bitmap): Pair<Double, Double> {
        val pa = IntArray(WIDTH * HEIGHT).also { a.getPixels(it, 0, WIDTH, 0, 0, WIDTH, HEIGHT) }
        val pb = IntArray(WIDTH * HEIGHT).also { b.getPixels(it, 0, WIDTH, 0, 0, WIDTH, HEIGHT) }
        var darker = 0
        var lighter = 0
        for (i in pa.indices) {
            val d = Color.blue(pb[i]) - Color.blue(pa[i])
            if (d < -TOLERANCE) darker++ else if (d > TOLERANCE) lighter++
        }
        return darker.toDouble() / pa.size to lighter.toDouble() / pa.size
    }

    private fun isClear(bitmap: Bitmap, at: Point) =
        Color.green(bitmap.getPixel(at.x, at.y)) > Color.green(BACKGROUND) / 2

    /** A point the given metres from the map's centre. */
    private fun point(id: Long, east: Double, south: Double, time: Long): ExploredPoint {
        val at = position(east, south)
        return ExploredPoint(id, at.latitude, at.longitude, RADIUS_M.toFloat(), time, startsTrail = false)
    }

    private fun position(east: Double, south: Double) = GeoPoint(
        CENTER_LAT - south / METRES_PER_DEGREE,
        CENTER_LON + east / (METRES_PER_DEGREE * cos(Math.toRadians(CENTER_LAT)))
    )

    /** Where osmdroid itself puts that position on the screen. */
    private fun pixelOf(east: Double, south: Double): Point =
        mapView.projection.toPixels(position(east, south), Point())

    private fun metresPerPixel() = 1_000.0 / (pixelOf(1_000.0, 0.0).x - pixelOf(0.0, 0.0).x)

    /** Share of pixels where the fog is (mostly) cut away. */
    private fun clearedShare(bitmap: Bitmap): Double {
        val px = IntArray(WIDTH * HEIGHT).also { bitmap.getPixels(it, 0, WIDTH, 0, 0, WIDTH, HEIGHT) }
        return px.count { Color.green(it) > Color.green(BACKGROUND) / 2 }.toDouble() / px.size
    }

    /** Into the folder AGP copies back from the device, when there is one. */
    private fun save(bitmap: Bitmap, name: String) {
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        runCatching {
            File(dir).mkdirs()
            File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.onFailure { Log.w(TAG, "couldn't save $name", it) }
    }

    /** To logcat, and to a file next to the pictures. */
    private fun report(line: String) {
        Log.i(TAG, line)
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        runCatching { File(dir, "fog-timings.txt").appendText(line + "\n") }
            .onFailure { Log.w(TAG, "couldn't save the timings", it) }
    }

    private fun ms(ns: Long) = "%.3f".format(ns / 1e6)

    /** A wandering walk around London, ~50-150 m between points. */
    private fun trail(n: Int): List<ExploredPoint> {
        val random = Random(5674)
        var lat = CENTER_LAT
        var lon = CENTER_LON
        var bearing = 0.0
        return (1..n).map { id ->
            bearing += (random.nextDouble() - 0.5) * 0.8
            val step = 50.0 + random.nextDouble() * 100.0
            lat += step * cos(bearing) / 111_320.0
            lon += step * sin(bearing) / (111_320.0 * cos(Math.toRadians(lat)))
            // Keep it within ~6 km of the centre so zoom 12 shows all of it.
            if (abs(lat - CENTER_LAT) > 0.05 || abs(lon - CENTER_LON) > 0.08) bearing += Math.PI
            ExploredPoint(id = id.toLong(), latitude = lat, longitude = lon, radiusMeters = 200f, timestamp = id * 1_000L, startsTrail = id == 1)
        }
    }

    private companion object {
        const val TAG = "FogOverlayTest"
        const val WIDTH = 1080
        const val HEIGHT = 2400
        const val CENTER_LAT = 51.5007
        const val CENTER_LON = -0.1246
        val ZOOMS = listOf(16.0, 12.0, 5.0)
        /** Enough frames for ART to compile both overlays, so neither is timed interpreted. */
        const val WARM_UP = 40
        const val FRAMES = 25
        const val TOLERANCE = 48
        const val RADIUS_M = 200.0
        /** On the WGS 84 equatorial radius, which Web Mercator uses. */
        const val METRES_PER_DEGREE = 111_319.49
        val BACKGROUND = Color.rgb(120, 160, 200)
    }
}
