package app.tether.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import app.tether.R
import app.tether.TetherApp
import app.tether.adb.Adb
import app.tether.adb.ConnectOrder
import app.tether.link.LinkLog
import app.tether.update.Updater

/**
 * Shared non-UI actions and diagnostics state used by the Compose activities (Home, Pairing, Settings, Help).
 * Keeps ADB pairing, TCP fallback, battery/helper diagnostics, and GitHub links in one testable place.
 */
object SharedActions {
    const val REPO = "https://github.com/Mohammadsb88/SimLink"
    const val NEW_ISSUE = "$REPO/issues/new/choose"
    const val SETUP_GUIDE = "$REPO/blob/main/docs/INSTALL.md"

    class Problem(
        val key: String,
        val title: String,
        val body: String,
        val action: String? = null,
        val onAction: (() -> Unit)? = null,
    )

    fun helperRunning(app: TetherApp): Boolean =
        app.hub.audio.helperStatus().optString("state") == "running"

    fun wirelessSetupCompleted(app: TetherApp): Boolean =
        Adb.hasSecureSettings(app) && app.prefs.getBoolean("adb_paired", false)

    fun wirelessDebuggingDone(app: TetherApp): Boolean =
        wirelessSetupCompleted(app) && !app.prefs.getBoolean(Adb.PREF_PAIRING_REJECTED, false)

    fun tcpDebuggingOn(app: TetherApp): Boolean =
        app.prefs.getBoolean(Adb.PREF_LEGACY, false)

    fun tcpPort(app: TetherApp): Int =
        app.prefs.getInt(Adb.PREF_LEGACY_PORT, ConnectOrder.DEFAULT_LEGACY_PORT)

    fun versionName(activity: Activity): String =
        runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull() ?: "?"

    fun updater(activity: Activity): Updater = Updater.get(activity, "Tether-A54")

    fun openWeb(activity: Activity, url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    fun startWirelessDebuggingPairing(activity: Activity) {
        Adb.showPairingNotification(activity)
        runCatching { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
    }

    fun turnOnUsbDebugging(activity: Activity, app: TetherApp, onDone: () -> Unit) {
        if (!Adb.enableUsbDebugging(activity)) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        }
        Thread { app.hub.pushStatus() }.start()
        onDone()
    }

    fun enableTcpAdb(activity: Activity, app: TetherApp, onDone: () -> Unit) {
        val port = tcpPort(app)
        AlertDialog.Builder(activity)
            .setMessage(activity.getString(R.string.adb_tcp_howto))
            .setPositiveButton(R.string.action_enable) { _, _ ->
                app.prefs.edit().putBoolean(Adb.PREF_LEGACY, true).apply()
                Toast.makeText(activity, R.string.adb_tcp_connecting, Toast.LENGTH_SHORT).show()
                Thread {
                    Adb.reset()
                    val ok = try { Adb.get(activity).ensureConnected() } catch (_: Throwable) { false }
                    if (ok) {
                        runCatching { Adb.bootstrap(activity) }
                        app.prefs.edit().putBoolean("adb_paired", true).apply()
                        app.hub.helper.ensureRunning()
                        app.hub.refresh()
                    }
                    activity.runOnUiThread {
                        Toast.makeText(
                            activity,
                            if (ok) activity.getString(R.string.adb_tcp_connected) else activity.getString(R.string.adb_tcp_failed, port),
                            Toast.LENGTH_LONG,
                        ).show()
                        onDone()
                    }
                }.start()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun turnOffTcpAdb(activity: Activity, app: TetherApp, onDone: () -> Unit) {
        app.prefs.edit().putBoolean(Adb.PREF_LEGACY, false).apply()
        Adb.reset()
        onDone()
    }

    fun audioProblems(activity: Activity, app: TetherApp, onDone: () -> Unit): List<Problem> {
        val out = ArrayList<Problem>()
        val h = app.hub.audio.helperStatus()
        when (app.hub.helper.audioLevel()) {
            "unavailable" -> out += Problem("unavailable", activity.getString(R.string.ui_audio_unavailable_title), activity.getString(R.string.audio_needs_android11))
            "blocked" -> out += Problem("blocked", activity.getString(R.string.ui_audio_blocked_title), activity.getString(R.string.audio_blocked))
        }
        val audioSetUp = wirelessDebuggingDone(app) || tcpDebuggingOn(app)
        if (audioSetUp && h.optString("why") == "wifi") {
            out += Problem("wifi", activity.getString(R.string.ui_no_audio_title), activity.getString(R.string.ui_no_audio_wifi), activity.getString(R.string.ui_use_tcp)) {
                enableTcpAdb(activity, app, onDone)
            }
        }
        if (h.optBoolean("needsWifi")) {
            out += Problem("needsWifi", activity.getString(R.string.ui_audio_needs_wifi_title), activity.getString(R.string.ui_audio_needs_wifi), activity.getString(R.string.action_usb_debugging)) {
                turnOnUsbDebugging(activity, app, onDone)
            }
        }
        if (h.optBoolean("stopsOnUnplug")) {
            out += Problem("unplug", activity.getString(R.string.ui_unplug_title), activity.getString(R.string.helper_stops_on_unplug))
        }
        if (app.hub.audio.callFwdNotice && !helperRunning(app)) {
            out += Problem("callfwd", activity.getString(R.string.ui_callfwd_title), activity.getString(R.string.ui_callfwd_body))
        }
        return out
    }

    fun showLinkLog(activity: Activity) {
        LinkLog.init(activity)
        val appName = activity.getString(R.string.app_name)
        val body = LinkLog.tail(600)
        val header = "$appName ${versionName(activity)} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        val log = header + "\n\n" + body.ifEmpty { activity.getString(R.string.link_log_empty) }
        val view = android.widget.TextView(activity).apply {
            val d = activity.resources.displayMetrics.density
            text = log
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            textDirection = android.view.View.TEXT_DIRECTION_LTR
            textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.link_log)
            .setView(android.widget.ScrollView(activity).apply { addView(view) })
            .setPositiveButton(R.string.action_share) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "$appName link log").putExtra(Intent.EXTRA_TEXT, log)
                runCatching { activity.startActivity(Intent.createChooser(send, activity.getString(R.string.link_log))) }
            }
            .setNeutralButton(R.string.action_copy) { _, _ ->
                activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("$appName link log", log))
                Toast.makeText(activity, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
