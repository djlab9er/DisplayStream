package app.displaystream.gemini

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Loudness (RMS) of 16-bit little-endian mono audio. */
fun rmsOf(pcm: ByteArray): Int {
    val n = pcm.size / 2
    if (n == 0) return 0
    var sum = 0.0
    for (i in 0 until n) {
        val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toDouble()
        sum += v * v
    }
    return Math.sqrt(sum / n).toInt()
}

/**
 * One live voice conversation with Gemini over the Live Interactions API (a two-way socket). The wearer's words go in
 * as text (the glasses transcribe them), Gemini's 24 kHz voice comes back and is played as media audio, so it comes out
 * of the glasses like the spoken answers do.
 *
 * Why not send the mic's sound: the glasses mute their speakers while a camera stream carries the mic
 * (meta-wearables-dat-android issue 244), so Gemini couldn't be heard. The full-duplex model (gemini-live-duplex-1)
 * only takes sound, hence Gemini Live 1. The sound version is in commit "Live: two-way voice conversation...".
 */
class LiveTalk(
    context: Context,
    private val key: String,
    /** 0 = everything, 1 = only home control, 2 = just talk; for when the server rejects one of the settings. */
    private val fallback: Int,
    private val log: (String) -> Unit,
    /** (from the wearer?, text so far). Called on a background thread. */
    private val onText: (Boolean, String) -> Unit,
    /** Runs a function Gemini called (home control or look): (function, arguments) -> (is it an error?, result). */
    private val onCall: suspend (String, JSONObject) -> Pair<Boolean, JSONObject>,
    /** Gemini's words for the history: (line id, line so far, is it complete?). Called on a background thread. */
    private val onSaid: (String, String, Boolean) -> Unit = { _, _, _ -> },
) {
    /** Completes with null once the conversation is open, or with what went wrong. */
    val ready = CompletableDeferred<String?>()
    /** Completes with the reason when the conversation is over. */
    val ended = CompletableDeferred<String>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Pieces of voice with the [epoch] they belong to. */
    private val voice = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
    /** Goes up whenever the voice so far must not be played any more. */
    @Volatile private var epoch = 0
    /** While true nothing is played; new voice waits. */
    @Volatile private var held = false
    private var ws: WebSocket? = null
    @Volatile private var closing = false
    @Volatile private var talkingUntil = 0L
    /** When Gemini's voice was last audible (0 = not yet). */
    @Volatile var lastVoiceAt = 0L
        private set
    val talking: Boolean get() = System.currentTimeMillis() < talkingUntil

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder()
            .setSampleRate(RATE_OUT).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(maxOf(RATE_OUT * 2 * 3 / 10, // about 0.3 s: short, so an interruption is heard quickly
            AudioTrack.getMinBufferSize(RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .build()

    private val audio = context.getSystemService(AudioManager::class.java)

    // ----- How each answer was played, to explain "the voice was cut off" -----
    /** Sound received but not yet handed to the player, in bytes. */
    private val queued = java.util.concurrent.atomic.AtomicLong(0)
    /** Samples handed to the player since it was last emptied. */
    @Volatile private var written = 0L
    /** Bytes of audible voice in the answer being played. */
    @Volatile private var answerBytes = 0L
    @Volatile private var longestGap = 0L
    private var underruns = 0

    private fun ms(bytes: Long) = bytes * 1000 / (RATE_OUT * 2)
    /** Sound the player has but hasn't played. */
    private fun unplayed(): Long = try { (written - track.playbackHeadPosition).coerceAtLeast(0) * 1000 / RATE_OUT } catch (e: IllegalStateException) { 0 }

    private fun noteCut(why: String) {
        if (answerBytes == 0L) return
        val left = unplayed() + ms(queued.get().coerceAtLeast(0))
        if (talking || left > 400) log("Voice cut off: $why, up to $left ms not played")
        answerBytes = 0; longestGap = 0
    }

    /** Once an answer is over: how long it was, whether the sound stuttered, and whether its end got stuck in the player. */
    private suspend fun watchAnswers() {
        while (!closing) {
            delay(200)
            if (answerBytes == 0L || held || System.currentTimeMillis() - lastVoiceAt < 1500) continue
            val u = track.underrunCount
            log("Voice: ${ms(answerBytes) / 100 / 10.0} s played, longest gap $longestGap ms, ${u - underruns} stutters, ${unplayed()} ms stuck at the end")
            underruns = u; answerBytes = 0; longestGap = 0
        }
    }

    /** Prefer the glasses when several Bluetooth speakers are connected; otherwise leave the choice to Android. */
    private fun preferGlasses() {
        val out = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = out.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        val glasses = bt.firstOrNull { d -> listOf("ray-ban", "meta", "rb ").any { d.productName.toString().lowercase().contains(it) } }
        if (glasses != null) track.preferredDevice = glasses
        log("Live sound: Bluetooth outputs ${bt.map { it.productName }.ifEmpty { listOf("none") }}")
    }

    /** Says where the voice really went, to explain "I can't hear it". */
    private fun logRoute() {
        val d = track.routedDevice
        val kind = when (d?.type) {
            null -> "nowhere"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "phone speaker"
            else -> "type ${d.type}"
        }
        log("Live sound: playing to $kind ${d?.productName ?: ""}, media volume " +
            "${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}, " +
            "played ${track.playbackHeadPosition / (RATE_OUT / 10) / 10.0} s")
    }

    fun open() {
        preferGlasses()
        track.play()
        scope.launch { watchAnswers() }
        scope.launch {
            var voiced = 0
            for (piece in voice) {
                val (made, chunk) = piece
                queued.addAndGet(-chunk.size.toLong())
                while (held) delay(30)
                if (made != epoch) continue // dropped while it waited
                // The stream also carries silence, so judge by loudness whether Gemini is really talking.
                if (rmsOf(chunk) > 60) {
                    val now = System.currentTimeMillis()
                    if (answerBytes > 0) longestGap = maxOf(longestGap, now - lastVoiceAt)
                    answerBytes += chunk.size
                    lastVoiceAt = now
                    val before = voiced
                    voiced += chunk.size
                    if (before < RATE_OUT * 4 && voiced >= RATE_OUT * 4) logRoute() // once, after 2 s of voice
                    // Piece length + our buffer + Bluetooth delay to the glasses.
                    talkingUntil = now + chunk.size * 1000L / (RATE_OUT * 2) + 700
                }
                val n = track.write(chunk, 0, chunk.size)
                if (n < 0) { finish("sound output failed"); break }
                written += n / 2
            }
        }
        val req = Request.Builder().url(URL).header("x-goog-api-key", key).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(createMessage().toString()) }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish("closed by Google ($code ${reason.take(160)})")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = try { response?.body?.string()?.take(200) } catch (e: Exception) { null }
                finish(if (response != null) "HTTP ${response.code} ${body.orEmpty()}" else "network: ${t.message}")
            }
        })
    }

    private fun createMessage() = JSONObject().apply {
        put("event_type", "interaction.create")
        put("model", MODEL)
        put("store", false) // required for live conversations
        put("system_instruction", INSTRUCTIONS)
        if (fallback < 2) put("tools", JSONArray().apply {
            HomeTools.declarations().forEach { put(it) }
            put(LOOK_DECLARATION)
            put(PhoneNotes.declaration)
            if (fallback == 0) put(JSONObject().put("type", "google_search"))
        })
        if (fallback == 0) {
            put("generation_config", JSONObject()
                .put("thinking_level", "low")
                .put("speech_config", JSONArray().put(JSONObject().put("voice", "Fola").put("language", "en-US"))))
        }
    }

    /** Sends what the wearer said. "immediate" = answer now, even if it was still talking. */
    fun say(text: String) {
        if (closing) return
        ws?.send(JSONObject().put("event_type", "input")
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("mode", "immediate").toString())
    }

    /** Ignore sound until this moment, or until a new answer starts: the rest of an interrupted one is still arriving. */
    @Volatile private var skipUntil = 0L

    /** Stop talking right now. */
    fun hush(why: String = "you spoke") {
        noteCut(why)
        skipUntil = System.currentTimeMillis() + 1500
        dropVoice()
        try { track.pause(); track.flush(); written = 0; if (!held) track.play() } catch (x: IllegalStateException) {}
    }

    /** Forget voice that hasn't been played yet. */
    fun dropVoice() {
        epoch++
        while (true) { val p = voice.tryReceive().getOrNull() ?: break; queued.addAndGet(-p.second.size.toLong()) }
        talkingUntil = 0L
    }

    /**
     * No sound to the glasses until [release]: sound during a photo transfer has made them drop their link.
     * Lets a sentence finish first, but not for long.
     */
    suspend fun hold() {
        withTimeoutOrNull(2500) { while (talking) delay(50) }
        noteCut("a photo is coming")
        held = true
        dropVoice()
        try { track.pause(); track.flush(); written = 0 } catch (x: IllegalStateException) {}
    }

    fun release() {
        held = false
        if (!closing) try { track.play() } catch (x: IllegalStateException) {}
    }

    // Transcripts: who is speaking, and their words so far, by transcript id.
    private val fromUser = HashMap<String, Boolean>()
    private val words = HashMap<String, StringBuilder>()

    private fun handle(raw: String) {
        val e = try { JSONObject(raw) } catch (x: Exception) { return }
        val id = e.optString("transcript_id")
        when (val type = e.optString("event_type")) {
            "interaction.created", "interaction.connected" -> ready.complete(null)
            "output.audio.append" -> {
                ready.complete(null)
                val d = e.optString("data")
                if (d.isNotEmpty() && !closing && System.currentTimeMillis() >= skipUntil) {
                    val sound = Base64.decode(d, Base64.DEFAULT)
                    queued.addAndGet(sound.size.toLong())
                    voice.trySend(epoch to sound)
                }
            }
            "output.audio.start" -> skipUntil = 0L
            "output.interrupted" -> hush("Google stopped the answer")
            "output.transcript.start" -> { fromUser[id] = e.optString("source") == "user"; words[id] = StringBuilder() }
            "output.transcript.delta" -> {
                val t = e.optString("text")
                if (t.isNotEmpty() && e.optString("transcription_type") != "interim") {
                    val w = words.getOrPut(id) { StringBuilder() }.append(t)
                    onText(fromUser[id] == true, w.toString().trim())
                    if (fromUser[id] != true) onSaid(id, w.toString(), false)
                }
            }
            "output.transcript.stop" -> {
                val gemini = fromUser.remove(id) != true
                val w = words.remove(id)?.toString()?.trim().orEmpty()
                if (gemini && w.isNotEmpty()) { log("Gemini said: ${w.take(300)}"); onSaid(id, w, true) }
            }
            "function_call" -> call(e)
            "error" -> finish("Google: " + (e.optJSONObject("error")?.optString("message") ?: raw).take(200))
            "interaction.completed", "interaction.cancelled", "interaction.requires_reconnection" -> finish(type)
            "interaction.status_update" -> {
                val st = e.optString("status")
                if (st == "in_progress") ready.complete(null)
                if (st == "failed" || st == "completed" || st == "cancelled") finish("status $st")
            }
        }
    }

    private fun call(e: JSONObject) {
        val name = e.optString("name")
        val args = e.optJSONObject("arguments") ?: try { JSONObject(e.optString("arguments")) } catch (x: Exception) { JSONObject() }
        log("Live: Gemini calls $name $args")
        scope.launch {
            val (isError, result) = onCall(name, args)
            log("Live: result ${result.toString().take(300)}")
            if (closing) return@launch
            ws?.send(JSONObject().put("event_type", "function_result").put("call_id", e.optString("call_id"))
                .put("name", name).put("is_error", isError).put("result", result).toString())
        }
    }

    private fun finish(why: String) { ready.complete(why); ended.complete(why) }

    /** Ends the conversation (and the billing) and frees the sound output. */
    fun close() {
        noteCut("Live ended")
        if (closing) return
        closing = true
        held = false
        ws?.let { it.send("{\"event_type\":\"interaction.complete\"}"); it.close(1000, null) }
        ws = null
        finish("closed")
        voice.close()
        scope.cancel()
        try { track.pause(); track.flush() } catch (e: IllegalStateException) {}
        track.release()
    }

    companion object {
        const val MODEL = "gemini-live-1"
        private const val RATE_OUT = 24000
        private const val URL = "wss://generativelanguage.googleapis.com/v1beta/interactions/live"
        private const val INSTRUCTIONS =
            "You are a friendly voice assistant in the wearer's smart glasses. You get their words as " +
                "text from the glasses' speech recognition, so expect small mistakes, and they hear you in the glasses' speakers. Keep replies short and natural, usually one or two sentences, " +
                "but when they ask for something long, like a story, tell it in full. Don't mention the glasses unless they do. If a message looks like stray background talk, reply very briefly. " +
                "You can switch, dim and colour the wearer's lights and smart plugs with your functions. Do it only when they clearly ask, " +
                "do it right away without asking for confirmation, and don't say it's done before the result arrives. Then confirm in a " +
                "few words, and say so if something didn't respond or is offline. If a name isn't found, pick the obvious match from " +
                "the available devices or ask. " +
                "You can't see by yourself, but your look function takes a photo through the glasses' camera and tells you what the answer is. " +
                "Call it whenever the wearer asks about something in front of them, like 'what am I looking at', 'what does this say' or " +
                "'which of these should I pick'. When they say 'this', as in 'translate this' or 'read this', and nothing in the conversation fits, " +
                "they mean what they're looking at: look, don't ask what they mean. Call it right away without saying anything first, and pass their question on in full. " +
                "Then tell them the answer in your own words. For more questions about the same thing, call it with new_photo false. " +
                "Never guess what they see, and say so briefly if the photo didn't work. " +
                "The wearer can't tap or read links here. When they want a link or want to keep something, use send_to_phone, then say in a few words " +
                "what you sent. If the result says a web search was sent, say it's a search, not a direct link."
        const val LOOK = "look"
        /** Pictures sent into the conversation itself (input.video.append) were ignored by gemini-live-1, so a photo is looked at separately. */
        private val LOOK_DECLARATION = JSONObject().put("type", "function").put("name", LOOK)
            .put("description", "Answers a question about what the wearer sees, from a photo taken now or from the last photo. A new photo takes " +
                "a few seconds and turns on the camera light, so only call this when their question is about something they can see.")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                .put("question", JSONObject().put("type", "string")
                    .put("description", "The wearer's full question, with anything from the conversation needed to understand it"))
                .put("new_photo", JSONObject().put("type", "boolean")
                    .put("description", "true = take a new photo (default). false = another question about the same thing as the last photo")))
                .put("required", JSONArray().put("question")))
        private val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).build()
    }
}
