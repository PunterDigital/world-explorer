package co.shaypunter.worldexplorer.ui

import co.shaypunter.worldexplorer.data.ExploredPoint
import co.shaypunter.worldexplorer.data.destination
import co.shaypunter.worldexplorer.data.withTrailStarts
import co.shaypunter.worldexplorer.location.GapFiller
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailJoinerTest {

    @Test
    fun neighboursOnATripAreJoinedInShortSteps() {
        val trail = join(eastwards(0.0, 150.0, 440.0))
        // 150 m in 2 steps, 290 m in 3, plus the first point.
        assertEquals(6, trail.size)
        assertEquals("only the first point is unjoined", listOf(0), unjoined(trail))
        val recorded = (0 until trail.size).filter { !trail.filler[it] }
        assertEquals(listOf(0, 2, 5), recorded)
        for (i in 1 until trail.size) {
            val step = metres(trail.x[i] - trail.x[i - 1], trail.y[i] - trail.y[i - 1])
            assertTrue("step $i is $step m", step <= TrailJoiner.STEP_M + 0.5)
        }
        // Each link leads exactly to the recorded point before it.
        for ((before, i) in recorded.zipWithNext()) {
            assertEquals(trail.x[before], trail.x[i] + trail.linkDx[i], 1e-12)
            assertEquals(trail.y[before], trail.y[i] + trail.linkDy[i], 1e-12)
        }
    }

    @Test
    fun everyRecordedPointStaysWhereItWas() {
        val points = eastwards(0.0, 60.0, 360.0, 5_000.0, 5_450.0)
        val trail = join(points)
        for (p in points) {
            val x = FogIndex.mercatorX(p.longitude)
            val y = FogIndex.mercatorY(p.latitude)
            assertTrue((0 until trail.size).any { abs(trail.x[it] - x) < 1e-12 && abs(trail.y[it] - y) < 1e-12 })
        }
    }

    @Test
    fun aRealDriveIsOneTrail() {
        // A fix every 30 s at 50 km/h, recorded the way the service does it.
        val points = mutableListOf<ExploredPoint>()
        var last: ExploredPoint? = null
        for (n in 0..40) {
            val fix = at(n * 417.0, id = 0, time = n * 30_000L)
            last?.let { l ->
                GapFiller.between(l.latitude, l.longitude, l.timestamp, fix.latitude, fix.longitude, fix.timestamp)
                    .forEach { points += fix.copy(latitude = it.latitude, longitude = it.longitude) }
            }
            points += fix
            last = fix
        }
        assertEquals(listOf(0), unjoined(join(points)))
    }

    @Test
    fun separateTripsStaySeparate() {
        val a = at(0.0, 1, 0L)
        // Close by, but more than five minutes later.
        assertEquals(listOf(0, 1), unjoined(join(listOf(a, at(100.0, 2, GapFiller.MAX_TIME_MS + 1)))))
        // The clock went back.
        assertEquals(listOf(0, 1), unjoined(join(listOf(a.copy(timestamp = 1_000L), at(100.0, 2, 0L)))))
        // Soon after, but too far: the way there was already explored, or a flight.
        assertEquals(listOf(0, 1), unjoined(join(listOf(a, at(TrailJoiner.MAX_JOIN_M + 5, 2, 1_000L)))))
        // Just within both limits.
        val joined = join(listOf(a, at(TrailJoiner.MAX_JOIN_M - 5, 2, GapFiller.MAX_TIME_MS)))
        assertEquals(listOf(0), unjoined(joined))
    }

    @Test
    fun joinsTheShortWayAcrossTheAntimeridian() {
        val west = ExploredPoint(1, 0.0, 179.999, 200f, 0L, startsTrail = true)
        val east = ExploredPoint(2, 0.0, -179.999, 200f, 1_000L, startsTrail = false)
        val trail = join(listOf(west, east))
        assertEquals(listOf(0), unjoined(trail))
        for (i in 0 until trail.size) {
            assertTrue("x ${trail.x[i]}", trail.x[i] >= 0.0 && trail.x[i] < 1.0)
            assertTrue("not near 180°", trail.x[i] < 0.001 || trail.x[i] > 0.999)
        }
    }

    @Test
    fun newPointsAreJoinedToTheOnesAlreadyIndexed() {
        val all = eastwards(0.0, 90.0, 180.0, 270.0, 360.0)
        // Three points are too many for the recent index, so they go into the base one.
        val builder = FogIndexBuilder(recentMax = 2)
        assertEquals(3, builder.update(all.take(3)).base.size)
        val scene = builder.update(all)
        assertEquals(2, scene.recent.size)
        assertTrue((0 until 2).none { scene.recent.linkDx[it].isNaN() || scene.recent.filler[it] })
        assertTrue(scene.recent.maxLink > 0.0)
    }

    private fun join(points: List<ExploredPoint>) = TrailJoiner.join(points.withTrailStarts())

    private fun unjoined(trail: TrailJoiner.Trail) = 
        (0 until trail.size).filter { !trail.filler[it] && trail.linkDx[it].isNaN() }

    private fun metres(dx: Double, dy: Double) =
        hypot(dx, dy) * 2 * PI * 6_378_137.0 * cos(Math.toRadians(LAT))

    private fun eastwards(vararg metres: Double) =
        metres.mapIndexed { i, m -> at(m, i + 1L, i * 30_000L) }.withTrailStarts()

    private fun at(metresEast: Double, id: Long, time: Long): ExploredPoint {
        val (lat, lon) = destination(LAT, -0.12, 90.0, metresEast)
        return ExploredPoint(id, lat, lon, 200f, time, startsTrail = false)
    }

    private companion object {
        const val LAT = 51.5
    }
}
