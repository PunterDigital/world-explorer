package co.shaypunter.worldexplorer.data

import androidx.collection.MutableLongObjectMap
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Area of the union of every point's explored circle, so overlapping circles
 * are counted once.
 *
 * Each circle is rasterised onto a grid of roughly [CELL_METERS]-square cells
 * (rows are a fixed number of metres tall; each row's longitude step widens
 * towards the poles so cells keep about the same area). A cell counts as
 * explored when its centre lies inside a circle. Cells are kept in a [CellSet], so
 * new points are added incrementally instead of re-scanning the history.
 *
 * Not thread-safe: feed it from a single coroutine.
 */
class ExploredArea {

    private val cells = CellSet()
    private var lastId = 0L

    val areaMeters2: Double
        get() = cells.size * CELL_METERS * CELL_METERS

    /**
     * Adds the points in [points] (ordered by id ascending) that haven't been
     * seen yet and returns the explored area in m². Starts over if the list no
     * longer contains the last point seen, e.g. after the data was cleared.
     */
    fun update(points: List<ExploredPoint>): Double {
        if (points.isEmpty() || points.last().id < lastId) reset()
        // Walk back from the end to find the first unseen point.
        var start = points.size
        while (start > 0 && points[start - 1].id > lastId) start--
        if (start == 0) reset()
        for (i in start until points.size) {
            val p = points[i]
            add(p.latitude, p.longitude, p.radiusMeters.toDouble())
            lastId = p.id
        }
        return areaMeters2
    }

    fun add(latitude: Double, longitude: Double, radiusMeters: Double) {
        val pointNorth = latitude * METERS_PER_DEGREE_LAT
        val firstRow = floor((pointNorth - radiusMeters) / CELL_METERS).toLong()
        val lastRow = floor((pointNorth + radiusMeters) / CELL_METERS).toLong()
        for (row in firstRow..lastRow) {
            val rowCentreNorth = (row + 0.5) * CELL_METERS
            val dy = rowCentreNorth - pointNorth
            val halfChord2 = radiusMeters * radiusMeters - dy * dy
            if (halfChord2 < 0) continue
            val halfChord = sqrt(halfChord2)
            val lonStep = lonStepDegrees(row)
            val metersPerDegreeLon = CELL_METERS / lonStep
            val pointEast = longitude * metersPerDegreeLon
            // Columns whose centre ((col + 0.5) cells east) is within the chord.
            val firstCol = ceil((pointEast - halfChord) / CELL_METERS - 0.5).toLong()
            val lastCol = floor((pointEast + halfChord) / CELL_METERS - 0.5).toLong()
            cells.addRow(row, firstCol, lastCol)
        }
    }

    fun reset() {
        cells.clear()
        lastId = 0L
    }

    private fun lonStepDegrees(row: Long): Double {
        val rowLat = (row + 0.5) * CELL_METERS / METERS_PER_DEGREE_LAT
        val cosLat = cos(Math.toRadians(rowLat)).coerceAtLeast(MIN_COS_LAT)
        return CELL_METERS / (METERS_PER_DEGREE_LAT * cosLat)
    }

    companion object {
        const val CELL_METERS = 50.0
        private const val METERS_PER_DEGREE_LAT = 111_320.0
        private const val MIN_COS_LAT = 0.0001

        // Earth's land surface area, ~148,940,000 km² (excludes oceans and seas).
        const val EARTH_LAND_AREA_M2 = 148_940_000_000_000.0

        /** [areaMeters2] as a percentage of Earth's land area, capped at 0–100. */
        fun percentOfLand(areaMeters2: Double): Double =
            (areaMeters2 / EARTH_LAND_AREA_M2 * 100.0).coerceIn(0.0, 100.0)

        /** π·r², for comparison with the rasterised area. */
        fun circleArea(radiusMeters: Double): Double = PI * radiusMeters * radiusMeters
    }
}

/**
 * A set of grid cells, one bit per cell (#8892). The bits sit in blocks of 32 x 32 cells
 * (1.6 x 1.6 km), and only blocks with an explored cell exist. A 400 m wide trail costs about
 * a byte per cell or less, in small pieces, so a very large map still fits in an app's memory.
 * One entry per cell took 16 to 32 bytes, in a single table that had to double in one go.
 */
internal class CellSet {
    private var blocks = MutableLongObjectMap<IntArray>()

    /** How many cells are in the set. */
    var size = 0L
        private set

    /** Adds the cells [firstCol]..[lastCol] of [row]; none when [lastCol] is before [firstCol]. */
    fun addRow(row: Long, firstCol: Long, lastCol: Long) {
        val rowInBlock = (row and LOW_BITS).toInt()
        var col = firstCol
        while (col <= lastCol) {
            val blockCol = col shr BLOCK_SHIFT
            val end = minOf(lastCol, (blockCol shl BLOCK_SHIFT) + LOW_BITS)
            val block = blocks.getOrPut(blockKey(row shr BLOCK_SHIFT, blockCol)) { IntArray(BLOCK_SIZE) }
            val before = block[rowInBlock]
            val mask = (-1 shl (col and LOW_BITS).toInt()) and (-1 ushr (LOW_BITS - (end and LOW_BITS)).toInt())
            block[rowInBlock] = before or mask
            size += (mask and before.inv()).countOneBits()
            col = end + 1
        }
    }

    fun clear() {
        // A new map, so the memory of a large one is given back.
        blocks = MutableLongObjectMap()
        size = 0L
    }

    private fun blockKey(blockRow: Long, blockCol: Long): Long = (blockRow shl 32) xor (blockCol and 0xFFFFFFFFL)

    private companion object {
        const val BLOCK_SHIFT = 5
        const val BLOCK_SIZE = 1 shl BLOCK_SHIFT
        const val LOW_BITS = (BLOCK_SIZE - 1).toLong()
    }
}
