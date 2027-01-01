package app.displaystream.gemini

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** What you asked and what Gemini said: a searchable list, newest first. Tap one to read all of it. */
class HistoryActivity : AppCompatActivity() {
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var talks: List<Talk> = emptyList()
    private var query = ""
    private var shown = PAGE
    private val openIds = HashSet<Long>()
    private lateinit var list: LinearLayout
    private lateinit var clearAll: TextView

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun box(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(1), MainActivity.STROKE) }
    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun action(t: String, color: Int, tap: () -> Unit) = label(t, 14f, color, bold = true).apply {
        gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { tap() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        clearAll = action("Delete all", MainActivity.MUTED) {
            android.app.AlertDialog.Builder(this).setTitle("Delete all history?").setMessage("This can't be undone.")
                .setPositiveButton("Delete all") { _, _ -> change { History.clear() } }.setNegativeButton("Cancel", null).show()
        }
        val search = EditText(this).apply {
            hint = "Search"; setSingleLine(); textSize = 16f
            setTextColor(MainActivity.TEXT); setHintTextColor(MainActivity.MUTED)
            background = box(MainActivity.FIELD, 14); setPadding(dp(14), dp(13), dp(14), dp(13))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s?.toString().orEmpty(); shown = PAGE; render() }
            })
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(28))
            addView(LinearLayout(this@HistoryActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(action("‹ Back", MainActivity.CYAN) { finish() }.apply { setPadding(0, 0, dp(16), 0) })
                addView(android.view.View(this@HistoryActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(clearAll)
            })
            addView(label("History", 28f, MainActivity.TEXT, bold = true), lp(4))
            addView(label("Saved on this phone only", 14f, MainActivity.VIOLET), lp(2))
            addView(search, lp(16))
            addView(list, lp(6))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(MainActivity.BG)
            isFillViewport = true
            clipToPadding = false
            addView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(scroll)
    }

    override fun onStart() { super.onStart(); change { } }
    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    /** Does [what] in the background, then shows the list as it is now. */
    private fun change(what: () -> Unit) {
        ui.launch {
            talks = withContext(Dispatchers.IO) { what(); History.all() }
            render()
        }
    }

    private fun day(t: Long): String {
        fun key(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
        val then = key(Calendar.getInstance().apply { timeInMillis = t })
        return when (then) {
            key(Calendar.getInstance()) -> "Today"
            key(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }) -> "Yesterday"
            else -> SimpleDateFormat("EEEE, MMM d, yyyy", Locale.US).format(Date(t))
        }
    }

    private fun render() {
        list.removeAllViews()
        clearAll.visibility = if (talks.isEmpty()) android.view.View.INVISIBLE else android.view.View.VISIBLE
        val found = talks.filter { it.matches(query) }
        if (found.isEmpty()) {
            list.addView(label(if (talks.isEmpty()) "Nothing yet. Talk to Gemini on your glasses and it shows up here." else "Nothing found.", 15f, MainActivity.MUTED), lp(18))
            return
        }
        var lastDay = ""
        for (t in found.take(shown)) {
            val d = day(t.id)
            if (d != lastDay) { list.addView(label(d, 13f, MainActivity.CYAN, bold = true), lp(20)); lastDay = d }
            list.addView(entry(t), lp(10))
        }
        if (found.size > shown) list.addView(action("Show more (${found.size - shown})", MainActivity.CYAN) { shown += PAGE; render() }, lp(12))
    }

    private fun entry(t: Talk): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = box(MainActivity.CARD, 18)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        fill(this, t)
    }

    /** Draws one conversation, closed or open. Only this card is redrawn on a tap, so the page doesn't jump. */
    private fun fill(card: LinearLayout, t: Talk) {
        card.removeAllViews()
        val open = t.id in openIds
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val asked = t.turns.count { it.who == Turn.YOU }
            addView(label(SimpleDateFormat("h:mm a", Locale.US).format(Date(t.id)) + " · " + t.kind + if (asked > 1) " · $asked questions" else "", 12f, MainActivity.MUTED))
            addView(label(t.title, 16f, MainActivity.TEXT, bold = true).apply { if (!open) { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END } }, lp(3))
            if (!open) t.turns.firstOrNull { it.who == Turn.GEMINI && !it.text.startsWith(t.title) }?.let {
                addView(label(it.text, 14f, MainActivity.MUTED).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(3))
            }
        }
        card.addView(head)
        val toggle = android.view.View.OnClickListener { if (!openIds.remove(t.id)) openIds.add(t.id); fill(card, t) }
        head.setOnClickListener(toggle)
        card.setOnClickListener(toggle)
        if (!open) return
        for (u in t.turns) {
            val name = when (u.who) { Turn.YOU -> "You"; Turn.GEMINI -> "Gemini"; else -> null }
            if (name != null) card.addView(label(name, 12f, if (u.who == Turn.YOU) MainActivity.CYAN else MainActivity.VIOLET, bold = true), lp(14))
            card.addView(label(u.text, if (name == null) 13f else 15f, if (name == null) MainActivity.MUTED else MainActivity.TEXT).apply {
                if (name != null) setTextIsSelectable(true)
            }, lp(if (name == null) 12 else 2))
        }
        card.addView(LinearLayout(this).apply {
            gravity = Gravity.END
            addView(action("Copy", MainActivity.CYAN) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Gemini Glasses", t.plain()))
                Toast.makeText(this@HistoryActivity, "Copied", Toast.LENGTH_SHORT).show()
            })
            addView(action("Delete", MainActivity.MUTED) { change { History.delete(t.id) } })
        }, lp(6))
    }

    private companion object { const val PAGE = 50 }
}
