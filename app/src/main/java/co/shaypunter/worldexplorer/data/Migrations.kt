package co.shaypunter.worldexplorer.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 1 → 2: every point knows whether it starts a trail (#7621). Same rule as [startsTrail], with the
 * times still exact: more than 5 minutes after the point before it, or earlier than it.
 */
private val SAVE_TRAIL_STARTS = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE explored_points ADD COLUMN startsTrail INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            """
            UPDATE explored_points SET startsTrail = 1
            WHERE COALESCE(
                timestamp - (
                    SELECT previous.timestamp FROM explored_points AS previous
                    WHERE previous.id < explored_points.id ORDER BY previous.id DESC LIMIT 1
                ) NOT BETWEEN 0 AND 300000,
                1)
            """
        )
    }
}

/**
 * Every schema change bumps the [AppDatabase] version and adds a migration
 * here, plus a case in MigrationTest. Never use fallbackToDestructiveMigration:
 * it would wipe the user's explored area.
 */
val ALL_MIGRATIONS: Array<Migration> = arrayOf(SAVE_TRAIL_STARTS)
