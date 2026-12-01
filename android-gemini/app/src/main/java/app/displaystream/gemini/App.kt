package app.displaystream.gemini

import android.app.Application
import android.content.Context
import com.meta.wearable.dat.core.Wearables

class App : Application() {
    companion object {
        /** True while the phone app's main screen is open (set by MainActivity). */
        @Volatile var foreground = false
    }

    override fun onCreate() {
        super.onCreate()
        Wearables.initialize(this)
        val prefs = getSharedPreferences("gg", Context.MODE_PRIVATE)
        AppLog.restore(this)
        Glasses.log = { AppLog.add(it) }
        Glasses.initTts(this)
        Glasses.watchDevices()
        HomeControl.log = { AppLog.add(it) }
        HomeControl.init(this)
        HomeWake.log = { AppLog.add(it) }
        HomeWake.init(this)
        Glasses.apiKey = { prefs.getString("key", "") ?: "" }
        Glasses.model = { prefs.getString("model", "") ?: "" }
        Glasses.speechRate = { prefs.getString("rate", "")?.toFloatOrNull()?.coerceIn(0.4f, 2f) ?: 0.8f }
    }
}
