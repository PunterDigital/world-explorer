package co.shaypunter.worldexplorer.ui

import co.shaypunter.worldexplorer.data.ExploredPoint
import co.shaypunter.worldexplorer.data.haversineMeters
import co.shaypunter.worldexplorer.location.GapFiller
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Joins the recorded points into the trails the fog overlay draws (#6140).
 * Only for drawing: nothing here is stored, so it works for old trails too.
 *
 * Two points recorded one after the other are joined when they're close in
 * time ([GapFiller.MAX_TIME_MS]) and distance ([MAX_JOIN_M]). Joined points
 * more than [STEP_M] apart get filler points in between, so the trail holds
 * together when it's drawn as dots. Close up it's drawn as strokes from one
 * recorded point to the one before it, and the fillers aren't used.
 *
 * Pure Kotlin (JVM-tested).
 */
object TrailJoiner {

    /**
     * Farther apart than this, two points aren't joined. The recorder fills
     * every gap over [GapFiller.THRESHOLD_M] (300 m) and smoothing can move
     * each point up to 80 m, so neighbours on a new road are never this far
     * apart. A bigger step means the points between were dropped because that
     * road was already explored (ExploredRepository.recordIfNew): the way
     * there is already clear, and a straight line would cut a corner nobody
     * walked.
     */
    const val MAX_JOIN_M = 500.0

    /** Most distance between a joined trail's dots: half the 200 m radius. */
    const val STEP_M = 100.0

    /** Points in recording order, in Web Mercator (0..1), fillers included. */
    class Trail(
        val x: DoubleArray,
        val y: DoubleArray,
        val radiusMeters: FloatArray,
        /** Offset to the previous recorded point, the short way round, or NaN when not joined. */
        val linkDx: DoubleArray,
        val linkDy: DoubleArray,
        /** True for the points in between that nobody recorded. They have no link. */
        val filler: BooleanArray
    ) {
        val size: Int get() = x.size
    }

    fun join(points: List<ExploredPoint>, previous: ExploredPoint? = null): Trail {
        // How many steps lead up to each point: 0 when it isn't joined.
        val steps = IntArray(points.size)
        var total = 0
        for (i in points.indices) {
            val before = if (i == 0) previous else points[i - 1]
            steps[i] = if (before == null) 0 else stepsBetween(before, points[i])
            total += maxOf(steps[i], 1)
        }

        val x = DoubleArray(total)
        val y = DoubleArray(total)
        val radius = FloatArray(total)
        val linkDx = DoubleArray(total)
        val linkDy = DoubleArray(total)
        val filler = BooleanArray(total)
        var at = 0
        for (i in points.indices) {
            val p = points[i]
            val px = FogIndex.mercatorX(p.longitude)
            val py = FogIndex.mercatorY(p.latitude)
            if (steps[i] == 0) {
                x[at] = px
                y[at] = py
                radius[at] = p.radiusMeters
                linkDx[at] = Double.NaN
                linkDy[at] = Double.NaN
                at++
                continue
            }
            val before = if (i == 0) previous!! else points[i - 1]
            // Back to the previous point, the short way round the world.
            var dx = FogIndex.mercatorX(before.longitude) - px
            if (dx > 0.5) dx -= 1.0 else if (dx < -0.5) dx += 1.0
            val dy = FogIndex.mercatorY(before.latitude) - py
            for (s in 1..steps[i]) {
                val left = (steps[i] - s).toDouble() / steps[i]
                val sx = px + dx * left
                x[at] = sx - floor(sx)
                y[at] = py + dy * left
                radius[at] = p.radiusMeters
                filler[at] = s < steps[i]
                linkDx[at] = if (filler[at]) Double.NaN else dx
                linkDy[at] = if (filler[at]) Double.NaN else dy
                at++
            }
        }
        return Trail(x, y, radius, linkDx, linkDy, filler)
    }

    /** Steps from [a] to [b], or 0 when they aren't the same trail. */
    private fun stepsBetween(a: ExploredPoint, b: ExploredPoint): Int {
        if (b.timestamp - a.timestamp !in 0..GapFiller.MAX_TIME_MS) return 0
        if (a.radiusMeters != b.radiusMeters) return 0
        val meters = haversineMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        if (meters > MAX_JOIN_M) return 0
        return maxOf(1, ceil(meters / STEP_M).toInt())
    }
}
