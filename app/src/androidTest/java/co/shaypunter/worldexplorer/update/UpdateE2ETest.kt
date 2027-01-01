package co.shaypunter.worldexplorer.update

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.isNotEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import co.shaypunter.worldexplorer.BuildConfig
import co.shaypunter.worldexplorer.MainActivity
import co.shaypunter.worldexplorer.R
import co.shaypunter.worldexplorer.assumeEmulator
import co.shaypunter.worldexplorer.data.TrackingPreferences
import co.shaypunter.worldexplorer.shell
import co.shaypunter.worldexplorer.waitUntil
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * In-app updates against a fake release feed on the device's loopback: the
 * "Update to vX.Y.Z" prompt, the once-a-day limit, the settings toggle, the
 * "Install unknown apps" explainer, and the download being checked before it
 * reaches the installer. Installing over the app for real is a manual check
 * (it would replace the app under test).
 */
@RunWith(AndroidJUnit4::class)
class UpdateE2ETest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pkg = context.packageName
    private lateinit var server: FakeReleaseServer
    private val prefs by lazy { UpdatePreferences(context) }

    private val newer = "v99.0.0"

    @Before
    fun setUp() {
        assumeEmulator()
        server = FakeReleaseServer()
        UpdateFeed.testOverrideUrl = server.feedUrl

        // Location granted and every first-launch dialog already answered, so
        // nothing covers the map; tracking stays off.
        shell("pm grant $pkg ${Manifest.permission.ACCESS_FINE_LOCATION}")
        shell("pm grant $pkg ${Manifest.permission.ACCESS_COARSE_LOCATION}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant $pkg ${Manifest.permission.POST_NOTIFICATIONS}")
        }
        TrackingPreferences(context).apply {
            trackingEnabled = false
            pausedByUser = true
            backgroundLocationPrompted = true
            batteryOptPrompted = true
        }
        prefs.clear()
        setInstallAllowed(false)
        AppUpdater(context).deleteDownloads()
        // A session left by an earlier, crashed run.
        AppUpdater(context).abandonOpenSessions()
    }

    @After
    fun tearDown() {
        if (!::server.isInitialized) return
        UpdateFeed.testOverrideUrl = null
        server.close()
        prefs.downloadId?.let { AppUpdater(context).cancelDownload(it) }
        prefs.clear()
        AppUpdater(context).deleteDownloads()
        AppUpdater.installPermissionTestOverride = null
        AppUpdater.forceUserActionTestOverride = false
        AppUpdater.confirmIntentTestSink = null
        InstallConfirmations.take()
        AppUpdater(context).abandonOpenSessions()
    }

    @Test
    fun newerReleaseShowsTheUpdatePrompt() {
        server.feedJson = server.release(newer)

        launch { scenario ->
            waitForChip(scenario, "Update to v99.0.0")
            assertEquals(listOf(FakeReleaseServer.FEED_PATH), server.requests)
            assertNotNull(prefs.lastCheckAt)
            assertEquals("99.0.0", prefs.latestRelease?.version)
        }
    }

    /**
     * The signature comes with the release, and Android's own crypto accepts it (#7606). The app's
     * own APK stands in for the update; only its version keeps it from being installable.
     */
    @Test
    fun theSignatureIsFetchedAndChecked() {
        val key = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val ownApk = File(context.applicationInfo.sourceDir)
        val sha256 = AppUpdater.sha256(ownApk)
        val name = "WorldExplorer-$newer.apk"
        server.signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update("world-explorer release file\nname=$name\nversion=99.0.0\nsha256=$sha256\n".toByteArray())
            Base64.encodeToString(sign(), Base64.NO_WRAP)
        }
        server.feedJson = server.release(newer, sha256 = sha256)

        val release = AppUpdater(context).fetchLatestRelease()
        assertEquals(server.signature, release.signature)
        prefs.latestRelease = release
        assertEquals("kept across restarts", release, prefs.latestRelease)

        val facts = ApkFacts(pkg, "99.0.0", Long.MAX_VALUE, sha256)
        val publicKey = Base64.encodeToString(key.public.encoded, Base64.NO_WRAP)
        assertNull(rejectDownloadedApk(facts, release, pkg, 1, publicKey))
        // The key built into the app didn't sign this.
        assertEquals(
            "the signature isn't ours",
            rejectDownloadedApk(facts, release, pkg, 1, UpdateFeed.PUBLIC_KEY)
        )
    }

    @Test
    fun currentReleaseShowsNothing() {
        server.feedJson = server.release("v${BuildConfig.VERSION_NAME}")

        launch { scenario ->
            waitUntil("the launch check") { server.requests.isNotEmpty() && prefs.lastCheckAt != null }
            Thread.sleep(1_000)
            assertFalse(chipShown(scenario))
        }
    }

    /** No release, no APK and a refused link all say "couldn't check", never "up to date" (#7627). */
    @Test
    fun anAnswerThatCannotBeUsedIsAFailedCheck() {
        server.feedJson = server.release(newer)
        val found = parseLatestRelease(server.feedJson!!, allowInsecureUrls = true)
        val refused = server.feedJson!!.replace("http://127.0.0.1", "https://example.com")
        val answers = listOf(null, "not json", """{"tag_name": "$newer", "assets": []}""", refused)
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (answer in answers) {
            prefs.clear()
            prefs.latestRelease = found
            server.feedJson = answer
            val viewModel = UpdateViewModel(app)
            viewModel.checkNow()
            val event = runBlocking { withTimeout(20_000) { viewModel.events.first() } }
            assertEquals(
                "for $answer",
                UpdateEvent.Message(context.getString(R.string.update_check_failed)),
                event
            )
            assertEquals("the release found earlier stays", found, prefs.latestRelease)
            assertNull("the next launch asks again", prefs.lastCheckAt)
        }
    }

    @Test
    fun checksAtMostOnceADay() {
        server.feedJson = server.release(newer)
        // Checked an hour ago and found v99: the prompt shows without asking again.
        prefs.lastCheckAt = System.currentTimeMillis() - 60 * 60 * 1000L
        prefs.latestRelease = parseLatestRelease(server.feedJson!!, allowInsecureUrls = true)

        launch { scenario ->
            waitForChip(scenario, "Update to v99.0.0")
            Thread.sleep(2_000)
            assertTrue("no request within the day: ${server.requests}", server.requests.isEmpty())
        }

        // A day later the next launch asks again.
        prefs.lastCheckAt = System.currentTimeMillis() - 25 * 60 * 60 * 1000L
        launch {
            waitUntil("the next day's check") { server.requests == listOf(FakeReleaseServer.FEED_PATH) }
        }
    }

    @Test
    fun settingsToggleTurnsChecksOff() {
        server.feedJson = server.release(newer)

        launch { scenario ->
            waitForChip(scenario, "Update to v99.0.0")

            onView(withId(R.id.btnSettings)).perform(click())
            onView(withId(R.id.versionText)).inRoot(isDialog())
                .check(matches(withText("Version ${BuildConfig.VERSION_NAME}")))
            onView(withId(R.id.mapSourceText)).inRoot(isDialog())
                .check(matches(withSubstring("OpenStreetMap")))
            onView(withId(R.id.backupText)).inRoot(isDialog())
                .check(matches(withSubstring("end-to-end encrypted")))
            onView(withId(R.id.switchUpdateChecks)).inRoot(isDialog())
                .check(matches(isChecked()))
                .perform(click())
            onView(withText(R.string.settings_done)).inRoot(isDialog()).perform(click())

            assertFalse(prefs.checksEnabled)
            waitUntil("the prompt to hide") { !chipShown(scenario) }
        }

        // Off means no launch check at all, even a day later.
        prefs.lastCheckAt = null
        server.requests.clear()
        launch { scenario ->
            Thread.sleep(2_000)
            assertTrue("no request with checks off: ${server.requests}", server.requests.isEmpty())
            assertFalse(chipShown(scenario))
        }
    }

    @Test
    fun explainsInstallUnknownAppsBeforeAnything() {
        server.feedJson = server.release(newer)

        launch { scenario ->
            waitForChip(scenario, "Update to v99.0.0")
            tapChip(scenario)

            onView(withText(R.string.install_permission_title)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withSubstring("Allow from this source")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(R.string.install_permission_skip)).inRoot(isDialog()).perform(click())

            // "Not now" downloads nothing.
            Thread.sleep(1_000)
            assertNull(prefs.downloadId)
            assertTrue(server.requests.none { it.startsWith("/download/") })
            waitForChip(scenario, "Update to v99.0.0")
        }
    }

    @Test
    fun downloadedApkIsCheckedBeforeInstalling() {
        // DownloadManager runs as a job that waits for a *validated* network,
        // even for a loopback URL. An emulator whose DNS doesn't work (this PC's
        // Gradle managed device) never validates, so the download never starts.
        val network = context.getSystemService(ConnectivityManager::class.java).let {
            it.getNetworkCapabilities(it.activeNetwork)
        }
        assumeTrue(
            "DownloadManager needs a validated network (emulator DNS working)",
            network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        )
        setInstallAllowed(true)
        // Serve the app's own APK (version ${BuildConfig.VERSION_NAME}) as "v99.0.0":
        // it downloads, then fails the version check and is deleted instead
        // of reaching the installer.
        val ownApk = File(context.applicationInfo.sourceDir)
        server.apkBytes = ownApk.readBytes()
        server.feedJson = server.release(newer, sha256 = AppUpdater.sha256(ownApk))

        launch { scenario ->
            waitForChip(scenario, "Update to v99.0.0")
            tapChip(scenario)

            waitUntil("DownloadManager to fetch the APK", timeoutMs = 60_000) {
                "/download/WorldExplorer-v99.0.0.apk" in server.requests
            }
            waitUntil("the rejected download to be discarded", timeoutMs = 60_000) {
                prefs.downloadId == null && noApkLeft()
            }
            // Back to offering the update.
            waitForChip(scenario, "Update to v99.0.0")
        }
    }

    @Test
    fun autoDownloadToggleFollowsUpdateChecks() {
        server.feedJson = server.release("v${BuildConfig.VERSION_NAME}")

        launch {
            onView(withId(R.id.btnSettings)).perform(click())
            onView(withId(R.id.switchAutoDownload)).inRoot(isDialog())
                .check(matches(isNotChecked()))
                .check(matches(isEnabled()))
                .perform(click())
            assertTrue(prefs.autoDownload)

            // Without update checks there's nothing to download.
            onView(withId(R.id.switchUpdateChecks)).inRoot(isDialog()).perform(click())
            onView(withId(R.id.switchAutoDownload)).inRoot(isDialog())
                .check(matches(isChecked()))
                .check(matches(isNotEnabled()))
            onView(withText(R.string.settings_done)).inRoot(isDialog()).perform(click())
            assertFalse(prefs.checksEnabled)
            assertTrue(prefs.autoDownload)
        }

        // Kept across launches.
        launch {
            onView(withId(R.id.btnSettings)).perform(click())
            onView(withId(R.id.switchAutoDownload)).inRoot(isDialog())
                .check(matches(isChecked()))
                .check(matches(isNotEnabled()))
        }
    }

    @Test
    fun autoDownloadFetchesTheApkWithoutATap() {
        val network = context.getSystemService(ConnectivityManager::class.java).let {
            it.getNetworkCapabilities(it.activeNetwork)
        }
        assumeTrue(
            "DownloadManager needs a validated network (emulator DNS working)",
            network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        )
        // Automatic downloads stay off metered networks, so they'd never start on one.
        assumeTrue(
            "automatic downloads wait for an unmetered network",
            network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        )
        prefs.autoDownload = true
        // The app's own APK as "v99.0.0": downloaded with nobody tapping, then
        // rejected (wrong version) and not fetched again by itself.
        val ownApk = File(context.applicationInfo.sourceDir)
        server.apkBytes = ownApk.readBytes()
        server.feedJson = server.release(newer, sha256 = AppUpdater.sha256(ownApk))

        launch { scenario ->
            waitUntil("DownloadManager to fetch the APK by itself", timeoutMs = 60_000) {
                "/download/WorldExplorer-v99.0.0.apk" in server.requests
            }
            waitUntil("the rejected download to be discarded", timeoutMs = 60_000) {
                prefs.downloadId == null && noApkLeft()
            }
            assertEquals("99.0.0", prefs.autoDownloadSkippedVersion)
            waitForChip(scenario, "Update to v99.0.0")
            Thread.sleep(3_000)
            assertEquals(
                "a rejected version isn't fetched again: ${server.requests}",
                1, server.requests.count { it.startsWith("/download/") }
            )
        }
    }

    @Test
    fun installSessionAsksForConfirmation() {
        // Never let Android install silently here: it would replace the app under test.
        AppUpdater.forceUserActionTestOverride = true
        val confirmations = java.util.concurrent.CopyOnWriteArrayList<android.content.Intent>()
        AppUpdater.confirmIntentTestSink = { confirmations += it }
        // Not in the updates folder: the app clears that on launch when nothing is pending.
        val apk = File(context.cacheDir, "WorldExplorer-v99.0.0.apk")
        File(context.applicationInfo.sourceDir).copyTo(apk, overwrite = true)

        launch {
            AppUpdater(context).installWithSession(apk, AppUpdater.sha256(apk))
            // The session reports back to InstallStatusReceiver, which checks the
            // confirmation and hands it to MainActivity, which would show this.
            waitUntil("the installer's confirmation", timeoutMs = 30_000) { confirmations.isNotEmpty() }
            val confirm = confirmations.first()
            assertNotNull(confirm.action)
            // Pinned to the system installer it resolved to, with no URI grants.
            val target = confirm.component
            assertNotNull(target)
            assertTrue(target!!.packageName != pkg)
            assertEquals(0, confirm.flags and GRANT_FLAGS)
            assertNull(confirm.selector)
            assertEquals(1, context.packageManager.packageInstaller.mySessions.size)
        }
    }

    @Test
    fun installSessionRefusesAnApkThatChangedAfterTheCheck() {
        AppUpdater.forceUserActionTestOverride = true
        val confirmations = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        AppUpdater.confirmIntentTestSink = { confirmations += it }
        val apk = File(context.cacheDir, "WorldExplorer-v99.0.0.apk")
        File(context.applicationInfo.sourceDir).copyTo(apk, overwrite = true)
        // What a swap between the check and the copy into the session looks like.
        val checked = "0".repeat(64)

        launch {
            try {
                AppUpdater(context).installWithSession(apk, checked)
                fail("a changed APK must not be committed")
            } catch (_: ApkChangedException) {
            }
            // Android drops an abandoned session asynchronously.
            waitUntil("the session to be abandoned") {
                context.packageManager.packageInstaller.mySessions.isEmpty()
            }
            Thread.sleep(2_000)
            assertTrue(confirmations.isEmpty())
        }
    }

    @Test
    fun installStatusReceiverIsNotExported() {
        val info = context.packageManager.getReceiverInfo(
            ComponentName(context, InstallStatusReceiver::class.java), 0
        )
        assertFalse(info.exported)
    }

    @Test
    fun installStatusFromAnotherAppStartsNothing() {
        val confirmations = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        AppUpdater.confirmIntentTestSink = { confirmations += it }
        // What another app could send to the exported MainActivity (#5616): a
        // "confirmation" that would hand it lasting access to the update folder.
        val smuggled = Intent(Settings.ACTION_SETTINGS)
            .setData(android.net.Uri.parse("content://$pkg.updates/updates/WorldExplorer-v99.0.0.apk"))
            .addFlags(GRANT_FLAGS)
        val forged = Intent(context, MainActivity::class.java)
            .setAction(AppUpdater.ACTION_INSTALL_STATUS)
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, smuggled)

        val started = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                started += intent
                // Block the smuggled intent if it ever gets started; let the rest through.
                return if (intent.action == Settings.ACTION_SETTINGS) {
                    Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                } else {
                    null
                }
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            // Cold start with the forged intent, then again through onNewIntent.
            ActivityScenario.launch<MainActivity>(forged).use { scenario ->
                Thread.sleep(1_500)
                scenario.onActivity {
                    it.startActivity(Intent(forged).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                Thread.sleep(1_500)
                // Straight at the receiver (only our own process can reach it): a
                // confirmation that isn't the package installer's is dropped.
                context.sendBroadcast(
                    Intent(context, InstallStatusReceiver::class.java)
                        .setAction(AppUpdater.ACTION_INSTALL_STATUS)
                        .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                        .putExtra(Intent.EXTRA_INTENT, smuggled)
                )
                Thread.sleep(2_000)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        assertTrue("smuggled intent started: $started", started.none { it.action == Settings.ACTION_SETTINGS })
        assertTrue("confirmation passed on: $confirmations", confirmations.isEmpty())
        assertNull(InstallConfirmations.pending.value)
    }

    @Test
    fun installerGetsTheApkThroughTheFileProvider() {
        // The app-private copy, never the external download folder.
        val dir = AppUpdater(context).installDir
        dir.mkdirs()
        val apk = File(dir, "WorldExplorer-v99.0.0.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val intent = AppUpdater(context).installIntent(apk)

        assertEquals(APK_CONTENT_TYPE, intent.type)
        assertEquals("content", intent.data?.scheme)
        assertEquals("$pkg.updates", intent.data?.authority)
        assertTrue(intent.flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val bytes = context.contentResolver.openInputStream(intent.data!!)!!.use { it.readBytes() }
        assertEquals(listOf<Byte>(1, 2, 3), bytes.toList())
    }

    /** Neither the download folder nor the app-private copy holds an APK. */
    private fun noApkLeft(): Boolean =
        File(context.getExternalFilesDir(null), AppUpdater.UPDATES_DIR).listFiles().isNullOrEmpty() &&
            AppUpdater(context).installDir.listFiles().isNullOrEmpty()

    /**
     * Stands in for "Install unknown apps". Not the real app op: revoking it
     * (allow → default/deny) kills the app's process, and this test with it.
     */
    private fun setInstallAllowed(allowed: Boolean) {
        AppUpdater.installPermissionTestOverride = allowed
    }

    /**
     * performClick rather than Espresso's click(): on a slow emulator a tap can
     * "oversleep" into a long press, which the chip ignores.
     */
    private fun tapChip(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { it.findViewById<View>(R.id.btnUpdate).performClick() }
    }

    private companion object {
        const val GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    }

    private fun launch(block: (ActivityScenario<MainActivity>) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use(block)
    }

    private fun chipShown(scenario: ActivityScenario<MainActivity>): Boolean {
        var shown = false
        scenario.onActivity { shown = it.findViewById<View>(R.id.btnUpdate).isShown }
        return shown
    }

    private fun waitForChip(scenario: ActivityScenario<MainActivity>, text: String) {
        var current = ""
        waitUntil("the update chip to read \"$text\"") {
            scenario.onActivity {
                val chip = it.findViewById<TextView>(R.id.btnUpdate)
                current = if (chip.isShown) chip.text.toString() else "(hidden)"
            }
            current == text
        }
    }
}
