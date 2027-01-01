package app.displaystream.gemini

import android.content.Context
import java.io.File
import java.util.concurrent.Executors

/** The conversation history, on this phone only (the app's private storage, not backed up). */
object History {
    private lateinit var app: Context
    private lateinit var store: HistoryStore
    private val disk = Executors.newSingleThreadExecutor()
    var log: (String) -> Unit = {}
    /** Look, Speak or Translate: the last one, so a follow-up joins it. */
    private var last: TalkRecorder? = null

    fun init(c: Context) {
        app = c.applicationContext
        store = HistoryStore(File(app.filesDir, "history"))
    }

    private fun prefs() = app.getSharedPreferences("gg", Context.MODE_PRIVATE)
    var on: Boolean
        get() = prefs().getBoolean("history", true)
        set(v) { prefs().edit().putBoolean("history", v).apply() }

    private fun recorder(kind: String) = TalkRecorder(Talk(System.currentTimeMillis(), kind)) { id, json ->
        disk.execute { try { store.save(id, json) } catch (e: Exception) { log("History: couldn't save: ${e.message}") } }
    }

    /** For a Live conversation; null while history is off. */
    fun live(): TalkRecorder? = if (on) recorder("Live") else null

    /** One question and answer from Look, Speak or Translate. */
    fun add(mode: Mode, a: Answer, followUp: Boolean) {
        if (!on) { last = null; return }
        val r = last?.takeIf { followUp } ?: recorder(mode.name.lowercase().replaceFirstChar { it.uppercase() })
        last = r
        if (a.question.isNotBlank()) r.heard(a.question.trim())
        r.said("a", (listOf(a.headline) + a.bullets.map { "• $it" }).joinToString("\n"), done = true)
    }

    // Called from a background thread by the phone screens.
    fun all() = store.all()
    fun count() = store.count()
    fun delete(id: Long) { last = null; disk.submit { store.delete(id) }.get() }
    fun clear() { last = null; disk.submit { store.clear() }.get() }
}
