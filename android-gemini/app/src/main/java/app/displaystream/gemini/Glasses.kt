package app.displaystream.gemini

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.AudioCodec
import com.meta.wearable.dat.camera.types.AudioSampleRate
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.removeSpeech
import com.meta.wearable.dat.speech.types.SpeechState
import com.meta.wearable.dat.display.Display
import com.meta.wearable.dat.display.addDisplay
import com.meta.wearable.dat.display.removeDisplay
import com.meta.wearable.dat.display.types.DisplayState
import com.meta.wearable.dat.display.views.ActionRole
import com.meta.wearable.dat.display.views.ButtonStyle
import com.meta.wearable.dat.display.views.CornerRadius
import com.meta.wearable.dat.display.views.ImageSize
import com.meta.wearable.dat.display.views.Direction
import com.meta.wearable.dat.display.views.FlexBoxBackground
import com.meta.wearable.dat.display.views.IconName
import com.meta.wearable.dat.display.views.TextColor
import com.meta.wearable.dat.display.views.TextStyle
import com.meta.wearable.dat.display.views.Alignment
import com.meta.wearable.dat.display.views.IconStyle
import com.meta.wearable.dat.display.views.FlexBoxScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** What the phone screen shows about the link to the glasses. */
enum class Link { OFF, CONNECTING, READY, BUSY }

/** Owns the glasses session: registration, display, camera, and the ask-Gemini loop. */
object Glasses {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var session: DeviceSession? = null
    private var display: Display? = null
    private var busy = false
    private var lastAnswer: Answer? = null
    /** The last photo as sent to Gemini (small JPEG), kept for follow-up questions. */
    private var lastJpeg: ByteArray? = null
    /** Photos found for the latest answer, when the person asked to see pictures. */
    private var lastPictures: List<Picture> = emptyList()
    private var lastMode = Mode.LOOK
    /** When the spoken answer finished; 0 when not relevant. Used to recover if the glasses close the screen then. */
    private var speechDoneAt = 0L
    private var restore: Answer? = null
    private var registrationWatched = false
    private var lastAt = 0L
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** The screen currently meant to be on the lens, so it can be restored if the glasses interrupt the display. */
    private var current: (com.meta.wearable.dat.display.views.ContentScope.() -> Unit)? = null

    var log: (String) -> Unit = {}
    var apiKey: () -> String = { "" }
    var model: () -> String = { "" }
    var speechRate: () -> Float = { 0.8f }
    /** Phone setting: "Hey Meta, start Gemini" goes straight to Live instead of the menu. */
    var voiceOpensLive: () -> Boolean = { false }
    val active: Boolean get() = session != null

    /** Link state for the phone screen; [onStatus] is called on the main thread when it changes. */
    var link = Link.OFF
        private set
    var onStatus: ((Link) -> Unit)? = null
    private fun mark(l: Link) { if (link != l) { link = l; onStatus?.invoke(l) } }
    /** Shows Meta's camera/microphone prompt. Set only while the phone screen is open, since the prompt needs it. */
    var requestPermission: (suspend (Permission) -> PermissionStatus)? = null

    private fun say(s: String) { log(s) }

    private var appCtx: Context? = null

    fun initTts(c: Context) {
        appCtx = c.applicationContext
        if (tts != null) return
        tts = TextToSpeech(c.applicationContext) { ok ->
            if (ok == TextToSpeech.SUCCESS) {
                // Use the voice picked in Android's text-to-speech settings (language and voice), not just the
                // phone's language, so a UK or other voice chosen there is what plays in the glasses.
                val t = tts
                val v = t?.defaultVoice
                if (t != null && v != null) { t.voice = v; say("Voice: ${v.name}") } else t?.language = Locale.getDefault()
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { speechDoneAt = System.currentTimeMillis() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {}
                })
                ttsReady = true
            }
        }
    }

    fun register(activity: Activity) {
        if (!registrationWatched) {
            registrationWatched = true
            scope.launch { Wearables.registrationErrorStream.collect { say("Registration error: ${it.description}") } }
            scope.launch { Wearables.registrationState.collect { say("Registration: $it") } }
        }
        Wearables.startRegistration(activity)
    }

    private var sessionJob: Job? = null
    private var sessionScope: CoroutineScope? = null
    private var retryJob: Job? = null
    private var lastLaunch = 0L
    private var devicesWatched = false
    /** Last known link state per pair of glasses, as reported by the Meta AI app. */
    private val links = mutableMapOf<DeviceIdentifier, String>()

    /** Logs whenever the Meta AI app reports a change in the glasses' link, so "no eligible device" can be explained. */
    private val linkLogged = mutableMapOf<DeviceIdentifier, String>()

    fun watchDevices() {
        if (devicesWatched) return
        devicesWatched = true
        val jobs = mutableMapOf<DeviceIdentifier, Job>()
        scope.launch {
            Wearables.devices.collect { ids ->
                (jobs.keys - ids).forEach { id -> jobs.remove(id)?.cancel(); links.remove(id); say("Glasses: gone from Meta AI") }
                ids.forEach { id ->
                    jobs.getOrPut(id) {
                        scope.launch {
                            Wearables.devicesMetadata[id]?.collect { d ->
                                // A battery that charges or drains would fill the log: only every 10%, and when it gets low.
                                val step = d.batteryLevel.let { if (it <= 15) it / 5 * 5 else it / 10 * 10 }
                                val key = "${d.linkState} ${d.compatibility} ${d.thermalLevel} $step"
                                val line = "${d.linkState}" + (if (d.isDisplayCapable()) "" else ", no display") +
                                    ", ${d.compatibility}, battery ${d.batteryLevel}%, heat ${d.thermalLevel}"
                                links[id] = line
                                if (linkLogged[id] != key) { linkLogged[id] = key; say("Glasses: $line") }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * After the glasses drop out, Meta's toolkit in this app sometimes never notices them come back (a force-stop fixed it).
     * If the background service is running, restart the app's process the same way: Android brings the service back
     * by itself a few seconds later, with a fresh link. The log is saved first so it survives.
     */
    private fun restartLink() {
        val c = appCtx ?: return
        if (KeepAliveService.launcherCode(c).isEmpty()) return
        say("Restarting the app's link to the glasses. Open Gemini on the glasses again in about 10 seconds.")
        mainHandler.postDelayed({
            AppLog.save(c)
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 1500)
    }

    private fun glassesLinked(): Boolean = links.values.any { it.startsWith(LinkState.CONNECTED.toString()) }

    /**
     * Called when the Gemini web app on the glasses asks to start. Both relays deliver the same request,
     * and the page retries, so ignore repeats while a connection is already being made. "Hey Meta, start Gemini" also
     * arrives twice (as a screen opening and as a request).
     *
     * If a session is already open, whoever asks can't be seeing Gemini: the glasses can leave our screen without
     * ending the session (seen Dec 25, a while after Live had ended). So start over instead of ignoring them.
     */
    fun launchFromGlasses(live: Boolean = false) {
        val now = System.currentTimeMillis()
        if (retryJob?.isActive == true || now - lastLaunch < 8000 || now - connectedAt < 8000) return
        lastLaunch = now
        liveWantedAt = if (live) now else 0L
        if (session == null) {
            say("Glasses launcher: start requested${if (live) ", straight to Live" else ""}")
            connect()
            return
        }
        say("Glasses launcher: start requested while a session was still open, starting over")
        disconnect()
        // Give the glasses a moment to close the old session.
        retryJob = scope.launch { delay(1200); if (session == null) connect(1) }
    }

    /** When someone asked to skip the menu; 0 = nobody. Forgotten after a while, so it can't surprise a later start. */
    private var liveWantedAt = 0L

    /** When the current (or last) session was asked for. */
    private var connectedAt = 0L

    /** Drops everything tied to the current session so the next connect() starts from a clean slate. */
    private fun cleanup() {
        sessionJob?.cancel(); sessionJob = null
        liveJob?.cancel(); liveJob = null
        homeLightId = null
        session = null; display = null; current = null; busy = false; standaloneOk = null; sessionScope = null
        displayUp.value = false
        loggedName = ""
        mark(Link.OFF)
    }

    /**
     * The glasses ended the session. If that happened right after a spoken answer to a voice question
     * (the glasses seem to close the screen when that audio ends), reopen once and put the answer back.
     */
    private fun endedByGlasses() {
        val a = lastAnswer
        val unseen = !answerShown && answerPending != null
        val revive = a != null && (unseen || (lastMode == Mode.SPEAK && speechDoneAt != 0L &&
            System.currentTimeMillis() - speechDoneAt < 4000))
        speechDoneAt = 0L
        cleanup()
        if (revive) {
            say(if (unseen) "Answer never reached the lens: reopening to show it" else "Glasses closed the screen right after speaking: reopening the answer")
            restore = a
            scope.launch { delay(1000); if (session == null) connect() }
        }
    }

    /** Opens a session and shows the home screen on the lens. Retries a few times if the glasses aren't ready. */
    fun connect(attempt: Int = 0) {
        if (session != null) { say("Already connecting/connected"); return }
        connectedAt = System.currentTimeMillis()
        if (attempt == 0) retryJob?.cancel()
        mark(Link.CONNECTING)
        Wearables.createSession(AutoDeviceSelector(filter = { it.isDisplayCapable() })).fold(
            onSuccess = { s ->
                session = s
                val job = SupervisorJob()
                sessionJob = job
                val ss = CoroutineScope(job + Dispatchers.Main)
                sessionScope = ss
                var started = false
                ss.launch {
                    s.errors.collect {
                        say("Session error: ${it.description}")
                        // The glasses ended it. If the state never reaches STOPPED, don't stay stuck as "connected".
                        ss.launch {
                            delay(2500)
                            if (session === s) { try { s.stop() } catch (e: Exception) {}; endedByGlasses() }
                        }
                    }
                }
                ss.launch {
                    s.state.collect { st ->
                        say("Session: $st")
                        if (st == DeviceSessionState.STARTED) started = true
                        if (st == DeviceSessionState.STARTED && display == null) attachDisplay(s, ss)
                        if (st == DeviceSessionState.STOPPED && session === s) endedByGlasses()
                    }
                }
                s.start()
                // Starting normally takes under a second. It can also hang for good (Dec 25), and then only a fresh
                // process helped, so: one more try, then restart the app's link.
                scope.launch {
                    delay(START_LIMIT_MS)
                    if (session !== s || started) return@launch
                    say("The glasses didn't start the session within ${START_LIMIT_MS / 1000} s")
                    disconnect()
                    if (attempt == 0) retryJob = scope.launch { delay(1200); if (session == null) connect(1) } else restartLink()
                }
            },
            onFailure = { e, _ ->
                say("Could not create session: ${e.description}" + if (attempt == 0) (if (glassesLinked()) "" else " (glasses not linked yet)") else "")
                // One retry chain at a time; wait for the glasses to come back if they aren't linked.
                if (attempt < 5) {
                    retryJob?.cancel()
                    retryJob = scope.launch {
                        var waited = 0
                        do { delay(1000); waited++ } while (!glassesLinked() && waited < 6)
                        if (session == null) connect(attempt + 1)
                    }
                } else {
                    say("Gave up. Make sure the glasses show as connected in the Meta AI app, then tap Connect.")
                    mark(Link.OFF)
                    restartLink()
                }
            },
        )
    }

    fun disconnect() {
        retryJob?.cancel()
        try { session?.removeDisplay() } catch (e: Exception) {}
        try { session?.stop() } catch (e: Exception) {}
        restore = null; speechDoneAt = 0L
        tts?.stop()
        cleanup()
    }

    private fun detachDisplay(s: DeviceSession) {
        if (display == null) return
        try { s.removeDisplay() } catch (e: Exception) { say("removeDisplay: ${e.message}") }
        display = null
        displayUp.value = false
    }

    private fun reattachDisplay(s: DeviceSession) {
        val ss = sessionScope ?: return
        if (session === s && display == null) attachDisplay(s, ss)
    }

    private fun attachDisplay(s: DeviceSession, ss: CoroutineScope) {
        s.addDisplay().fold(
            onSuccess = { d ->
                display = d
                ss.launch {
                    d.state.collect { st ->
                        say("Display: $st")
                        if (display !== d) return@collect // an old, detached display
                        displayUp.value = st == DisplayState.STARTED
                        if (st == DisplayState.STARTED) {
                            if (!busy) mark(Link.READY)
                            val c = current
                            val r = restore
                            restore = null
                            val pend = answerPending
                            if (pend != null && !answerShown) answer(pend) else if (c != null) show(content = c) else if (r != null) answer(r)
                            else if (System.currentTimeMillis() - liveWantedAt < 40_000 && !busy) { liveWantedAt = 0L; startLive() }
                            else home()
                        }
                    }
                }
            },
            onFailure = { e, _ -> say("Could not add display: ${e.description}") },
        )
    }

    private val sendLock = Mutex()
    /** True while the lens accepts content. The glasses briefly drop it after a photo transfer. */
    private val displayUp = MutableStateFlow(false)
    /** The latest answer has been put on the lens successfully. */
    private var answerShown = true
    private var answerPending: Answer? = null
    private val shutter by lazy { android.media.MediaActionSound().apply { load(android.media.MediaActionSound.SHUTTER_CLICK) } }
    private var screenVersion = 0
    /** What the lens is meant to show, in words, so the log says it without a screenshot. */
    private var currentName = "home"
    private var loggedName = ""

    /**
     * Puts a screen on the lens. Sends go one at a time and a screen that has already been replaced is skipped,
     * so a slow "THINKING…" can never land on top of the answer.
     */
    private fun show(name: String = currentName, isAnswer: Boolean = false, content: com.meta.wearable.dat.display.views.ContentScope.() -> Unit) {
        current = content
        currentName = name
        val v = ++screenVersion
        scope.launch {
            sendLock.withLock {
                if (v != screenVersion) return@withLock
                // Don't send while the lens is down; the STARTED handler re-sends the current screen.
                if (!displayUp.value) return@withLock
                val d = display ?: return@withLock
                d.sendContent(content).fold(
                    onSuccess = {
                        if (isAnswer && v == screenVersion) { answerShown = true; answerPending = null }
                        if (name != loggedName) { loggedName = name; say("On the lens: $name") }
                    },
                    onFailure = { e, _ -> say("Display send failed ($name): ${e.description}") },
                )
            }
        }
    }

    /** Sends the current screen again (used after the camera releases the lens, which can drop an update). */
    private fun reshow(afterMs: Long) {
        val c = current ?: return
        val v = screenVersion
        scope.launch { delay(afterMs); if (v == screenVersion && current === c) show(content = c) }
    }

    private fun home(note: String? = null) {
        leaveDevices()
        val s = session
        if (s != null && flashedFor !== s && !busy && displayUp.value) {
            flashedFor = s
            flashTitle(note)
        } else show(homeName(note), content = homeScreen(note, Retro.banner()))
    }

    /** The session whose title has already flashed. */
    private var flashedFor: DeviceSession? = null

    /**
     * When Gemini opens, its name flashes in three colours, bigger each time, above a menu that works right away; then the
     * normal picture appears. Every flash replaces the whole screen, which also moves the selection back to the first
     * button, so there are only three, and slow ones are cut short. Anything else shown (a tap on a button) ends it.
     */
    private fun flashTitle(note: String?) {
        val last = homeScreen(note, Retro.banner())
        val v = ++screenVersion
        current = last // what a lens that drops out should come back to
        scope.launch {
            val times = mutableListOf<Long>()
            for (i in 0 until Retro.FLASHES) {
                val t0 = System.currentTimeMillis()
                val ok = sendLock.withLock {
                    val d = display
                    if (v != screenVersion || d == null || !displayUp.value) return@withLock false
                    withTimeoutOrNull(FLASH_LIMIT_MS) {
                        d.sendContent(homeScreen(note, Retro.flash(i))).fold(onSuccess = { true }, onFailure = { _, _ -> false })
                    } ?: false
                }
                times += System.currentTimeMillis() - t0
                if (!ok || times.last() > SLOW_FLASH_MS) break // a slow link: get to the real menu instead
                delay(FLASH_HOLD_MS)
            }
            if (v == screenVersion) show(homeName(note), content = last)
            say("Title flashes: ${times.joinToString { "$it ms" }}")
        }
    }

    private fun homeName(note: String?) = if (note == null) "home" else "home, note: ${note.take(80)}"

    private fun homeScreen(note: String?, banner: Bitmap): com.meta.wearable.dat.display.views.ContentScope.() -> Unit = {
        flexBox(direction = Direction.COLUMN, gap = 6) {
            // Retro title art floats above the frosted card (its black parts are see-through on the lens).
            image(bitmap = banner, sizePreset = ImageSize.FILL)
            flexBox(direction = Direction.COLUMN, gap = 12, padding = 22, background = FlexBoxBackground.CARD) {
                text(note ?: "Swipe to choose, pinch to start.", style = TextStyle.BODY, color = TextColor.SECONDARY)
                // One row: the glasses shrink every button to its icon, except the selected one. They don't tell the app which one
                // that is, so the text above can't follow it; the labels say what each does instead. Room for about 10 letters.
                buttonGroup {
                    askButtons()
                    button("Live chat", style = ButtonStyle.SECONDARY, iconName = IconName.THREE_DOT_SPEECH_BUBBLE, onClick = { startLive() })
                    button("My lights", style = ButtonStyle.SECONDARY, iconName = IconName.LIGHT_BULB,
                        onClick = { say("Tap received: devices"); mainHandler.post { openDevices() } })
                }
            }
        }
    }

    // ----- Devices: Google Home lights and plugs (see HomeModel.kt / HomeControl.kt) -----
    private var homeState: HomeState = HomeState.Loading
    private var homeShowAll = false
    private var homePage = 0
    /** A one-line note under the title, e.g. "Couch lamp didn't respond". */
    private var homeNote: String? = null
    /** True while a command is being sent, so double taps don't stack up. */
    private var homeWorking = false
    /** True while the lens is meant to show Devices; late results never redraw over another screen. */
    private var onDevices = false
    /** The one running Devices read/command; cancelled when leaving Devices or starting a new one. */
    private var homeJob: Job? = null

    /** Leave Devices: stop its work and let the phone screen page close. */
    private fun leaveDevices() {
        if (!onDevices && homeJob == null) return
        onDevices = false
        closeLight()
        homeJob?.cancel(); homeJob = null
        homeWorking = false
        HomeWake.release("left Devices")
    }

    private fun openDevices() {
        homeShowAll = false; homePage = 0; homeNote = null; homeLightId = null
        onDevices = true
        loadDevices()
    }

    /** Reads Google Home fresh and redraws. [check] = device ids and the state they should now be in. */
    private fun loadDevices(check: Map<String, Boolean> = emptyMap(), note: String? = null) {
        homeState = HomeState.Loading
        homeNote = note
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            homeState = if (!HomeControl.isConnected()) HomeState.NotConnected else try {
                HomeState.Loaded(HomeControl.devices())
            } catch (e: Exception) { HomeState.Failed(e.message ?: "error") }
            val loaded = homeState as? HomeState.Loaded
            val stuck = loaded?.devices?.filter { d -> check[d.id]?.let { want -> d.isOn != want } == true }.orEmpty()
            homeNote = when {
                stuck.size == 1 -> "${stuck[0].name} didn't respond"
                stuck.size > 1 -> "${stuck.size} didn't respond"
                homeState is HomeState.Failed && HomeWake.locked() -> "Phone is locked. Unlock it, or check Extend Unlock."
                else -> note?.takeIf { it.contains("didn't respond") || it.endsWith("✓") }
            }
            devicesScreen()
        }
    }

    private fun devicesScreen() {
        if (!onDevices) return
        if (homeLightId != null) { lightScreen(); return }
        val v = homeView(homeState, homeShowAll, homePage)
        homePage = v.page
        val note = homeNote
        val badge = Retro.badge(Retro.Badge.DEVICES)
        show("devices, page ${homePage + 1}" + (note?.let { ", note: ${it.take(80)}" } ?: "")) {
            flexBox(direction = Direction.COLUMN, gap = 6) {
            image(bitmap = badge, sizePreset = ImageSize.FILL)
            flexBox(direction = Direction.COLUMN, gap = 8, padding = 20, background = FlexBoxBackground.CARD) {
                header(IconName.HOUSE, v.title)
                if (note != null) text(note, style = TextStyle.BODY, color = TextColor.SECONDARY)
                // One frosted strip per device: name on the left, status on the right (easier to scan than
                // centred buttons). Tapping a strip switches that device. Nothing is the "primary" action, so
                // focus starts on the first device rather than on Turn all off (one stray pinch turned everything off).
                var lastRoom: String? = null
                v.rows.forEach { r ->
                    // Room heading above each group, like the Google Home app (repeats at the top of a new page).
                    if (r.room != lastRoom) {
                        val room = r.room
                        val devs = (homeState as? HomeState.Loaded)?.devices.orEmpty()
                        // Room heading, with On/Off for the room's lights (Google's light groups aren't available to apps).
                        flexBox(direction = Direction.ROW, gap = 8, crossAlignment = Alignment.CENTER) {
                            flexBox(flexGrow = 1f) { text(room.uppercase(), style = TextStyle.META, color = TextColor.SECONDARY) }
                            if (roomHasSwitch(devs, room)) {
                                flexBox(paddingStart = 12, paddingEnd = 12, paddingTop = 4, paddingBottom = 4, background = FlexBoxBackground.CARD,
                                    onClick = { say("Tap received: $room on"); mainHandler.post { switchRoom(room, true) } }) {
                                    text("On", style = TextStyle.BODY)
                                }
                                flexBox(paddingStart = 12, paddingEnd = 12, paddingTop = 4, paddingBottom = 4, background = FlexBoxBackground.CARD,
                                    onClick = { say("Tap received: $room off"); mainHandler.post { switchRoom(room, false) } }) {
                                    text("Off", style = TextStyle.BODY)
                                }
                            }
                        }
                        lastRoom = room
                    }
                    val action = when { r.canTurnOff -> false; r.canTurnOn -> true; else -> null }
                    val tap: (() -> Unit)? = when {
                        r.hasControls -> { { say("Tap received: open ${r.label}"); mainHandler.post { openLight(r.id) } } }
                        action == null -> null
                        else -> { { say("Tap received: ${r.label} ${if (action) "on" else "off"}"); mainHandler.post { switchDevice(r, action) } } }
                    }
                    // Offline/unknown rows can't be tapped: no frosted strip, so they recede behind the live ones.
                    flexBox(direction = Direction.ROW, gap = 12, crossAlignment = Alignment.CENTER, padding = 14,
                        background = if (tap != null) FlexBoxBackground.CARD else FlexBoxBackground.NONE, onClick = tap) {
                        text(titleCase(r.label), style = TextStyle.BODY,
                            color = if (action == null) TextColor.SECONDARY else TextColor.PRIMARY, flexGrow = 1f, flexShrink = 1f)
                        text(titleCase(r.status), style = TextStyle.BODY, color = TextColor.SECONDARY)
                    }
                }
                // Saved scenes, below the devices so a stray first pinch can't run one (focus starts on the first device).
                if (homeState is HomeState.Loaded) {
                    text("SCENES", style = TextStyle.META, color = TextColor.SECONDARY)
                    flexBox(direction = Direction.ROW, gap = 8) {
                        SCENES.forEach { sc ->
                            flexBox(paddingStart = 16, paddingEnd = 16, paddingTop = 6, paddingBottom = 6, background = FlexBoxBackground.CARD,
                                onClick = { say("Tap received: scene ${sc.name}"); mainHandler.post { runScene(sc) } }) {
                                text(sc.name, style = TextStyle.BODY)
                            }
                        }
                    }
                }
                buttonGroup {
                    if (v.showRetry) button("Retry", style = ButtonStyle.PRIMARY, iconName = IconName.TWO_ARROWS_CLOCKWISE,
                        onClick = { mainHandler.post { loadDevices() } }, actionRole = ActionRole.PRIMARY)
                    else if (v.showTurnAllOff) button(onCount().let { if (it > 0) "Turn all off ($it)" else "Turn all off" }, style = ButtonStyle.SECONDARY, iconName = IconName.LIGHT_BULB,
                        onClick = { say("Tap received: all off"); mainHandler.post { allOff() } })
                    if (homeState is HomeState.Loaded) button(if (homeShowAll) "On only" else "Show all", style = ButtonStyle.SECONDARY,
                        iconName = IconName.THREE_HORIZONTAL_LINES,
                        onClick = { mainHandler.post { homeShowAll = !homeShowAll; homePage = 0; homeNote = null; devicesScreen() } })
                    button("Back", style = ButtonStyle.SECONDARY, iconName = IconName.ARROW_LEFT, onClick = { mainHandler.post { home() } })
                }
                if (v.pageCount > 1) buttonGroup {
                    button("Next (${v.page + 1}/${v.pageCount})", style = ButtonStyle.SECONDARY, iconName = IconName.CARET_RIGHT,
                        onClick = { mainHandler.post { homePage++; devicesScreen() } })
                }
            }
            }
        }
    }

    private fun switchDevice(r: Row, on: Boolean) {
        if (homeWorking) { say("Ignored: still switching"); return }
        homeWorking = true
        homeNote = "Turning ${r.label} ${if (on) "on" else "off"}…"
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            val ok = HomeControl.setOn(r.id, on)
            delay(2_000) // give Google Home a moment to report the new state
            homeWorking = false
            loadDevices(check = mapOf(r.id to on), note = if (ok) null else "${r.label} didn't respond")
        }
    }

    // ----- One light's screen: on/off, brightness presets, colour presets -----
    /** The light whose screen is open (null = the Devices list). */
    private var homeLightId: String? = null

    /** Last known data for the open light, so its screen stays up while Google Home is re-read after a command. */
    private var lastLight: HomeDevice? = null

    private fun lightDevice(): HomeDevice? =
        (homeState as? HomeState.Loaded)?.devices?.firstOrNull { it.id == homeLightId }?.also { lastLight = it }
            ?: lastLight?.takeIf { it.id == homeLightId && homeState !is HomeState.Loaded }

    private fun openLight(id: String) {
        homeLightId = id; homeNote = null; lastLight = null
        devicesScreen()
    }

    /** Back to the Devices list (keeps Devices open). */
    private fun closeLight() {
        if (homeLightId == null) return
        homeLightId = null
    }

    private fun lightScreen() {
        val d = lightDevice() ?: run { homeLightId = null; devicesScreen(); return }
        val note = homeNote ?: if (homeState is HomeState.Failed) "Couldn't reach Google Home" else null
        val badge = Retro.badge(Retro.Badge.DEVICES)
        val pct = d.level
        val status = when {
            !d.online -> "Offline"
            d.isOn == null -> "?"
            d.isOn != true -> "Off"
            pct != null && d.dimmable -> "On · $pct%"
            else -> "On"
        }
        val colors = colorsFor(d)
        show("light: ${d.name}") {
            flexBox(direction = Direction.COLUMN, gap = 6) {
            image(bitmap = badge, sizePreset = ImageSize.FILL)
            flexBox(direction = Direction.COLUMN, gap = 8, padding = 20, background = FlexBoxBackground.CARD) {
                header(IconName.LIGHT_BULB, titleCase(d.name))
                text(status, style = TextStyle.BODY, color = TextColor.SECONDARY)
                if (note != null) text(note, style = TextStyle.BODY, color = TextColor.SECONDARY)
                buttonGroup {
                    if (d.isOn == true) button("Turn off", style = ButtonStyle.SECONDARY, iconName = IconName.LIGHT_BULB,
                        onClick = { mainHandler.post { lightCommand("Turning off…") { HomeControl.setOn(d.id, false) } } })
                    else button("Turn on", style = ButtonStyle.SECONDARY, iconName = IconName.LIGHT_BULB,
                        onClick = { mainHandler.post { lightCommand("Turning on…") { HomeControl.setOn(d.id, true) } } })
                    button("Back", style = ButtonStyle.SECONDARY, iconName = IconName.ARROW_LEFT,
                        onClick = { mainHandler.post { closeLight(); homeNote = null; devicesScreen() } })
                }
                if (d.dimmable) {
                    text("BRIGHTNESS", style = TextStyle.META, color = TextColor.SECONDARY)
                    BRIGHTNESS_PRESETS.chunked(3).forEach { group ->
                        buttonGroup {
                            group.forEach { p ->
                                button("$p%", style = ButtonStyle.SECONDARY, onClick = {
                                    say("Tap received: ${d.name} $p%")
                                    mainHandler.post { lightCommand("Brightness $p%…") { HomeControl.setLevel(d.id, p) } }
                                })
                            }
                        }
                    }
                }
                if (colors.isNotEmpty()) {
                    text("COLOUR", style = TextStyle.META, color = TextColor.SECONDARY)
                    // Each colour is a picture of its name inside a translucent ring of that colour (the lens can't
                    // colour buttons, but images can be any colour). Three per row; each is its own pinch target.
                    colors.chunked(3).forEach { group ->
                        flexBox(direction = Direction.ROW, gap = 8) {
                            group.forEach { c ->
                                flexBox(direction = Direction.COLUMN, padding = 2, background = FlexBoxBackground.CARD, flexGrow = 1f, onClick = {
                                    say("Tap received: ${d.name} ${c.label}")
                                    mainHandler.post { lightCommand("${c.label}…") { HomeControl.setColor(d.id, c) } }
                                }) {
                                    image(bitmap = Retro.colorChip(c), sizePreset = ImageSize.FILL)
                                }
                            }
                            // Keep the last row's chips the same size as the others.
                            repeat(3 - group.size) { flexBox(flexGrow = 1f) {} }
                        }
                    }
                }
            }
            }
        }
    }

    /** Sends one command for the open light, then re-reads Google Home and redraws its screen. */
    private fun lightCommand(working: String, cmd: suspend () -> Boolean) {
        if (homeWorking) { say("Ignored: still switching"); return }
        homeWorking = true
        homeNote = working
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            val ok = cmd()
            delay(1_500) // give Google Home a moment to report the new state
            homeWorking = false
            loadDevices(note = if (ok) null else "Didn't respond")
        }
    }

    private fun runScene(sc: Scene) {
        if (homeWorking) { say("Ignored: still switching"); return }
        homeWorking = true
        homeNote = "${sc.name}…"
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            val failed = try { HomeControl.runScene(sc) } catch (e: Exception) { say("Home: scene failed: ${e.message}"); listOf("all") }
            delay(2_000)
            homeWorking = false
            val note = when {
                failed.isEmpty() -> "${sc.name} ✓"
                failed.size == 1 -> "${sc.name}: ${failed[0]} didn't respond"
                else -> "${sc.name}: ${failed.size} didn't respond"
            }
            loadDevices(note = note)
        }
    }

    private fun switchRoom(room: String, on: Boolean) {
        if (homeWorking) { say("Ignored: still switching"); return }
        homeWorking = true
        homeNote = "Turning $room ${if (on) "on" else "off"}…"
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            val failed = try { HomeControl.setRoom(room, on) } catch (e: Exception) { say("Home: room failed: ${e.message}"); -1 }
            delay(2_000)
            homeWorking = false
            loadDevices(note = if (failed != 0) "Some didn't respond" else null)
        }
    }

    private fun allOff() {
        if (homeWorking) { say("Ignored: still switching"); return }
        homeWorking = true
        homeNote = "Turning everything off…"
        devicesScreen()
        homeJob?.cancel()
        homeJob = scope.launch {
            HomeWake.hold()
            val failed = try { HomeControl.allOff() } catch (e: Exception) { say("Home: all off failed: ${e.message}"); -1 }
            say("Home: all off, $failed failed")
            delay(2_000)
            homeWorking = false
            loadDevices(note = if (failed != 0) "Some didn't respond" else null)
        }
    }

    private fun com.meta.wearable.dat.display.views.ButtonGroupScope.askButtons() {
        button("Ask aloud", style = ButtonStyle.PRIMARY, iconName = IconName.SPEECH_BUBBLE,
            onClick = { ask(Mode.SPEAK) }, actionRole = ActionRole.PRIMARY)
        button("What's this?", style = ButtonStyle.SECONDARY, iconName = IconName.EYE, onClick = { ask(Mode.LOOK) })
        button("Translate", style = ButtonStyle.SECONDARY, iconName = IconName.GLOBE_WESTERN_HEMISPHERE, onClick = { ask(Mode.TRANSLATE) })
    }

    /** Status screens stay text + icon only (no pictures): they appear while the camera/mic are busy. */
    private fun status(title: String, sub: String? = null) {
        val icon = when {
            title.startsWith("GET READY") || title.startsWith("LISTENING") -> IconName.SPEECH_BUBBLE
            title.startsWith("READING") -> IconName.GLOBE_WESTERN_HEMISPHERE
            title.startsWith("LOOK") || title.startsWith("TAKING PHOTO") -> IconName.EYE
            title.startsWith("THINKING") -> IconName.STAR_CIRCLE_TRIANGLE_AI
            else -> IconName.SMART_GLASSES
        }
        show("status: ${title.take(60)}") {
            flexBox(direction = Direction.COLUMN, gap = 12, padding = 24, background = FlexBoxBackground.CARD) {
                header(icon, title)
                if (sub != null) text(sub, style = TextStyle.BODY, color = TextColor.SECONDARY)
            }
        }
    }

    /** How many lights/plugs are on right now (for the "Turn all off (N)" label). */
    private fun onCount(): Int = (homeState as? HomeState.Loaded)?.devices?.count { it.isOn == true } ?: 0

    /** "bed board light" → "Bed Board Light" (only the first letter of each word changes). */
    private fun titleCase(t: String) = t.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase() } }

    /** Icon + heading on one line. */
    private fun FlexBoxScope.header(icon: IconName, title: String) {
        flexBox(direction = Direction.ROW, gap = 12, crossAlignment = Alignment.CENTER) {
            icon(name = icon, style = IconStyle.FILLED)
            text(title, style = TextStyle.HEADING, flexShrink = 1f)
        }
    }

    private fun answer(a: Answer) {
        answerShown = false; answerPending = a
        val badge = Retro.badge(Retro.badgeFor(lastMode))
        show("answer: ${a.headline.take(60)}", isAnswer = true, content = {
        flexBox(direction = Direction.COLUMN, gap = 6) {
        image(bitmap = badge, sizePreset = ImageSize.FILL)
        flexBox(direction = Direction.COLUMN, gap = 12, padding = 22, background = FlexBoxBackground.CARD) {
            text(a.headline, style = TextStyle.HEADING)
            a.bullets.forEach { text(it, style = TextStyle.BODY) }
            buttonGroup {
                val home = { say("Tap received: home"); mainHandler.post { home() }; Unit }
                if (lastPictures.isNotEmpty()) {
                    button("Pictures (${lastPictures.size})", style = ButtonStyle.PRIMARY, iconName = IconName.MOUNTAIN_SQUARE_STACKED,
                        onClick = { say("Tap received: pictures"); mainHandler.post { gallery(0) } }, actionRole = ActionRole.PRIMARY)
                    if (lastJpeg != null) button("Follow-up", style = ButtonStyle.SECONDARY, iconName = IconName.THREE_DOT_SPEECH_BUBBLE,
                        onClick = { ask(Mode.SPEAK, followUp = true) })
                    button("Home", style = ButtonStyle.SECONDARY, iconName = IconName.HOUSE, onClick = home)
                } else if (lastJpeg != null) {
                    button("Follow-up", style = ButtonStyle.PRIMARY, iconName = IconName.THREE_DOT_SPEECH_BUBBLE,
                        onClick = { ask(Mode.SPEAK, followUp = true) }, actionRole = ActionRole.PRIMARY)
                    button("Home", style = ButtonStyle.SECONDARY, iconName = IconName.HOUSE, onClick = home)
                } else {
                    button("Home", style = ButtonStyle.PRIMARY, iconName = IconName.HOUSE, onClick = home, actionRole = ActionRole.PRIMARY)
                }
            }
        }
        }
        })
    }


    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Fetches the photos Gemini suggested, then adds a Pictures button to the answer if it's still on screen. */
    private fun loadPictures(a: Answer) {
        scope.launch {
            val pics = Pictures.find(a.pictures) { say(it) }
            say("Pictures found: ${pics.size} of ${a.pictures.size}")
            if (pics.isEmpty() || lastAnswer !== a) return@launch
            lastPictures = pics
            if (answerPending === a || answerShown) answer(a)
        }
    }

    /** One photo per screen: photo, name, short description, Next / Back. */
    private fun gallery(i: Int) {
        val pics = lastPictures
        if (pics.isEmpty()) return
        val n = pics.size
        val p = pics[((i % n) + n) % n]
        say("Showing picture ${(i % n) + 1}/$n: ${p.label} (${p.bitmap.width}x${p.bitmap.height})")
        show("picture ${((i % n) + n) % n + 1} of $n") {
            flexBox(direction = Direction.COLUMN, gap = 8, padding = 16, background = FlexBoxBackground.CARD) {
                image(bitmap = p.bitmap, sizePreset = ImageSize.FILL, cornerRadius = CornerRadius.MEDIUM)
                text("${p.label}  ${(i % n) + 1}/$n", style = TextStyle.BODY)
                if (p.caption.isNotEmpty()) text(p.caption, style = TextStyle.META, color = TextColor.SECONDARY)
                buttonGroup {
                    button("Next", style = ButtonStyle.PRIMARY, iconName = IconName.CARET_RIGHT,
                        onClick = { mainHandler.post { gallery(i + 1) } }, actionRole = ActionRole.PRIMARY)
                    button("Back", style = ButtonStyle.SECONDARY, iconName = IconName.ARROW_LEFT,
                        onClick = { mainHandler.post { lastAnswer?.let { answer(it) } ?: home() } })
                }
            }
        }
    }

    /**
     * Glasses taps arrive on a background thread. Everything here (and the phone screen it updates) must run on
     * the main thread: touching the phone screen from the tap thread crashed the request and left the app "busy".
     */
    fun ask(mode: Mode = Mode.LOOK, followUp: Boolean = false) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { ask(mode, followUp) }
            return
        }
        val voice = mode == Mode.SPEAK
        say("Tap received: ${if (followUp) "Follow-up" else mode.name.lowercase()}")
        if (busy) { say("Ignored: still working on the last request"); return }
        leaveDevices()
        val s = session ?: run { say("Not connected"); return }
        if (display == null) { say("Display not ready"); return }
        if (apiKey().isBlank()) { home("Add your Gemini key in the phone app."); return }
        busy = true
        mark(Link.BUSY)
        speechDoneAt = 0L
        tts?.stop()
        scope.launch {
            try {
                status(if (voice) "GET READY…" else if (mode == Mode.TRANSLATE) "READING…" else "LOOK…", if (voice) "Wait for the light, then speak" else null)
                val reuse = if (followUp) lastJpeg else null
                val cap = capture(s, voice, skipPhoto = reuse != null, translate = mode == Mode.TRANSLATE)
                status("THINKING…")
                val photo = cap.photo
                val jpeg = reuse ?: withContext(Dispatchers.Default) {
                    Gemini.encode(photo ?: error("No photo"), Gemini.edgeFor(mode))
                }
                lastJpeg = jpeg
                val t0 = System.currentTimeMillis()
                val a = Gemini.ask(apiKey(), jpeg, model(), cap.wav, mode,
                    lastAnswer?.takeIf { System.currentTimeMillis() - lastAt < 120_000 }) { say(it) }
                say("Gemini: ${a.headline} (${(System.currentTimeMillis() - t0) / 100 / 10.0}s)")
                lastAnswer = a; lastAt = System.currentTimeMillis(); lastMode = mode
                History.add(mode, a, followUp)
                lastPictures = emptyList()
                answer(a)
                if (a.pictures.isNotEmpty()) loadPictures(a)
                reshow(1500)
                // Speak once the answer can be seen too (the lens can be down for a few seconds after a photo).
                withTimeoutOrNull(8000) { displayUp.first { it } }
                if (ttsReady) {
                    tts?.setSpeechRate(speechRate())
                    tts?.speak(a.spoken, TextToSpeech.QUEUE_FLUSH, null, "ans")
                }
            } catch (e: Exception) {
                say("Ask failed: ${e.message}")
                home("Failed: ${e.message?.take(120)}")
            } finally {
                busy = false
                if (session != null) mark(if (display != null) Link.READY else Link.CONNECTING)
            }
        }
    }

    // ----- Live: a two-way conversation (see LiveTalk.kt) -----
    private var liveJob: Job? = null
    /** Completed by the End button. */
    private var liveStop: CompletableDeferred<String>? = null

    /** Safe to call from the glasses' tap thread. */
    fun startLive() {
        mainHandler.post {
            say("Tap received: live")
            if (busy) { say("Ignored: still working on the last request"); return@post }
            leaveDevices()
            val s = session ?: run { say("Not connected"); return@post }
            if (display == null) { say("Display not ready"); return@post }
            if (apiKey().isBlank()) { home("Add your Gemini key in the phone app."); return@post }
            busy = true
            mark(Link.BUSY)
            speechDoneAt = 0L
            tts?.stop()
            val stop = CompletableDeferred<String>()
            liveStop = stop
            liveJob = scope.launch {
                var note: String? = null
                try {
                    note = live(s, stop)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    say("Live failed: ${e.message}")
                    note = "Live failed: ${e.message?.take(120)}"
                } finally {
                    // If the glasses closed the session, cleanup() has already reset all of this.
                    if (session === s) {
                        busy = false
                        liveStop = null
                        mark(if (display != null) Link.READY else Link.CONNECTING)
                        home(note)
                    }
                }
            }
        }
    }

    /** Text only, like the other status screens: the mic is on, and pictures are hard on the link then. */
    private fun liveScreen(title: String, you: String, gemini: String) {
        fun tail(t: String, n: Int) = if (t.length <= n) t else "…" + t.takeLast(n).substringAfter(' ')
        // LISTENING and GEMINI alternate all the time; only the unusual ones are worth a line in the log.
        show(if (title.startsWith("LISTENING") || title == "GEMINI") "Live" else "Live, $title") {
            flexBox(direction = Direction.COLUMN, gap = 12, padding = 24, background = FlexBoxBackground.CARD) {
                header(IconName.THREE_DOT_SPEECH_BUBBLE, title)
                if (you.isNotEmpty()) text(tail(you, 80), style = TextStyle.BODY, color = TextColor.SECONDARY)
                if (gemini.isNotEmpty()) text(tail(gemini, 180), style = TextStyle.BODY)
                buttonGroup {
                    button("End", style = ButtonStyle.PRIMARY, iconName = IconName.CHECKMARK,
                        onClick = { say("Tap received: end live"); liveStop?.complete("ended by you") }, actionRole = ActionRole.PRIMARY)
                }
            }
        }
    }

    /** Runs one conversation until End, a long silence, the time limit or a problem. Returns a note for the home screen. */
    private suspend fun live(s: DeviceSession, stop: CompletableDeferred<String>): String? = kotlinx.coroutines.coroutineScope {
        liveScreen("CONNECTING…", "", "")
        ensure(Permission.MICROPHONE)
        // The glasses' own speech recognition: no camera (no white light), and their speakers keep working.
        val speech = s.addSpeech().fold(onSuccess = { it }, onFailure = { e, _ -> error("speech: ${e.description}") })
        var talk: LiveTalk? = null
        val record = History.live()
        val jobs = mutableListOf<Job>()
        try {
            jobs += launch { speech.errors.collect { e -> if (e != null) say("Speech error: ${e.description}") } }
            speech.start().fold(onSuccess = {}, onFailure = { e, _ -> error("speech start: ${e.description}") })
            withTimeoutOrNull(10_000) { speech.state.first { it == SpeechState.STARTED } } ?: error("the glasses didn't start listening")
            say("Speech: listening (${speech.locale.value})")

            val said = MutableStateFlow("")
            val homeCalls = java.util.concurrent.atomic.AtomicInteger(0)
            /** More than 0 while a photo is being taken or looked at. */
            val looks = java.util.concurrent.atomic.AtomicInteger(0)
            val inLook = java.util.concurrent.atomic.AtomicBoolean(false)
            /** A look started from the wearer's words alone, for the look call that should follow. */
            val early = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Deferred<EarlyLook?>?>(null)
            val lookPhoto = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
            val lookedAt = java.util.concurrent.atomic.AtomicLong(0)
            // If Google rejects one of the optional settings, try again with fewer.
            for (fallback in 0..2) {
                if (stop.isCompleted) return@coroutineScope null
                val t = LiveTalk(appCtx ?: error("app not ready"), apiKey(), fallback, { say(it) },
                    onText = { user, text -> if (!user) said.value = text },
                    onCall = { name, args ->
                        if (name == LiveTalk.LOOK) {
                            val now = talk
                            if (now == null || !inLook.compareAndSet(false, true)) true to JSONObject().put("error", "Already taking a photo.")
                            else {
                                looks.incrementAndGet()
                                record?.note("Looked through the camera")
                                try { look(s, now, args, lookPhoto, early.getAndSet(null)) } finally {
                                    lookedAt.set(System.currentTimeMillis()); looks.decrementAndGet(); inLook.set(false)
                                }
                            }
                        } else if (name == PhoneNotes.FUNCTION) {
                            PhoneNotes.send(args).also { (failed, _) -> if (!failed) record?.note("Sent to your phone: ${args.optString("title")}") }
                        } else {
                            homeCalls.incrementAndGet()
                            try { HomeTools.run(name, args) } finally { homeCalls.decrementAndGet() }
                        }
                    },
                    onSaid = { id, text, done -> record?.said(id, text, done) })
                talk = t
                t.open()
                val r = withTimeoutOrNull(12_000) { t.ready.await() ?: "" } ?: "no answer from Google"
                if (r.isEmpty()) { say("Live: connected to ${LiveTalk.MODEL}${listOf("", " (no search)", " (talk only, no home control)")[fallback]}"); break }
                say("Live: didn't start (try ${fallback + 1}): $r")
                t.close(); talk = null
                if (r.startsWith("network")) break
            }
            val t = talk ?: error("couldn't start, see the log on the phone")

            var heard = ""            // latest words, for the lens
            var partial = ""          // words not yet sent
            var partialAt = 0L
            var sent = ""             // last words sent, so a late "final" version isn't sent twice
            var sentAt = 0L
            var heardAt = System.currentTimeMillis()
            var turns = 0; var echoes = 0; var cutOffs = 0
            /** Gemini's voice can only come back through the mic while it's playing, or just after. */
            fun echoPossible() = t.talking || System.currentTimeMillis() - t.lastVoiceAt < 2500
            fun send(text: String) {
                partial = ""
                val now = System.currentTimeMillis()
                val w = LiveWords.words(text)
                if (w.isEmpty()) return
                if (now - sentAt < 5000 && w.take(LiveWords.words(sent).size) == LiveWords.words(sent)) return
                if (echoPossible() && LiveWords.isEcho(text, said.value)) { echoes++; say("Ignored (Gemini's own voice): ${text.take(60)}"); return }
                heard = text; heardAt = now; sent = text; sentAt = now
                if (LiveWords.isStop(text)) { t.hush(); say("Heard: ${text.take(60)} (stopping)"); return }
                turns++
                say("Heard: ${text.take(300)}")
                record?.heard(text)
                t.hush()
                t.say(text)
                // Clearly about what they see: start the camera now. Gemini asks for the photo about 2 s later and gets this one.
                if (looks.get() == 0 && early.get() == null && LiveWords.asksToLook(text)) {
                    say("Live look: starting the camera early")
                    looks.incrementAndGet()
                    val d = async {
                        try {
                            livePhoto(s, t, sharp = LiveWords.needsSharpText(text))?.let { jpeg ->
                                val t1 = System.currentTimeMillis()
                                val a = try { Gemini.see(apiKey(), jpeg, model(), text) { say(it) } }
                                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                    catch (e: Exception) { say("Live look: early answer failed: ${e.message}"); null }
                                if (a != null) say("Live look: answered early, in ${(System.currentTimeMillis() - t1) / 100 / 10.0} s")
                                EarlyLook(jpeg, a)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { say("Live look: early photo failed: ${e.message}"); null }
                        finally { lookedAt.set(System.currentTimeMillis()); looks.decrementAndGet() }
                    }
                    early.set(d)
                    jobs += d
                    jobs += launch {
                        d.join()
                        delay(8000)
                        if (early.compareAndSet(d, null)) say("Live look: Gemini didn't need that photo")
                    }
                }
            }
            jobs += launch {
                speech.transcriptions.collect { r ->
                    if (r == null || r.text.isBlank()) return@collect
                    if (r.isFinal) { send(r.text); return@collect }
                    if (r.text != partial) { partial = r.text; partialAt = System.currentTimeMillis() }
                    if (t.talking && LiveWords.interrupts(r.text, said.value)) { cutOffs++; t.hush(); say("Interrupted by: ${r.text.take(60)}") }
                }
            }
            // Speech recognition can stop by itself, and a photo often stops it; start it again. A start can be refused
            // or not take, so keep trying for a while, but not while a photo is still on its way.
            var restarts = 0
            jobs += launch {
                speech.state.collect { st ->
                    if (st != SpeechState.STOPPED) return@collect
                    var tries = 0
                    while (speech.state.value == SpeechState.STOPPED && tries < 15 && restarts < 200) {
                        while (looks.get() > 0) delay(100)
                        delay(if (tries == 0) 300 else 1000)
                        if (speech.state.value != SpeechState.STOPPED) break
                        tries++; restarts++
                        speech.start().fold(onSuccess = {}, onFailure = { e, _ -> say("Speech restart $tries: ${e.description}") })
                    }
                    if (tries > 0) say("Speech: ${if (speech.state.value == SpeechState.STOPPED) "didn't come back" else "listening again"} after $tries tries")
                }
            }
            // Redraw at most about once a second, and only when something changed.
            jobs += launch {
                var shown = ""
                while (true) {
                    val title = if (looks.get() > 0) "LOOKING…" else if (homeCalls.get() > 0) "ONE MOMENT…" else if (t.talking) "GEMINI" else "LISTENING…"
                    val you = partial.takeIf { it.isNotEmpty() && !echoPossible() } ?: heard
                    val key = title + "|" + you + "|" + said.value
                    if (key != shown) { shown = key; liveScreen(title, you, said.value) }
                    delay(1100)
                }
            }
            val t0 = System.currentTimeMillis()
            var why: String
            while (true) {
                val now = System.currentTimeMillis()
                // In case the glasses never mark a sentence as final: send it once it hasn't changed for 2 s.
                if (partial.isNotEmpty() && now - partialAt > 2000) send(partial)
                why = when {
                    stop.isCompleted -> stop.await()
                    t.ended.isCompleted -> "stopped: " + t.ended.await()
                    looks.get() == 0 && now - maxOf(heardAt, t.lastVoiceAt, lookedAt.get()) > LIVE_QUIET_MS -> "ended after ${LIVE_QUIET_MS / 1000} s of silence"
                    now - t0 > LIVE_MAX_MS -> "ended at the ${LIVE_MAX_MS / 60_000} minute limit"
                    else -> ""
                }
                if (why.isNotEmpty()) break
                delay(200)
            }
            say("Live: $why, ${(System.currentTimeMillis() - t0) / 1000} s. $turns sent, $cutOffs interruptions, $echoes echoes ignored, $restarts speech restarts")
            if (why == "ended by you") null else "Live " + why.take(120)
        } finally {
            talk?.close()
            record?.end()
            jobs.forEach { it.cancel() }
            HomeWake.release("Live ended")
            try { speech.stop(); s.removeSpeech() } catch (e: Exception) { say("Live: speech stop: ${e.message}") }
        }
    }

    /** What a look started early has found so far; [answer] is null if only the photo worked. */
    private class EarlyLook(val jpeg: ByteArray, val answer: String?)

    /**
     * Live's "look": answers a question about what the wearer sees. The photo is looked at by the same model and in the
     * same way as Look's; Live gets the answer as text and says it.
     */
    private suspend fun look(
        s: DeviceSession, t: LiveTalk, args: JSONObject, last: java.util.concurrent.atomic.AtomicReference<ByteArray?>,
        early: kotlinx.coroutines.Deferred<EarlyLook?>?,
    ): Pair<Boolean, JSONObject> {
        val question = args.optString("question").ifBlank { "What am I looking at?" }
        try {
            if (early != null) {
                val e = early.await() ?: return true to JSONObject().put("error", "The photo didn't come through. The wearer can ask again.")
                last.set(e.jpeg)
                t.dropVoice()
                if (e.answer != null) return false to JSONObject().put("photo", "worked").put("answer", e.answer)
            }
            val old = last.get()
            val jpeg = if (early != null && old != null) old
                else if (old != null && args.has("new_photo") && !args.optBoolean("new_photo", true)) old
                else livePhoto(s, t, sharp = LiveWords.needsSharpText(question))?.also {
                    last.set(it)
                    t.dropVoice() // anything said before the photo was looked at ("let me look") is out of date
                } ?: return true to JSONObject().put("error", "The photo didn't come through. The wearer can ask again.")
            val t0 = System.currentTimeMillis()
            val a = Gemini.see(apiKey(), jpeg, model(), question) { say(it) }
            say("Live look: ${if (jpeg === old) "same photo, " else ""}answered in ${(System.currentTimeMillis() - t0) / 100 / 10.0} s")
            return false to JSONObject().put("photo", "worked").put("answer", a)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            say("Live look failed: ${e.message}")
            return true to JSONObject().put("error", "Looking didn't work: ${e.message?.take(100)}")
        }
    }

    /**
     * Takes a photo during a Live conversation, with the lens and the sound off meanwhile. Null if it didn't come through.
     * [sharp] = normal compression, for reading text: strong compression left small text blurry (Dec 25) and saves under a second.
     */
    private suspend fun livePhoto(s: DeviceSession, t: LiveTalk, sharp: Boolean): ByteArray? = withContext(Dispatchers.Main) {
        val t0 = System.currentTimeMillis()
        try {
            t.hold()
            ensure(Permission.CAMERA)
            smallPhoto = !sharp
            detachDisplay(s)
            val photo = withTimeoutOrNull(30_000) {
                standalonePhoto(s) ?: run { say("Live look: trying the photo once more"); standalonePhoto(s) }
            }
            say("Live look: ${if (photo == null) "no photo" else "photo ${photo.width}x${photo.height}"} after ${(System.currentTimeMillis() - t0) / 100 / 10.0} s")
            photo?.let { withContext(Dispatchers.Default) { Gemini.encode(it, LIVE_LOOK_EDGE) } }
        } finally {
            // Same care as after Look's photo: give the glasses a moment before the lens and the sound come back. On its
            // own, so the question can go to Gemini meanwhile, and so it also happens if Live ends right now.
            scope.launch { delay(1500); reattachDisplay(s); t.release() }
        }
    }

    private class Capture(val photo: Bitmap?, val wav: ByteArray?)

    /**
     * Checks Meta's camera/microphone permission. If it isn't granted and the phone screen is open, shows the prompt
     * (with a time limit). Otherwise carries on and lets the glasses decide, so a stale "not granted" answer never blocks.
     */
    private suspend fun ensure(p: Permission) {
        var status: PermissionStatus? = null
        // Run the check off the main thread and stop waiting after 4 s: the first check after connecting
        // can block for a long time, which froze the app and made the glasses ignore taps.
        val job = scope.async(Dispatchers.IO) {
            Wearables.checkPermissionStatus(p).fold(
                onSuccess = { status = it },
                onFailure = { e, _ -> say("Permission check (${p.name}): ${e.description}") })
            true
        }
        val checked = withTimeoutOrNull(4000) { job.await() }
        if (checked == null) { say("Permission check (${p.name}) timed out, trying anyway"); return }
        if (status == PermissionStatus.Granted) return
        say("${p.name} permission: ${status ?: "unknown"}")
        val ask = requestPermission
        if (ask == null) {
            say("Phone screen closed, trying ${p.name} anyway. If it fails, open Gemini Glasses on the phone and try again.")
            return
        }
        val r = withTimeoutOrNull(60_000) { ask(p) }
        say("${p.name} permission answer: ${r ?: "no answer"}")
        if (r == PermissionStatus.Denied) error("${p.name} permission denied in Meta AI")
    }

    /**
     * Gets what an ask needs. Following Meta's guidance, the photo is taken with the standalone photo feature
     * (no video stream running), after any voice recording has finished. If that feature doesn't work on these
     * glasses, it falls back to the older in-stream photo and stops trying the standalone one until reconnect.
     */
    private suspend fun capture(s: DeviceSession, voice: Boolean, skipPhoto: Boolean = false, translate: Boolean = false): Capture {
        ensure(Permission.CAMERA)
        if (voice) ensure(Permission.MICROPHONE)
        // Look only describes things, so strong compression will do: on Jan 1 a default photo took 7 s, Live's small ones 2 to 3 s.
        // Translate reads text, and a spoken question may be about text, so those keep the sharper default (see livePhoto).
        smallPhoto = !voice && !translate
        if (skipPhoto) return streamCapture(s, voice, skipPhoto = true)
        val wav = if (voice) streamCapture(s, voice = true, skipPhoto = true).wav else null
        // Meta's known-issues page: "Do not combine capture with display capabilities." So take the lens away
        // while the photo is taken and transferred, then put it back; the answer is shown once it's back.
        if (voice) status("TAKING PHOTO…")
        detachDisplay(s)
        try {
            // Logs from outdoors: every time the old in-stream photo (a video stream) was used as a fallback, the
            // glasses dropped their link. So retry the standalone photo once instead, and never fall back to the stream.
            val photo = withTimeoutOrNull(30_000) {
                standalonePhoto(s) ?: run { say("Trying the photo once more"); standalonePhoto(s) }
            }
                ?: error("photo didn't come through, try again")
            return Capture(photo, wav)
        } finally {
            // The glasses closed their link once right as the photo finished and audio started.
            // Give them a moment before putting the lens back and before any sound plays.
            delay(1500)
            reattachDisplay(s)
        }
    }

    /** null = not tried yet, false = didn't work on these glasses (skip until reconnect). */
    private var standaloneOk: Boolean? = null

    private suspend fun standalonePhoto(s: DeviceSession): Bitmap? {
        val t0 = System.currentTimeMillis()
        val camera = s.addCamera(StreamConfiguration(videoQuality = VideoQuality.LOW, frameRate = 7, compressVideo = true)).fold(
            onSuccess = { it },
            onFailure = { e, _ -> say("Photo (new method): camera unavailable: ${e.description}"); null },
        ) ?: return null
        val jobs = mutableListOf<Job>()
        try {
            val photo = camera.photo
            val result = CompletableDeferred<Bitmap?>()
            fun at() = System.currentTimeMillis() - t0
            var firstData = 0L; var arrived = 0L; var kb = 0
            jobs += scope.launch { photo.transferProgressStream.collect { if (firstData == 0L) firstData = at() } }
            jobs += scope.launch { photo.errors.collect { say("Photo (new method) error: $it"); result.complete(null) } }
            jobs += scope.launch {
                photo.photoStream.collect { c ->
                    val data: Any = c.imageData
                    arrived = at()
                    kb = (when (data) { is ByteArray -> data.size; is ByteBuffer -> data.limit(); else -> 0 }) / 1024
                    result.complete(withContext(Dispatchers.Default) { decodeImage(data) })
                }
            }
            val ready = withTimeoutOrNull(5000) { photo.state.first { it.toString() == "STARTED" } }
            if (ready == null) {
                say("Photo (new method): not ready after 5 s, using the old method")
                standaloneOk = false
                return null
            }
            val readyAt = at()
            // A smaller photo is a shorter Bluetooth transfer, which matters when the link is weak (outdoors).
            // Transcription needs detail, so Translate keeps the default size.
            if (!(smallPhoto && capturePhotoLow(photo))) photo.capturePhoto() // defaults: medium size and quality
            val b = withTimeoutOrNull(12_000) { result.await() }
            if (b == null) {
                say("Photo (new method) failed, using the old method")
                standaloneOk = false
                return null
            }
            standaloneOk = true
            say("Photo (new method) in ${at()} ms: camera ready $readyAt, first data ${if (firstData == 0L) "?" else "$firstData"}, all $kb KB received $arrived")
            logPhotoSizes(photo)
            return b
        } catch (e: Exception) {
            say("Photo (new method) error: ${e.message}")
            standaloneOk = false
            return null
        } finally {
            jobs.forEach { it.cancel() }
            camera.stop()
        }
    }

    private var photoSizesLogged = false

    /** Once per app start: which photo sizes this toolkit version offers, to see whether a smaller (faster) one exists. */
    private fun logPhotoSizes(photo: Any) {
        if (photoSizesLogged) return
        photoSizesLogged = true
        val sizes = runCatching {
            photo.javaClass.methods.filter { it.name.startsWith("capturePhoto") }.flatMap { it.parameterTypes.toList() }.distinct()
                .joinToString { t -> t.simpleName + (t.enumConstants?.joinToString("/", "=") { (it as? Enum<*>)?.name ?: "$it" } ?: "") }
        }.getOrElse { "unknown (${it.message})" }
        say("Photo sizes offered: $sizes")
    }

    /** Set per photo: true for Look and most of Live, false where text has to be readable. */
    private var smallPhoto = false

    /**
     * Asks for a normal-size photo (720x1280) with stronger compression: fewer bytes over Bluetooth, but text stays
     * readable. The settings' types aren't reachable at compile time here, so they're looked up at run time (resolution
     * SMALL/MEDIUM/LARGE/FULL, quality LOW/MEDIUM/HIGH); if anything doesn't match, returns false and the caller takes a
     * default photo.
     */
    private fun capturePhotoLow(photo: Any): Boolean = try {
        val m = photo.javaClass.methods.firstOrNull { m ->
            m.name.startsWith("capturePhoto") && m.parameterTypes.size == 2 && m.parameterTypes.all { it.isEnum }
        }
        val args = m?.parameterTypes?.map { t ->
            val want = if (t.simpleName.contains("Quality")) "LOW" else "MEDIUM"
            t.enumConstants?.firstOrNull { (it as Enum<*>).name == want }
        }
        if (m == null || args == null || args.any { it == null }) {
            false
        } else {
            m.invoke(photo, *args.toTypedArray()); say("Photo size: medium, low quality"); true
        }
    } catch (e: Exception) {
        say("Small photo failed (${e.javaClass.simpleName}), using default size"); false
    }

    private fun decodeImage(data: Any): Bitmap? {
        val bytes = when (data) {
            is ByteArray -> data
            is ByteBuffer -> { val b = data.duplicate().apply { rewind() }; ByteArray(b.remaining()).also { b.get(it) } }
            else -> return null
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { upright(it, bytes) }
    }

    /** Decoding ignores the photo's rotation tag, so without this Gemini gets to see some photos sideways. */
    private fun upright(b: Bitmap, bytes: ByteArray): Bitmap = try {
        val tag = android.media.ExifInterface(bytes.inputStream())
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_UNDEFINED)
        val turn = when (tag) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        say("Photo: ${b.width}x${b.height}, rotation tag $tag${if (turn != 0f) ", turned ${turn.toInt()}°" else ""}")
        if (turn == 0f) b
        else Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(turn) }, true)
    } catch (e: Exception) {
        say("Photo: rotation unknown (${e.message})"); b
    }

    /** The older path: a camera stream (with the glasses mic for voice) and, if needed, an in-stream photo. */
    private suspend fun streamCapture(s: DeviceSession, voice: Boolean, skipPhoto: Boolean): Capture {

        val cam = CompletableDeferred<Camera>()
        val cfg = StreamConfiguration(
            audioCodec = if (voice) AudioCodec.PCM(AudioSampleRate.RATE_16000, 1) else null,
            videoQuality = VideoQuality.LOW,
            frameRate = 7,
            compressVideo = true,
        )
        s.addCamera(cfg).fold(
            onSuccess = { cam.complete(it) },
            onFailure = { e, _ -> cam.completeExceptionally(IllegalStateException("addCamera: ${e.description}")) },
        )
        val camera = cam.await()
        var audioJob: Job? = null
        try {
            val stream = camera.stream
            val pcm = ByteArrayOutputStream()
            val heard = MutableStateFlow(0L) // bumps on every loud frame
            var lastLoud = 0L
            var spoke = false
            var frames = 0
            var maxRms = 0
            var liveAt = 0L
            if (voice) {
                audioJob = scope.launch(Dispatchers.Default) {
                    stream.audioStream.collect { frame ->
                        val sb = frame.buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                        if (!sb.hasRemaining()) return@collect
                        var sum = 0.0
                        val bytes = ByteArray(sb.remaining() * 2)
                        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                        while (sb.hasRemaining()) { val v = sb.get(); sum += v.toDouble() * v; bb.putShort(v) }
                        synchronized(pcm) { pcm.write(bytes) }
                        val rms = Math.sqrt(sum / (bytes.size / 2))
                        frames++
                        // The glasses mic only goes live once the camera stream starts (the white light).
                        // Tell the wearer when it's actually listening.
                        if (frames == 1) {
                            liveAt = System.currentTimeMillis()
                            say("Mic live")
                            mainHandler.post { status("LISTENING…", "Speak now") }
                        }
                        if (rms.toInt() > maxRms) maxRms = rms.toInt()
                        if (rms > SPEECH_LEVEL) { spoke = true; lastLoud = System.currentTimeMillis(); heard.value = lastLoud }
                    }
                }
            }
            stream.start().fold(onSuccess = {}, onFailure = { e, _ -> error("stream start: ${e.description}") })
            withTimeout(15_000) { stream.state.first { it == StreamState.STREAMING } }
            // Wait for the camera to actually deliver a frame before asking for a photo; asking earlier tends to fail.
            if (!skipPhoto) {
                val t0 = System.currentTimeMillis()
                val got = withTimeoutOrNull(4000) { stream.videoStream.first { !it.isCodecConfig } }
                say(if (got != null) "Camera ready (${System.currentTimeMillis() - t0} ms)" else "Camera: no frame yet, trying anyway")
            }
            if (voice) {
                val t0 = System.currentTimeMillis()
                while (true) {
                    delay(100)
                    val now = System.currentTimeMillis()
                    // Count the 7 seconds from when the mic actually went live, not from when we asked for it.
                    val base = if (liveAt > 0) liveAt else t0
                    if (spoke && now - lastLoud > 1300) break
                    if (!spoke && now - base > 7000) error(if (frames == 0) "No audio from glasses mic (turn off Hey Meta in Meta AI, close other mic apps)" else "I didn't hear anything (loudest $maxRms, need $SPEECH_LEVEL)")
                    if (now - base > 15000) break
                }
            } else {
                delay(400)
            }
            if (skipPhoto) {
                val wav2 = if (voice) synchronized(pcm) { wavOf(pcm.toByteArray()) } else null
                return Capture(null, wav2)
            }
            // Photo transfer from the glasses sometimes fails on a weak link: try up to 3 times.
            var photo: Bitmap? = null
            var lastErr = ""
            for (attempt in 1..3) {
                // The first photo request often hangs ~11 s and then fails while a second one works in ~2 s,
                // so give each attempt a short time limit and move on.
                val t0 = System.currentTimeMillis()
                val res = withTimeoutOrNull(if (attempt == 1) 4500L else 9000L) { stream.capturePhoto() }
                if (res == null) {
                    lastErr = "no photo after ${(System.currentTimeMillis() - t0) / 1000.0}s"
                    say("Photo attempt $attempt timed out")
                    continue
                }
                res.fold(
                    onSuccess = { p ->
                        photo = when (p) {
                            is PhotoData.Bitmap -> p.bitmap
                            is PhotoData.HEIC -> {
                                val buf: ByteBuffer = p.data.duplicate().apply { rewind() }
                                val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }
                        }
                        if (photo == null) lastErr = "could not decode photo"
                    },
                    onFailure = { e, _ -> lastErr = e.description },
                )
                if (photo != null) break
                say("Photo attempt $attempt failed: $lastErr")
                if (attempt < 3) delay(1200)
            }
            if (photo == null) error("capture: $lastErr")
            val wav = if (voice) synchronized(pcm) { wavOf(pcm.toByteArray()) } else null
            return Capture(photo, wav)
        } finally {
            audioJob?.cancel()
            camera.stop()
        }
    }

    /** Loudness that counts as speech. 600 was too strict outdoors (a real question peaked at 292). */
    private const val SPEECH_LEVEL = 250
    /** Live costs money per minute on a paid key (silence too), so it ends by itself. */
    private const val LIVE_QUIET_MS = 45_000L
    private const val START_LIMIT_MS = 10_000L
    private const val FLASH_LIMIT_MS = 1_500L
    private const val FLASH_HOLD_MS = 150L
    private const val SLOW_FLASH_MS = 700L
    /** Longest edge of a Live photo: enough to read signs and labels. */
    private const val LIVE_LOOK_EDGE = 1024
    private const val LIVE_MAX_MS = 10 * 60_000L

    private fun wavOf(pcm: ByteArray, rate: Int = 16000): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size)
        return h.array() + pcm
    }
}
