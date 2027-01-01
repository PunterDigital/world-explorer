package co.shaypunter.worldexplorer.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import co.shaypunter.worldexplorer.assumeEmulator
import co.shaypunter.worldexplorer.ui.TrailJoiner
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Builds each exported schema version (app/schemas) and checks that the
 * current database opens it with [ALL_MIGRATIONS] and keeps the data. When an
 * entity changes without a version bump and migration, Room fails to validate
 * the old file here instead of crashing on users' phones.
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(instrumentation, AppDatabase::class.java)

    @Before
    fun setUp() = assumeEmulator()

    @Test
    fun version1OpensWithTheCurrentDatabaseAndKeepsPoints() {
        helper.createDatabase(TEST_DB, 1).use { db ->
            db.insert(
                "explored_points",
                SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply {
                    put("latitude", 51.5007)
                    put("longitude", -0.1246)
                    put("radiusMeters", 200f)
                    put("timestamp", 1_700_000_000_000L)
                }
            )
        }

        val db = Room.databaseBuilder(instrumentation.targetContext, AppDatabase::class.java, TEST_DB)
            .addMigrations(*ALL_MIGRATIONS)
            .build()
        try {
            // Opening validates the migrated schema against the current entities.
            val points = runBlocking { db.exploredPointDao().getAll() }
            assertEquals(1, points.size)
            assertEquals(51.5007, points.single().latitude, 1e-9)
            assertEquals(200f, points.single().radiusMeters)
        } finally {
            db.close()
            instrumentation.targetContext.deleteDatabase(TEST_DB)
        }
    }

    /**
     * The map must look the same after an update (#7621): the trails drawn from a migrated history
     * whose times are now days are the ones its exact times gave.
     */
    @Test
    fun version1TrailsSurviveTheUpdateAndLosingTheirTimes() {
        val random = Random(7621)
        var time = 1_600_000_000_000L
        val old = (1L..2_000L).map { id ->
            time += when (random.nextInt(20)) {
                0 -> MAX_TRAIL_GAP_MS + 1 + random.nextLong(2 * DAY_MS)
                1 -> -1L
                2 -> MAX_TRAIL_GAP_MS
                else -> random.nextLong(30_000L)
            }
            // Ids with holes, as after a failed insert.
            ExploredPoint(id * 3, 51.5, -0.12 + id * 0.002, 200f, time, startsTrail = false)
        }.withTrailStarts()
        helper.createDatabase(TEST_DB, 1).use { db ->
            db.beginTransaction()
            for (p in old) {
                db.execSQL(
                    "INSERT INTO explored_points (id, latitude, longitude, radiusMeters, timestamp) VALUES (?, ?, ?, ?, ?)",
                    arrayOf<Any>(p.id, p.latitude, p.longitude, p.radiusMeters, p.timestamp)
                )
            }
            db.setTransactionSuccessful()
            db.endTransaction()
        }

        val db = Room.databaseBuilder(instrumentation.targetContext, AppDatabase::class.java, TEST_DB)
            .addMigrations(*ALL_MIGRATIONS)
            .build()
        try {
            val migrated = runBlocking { db.exploredPointDao().getAll() }
            assertEquals(old, migrated)
            val daysOnly = runBlocking {
                ExploredRepository(db).forgetOldTimes(now = time + 100 * DAY_MS)
                db.exploredPointDao().getAll()
            }
            assertEquals(old.map { it.copy(timestamp = it.timestamp - it.timestamp % DAY_MS) }, daysOnly)
            val before = TrailJoiner.join(old)
            val after = TrailJoiner.join(daysOnly)
            assertArrayEquals(before.x, after.x, 0.0)
            assertArrayEquals(before.linkDx, after.linkDx, 0.0)
        } finally {
            db.close()
            instrumentation.targetContext.deleteDatabase(TEST_DB)
        }
    }

    private companion object {
        const val TEST_DB = "migration-test.db"
    }
}
