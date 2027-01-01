package co.shaypunter.worldexplorer.update

import android.util.Log

/**
 * Logs why an update failed or was refused, in release builds too. R8 removes every `Log.v/d/i/w/e`
 * call from those (proguard-rules.pro, #7631), because the map library logs which tiles it loads;
 * `Log.println` stays. Never pass anything here that says where the phone is.
 */
internal fun logUpdateProblem(message: String, error: Throwable? = null) {
    val text = if (error == null) message else "$message\n${Log.getStackTraceString(error)}"
    Log.println(Log.ERROR, UPDATE_LOG_TAG, text)
}

internal const val UPDATE_LOG_TAG = "AppUpdate"
