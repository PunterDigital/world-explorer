package co.shaypunter.worldexplorer.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "explored_points",
    indices = [Index(value = ["latitude", "longitude"])]
)
data class ExploredPoint(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Float,
    /** When it was recorded; only the day (midnight UTC) once it's older than [EXACT_TIME_MS]. */
    val timestamp: Long,
    /**
     * Whether it starts a new trail instead of carrying on from the point before it. The trails on
     * the map and the smoother go by this, never by [timestamp] (#7621).
     */
    @ColumnInfo(defaultValue = "0") val startsTrail: Boolean
)
