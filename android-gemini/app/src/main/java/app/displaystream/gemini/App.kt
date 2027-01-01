package app.displaystream.gemini

import android.app.Application
import android.content.Context
import com.meta.wearable.dat.core.Wearables

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Wearables.initialize(this)
        val prefs = getSharedPreferences("gg", Context.MODE_PRIVATE)
        AppLog.restore(this)
        AppLog.watchFreezes()
        Glasses.log = { AppLog.add(it) }
        Glasses.initTts(this)
        Glasses.watchDevices()
        logLastExit()
        VoiceLaunch.log = { AppLog.add(it) }
        logMetaMode()
        VoiceLaunch.start()
        HomeControl.log = { AppLog.add(it) }
        HomeControl.init(this)
        HomeWake.log = { AppLog.add(it) }
        HomeWake.init(this)
        PhoneNotes.log = { AppLog.add(it) }
        PhoneNotes.init(this)
        History.log = { AppLog.add(it) }
        History.init(this)
        Glasses.apiKey = { prefs.getString("key", "") ?: "" }
        Glasses.model = { prefs.getString("model", "") ?: "" }
        Glasses.voiceOpensLive = { prefs.getBoolean("voiceLive", false) }
        Glasses.speechRate = { prefs.getString("rate", "")?.toFloatOrNull()?.coerceIn(0.4f, 2f) ?: 0.8f }
    }

    /** Says in the log whether this build uses the Developer Center project (needed for "Hey Meta") or Developer Mode. */
    private fun logMetaMode() {
        val id = try {
            packageManager.getApplicationInfo(packageName, android.content.pm.PackageManager.GET_META_DATA)
                .metaData?.get("com.meta.wearable.mwdat.APPLICATION_ID")?.toString().orEmpty()
        } catch (e: Exception) { "" }
        AppLog.add(if (id.isEmpty() || id == "0") "Meta: Developer Mode build" else "Meta: project build (app id …${id.takeLast(4)}), Hey Meta enabled")
    }

    /** Says why the app last stopped (crash, killed by Android, closed by hand), to explain restarts seen in the log. */
    private fun logLastExit() {
        val e = try {
            getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()
        } catch (x: Exception) { null } ?: return
        val why = when (e.reason) {
            android.app.ApplicationExitInfo.REASON_CRASH, android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash"
            android.app.ApplicationExitInfo.REASON_ANR -> "not responding"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed or updated by hand"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "restarted itself or killed"
            else -> "reason ${e.reason}"
        }
        AppLog.add("Last stopped ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(e.timestamp))}: $why ${e.description.orEmpty().take(120)}")
    }
}
