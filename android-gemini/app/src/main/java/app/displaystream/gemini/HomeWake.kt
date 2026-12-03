package app.displaystream.gemini

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Google Home only answers while the app is "in use". When the phone screen is off or locked, Devices wakes the
 * screen and shows [HomeWakeActivity] over the lock screen using a full-screen notification (the way alarm and call
 * apps do), and asks Android to dismiss the lock screen. That needs no PIN while a trusted device (the glasses, via
 * Extend Unlock) keeps the phone unlocked. It closes again when you leave Devices or after [IDLE_MS] without use.
 */
object HomeWake {
    private const val CHANNEL = "home_wake"
    private const val NOTE_ID = 7
    private const val IDLE_MS = 45_000L

    var log: (String) -> Unit = {}
    private var ctx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val closeTask = Runnable { release("idle") }

    /** True while [HomeWakeActivity] is on screen (resumed). */
    val visible = MutableStateFlow(false)
    /** The page while it exists (kept through onPause, so release() can always close it). */
    internal var activity: Activity? = null
    /** Whether Devices still wants the page. A page that opens or comes back after release() closes itself. */
    @Volatile internal var wanted = false
    /** Ask Android to dismiss the lock screen once per hold(), so a PIN screen isn't requested over and over. */
    @Volatile internal var dismissAsked = false

    fun init(c: Context) {
        ctx = c.applicationContext
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Google Home from glasses", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Briefly wakes the screen so Google Home answers the glasses"
                setSound(null, null)
                enableVibration(false)
            })
    }

    /** Whether Android lets the app show over the lock screen (Settings → Apps → Special app access → Full-screen notifications). */
    fun allowed(): Boolean {
        val c = ctx ?: return false
        return Build.VERSION.SDK_INT < 34 || c.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    }

    fun settingsIntent(c: Context): Intent =
        if (Build.VERSION.SDK_INT >= 34) Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, android.net.Uri.parse("package:${c.packageName}"))
        else Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, c.packageName)

    private fun state(c: Context): String {
        val on = c.getSystemService(PowerManager::class.java).isInteractive
        val locked = c.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        return (if (on) "screen on" else "screen off") + if (locked) ", locked" else ""
    }

    /**
     * Makes sure the app counts as "in use" before talking to Google Home, waking the screen if needed.
     * Waits up to 4 s for the screen page to appear; returns either way (the read itself will then fail or work).
     * Call before every Google Home read or command; it also restarts the idle timer.
     */
    suspend fun hold() {
        val c = ctx ?: return
        wanted = true
        main.removeCallbacks(closeTask)
        main.postDelayed(closeTask, IDLE_MS)
        if (visible.value && !locked()) return
        val pm = c.getSystemService(PowerManager::class.java)
        val km = c.getSystemService(KeyguardManager::class.java)
        // Phone awake and unlocked: someone is using it, so don't pop up a full-screen page over what they're doing.
        if (pm.isInteractive && !km.isKeyguardLocked) return
        dismissAsked = false
        if (!allowed()) { log("Home: can't wake the screen (${state(c)}): allow full-screen notifications in the phone app"); return }
        log("Home: waking the phone screen (${state(c)})")
        val open = Intent(c, HomeWakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(c, 7, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Google Home")
            .setContentText("Controlling from your glasses")
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        c.getSystemService(NotificationManager::class.java).notify(NOTE_ID, n)
        val shown = withTimeoutOrNull(4_000) { visible.first { it } } != null
        if (!shown) { log("Home: the screen page didn't open (${state(c)})"); return }
        // Google Home only answers while the phone is unlocked. The page asks Android to dismiss the lock screen,
        // which works without a PIN while a trusted device (the glasses, via Extend Unlock) keeps the phone unlocked.
        val unlocked = withTimeoutOrNull(4_000) { this@HomeWake.unlocked.first { it } } != null
        log(if (unlocked) "Home: phone unlocked" else "Home: phone still locked (${state(c)})")
    }

    /** True once the lock screen is out of the way. */
    val unlocked = MutableStateFlow(false)

    /** For the lens message when a read fails. */
    fun locked(): Boolean = ctx?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /** Closes the screen page (leaving Devices, or idle). */
    fun release(why: String) {
        wanted = false
        main.removeCallbacks(closeTask)
        ctx?.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID)
        val a = activity ?: return
        log("Home: closing the screen page ($why)")
        a.finish()
    }

    internal fun shown(a: Activity) {
        activity = a
        if (!wanted) { log("Home: screen page no longer needed"); a.finish(); return }
        visible.value = true
        ctx?.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID)
    }

    internal fun paused(a: Activity) {
        if (activity === a) { visible.value = false; unlocked.value = false }
    }

    internal fun destroyed(a: Activity) {
        if (activity === a) { activity = null; visible.value = false; unlocked.value = false }
    }
}

/** The small page shown over the lock screen while the glasses use Google Home. Asks Android to dismiss the lock screen. */
class HomeWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply {
            text = "Google Home\n\nControlling from your glasses.\nThis closes by itself."
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFFEEF1FA.toInt())
            setBackgroundColor(0xFF0B1020.toInt())
            setOnClickListener { HomeWake.release("tapped") }
        })
    }

    override fun onResume() {
        super.onResume()
        HomeWake.shown(this)
        if (isFinishing) return
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isKeyguardLocked) { HomeWake.unlocked.value = true; return }
        HomeWake.unlocked.value = false
        if (HomeWake.dismissAsked) return
        HomeWake.dismissAsked = true
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() { HomeWake.log("Home: lock screen dismissed"); HomeWake.unlocked.value = true }
            override fun onDismissCancelled() { HomeWake.log("Home: lock screen dismiss cancelled") }
            override fun onDismissError() { HomeWake.log("Home: lock screen dismiss error (needs PIN?)") }
        })
    }
    override fun onPause() { HomeWake.paused(this); super.onPause() }
    override fun onDestroy() { HomeWake.destroyed(this); super.onDestroy() }
}
