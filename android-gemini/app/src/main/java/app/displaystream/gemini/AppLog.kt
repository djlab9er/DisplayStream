package app.displaystream.gemini

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the recent activity lines so the screen can show them even after it is reopened. The log is also saved
 * shortly after every change, so it survives the app being closed after a freeze ("isn't responding" → Close app).
 */
object AppLog {
    private const val MAX = 200
    private val lines = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var ctx: Context? = null
    private val saver = Handler(android.os.HandlerThread("applog").apply { start() }.looper)
    private var savePending = false

    /** Called on the main thread whenever the log changes. */
    var onChange: (() -> Unit)? = null

    fun add(s: String) {
        val line = synchronized(clock) { clock.format(Date()) } + "  " + s
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        scheduleSave()
        main.post { onChange?.invoke() }
    }

    private fun scheduleSave() {
        synchronized(this) { if (savePending) return; savePending = true }
        saver.postDelayed({
            synchronized(this) { savePending = false }
            ctx?.let { save(it) }
        }, 1000)
    }

    /** Keeps the log across the app restarting itself (safe to call from any thread). */
    fun save(c: Context) {
        c.getSharedPreferences("gg", Context.MODE_PRIVATE).edit().putString("log", text()).commit()
    }

    fun restore(c: Context) {
        ctx = c.applicationContext
        val p = c.getSharedPreferences("gg", Context.MODE_PRIVATE)
        val old = p.getString("log", null) ?: return
        synchronized(lines) {
            old.split("\n").filter { it.isNotBlank() }.asReversed().forEach { lines.addFirst(it) }
            while (lines.size > MAX) lines.removeFirst()
        }
        main.post { onChange?.invoke() }
    }

    fun clear() {
        synchronized(lines) { lines.clear() }
        ctx?.let { save(it) }
        onChange?.invoke()
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    /**
     * Freeze detector: if the app's main thread doesn't answer for 3 s, write down what it is stuck on
     * (the top of its stack) and save the log at once, so a freeze can be diagnosed after "Close app".
     */
    fun watchFreezes() {
        Thread({
            var reported = false
            while (true) {
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                main.post { answered.set(true) }
                Thread.sleep(3000)
                if (!answered.get()) {
                    if (!reported) {
                        reported = true
                        val stack = Looper.getMainLooper().thread.stackTrace
                            .take(14).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        add("FREEZE: app stuck >3 s at: $stack")
                        ctx?.let { save(it) }
                    }
                } else reported = false
            }
        }, "freeze-watch").apply { isDaemon = true; start() }
    }
}
