package app.displaystream.gemini

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * "Send that to my phone" in Live: puts a link or a note on the phone as a notification and in a list in the app.
 * Nothing leaves the phone except a quick check that a link exists.
 */
object PhoneNotes {
    const val FUNCTION = "send_to_phone"
    private const val MAX = 30
    private const val GONE = "app.displaystream.gemini.NOTE_GONE"
    private const val CHANNEL = "sent2" // a channel's importance can't be raised later, so a new one replaced "sent"

    class Note(val id: Int, val at: Long, val title: String, val text: String, val url: String?)

    private lateinit var app: Context
    var log: (String) -> Unit = {}
    /** The phone screen listens here, on the main thread's own time. */
    @Volatile var onChange: (() -> Unit)? = null

    private val http = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
    private fun prefs() = app.getSharedPreferences("gg", Context.MODE_PRIVATE)

    fun init(c: Context) {
        app = c.applicationContext
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel("sent")
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Sent from Gemini Live", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // the phone's sound plays in the glasses, in the middle of the conversation
                enableVibration(true) // so it is noticed, and Android only shows a banner for one that buzzes or sounds
                vibrationPattern = longArrayOf(0, 180, 120, 180)
            })
        // Hears about notifications swiped away or removed by something else (not about ones that were tapped).
        val gone = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val s = (System.currentTimeMillis() - i.getLongExtra("at", 0)) / 1000
                log("Notification \"${i.getStringExtra("title")}\": dismissed ${s} s after it was sent")
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(gone, IntentFilter(GONE), Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(gone, IntentFilter(GONE))
    }

    val declaration: JSONObject = JSONObject().put("type", "function").put("name", FUNCTION)
        .put("description", "Sends something from this conversation to the wearer's phone as a notification they can open later: a link, a list, " +
            "a recipe, an address, a reminder text. Call it when they ask for a link or say things like 'send that to my phone' or 'save that'.")
        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
            .put("title", JSONObject().put("type", "string").put("description", "A few words saying what it is"))
            .put("text", JSONObject().put("type", "string").put("description", "The useful content, complete and readable on its own, up to about 150 words"))
            .put("url", JSONObject().put("type", "string").put("description", "Web address, only if it came from a search result in this conversation. Never guess one"))
            .put("search", JSONObject().put("type", "string").put("description", "Words to search the web for, when a link is wanted but you have no address from a search result")))
            .put("required", JSONArray().put("title").put("text")))

    /** Runs a call from Gemini: (is it an error?, result). */
    suspend fun send(args: JSONObject): Pair<Boolean, JSONObject> = withContext(Dispatchers.IO) {
        val title = args.optString("title").trim().take(80).ifEmpty { "From Gemini" }
        val text = args.optString("text").trim().take(3000)
        val given = Links.safe(args.optString("url"))
        val words = args.optString("search").trim().ifEmpty { if (args.optString("url").isNotBlank()) title else "" }
        val found = given?.let { resolve(it) }
        val works = found != null
        val url = if (works) found else words.takeIf { it.isNotEmpty() }?.let { Links.search(it) } ?: given?.let { Links.search(title) }
        val note = synchronized(this@PhoneNotes) {
            val old = all()
            Note((old.maxOfOrNull { it.id } ?: 1000) + 1, System.currentTimeMillis(), title, text, url).also { save((listOf(it) + old).take(MAX)) }
        }
        val shown = notify(note)
        val kind = when { url == null -> "a note"; works -> "a link"; else -> "a web search" }
        log("Sent to phone: $kind${if (given != null && !works) " (the link didn't work)" else ""}${if (shown) "" else ", notifications are off"}")
        onChange?.invoke()
        false to JSONObject().put("sent", kind).put("where", if (shown) "phone notification" else "list in the Gemini Glasses app, because notifications are off")
    }

    /**
     * The page's own address, or null only if the page clearly isn't there. Many shops refuse such checks, and that says
     * nothing about the page. Google search hands out temporary redirect addresses, so those are swapped for where they lead.
     */
    private fun resolve(url: String): String? = try {
        http.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android) GeminiGlasses").build())
            .execute().use {
                if (it.code == 404 || it.code == 410) null
                else if (url.contains("/grounding-api-redirect/")) Links.safe(it.request.url.toString()) ?: url
                else url
            }
    } catch (e: java.net.UnknownHostException) { null } catch (e: java.io.IOException) { url }

    private fun open(n: Note): PendingIntent {
        val i = if (n.url != null) Intent(Intent.ACTION_VIEW, Uri.parse(n.url)) else Intent(app, MainActivity::class.java)
        return PendingIntent.getActivity(app, n.id, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notify(n: Note): Boolean {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        nm.notify(n.id, Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(n.title).setContentText(n.text).setStyle(Notification.BigTextStyle().bigText(n.text))
            .setContentIntent(open(n)).setAutoCancel(true)
            .setDeleteIntent(PendingIntent.getBroadcast(app, n.id,
                Intent(GONE).setPackage(app.packageName).putExtra("title", n.title).putExtra("at", n.at),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setGroup("note${n.id}") // not bundled with the "running" notification
            .build())
        // Ask Android what it did with it, to explain "I didn't get one".
        val h = Handler(Looper.getMainLooper())
        h.postDelayed({ log("Notification after 1 s: ${describe(nm, n.id)}. ${phoneState(nm)}") }, 1000)
        h.postDelayed({ log("Notification after 15 s: ${describe(nm, n.id)}") }, 15_000)
        return true
    }

    /** Whether the notification is there, whether Android put it in a bundle, and what else of this app is showing. */
    private fun describe(nm: NotificationManager, id: Int): String = try {
        val all = nm.activeNotifications
        val me = all.firstOrNull { it.id == id && it.notification.channelId == CHANNEL }
        val others = all.filter { it !== me }.map {
            (it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(30) ?: "untitled") +
                if (it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) " (bundle)" else ""
        }
        (if (me == null) "NOT showing" else "showing" + if (me.overrideGroupKey != null) ", bundled by Android" else ", on its own") +
            "; also showing: ${others.ifEmpty { listOf("nothing") }.joinToString()}"
    } catch (e: Exception) { "can't tell (${e.message})" }

    /** Settings that decide whether a notification buzzes and pops up. */
    private fun phoneState(nm: NotificationManager): String = try {
        val ch = nm.getNotificationChannel(CHANNEL)
        val screen = app.getSystemService(PowerManager::class.java).isInteractive
        val locked = app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val ringer = when (app.getSystemService(AudioManager::class.java).ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "ring"
        }
        val dnd = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        val cooldown = try { when (Settings.System.getInt(app.contentResolver, "notification_cooldown_enabled")) { 0 -> "off"; else -> "on" } }
            catch (e: Exception) { "unknown" }
        "Importance ${ch?.importance}, vibration ${if (ch?.shouldVibrate() == true) "on" else "off"}, ringer $ringer, do not disturb ${if (dnd) "on" else "off"}, " +
            "cooldown $cooldown, screen ${if (screen) "on" else "off"}${if (locked) ", locked" else ""}"
    } catch (e: Exception) { "Phone state unknown (${e.message})" }

    fun all(): List<Note> = try {
        val a = JSONArray(prefs().getString("sent", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }
            .map { Note(it.getInt("id"), it.getLong("at"), it.getString("title"), it.getString("text"), it.optString("url").ifEmpty { null }) }
    } catch (_: Exception) { emptyList() }

    private fun save(l: List<Note>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("at", it.at).put("title", it.title).put("text", it.text).put("url", it.url ?: "")) }
        prefs().edit().putString("sent", a.toString()).apply()
    }

    fun remove(id: Int) {
        synchronized(this) { save(all().filter { it.id != id }) }
        app.getSystemService(NotificationManager::class.java).cancel(id)
        onChange?.invoke()
    }
}
