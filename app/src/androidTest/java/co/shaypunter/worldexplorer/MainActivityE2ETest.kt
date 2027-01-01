package co.shaypunter.worldexplorer

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import co.shaypunter.worldexplorer.data.AppDatabase
import co.shaypunter.worldexplorer.data.ExploredArea
import co.shaypunter.worldexplorer.data.ExploredPoint
import co.shaypunter.worldexplorer.data.TrackingPreferences
import co.shaypunter.worldexplorer.location.BootReceiver
import co.shaypunter.worldexplorer.location.LocationTrackingService
import co.shaypunter.worldexplorer.location.MOVING_CADENCE
import co.shaypunter.worldexplorer.location.STATIONARY_CADENCE
import co.shaypunter.worldexplorer.update.UpdatePreferences
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.tileprovider.modules.SqlTileWriter
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.MapTileIndex

/**
 * Smoke test of the core flow: launch with location granted, tracking starts
 * on its own, a (mock) GPS fix is written to the database, and the tracking
 * button stops and restarts tracking.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityE2ETest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(context) }

    @Before
    fun setUp() {
        assumeEmulator()
        val pkg = context.packageName
        shell("pm grant $pkg ${Manifest.permission.ACCESS_FINE_LOCATION}")
        shell("pm grant $pkg ${Manifest.permission.ACCESS_COARSE_LOCATION}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant $pkg ${Manifest.permission.POST_NOTIFICATIONS}")
        }
        shell("appops set $pkg android:mock_location allow")

        // Fresh state, and skip the one-time background-location and battery
        // dialogs so they don't cover the map.
        AppDatabase.get(context).clearAllTables()
        TrackingPreferences(context).apply {
            trackingEnabled = false
            pausedByUser = false
            clearLastFix()
            backgroundLocationPrompted = true
            batteryOptPrompted = true
        }
        // No update checks against the real GitHub feed here (UpdateE2ETest covers them).
        UpdatePreferences(context).apply {
            clear()
            checksEnabled = false
        }
    }

    @After
    fun tearDown() {
        runCatching { Tasks.await(fused.setMockMode(false), 10, TimeUnit.SECONDS) }
        runCatching { LocationTrackingService.stop(context) }
    }

    @Test
    fun launchRecordsAFixAndTogglesTracking() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.mapView)).check(matches(isDisplayed()))
            onView(withId(R.id.statsText)).check(matches(withSubstring("explored")))
            // OSM attribution (tile usage policy / ODbL) stays on screen.
            onView(withId(R.id.osmAttribution))
                .check(matches(isDisplayed()))
                .check(matches(withSubstring("OpenStreetMap contributors")))

            // Location is granted, so tracking starts automatically.
            waitUntil("tracking to start") { TrackingPreferences(context).trackingEnabled }
            onView(withId(R.id.trackingDot)).check(matches(isDisplayed()))

            startMockLocations()
            val dao = AppDatabase.get(context).exploredPointDao()
            waitUntil("a mock fix to be recorded", timeoutMs = 60_000) {
                // Keep pushing fixes until the service's request picks one up.
                pushFix(mockFix(51.5007, -0.1246))
                runBlocking { dao.getAll() }.any {
                    Math.abs(it.latitude - 51.5007) < 0.001 && Math.abs(it.longitude + 0.1246) < 0.001
                }
            }

            // A fix ~1 km east: the service fills the gap with points ~143 m
            // apart (GapFiller: ceil(1000 / 150) = 7 steps, 6 in between).
            val eastLon = -0.1246 + 1_000.0 / (111_320.0 * Math.cos(Math.toRadians(51.5007)))
            waitUntil("the gap to the next fix to be filled", timeoutMs = 30_000) {
                pushFix(mockFix(51.5007, eastLon))
                runBlocking { dao.getAll() }.count {
                    Math.abs(it.latitude - 51.5007) < 0.0001 &&
                        it.longitude > -0.1246 + 0.0005 && it.longitude < eastLon - 0.0005
                } >= 6
            }

            tapTracking(it)
            waitUntil("tracking to stop") { !TrackingPreferences(context).trackingEnabled }
            onView(withId(R.id.trackingDot))
                .check(matches(withEffectiveVisibility(Visibility.GONE)))

            tapTracking(it)
            waitUntil("tracking to restart") { TrackingPreferences(context).trackingEnabled }
            onView(withId(R.id.trackingDot)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun backgroundTrackingSlowsDownWhileStationary() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil("tracking to start") { TrackingPreferences(context).trackingEnabled }
            startMockLocations()
            // Off screen: the background cadence (GPS every 30 s).
            scenario.moveToState(Lifecycle.State.CREATED)
            waitUntil("the background cadence") {
                LocationTrackingService.registeredCadenceForTest == MOVING_CADENCE
            }
            assertNoTrackingWakeLock()

            // The stationary check goes by the fixes' own times, so a fix
            // "six minutes later" at the same spot settles it without waiting.
            val t0 = System.currentTimeMillis()
            val prefs = TrackingPreferences(context)
            waitUntil("the first background fix", timeoutMs = 60_000) {
                pushFix(mockFix(51.5007, -0.1246, t0))
                prefs.lastFix?.timestamp == t0
            }
            waitUntil("the request to drop to balanced", timeoutMs = 90_000) {
                pushFix(mockFix(51.5009, -0.1246, t0 + 6 * 60_000L))
                LocationTrackingService.registeredCadenceForTest == STATIONARY_CADENCE
            }
            assertNoTrackingWakeLock()

            // 500 m north: moving again, back to GPS.
            waitUntil("the request to go back to high accuracy", timeoutMs = 240_000) {
                pushFix(mockFix(51.5052, -0.1246, t0 + 7 * 60_000L))
                LocationTrackingService.registeredCadenceForTest == MOVING_CADENCE
            }
        }
    }

    /** Tracking used to hold a wake lock with no timeout all day (#5672). */
    private fun assertNoTrackingWakeLock() {
        val power = shell("dumpsys power")
        assertFalse("tracking wake lock held: $power", power.contains("WorldExplorer:LocationTracking"))
    }

    @Test
    fun notificationStopKeepsTrackingOff() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntil("tracking to start") { TrackingPreferences(context).trackingEnabled }
            onView(withId(R.id.trackingDot)).check(matches(isDisplayed()))

            // Tap Stop the way the user would: fire the action on the
            // service's own notification.
            val notifications = context.getSystemService(NotificationManager::class.java)
            var stopAction: android.app.PendingIntent? = null
            waitUntil("the tracking notification") {
                stopAction = notifications.activeNotifications
                    .firstOrNull { it.notification.channelId == WorldExplorerApp.TRACKING_CHANNEL_ID }
                    ?.notification?.actions?.firstOrNull()?.actionIntent
                stopAction != null
            }
            stopAction!!.send()

            waitUntil("tracking to stop") { !TrackingPreferences(context).trackingEnabled }
            assertTrue(TrackingPreferences(context).lastFix == null)
            // The open activity follows the change without being reopened.
            waitUntil("the tracking dot to hide") {
                var hidden = false
                it.onActivity { a -> hidden = !a.findViewById<android.view.View>(R.id.trackingDot).isShown }
                hidden
            }
        }

        // Reopening the app must not quietly start tracking again.
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.mapView)).check(matches(isDisplayed()))
            Thread.sleep(2_000)
            assertFalse(TrackingPreferences(context).trackingEnabled)
            onView(withId(R.id.trackingDot))
                .check(matches(withEffectiveVisibility(Visibility.GONE)))
        }

        // Nor must a reboot.
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(TrackingPreferences(context).trackingEnabled)
    }

    @Test
    fun bootWithoutBackgroundLocationWaitsForTheAppToOpen() {
        // Android 14 crashed here: a location foreground service started at
        // boot without "Allow all the time" throws a SecurityException.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        assertTrue(
            "the test grants only while-in-use location",
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
        )
        waitUntil("an earlier test's service to stop") { !isTrackingServiceRunning() }
        TrackingPreferences(context).trackingEnabled = true

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Thread.sleep(2_000)
        assertFalse(isTrackingServiceRunning())
        assertTrue(TrackingPreferences(context).trackingEnabled)

        // Tracking picks up again the next time the app is opened.
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntil("tracking to resume") { isTrackingServiceRunning() }
            onView(withId(R.id.trackingDot)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun percentExploredCountsOverlappingCirclesOnce() {
        // Tracking stays off so no extra fix changes the number.
        TrackingPreferences(context).pausedByUser = true

        // A 30 x 30 km block of points 300 m apart: their 200 m circles overlap.
        val points = (0 until 100).flatMap { row ->
            (0 until 100).map { col ->
                ExploredPoint(
                    latitude = 45.0 + row * 300.0 / 111_320.0,
                    longitude = 7.0 + col * 300.0 / (111_320.0 * Math.cos(Math.toRadians(45.0))),
                    radiusMeters = LocationTrackingService.UNLOCK_RADIUS_METERS,
                    timestamp = 0L,
                    startsTrail = true
                )
            }
        }
        val db = AppDatabase.get(context)
        runBlocking { db.withTransaction { points.forEach { db.exploredPointDao().insert(it) } } }

        val union = ExploredArea().update(runBlocking { db.exploredPointDao().getAll() })
        val naiveSum = points.size * Math.PI * 200.0 * 200.0
        val expected = formatPercent(union)
        assertNotEquals("test area too small to tell the two apart", formatPercent(naiveSum), expected)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var shown = ""
            waitUntil("the stats to show the union area", timeoutMs = 30_000) {
                scenario.onActivity { shown = it.findViewById<TextView>(R.id.statsText).text.toString() }
                shown.startsWith(expected)
            }
        }
    }

    /**
     * Over 20,000 km² of trails, as many points as a real map that size has (#8892). Counting it
     * once took more memory than an app gets on this emulator (192 MB), fog included.
     */
    @Test
    fun aVeryLargeMapOpensAndShowsItsArea() {
        TrackingPreferences(context).pausedByUser = true
        val db = AppDatabase.get(context)
        try {
            // 380 trails of 143 km next to each other, a point every 143 m as GapFiller leaves them.
            // Made by SQLite itself: 380,000 inserts from here take minutes.
            val lonStep = 143.0 / (111_320.0 * Math.cos(Math.toRadians(45.0)))
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO explored_points (latitude, longitude, radiusMeters, timestamp, startsTrail)
                WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < 379999)
                SELECT 45.0 + (i / 1000) * ${400.0 / 111_320.0}, 7.0 + (i % 1000) * $lonStep,
                    ${LocationTrackingService.UNLOCK_RADIUS_METERS}, 0, i % 1000 = 0
                FROM n
                """
            )

            val atLeast = ExploredArea.percentOfLand(20_000e6)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitUntil("the area of the large map", timeoutMs = 120_000) {
                    var shown = ""
                    scenario.onActivity { shown = it.findViewById<TextView>(R.id.statsText).text.toString() }
                    (shown.substringBefore('%').toDoubleOrNull() ?: 0.0) >= atLeast
                }
            }
        } finally {
            db.clearAllTables()
        }
    }

    /** What goes and what stays (#7621, #8754): the points, the last place and the map images go, every setting stays. */
    @Test
    fun deletingTheMapAsksFirstAndKeepsTheSettings() {
        val prefs = TrackingPreferences(context)
        prefs.pausedByUser = true // no new fix while this runs
        prefs.setLastFix(45.0, 7.0, 1_700_000_000_000L)
        prefs.smoothedUpToId = 1L
        UpdatePreferences(context).autoDownload = true
        val dao = AppDatabase.get(context).exploredPointDao()
        val point = ExploredPoint(
            latitude = 45.0, longitude = 7.0, radiusMeters = 10_000f, timestamp = 0L, startsTrail = true
        )
        runBlocking { dao.insertAll(listOf(point, point.copy(latitude = 46.0))) }
        // A saved map image of a place that isn't on screen, so the map can't fetch it again meanwhile.
        val images = SqlTileWriter()
        val image = MapTileIndex.getTileIndex(19, 1, 1)
        val source = TileSourceFactory.MAPNIK
        val expires = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(7)
        images.saveFile(source, image, byteArrayOf(1, 2, 3).inputStream(), expires) // always answers false; "exists" below checks it

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun shown(): String {
                var text = ""
                scenario.onActivity { text = it.findViewById<TextView>(R.id.statsText).text.toString() }
                return text
            }
            waitUntil("the map to load") { shown().startsWith("00.0") && !shown().startsWith("00.00000%") }

            // "Keep my map" changes nothing.
            onView(withId(R.id.btnSettings)).perform(click())
            onView(withId(R.id.btnDeleteMap)).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withText(R.string.delete_map_message)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(R.string.delete_map_keep)).inRoot(isDialog()).perform(click())
            assertEquals(2, runBlocking { dao.getAll() }.size)
            assertNotNull(prefs.lastFix)
            assertTrue(images.exists(source, image))

            onView(withId(R.id.btnSettings)).perform(click())
            onView(withId(R.id.btnDeleteMap)).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withText(R.string.delete_map_confirm)).inRoot(isDialog()).perform(click())
            waitUntil("the map to empty") { shown().startsWith("00.00000%") }
            waitUntil("the saved map images to go") { !images.exists(source, image) }
        }
        assertEquals(emptyList<ExploredPoint>(), runBlocking { dao.getAll() })
        assertNull(prefs.lastFix)
        // The write-ahead log next to the database is emptied too.
        assertEquals(0L, context.getDatabasePath("world-explorer.db-wal").length())

        assertTrue(prefs.pausedByUser)
        assertTrue(prefs.backgroundLocationPrompted)
        assertTrue(prefs.batteryOptPrompted)
        assertTrue(UpdatePreferences(context).autoDownload)
        assertFalse(UpdatePreferences(context).checksEnabled)
    }

    @Test
    fun controlsStayClearOfTheSystemBars() {
        TrackingPreferences(context).pausedByUser = true

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var problems = listOf("not laid out yet")
            waitUntil("every control to clear the system bars") {
                scenario.onActivity { problems = systemBarProblems(it) }
                problems.isEmpty()
            }
            assertTrue(problems.joinToString(), problems.isEmpty())
        }
    }

    /** What sits under a system bar or cutout; empty when the layout is right. */
    private fun systemBarProblems(activity: MainActivity): List<String> {
        val root = activity.findViewById<View>(R.id.root)
        val insets = ViewCompat.getRootWindowInsets(root)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        if (insets == null || root.height == 0) return listOf("not laid out yet")

        val found = mutableListOf<String>()
        // Edge-to-edge: the map itself runs under the status bar.
        if (insets.top == 0) found += "no status bar inset (not edge-to-edge)"
        if (activity.findViewById<View>(R.id.mapView).locationInWindow()[1] != 0) {
            found += "map does not start at the top of the window"
        }
        listOf(R.id.statusBar, R.id.btnSettings, R.id.osmAttribution, R.id.btnTracking, R.id.btnCenter).forEach { id ->
            val view = activity.findViewById<View>(id)
            val (x, y) = view.locationInWindow()
            val name = activity.resources.getResourceEntryName(id)
            if (y < insets.top) found += "$name under the status bar"
            if (y + view.height > root.height - insets.bottom) found += "$name under the navigation bar"
            if (x < insets.left || x + view.width > root.width - insets.right) {
                found += "$name under a side bar or cutout"
            }
        }
        return found
    }

    private fun View.locationInWindow() = IntArray(2).also { getLocationInWindow(it) }

    /**
     * performClick rather than Espresso's click(): on a slow CI emulator a tap
     * can "oversleep" into a long press and never toggle (as in UpdateE2ETest).
     */
    private fun tapTracking(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { it.findViewById<View>(R.id.btnTracking).performClick() }
    }

    private fun formatPercent(areaM2: Double) =
        String.format(Locale.US, "%08.5f%%", areaM2 / 148_940_000_000_000.0 * 100.0)

    /**
     * On a freshly booted emulator Play services can hang, and Android then restarts it. A call from
     * before that is never answered, so ask again (#8901).
     */
    private fun startMockLocations() =
        waitUntil("Play services to take mock locations", timeoutMs = 180_000) {
            answers(fused.setMockMode(true), 20)
        }

    /**
     * Sends a fix. It gets lost when Play services hangs or restarts, which also ends the mock mode:
     * callers repeat it until the app has the fix.
     */
    private fun pushFix(fix: Location) {
        if (!answers(fused.setMockLocation(fix), 10)) answers(fused.setMockMode(true), 20)
    }

    /** False when Play services doesn't answer or went away. Any other error still fails the test. */
    private fun answers(task: Task<Void>, seconds: Long): Boolean = try {
        Tasks.await(task, seconds, TimeUnit.SECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } catch (e: ExecutionException) {
        if (e.cause !is ApiException) throw e
        false
    }

    private fun mockFix(lat: Double, lon: Double, timeMs: Long = System.currentTimeMillis()) = Location("fused").apply {
        latitude = lat
        longitude = lon
        accuracy = 5f
        time = timeMs
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Suppress("DEPRECATION") // still returns the caller's own services
    private fun isTrackingServiceRunning() =
        context.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == LocationTrackingService::class.java.name }

}
