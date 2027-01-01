package co.shaypunter.worldexplorer.data

import co.shaypunter.worldexplorer.ui.TrailJoiner
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailStartsTest {

    @Test
    fun aTrailStartsAfterFiveMinutesOrWhenTheClockGoesBack() {
        assertTrue(startsTrail(null, 0L))
        assertFalse(startsTrail(1_000L, 1_000L))
        assertFalse(startsTrail(1_000L, 1_000L + MAX_TRAIL_GAP_MS))
        assertTrue(startsTrail(1_000L, 1_001L + MAX_TRAIL_GAP_MS))
        assertTrue(startsTrail(1_000L, 999L))
    }

    /** The map must look the same once the exact times are gone (#7621). */
    @Test
    fun droppingTheTimesChangesNeitherTheTrailsNorTheSmoothing() {
        val random = Random(7621)
        var time = 1_700_000_000_000L
        var metres = 0.0
        val exact = (1L..3_000L).map { id ->
            time += when (random.nextInt(20)) {
                0 -> MAX_TRAIL_GAP_MS + random.nextLong(3 * DAY_MS)
                1 -> -random.nextLong(60_000L)
                2 -> MAX_TRAIL_GAP_MS
                else -> random.nextLong(30_000L)
            }
            metres += random.nextDouble(20.0, 400.0)
            val (lat, lon) = destination(51.5 + random.nextDouble() * 0.0002, -0.12, 90.0, metres)
            ExploredPoint(id, lat, lon, 200f, time, startsTrail = false)
        }.withTrailStarts()
        val daysOnly = exact.map { it.copy(timestamp = it.timestamp - it.timestamp % DAY_MS) }
        assertTrue(exact.count { it.startsTrail } in 100..1_000)

        val before = TrailJoiner.join(exact)
        val after = TrailJoiner.join(daysOnly)
        assertArrayEquals(before.x, after.x, 0.0)
        assertArrayEquals(before.y, after.y, 0.0)
        assertArrayEquals(before.linkDx, after.linkDx, 0.0)
        assertArrayEquals(before.linkDy, after.linkDy, 0.0)
        assertArrayEquals(before.filler, after.filler)

        fun moved(points: List<ExploredPoint>) =
            TrailSmoother.smooth(points, 0L).updates.map { Triple(it.id, it.latitude, it.longitude) }
        assertTrue(moved(exact).isNotEmpty())
        assertEquals(moved(exact), moved(daysOnly))
    }
}
