package app.revanced.extension.youtube.patches.noharam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import app.revanced.extension.shared.settings.BaseSettings
import app.revanced.extension.shared.utils.Utils

internal object NoHaramOnboarding {
    private const val PREF_NAME = "noharam_onboarding_v2"
    private const val KEY_LAUNCH_COUNT = "launch_count"
    private const val KEY_DONT_SHOW = "dont_show_again"
    private const val KEY_MODIFIED = "settings_modified"
    private const val KEY_SNAPSHOT = "initial_snapshot"
    private const val MAX_SHOW_COUNT = 3
    @Volatile private var handledThisProcess = false

    private fun currentSnapshot(): String = listOf(
        BaseSettings.NOHARAM_ENABLED.get(), BaseSettings.NOHARAM_MODE.get(), BaseSettings.NOHARAM_SENSITIVITY.get(),
        BaseSettings.NOHARAM_FAIL_SAFE.get(), BaseSettings.NOHARAM_PRELOAD_SHORTS.get(), BaseSettings.NOHARAM_BG_ENABLED.get(),
        BaseSettings.NOHARAM_BG_LIMIT.get(), BaseSettings.NOHARAM_BATTERY_GUARD.get(), BaseSettings.NOHARAM_VOCAL_BOOST.get(),
    ).joinToString("|")

    @JvmStatic
    fun maybeShowPrompt(activity: Activity) {
        if (handledThisProcess) return
        handledThisProcess = true
        val prefs = activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DONT_SHOW, false) || prefs.getBoolean(KEY_MODIFIED, false)) return
        val snap = currentSnapshot()
        val savedSnap = prefs.getString(KEY_SNAPSHOT, null)
        if (savedSnap == null) prefs.edit().putString(KEY_SNAPSHOT, snap).apply()
        else if (savedSnap != snap) { prefs.edit().putBoolean(KEY_MODIFIED, true).apply(); return }

        val count = prefs.getInt(KEY_LAUNCH_COUNT, 0)
        if (count >= MAX_SHOW_COUNT) return
        val nextCount = count + 1
        prefs.edit().putInt(KEY_LAUNCH_COUNT, nextCount).apply()

        Handler(Looper.getMainLooper()).postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            try {
                AlertDialog.Builder(activity)
                    .setTitle("Welcome to NoHaramYT ($nextCount/$MAX_SHOW_COUNT)")
                    .setMessage(
                        "Customize your AI music isolation in No Haram Settings:\n\n" +
                            "• Enable Background Pre-Isolation (★ Recommended) to pre-process queued videos.\n" +
                            "• Choose how many videos to isolate in background (3–20).\n" +
                            "• Adjust Strict Fail-Safe and Music Sensitivity."
                    )
                    .setPositiveButton("Open NoHaram Settings") { _, _ -> openNoHaramSettings(activity) }
                    .setNeutralButton("Don't show again") { _, _ -> prefs.edit().putBoolean(KEY_DONT_SHOW, true).apply() }
                    .setNegativeButton("Later", null).show()
            } catch (_: Throwable) {}
        }, 1300L)
    }

    private fun openNoHaramSettings(activity: Activity) {
        try {
            val intent = Intent().apply {
                setClassName(activity.packageName, "com.google.android.libraries.social.licenses.LicenseMenuActivity")
                data = android.net.Uri.parse("revanced_settings_intent")
                putExtra("dataString", "revanced_settings_intent")
            }
            activity.startActivity(intent)
            Utils.showToastShort("Tap 'No Haram Settings' at the top")
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent().setClassName(activity.packageName, "com.google.android.apps.youtube.app.application.Shell_SettingsActivity"))
                Utils.showToastShort("Open RVX Settings -> No Haram Settings")
            } catch (_: Throwable) {
                Utils.showToastShort("Open Settings -> RVX -> No Haram Settings")
            }
        }
    }
}
