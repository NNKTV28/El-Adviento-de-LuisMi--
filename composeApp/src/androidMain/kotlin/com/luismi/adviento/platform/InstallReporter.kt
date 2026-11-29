package com.luismi.adviento.platform

import android.content.Context
import android.util.Log
import com.luismi.adviento.BuildFlags
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Tells the website once that the app was opened, for its live install counter.
 * Sends only the app version and whether it is the test build: no identifier, no personal data.
 * If the phone is offline it tries again on the next launch.
 */
object InstallReporter {
    private const val ENDPOINT = "https://luismigueladviento.nikicoding.com/api/installs"
    private const val PREFS = "install_report"
    private const val KEY_REPORTED = "reported"

    fun reportOnce(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_REPORTED, false)) return
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "unknown"
        val variant = if (BuildFlags.TEST_MODE_AVAILABLE) "test" else "production"
        thread(name = "install-report", isDaemon = true) {
            try {
                val query = "variant=$variant&version=${URLEncoder.encode(version, "UTF-8")}"
                val connection = URL("$ENDPOINT?$query").openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 10_000
                    if (connection.responseCode in 200..299) prefs.edit().putBoolean(KEY_REPORTED, true).apply()
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.i("InstallReporter", "Not sent, will retry on next launch: ${e.message}")
            }
        }
    }
}
