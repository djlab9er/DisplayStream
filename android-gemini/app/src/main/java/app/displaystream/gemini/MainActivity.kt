package app.displaystream.gemini

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.Intent
import android.os.Bundle
import com.meta.wearable.dat.core.voiceinvocations.isVoiceInvocationsIntent
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/** The phone screen: connect button, Gemini settings, glasses launcher, setup shortcuts and the activity log. */
class MainActivity : AppCompatActivity() {
    internal companion object {
        const val BG = 0xFF0B1020.toInt()
        const val CARD = 0xFF151B30.toInt()
        const val FIELD = 0xFF0F1426.toInt()
        const val STROKE = 0xFF27304F.toInt()
        const val TEXT = 0xFFEEF1FA.toInt()
        const val MUTED = 0xFF8E97B5.toInt()
        const val CYAN = 0xFF7FE7FF.toInt()
        const val VIOLET = 0xFFB9A6FF.toInt()
        const val GREEN = 0xFF5EE6A8.toInt()
        const val AMBER = 0xFFFFC46B.toInt()
        const val GREY = 0xFF5A6384.toInt()
    }

    private lateinit var logView: TextView
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var mainButton: TextView
    private lateinit var testButton: TextView
    private lateinit var launchState: TextView
    private lateinit var homeStatus: TextView
    private lateinit var homeConnect: TextView
    private lateinit var homeList: LinearLayout
    private lateinit var homeWakeButton: TextView
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var camCont: CancellableContinuation<PermissionStatus>? = null

    private val camLauncher = registerForActivityResult(Wearables.RequestPermissionContract()) { r ->
        camCont?.resume(r.getOrDefault(PermissionStatus.Denied)); camCont = null
    }
    private val btLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun lp(top: Int = 0, width: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun label(t: String, size: Float = 14f, color: Int = MUTED, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** A tappable pill. [fill] null gives an outlined (secondary) button. */
    private fun button(t: String, fill: Int?, onTap: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = dp(52)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        setTextColor(if (fill != null) BG else TEXT)
        val shape = if (fill != null) rounded(fill, 26) else rounded(Color.TRANSPARENT, 26, STROKE)
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, rounded(Color.WHITE, 26))
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
    }

    private fun field(hintText: String, value: String, mono: Boolean = false) = EditText(this).apply {
        hint = hintText
        setText(value)
        setSingleLine()
        textSize = 16f
        setTextColor(TEXT)
        setHintTextColor(GREY)
        if (mono) typeface = Typeface.MONOSPACE
        background = rounded(FIELD, 14, STROKE)
        setPadding(dp(14), dp(13), dp(14), dp(13))
    }

    private fun EditText.onChanged(f: (String) -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { f(s?.toString().orEmpty().trim()) }
    })

    private fun card(vararg children: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 22, STROKE)
        setPadding(dp(18), dp(18), dp(18), dp(18))
        children.forEach { addView(it) }
    }

    private fun section(t: String) = label(t.uppercase(Locale.US), 12f, MUTED, bold = true).apply {
        letterSpacing = 0.12f
        setPadding(dp(6), 0, 0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HomeControl.attach(this) // before the screen starts, so Google's permission screen can open
        val prefs = getSharedPreferences("gg", Context.MODE_PRIVATE)
        btLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
        if (savedInstanceState == null) voiceLaunch(intent)

        // ----- Status card: the one thing you tap day to day -----
        statusDot = View(this).apply { background = rounded(GREY, 6) }
        statusTitle = label("Not connected", 20f, TEXT, bold = true)
        statusSub = label("", 14f, 0xFFC9D2F0.toInt())
        mainButton = button("Connect glasses", CYAN) {
            if (Glasses.active) {
                Glasses.disconnect()
                KeepAliveService.stop(this)
            } else {
                if (prefs.getString("key", "").isNullOrBlank()) toast("Add your Gemini API key below first")
                KeepAliveService.start(this)
                Glasses.connect()
            }
        }
        testButton = button("Test: describe what I see", null) { Glasses.ask(Mode.LOOK) }
        val statusRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(10) })
            addView(statusTitle)
        }
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF2B1F8F.toInt(), 0xFF121A3A.toInt())).apply {
                cornerRadius = dp(26).toFloat()
            }
            setPadding(dp(20), dp(22), dp(20), dp(20))
            addView(statusRow)
            addView(statusSub, lp(6))
            addView(mainButton, lp(18))
            addView(testButton, lp(10))
        }

        // ----- Google Home: connect once, then a live list for testing without the glasses -----
        homeStatus = label("Checking…", 14f, TEXT)
        homeConnect = button("Connect Google Home", CYAN) {
            ui.launch {
                homeStatus.text = "Waiting for Google…"
                val err = HomeControl.requestPermission()
                if (err != null) toast("Google Home: $err")
                refreshHome()
            }
        }
        val homeRefresh = button("Refresh", null) { refreshHome() }
        // Lets Devices on the glasses wake the phone screen (Google Home only answers while the app is in use).
        homeWakeButton = button("Allow waking the screen for Devices", AMBER) {
            try { startActivity(HomeWake.settingsIntent(this)) } catch (e: Exception) { toast("Open Settings → Apps → Special app access → Full-screen notifications") }
        }
        homeList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val homeCard = card(homeStatus).apply {
            addView(homeList, lp(6))
            addView(homeConnect, lp(12))
            addView(homeRefresh, lp(10))
            // Saved scenes (same as the lens).
            SCENES.forEach { sc ->
                addView(button(sc.name, null) {
                    ui.launch {
                        toast("${sc.name}…")
                        val failed = HomeControl.runScene(sc)
                        toast(if (failed.isEmpty()) "${sc.name} ✓" else "${sc.name}: ${failed.joinToString()} didn't respond")
                        kotlinx.coroutines.delay(1_500)
                        refreshHome()
                    }
                }, lp(10))
            }
            addView(homeWakeButton, lp(10))
        }

        // ----- Gemini settings (saved as you type) -----
        val key = field("Paste your Gemini API key", prefs.getString("key", "").orEmpty(), mono = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            typeface = Typeface.MONOSPACE
            onChanged { prefs.edit().putString("key", it).apply() }
        }
        val showKey = label("Show", 14f, CYAN, bold = true).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                val hidden = text.toString() == "Show"
                key.inputType = InputType.TYPE_CLASS_TEXT or
                    (if (hidden) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                key.typeface = Typeface.MONOSPACE
                key.setSelection(key.text.length)
                text = if (hidden) "Hide" else "Show"
            }
        }
        val keyHead = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("API key"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(showKey)
        }
        val model = field(Gemini.DEFAULT_MODEL, prefs.getString("model", Gemini.DEFAULT_MODEL).orEmpty()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            onChanged { prefs.edit().putString("model", it).apply(); render(Glasses.link) }
        }
        // Speech speed: 0.5x to 1.5x in steps of 0.1 (stored as text, as before).
        val startRate = prefs.getString("rate", "")?.toFloatOrNull()?.coerceIn(0.5f, 1.5f) ?: 0.8f
        val rateLabel = label(rateText(startRate), 14f, TEXT, bold = true)
        val rate = SeekBar(this).apply {
            max = 10
            progress = Math.round((startRate - 0.5f) * 10)
            progressTintList = ColorStateList.valueOf(CYAN)
            thumbTintList = ColorStateList.valueOf(CYAN)
            progressBackgroundTintList = ColorStateList.valueOf(GREY)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 0.5f + p / 10f
                    rateLabel.text = rateText(v)
                    if (fromUser) prefs.edit().putString("rate", String.format(Locale.US, "%.1f", v)).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val rateHead = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Speaking speed"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(rateLabel)
        }
        val settings = card().apply {
            addView(keyHead)
            addView(key, lp(2))
            addView(label("Model"), lp(16))
            addView(model, lp(8))
            addView(rateHead, lp(18))
            addView(rate, lp(8))
            addView(label("Changes save as you type.", 12f, GREY), lp(10))
        }

        // ----- Open from the glasses (launcher code) -----
        launchState = label("", 13f, MUTED)
        fun codeField(pref: String, what: String) = field("8-letter code", prefs.getString(pref, "").orEmpty(), mono = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(8))
            letterSpacing = 0.2f
            textSize = 20f
            onChanged { c ->
                // Only a complete code (or none) changes anything, so typing doesn't restart the listener per letter.
                if (c.length == 8 && c != prefs.getString(pref, "")) {
                    prefs.edit().putString(pref, c).apply()
                    KeepAliveService.start(this@MainActivity)
                    AppLog.add("$what icon: code saved, waiting for the glasses")
                } else if (c.isEmpty() && !prefs.getString(pref, "").isNullOrEmpty()) {
                    prefs.edit().putString(pref, "").apply()
                    if (KeepAliveService.launcherCode(this@MainActivity).isNotEmpty() || Glasses.active) KeepAliveService.start(this@MainActivity)
                    else KeepAliveService.stopAll(this@MainActivity)
                    AppLog.add("$what icon: off")
                }
                renderLauncher(c)
            }
        }
        val launcher = card(
            label("Open the web app on your glasses and type the code it shows. After that, opening it on the glasses starts Gemini here. Each app has its own code.", 14f, MUTED),
        ).apply {
            addView(label("Gemini (menu)", 14f, TEXT, bold = true), lp(14))
            addView(codeField("launch", "Gemini"), lp(6))
            addView(label("Gemini Live", 14f, TEXT, bold = true), lp(14))
            addView(codeField("launchLive", "Gemini Live"), lp(6))
            addView(launchState, lp(8))
            addView(android.widget.Switch(this@MainActivity).apply {
                text = "\"Hey Meta, start Gemini\" opens Live"
                textSize = 16f
                setTextColor(TEXT)
                minHeight = dp(48)
                isChecked = prefs.getBoolean("voiceLive", false)
                setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("voiceLive", on).apply() }
            }, lp(16))
            addView(label("Off: it opens the menu. The Gemini Live web app always opens Live, the Gemini one always the menu.", 13f, MUTED), lp(4))
        }
        renderLauncher("")
        // If a launcher code is saved, make sure the listener is running whenever the app is opened.
        if (KeepAliveService.launcherCode(this).isNotEmpty()) KeepAliveService.start(this)

        // ----- History -----
        historyCount = label("", 14f, TEXT)
        val history = card(historyCount).apply {
            addView(button("Open history", CYAN) { startActivity(Intent(this@MainActivity, HistoryActivity::class.java)) }, lp(12))
            addView(android.widget.Switch(this@MainActivity).apply {
                text = "Save what I ask and Gemini's answers"
                textSize = 16f
                setTextColor(TEXT)
                minHeight = dp(48)
                isChecked = History.on
                setOnCheckedChangeListener { _, on -> History.on = on }
            }, lp(12))
            addView(label("Saved on this phone only: the newest 300, without photos or sound. Live also hears people near you, so their words can end up here.", 13f, MUTED), lp(4))
        }

        // ----- Sent from Live -----
        sentCard = card()

        // ----- One-time setup and updates -----
        val setup = card(
            label("Needed once, and again only if the glasses stop connecting.", 14f, MUTED),
        ).apply {
            addView(button("Register with Meta AI", null) { Glasses.register(this@MainActivity) }, lp(12))
            addView(button("Update glasses app", null) { Wearables.openDATGlassesAppUpdate(this@MainActivity) }, lp(10))
            addView(button("Update glasses firmware", null) { Wearables.openFirmwareUpdate(this@MainActivity) }, lp(10))
        }

        // ----- Activity log -----
        logView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFB8C1DE.toInt())
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val logActions = LinearLayout(this).apply {
            gravity = Gravity.END
            addView(label("Copy", 14f, CYAN, bold = true).apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Gemini Glasses log", AppLog.text()))
                    toast("Log copied")
                }
            })
            addView(label("Clear", 14f, CYAN, bold = true).apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { AppLog.clear() }
            })
        }
        val logCard = card(logActions, logView)

        // ----- Page -----
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            addView(label("Gemini Glasses", 28f, TEXT, bold = true))
            addView(label("Gemini on your Meta Ray-Ban Display", 14f, VIOLET), lp(2))
            addView(statusCard, lp(18))
            addView(section("Google Home"), lp(26))
            addView(homeCard, lp(10))
            addView(section("History"), lp(26))
            addView(history, lp(10))
            addView(section("Sent from Live"), lp(26))
            addView(sentCard, lp(10))
            addView(section("Gemini"), lp(26))
            addView(settings, lp(10))
            addView(section("Open from glasses"), lp(26))
            addView(launcher, lp(10))
            addView(section("Setup"), lp(26))
            addView(setup, lp(10))
            addView(section("Activity"), lp(26))
            addView(logCard, lp(10))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            clipToPadding = false
            addView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // Keep content clear of the status bar, navigation bar and keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(scroll)

    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        voiceLaunch(intent)
    }

    /** "Hey Meta, start Gemini": Meta AI opens this screen with a marked intent. Start the glasses like the launcher does. */
    private fun voiceLaunch(i: Intent?) {
        if (i == null || !isVoiceInvocationsIntent(i)) return
        // Opening the app from Recents repeats the old request; nobody is asking for a (re)start then.
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        AppLog.add("Hey Meta: opened the app")
        KeepAliveService.start(this)
        Glasses.launchFromGlasses(live = Glasses.voiceOpensLive())
    }

    override fun onStart() {
        super.onStart()
        Glasses.onStatus = { l -> runOnUiThread { render(l) } }
        // Meta's permission prompt must be launched from a live, visible screen.
        Glasses.requestPermission = { perm ->
            suspendCancellableCoroutine { c ->
                camCont?.resume(PermissionStatus.Denied)
                camCont = c
                c.invokeOnCancellation { camCont = null }
                camLauncher.launch(perm)
            }
        }
        AppLog.onChange = { logView.text = AppLog.text().ifEmpty { "Nothing yet." } }
        PhoneNotes.onChange = { runOnUiThread { renderSent() } }
        renderSent()
        ui.launch {
            val n = kotlinx.coroutines.withContext(Dispatchers.IO) { History.count() }
            historyCount.text = when (n) { 0 -> "Nothing saved yet."; 1 -> "1 conversation"; else -> "$n conversations" }
        }
        render(Glasses.link)
        AppLog.onChange?.invoke()
        refreshHome()
    }

    override fun onDestroy() {
        ui.cancel()
        super.onDestroy()
    }

    /** Reads Google Home and shows every light and plug with a Turn on / Turn off button. */
    private var homeJob: kotlinx.coroutines.Job? = null

    private fun refreshHome() {
        homeJob?.cancel()
        homeJob = ui.launch { readHome() }
    }

    private suspend fun readHome() {
        homeWakeButton.visibility = if (HomeWake.allowed()) View.GONE else View.VISIBLE
        homeStatus.text = "Checking…"
        val state = when {
            !HomeControl.isConnected() -> HomeState.NotConnected
            else -> try { HomeState.Loaded(HomeControl.devices()) } catch (e: Exception) {
                HomeState.Failed(e.message ?: "error")
            }
        }
        homeConnect.visibility = if (state == HomeState.NotConnected) View.VISIBLE else View.GONE
        homeList.removeAllViews()
        val first = homeView(state, showAll = true)
        homeStatus.text = when (state) {
            HomeState.NotConnected -> "Not connected. Tap Connect and pick your home."
            is HomeState.Loaded -> {
                val on = homeView(state, showAll = false).title
                "Connected: ${state.devices.size} lights and plugs. $on"
            }
            else -> first.title
        }
        var lastRoom: String? = null
        for (p in 0 until first.pageCount) for (r in homeView(state, showAll = true, page = p).rows) {
            if (r.room != lastRoom) {
                val room = r.room
                val devs = (state as? HomeState.Loaded)?.devices.orEmpty()
                val head = LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(label(room, 13f, CYAN, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (roomHasSwitch(devs, room)) for (on in listOf(true, false)) addView(label(if (on) "All on" else "All off", 13f, CYAN, bold = true).apply {
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        setOnClickListener {
                            text = "…"
                            ui.launch {
                                val failed = HomeControl.setRoom(room, on)
                                if (failed != 0) toast("$room: $failed didn't respond")
                                kotlinx.coroutines.delay(1_500)
                                refreshHome()
                            }
                        }
                    })
                }
                homeList.addView(head, lp(if (lastRoom == null) 4 else 14))
                lastRoom = room
            }
            val action = when { r.canTurnOff -> "Turn off"; r.canTurnOn -> "Turn on"; else -> null }
            val row = LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label("${r.label} · ${r.status}", 15f, TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (action != null) addView(label(action, 14f, CYAN, bold = true).apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener {
                        text = "…"
                        ui.launch {
                            if (!HomeControl.setOn(r.id, action == "Turn on")) toast("${r.label} didn't respond")
                            refreshHome()
                        }
                    }
                })
                val dev = (state as? HomeState.Loaded)?.devices?.firstOrNull { it.id == r.id }
                if (r.hasControls && dev != null) addView(label("Colours", 14f, CYAN, bold = true).apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener { showLightOptions(dev) }
                })
            }
            homeList.addView(row, lp(4))
        }
    }

    /** Brightness and colour presets for one light (same choices as the lens). */
    private fun showLightOptions(d: HomeDevice) {
        val levels = if (d.dimmable) BRIGHTNESS_PRESETS else emptyList()
        val colors = colorsFor(d)
        val names = levels.map { "Brightness $it%" } + colors.map { it.label }
        android.app.AlertDialog.Builder(this)
            .setTitle(d.name)
            .setItems(names.toTypedArray()) { _, i ->
                ui.launch {
                    val ok = if (i < levels.size) HomeControl.setLevel(d.id, levels[i]) else HomeControl.setColor(d.id, colors[i - levels.size])
                    if (!ok) toast("${d.name} didn't respond")
                    kotlinx.coroutines.delay(1_500)
                    refreshHome()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onStop() {
        Glasses.onStatus = null
        Glasses.requestPermission = null
        AppLog.onChange = null
        super.onStop()
    }

    private fun rateText(v: Float) = String.format(Locale.US, "%.1f×", v)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private lateinit var sentCard: LinearLayout
    private lateinit var historyCount: TextView

    private fun renderSent() {
        sentCard.removeAllViews()
        val notes = PhoneNotes.all()
        if (notes.isEmpty()) {
            sentCard.addView(label("Say \"send that to my phone\" in Live, and links and notes show up here.", 14f, MUTED))
            return
        }
        val day = java.text.SimpleDateFormat("MMM d, h:mm a", Locale.US)
        notes.forEachIndexed { i, n ->
            sentCard.addView(label(n.title, 16f, TEXT, bold = true), lp(if (i == 0) 0 else 18))
            if (n.text.isNotEmpty()) sentCard.addView(label(n.text, 14f, MUTED).apply { setTextIsSelectable(true) }, lp(2))
            sentCard.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(day.format(java.util.Date(n.at)), 12f, GREY), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                fun act(t: String, color: Int, tap: () -> Unit) = addView(label(t, 14f, color, bold = true).apply {
                    gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(14), 0, dp(14), 0)
                    setOnClickListener { tap() }
                })
                if (n.url != null) act(if (n.url.startsWith("https://www.google.com/search")) "Search" else "Open link", CYAN) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(n.url))) } catch (_: Exception) { toast("No app can open this link") }
                }
                act("Delete", MUTED) { PhoneNotes.remove(n.id) }
            })
        }
    }

    /** [typed] = what is in the field being edited right now. */
    private fun renderLauncher(typed: String) {
        val n = KeepAliveService.launcherCode(this).split(" ").count { it.isNotEmpty() }
        val on = n > 0 && typed.length in listOf(0, 8)
        launchState.text = when {
            on -> if (n > 1) "● Listening for both icons" else "● Listening for one icon"
            typed.isEmpty() -> "Off. Leave empty if you only use the Connect button."
            else -> "Enter all 8 characters"
        }
        launchState.setTextColor(if (on) GREEN else MUTED)
    }

    private fun render(l: Link) {
        val model = getSharedPreferences("gg", Context.MODE_PRIVATE).getString("model", "").orEmpty().ifBlank { Gemini.DEFAULT_MODEL }
        val (title, sub, color) = when (l) {
            Link.OFF -> Triple("Not connected", "Tap Connect, or open the Gemini web app on your glasses.", GREY)
            Link.CONNECTING -> Triple("Connecting…", "Reaching your glasses through the Meta AI app.", AMBER)
            Link.READY -> Triple("Ready on your glasses", "Using $model", GREEN)
            Link.BUSY -> Triple("Working…", "Using $model", CYAN)
        }
        statusTitle.text = title
        statusSub.text = sub
        (statusDot.background as? GradientDrawable)?.setColor(color)
        mainButton.text = if (l == Link.OFF) "Connect glasses" else "Disconnect"
        testButton.visibility = if (l == Link.READY) View.VISIBLE else View.GONE
    }
}
