package co.shaypunter.worldexplorer.location

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import co.shaypunter.worldexplorer.BuildConfig
import co.shaypunter.worldexplorer.MainActivity
import co.shaypunter.worldexplorer.R
import co.shaypunter.worldexplorer.WorldExplorerApp
import co.shaypunter.worldexplorer.data.AppDatabase
import co.shaypunter.worldexplorer.data.ExploredRepository
import co.shaypunter.worldexplorer.data.TrackingPreferences
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Foreground service that polls the fused location provider and writes new
 * exploration points into the database. The request follows [trackingCadence]:
 *   - app on screen: GPS every second;
 *   - background and moving: GPS (PRIORITY_HIGH_ACCURACY) every 30 s;
 *   - background and stationary for 5 minutes ([StationaryDetector]):
 *     PRIORITY_BALANCED_POWER_ACCURACY every 3 minutes, back to GPS on the
 *     first fix that shows movement (#5672);
 *   - dedup at half-radius keeps the DB small while standing still.
 * No wake lock is held between fixes: a location foreground service with the
 * battery-optimisation exemption gets its fixes through Doze. Each fix takes
 * a short wake lock (with a timeout) only while it's written.
 */
class LocationTrackingService : LifecycleService() {

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var repository: ExploredRepository
    private lateinit var prefs: TrackingPreferences

    // Previous-fix coordinates used to fill gaps with straight-line
    // interpolation when a single update spans a large distance. Backed by
    // SharedPreferences so the cache survives service restarts (Doze, OEM
    // kills, app process death) — without that, the first fix after every
    // restart skips interpolation and a long drive ends up dotted.
    private var lastFixLat: Double? = null
    private var lastFixLon: Double? = null
    private var lastFixTimestamp: Long = 0L

    /** True while the activity is in STARTED state; drives the polling cadence. */
    private var foregroundActive: Boolean = false

    /** Slows the background request down while the phone sits still. */
    private val stationary = StationaryDetector()

    /** The request registered now, so a cadence change re-registers only when it differs. */
    private var registered: TrackingCadence? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val location = result.lastLocation ?: return
            // Snapshot previous-fix coordinates on the caller thread before we
            // hand off to IO, then advance both the in-memory cache and the
            // persisted copy so a service restart between this callback and
            // the next still has a starting point.
            if (prefs.lastFix == null) {
                // First fix, or the map was deleted: don't draw a line from a place that's gone.
                lastFixLat = null
                lastFixLon = null
            }
            val prevLat = lastFixLat
            val prevLon = lastFixLon
            val prevTs = lastFixTimestamp
            val curLat = location.latitude
            val curLon = location.longitude
            val timestamp = location.time
            lastFixLat = curLat
            lastFixLon = curLon
            lastFixTimestamp = timestamp
            prefs.setLastFix(curLat, curLon, timestamp)

            val accuracy = if (location.hasAccuracy()) location.accuracy else 0f
            if (stationary.onFix(curLat, curLon, timestamp, accuracy)) {
                Log.i(TAG, if (stationary.stationary) "Stationary: slowing down" else "Moving again")
                startUpdates()
            }

            // Tighter dedup when the activity is visible so the trail extends
            // smoothly with each fix; the default (half-radius) keeps the DB
            // small while running in the background.
            val dedup = if (foregroundActive) FG_DEDUP_METERS else UNLOCK_RADIUS_METERS * 0.5f

            // Keep the CPU up just long enough to write this fix.
            val lock = fixWakeLock()
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    record(prevLat, prevLon, prevTs, curLat, curLon, timestamp, dedup)
                } finally {
                    if (lock.isHeld) lock.release()
                }
            }
        }
    }

    private suspend fun record(
        prevLat: Double?,
        prevLon: Double?,
        prevTs: Long,
        curLat: Double,
        curLon: Double,
        timestamp: Long,
        dedup: Float
    ) {
        val gap = if (prevLat != null && prevLon != null) {
            GapFiller.between(prevLat, prevLon, prevTs, curLat, curLon, timestamp)
        } else {
            emptyList()
        }
        // The gap's points and the fix itself go in as one transaction, so
        // the map is told about the table change once per fix (#5676).
        repository.recordAllIfNew(
            positions = gap.map { it.latitude to it.longitude } + (curLat to curLon),
            radiusMeters = UNLOCK_RADIUS_METERS,
            timestamp = timestamp,
            dedupRadiusMeters = dedup.toDouble()
        )
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        repository = ExploredRepository(AppDatabase.get(this))
        prefs = TrackingPreferences(this)
        prefs.lastFix?.let { fix ->
            lastFixLat = fix.latitude
            lastFixLon = fix.longitude
            lastFixTimestamp = fix.timestamp
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val inForeground = startInForeground()

        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_FROM_NOTIFICATION -> {
                stopUpdates()
                // The notification's Stop action comes straight here without
                // going through stop(), so record the stop now, or the app
                // and BootReceiver would see tracking as on and restart it.
                // stop() records it itself, synchronously: doing it again
                // here would race a quick stop-then-start and undo the start.
                if (intent.action == ACTION_STOP_FROM_NOTIFICATION) markStopped(prefs)
                lastFixLat = null
                lastFixLon = null
                lastFixTimestamp = 0L
                stationary.reset()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!inForeground) {
            // Android won't let us run as a location service right now (see
            // startInForeground). Stay enabled, so tracking resumes the next
            // time the app is opened, rather than retrying from the background.
            stopUpdates()
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_FOREGROUND -> {
                foregroundActive = true
                startUpdates()
            }
            ACTION_BACKGROUND -> {
                foregroundActive = false
                startUpdates()
            }
            else -> startUpdates()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        stopUpdates()
        super.onDestroy()
    }

    private fun startUpdates() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }

        // Foreground: aggressive updates so the user sees their discs land
        // almost continuously as they walk (the screen is on anyway).
        // Background: GPS every 30 s, or balanced every few minutes while the
        // phone sits still.
        val cadence = trackingCadence(foregroundActive, stationary.stationary)
        if (cadence == registered) return

        // Remove any previous registration so the new cadence takes effect
        // (requestLocationUpdates with the same callback doesn't replace —
        // it stacks).
        fusedClient.removeLocationUpdates(locationCallback)

        val request = LocationRequest.Builder(
            if (cadence.highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            cadence.intervalMs
        )
            .setMinUpdateIntervalMillis(cadence.fastestMs)
            .setMinUpdateDistanceMeters(cadence.minDistanceMeters)
            .setGranularity(Granularity.GRANULARITY_PERMISSION_LEVEL)
            .setWaitForAccurateLocation(false)
            .build()

        fusedClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )
        registered = cadence
        if (BuildConfig.DEBUG) registeredCadenceForTest = cadence
    }

    private fun stopUpdates() {
        fusedClient.removeLocationUpdates(locationCallback)
        registered = null
        if (BuildConfig.DEBUG) registeredCadenceForTest = null
    }

    /**
     * A wake lock for writing one fix, released when the write is done and
     * by itself after [FIX_WAKE_LOCK_TIMEOUT_MS] at the latest. Tracking used
     * to hold one with no timeout for the whole session (#5672: the CPU never
     * slept, all day); the foreground service and the battery-optimisation
     * exemption are what keep fixes coming through Doze.
     */
    private fun fixWakeLock(): PowerManager.WakeLock {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, FIX_WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(FIX_WAKE_LOCK_TIMEOUT_MS)
        }
    }

    /**
     * Promotes the service to a location foreground service. Returns false
     * instead of crashing when Android refuses: on Android 14+ a location
     * service started from the background (sticky restart, boot) needs
     * background location, and Android 12+ can refuse foreground starts.
     */
    private fun startInForeground(): Boolean {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LocationTrackingService::class.java).apply {
                action = ACTION_STOP_FROM_NOTIFICATION
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification =
            NotificationCompat.Builder(this, WorldExplorerApp.TRACKING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_explore)
                .setContentTitle(getString(R.string.tracking_title))
                .setContentText(getString(R.string.tracking_text))
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, getString(R.string.tracking_stop), stopIntent)
                .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to start location tracking in the foreground", e)
            false
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (Android 12+)
            Log.w(TAG, "Not allowed to start location tracking in the foreground", e)
            false
        }
    }

    companion object {
        const val ACTION_STOP = "co.shaypunter.worldexplorer.action.STOP_TRACKING"
        const val ACTION_STOP_FROM_NOTIFICATION =
            "co.shaypunter.worldexplorer.action.STOP_TRACKING_FROM_NOTIFICATION"
        const val ACTION_FOREGROUND = "co.shaypunter.worldexplorer.action.FOREGROUND"
        const val ACTION_BACKGROUND = "co.shaypunter.worldexplorer.action.BACKGROUND"
        private const val NOTIFICATION_ID = 4242
        private const val TAG = "LocationTracking"

        /** Test hook (debug builds only): the request the running service registered. */
        @Volatile
        var registeredCadenceForTest: TrackingCadence? = null

        /** Held only while one fix is written (see fixWakeLock). */
        const val FIX_WAKE_LOCK_TAG = "WorldExplorer:RecordFix"
        private const val FIX_WAKE_LOCK_TIMEOUT_MS = 10_000L

        // Tighter dedup while in foreground — new discs land every ~15 s of
        // brisk walking instead of every ~70 s, which is what makes the trail
        // feel like it's growing in real time.
        private const val FG_DEDUP_METERS = 20f

        const val UNLOCK_RADIUS_METERS = 200f

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(WorldExplorerApp.TRACKING_CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                WorldExplorerApp.TRACKING_CHANNEL_ID,
                "Location tracking",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing notification shown while exploration tracking is active."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        fun start(context: Context) {
            ensureChannel(context)
            TrackingPreferences(context).apply {
                trackingEnabled = true
                pausedByUser = false
            }
            val intent = Intent(context, LocationTrackingService::class.java)
            startSafely(context, intent, foreground = true)
        }

        fun stop(context: Context) {
            // Recorded synchronously so the UI can read the new state straight
            // away and a start() right after this can't be undone by the service.
            markStopped(TrackingPreferences(context))
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_STOP
            }
            startSafely(context, intent, foreground = false)
        }

        /**
         * Starts the service without ever crashing the caller. Android 12+
         * refuses foreground-service starts from the background (onStop can
         * land there, as can the boot receiver), and Android 8+ refuses plain
         * service starts from the background. Logs instead.
         */
        private fun startSafely(context: Context, intent: Intent, foreground: Boolean) {
            try {
                if (foreground) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Could not start the tracking service (${intent.action})", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Could not start the tracking service (${intent.action})", e)
            }
        }

        private fun markStopped(prefs: TrackingPreferences) {
            prefs.trackingEnabled = false
            prefs.pausedByUser = true
            prefs.clearLastFix()
        }

        /**
         * Switch into the high-cadence (foreground) cadence. Safe to call even
         * if the service isn't running yet — onStartCommand will swap mode and
         * begin updates on the first fix.
         */
        fun enterForeground(context: Context) {
            if (!TrackingPreferences(context).trackingEnabled) return
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_FOREGROUND
            }
            startSafely(context, intent, foreground = true)
        }

        fun exitForeground(context: Context) {
            if (!TrackingPreferences(context).trackingEnabled) return
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_BACKGROUND
            }
            startSafely(context, intent, foreground = true)
        }
    }
}
