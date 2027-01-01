package co.shaypunter.worldexplorer.data

/** Two points recorded further apart in time than this belong to different trails. */
const val MAX_TRAIL_GAP_MS = 5L * 60L * 1000L

const val DAY_MS = 24L * 60L * 60L * 1000L

/** How long a point keeps the exact time it was recorded; after that only its day (#7621). */
const val EXACT_TIME_MS = 30L * DAY_MS

/**
 * Whether a point recorded at [timestamp] starts a new trail, given when the point before it was
 * recorded (null: there is none). Saved with the point ([ExploredPoint.startsTrail]), because
 * the exact times are dropped later. The 1 → 2 migration has the same rule in SQL.
 */
fun startsTrail(previousTimestamp: Long?, timestamp: Long): Boolean =
    previousTimestamp == null || timestamp - previousTimestamp !in 0..MAX_TRAIL_GAP_MS
