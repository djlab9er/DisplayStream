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
        VoiceLaunch.log = { AppLog.add(it) }
        logMetaMode()
        VoiceLaunch.start()
        HomeControl.log = { AppLog.add(it) }
        HomeControl.init(this)
        HomeWake.log = { AppLog.add(it) }
        HomeWake.init(this)
        Glasses.apiKey = { prefs.getString("key", "") ?: "" }
        Glasses.model = { prefs.getString("model", "") ?: "" }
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
}
