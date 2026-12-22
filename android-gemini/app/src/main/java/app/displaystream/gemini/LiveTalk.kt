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
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * One live voice conversation with Gemini over the Live Interactions API (a two-way socket).
 * [send] takes 100 ms pieces of 16 kHz mic audio; Gemini's 24 kHz voice is played as media audio, so it comes out of
 * the glasses like the spoken answers do. The socket must keep getting audio (silence counts) or Google ends it.
 */
class LiveTalk(
    context: Context,
    private val key: String,
    private val model: String,
    /** Leave out the optional settings (voice, search, thinking) in case the server rejects one of them. */
    private val bare: Boolean,
    private val log: (String) -> Unit,
    /** (from the wearer?, text so far). Called on a background thread. */
    private val onText: (Boolean, String) -> Unit,
) {
    /** Completes with null once the conversation is open, or with what went wrong. */
    val ready = CompletableDeferred<String?>()
    /** Completes with the reason when the conversation is over. */
    val ended = CompletableDeferred<String>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val voice = Channel<ByteArray>(Channel.UNLIMITED)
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
        scope.launch {
            var voiced = 0
            for (chunk in voice) {
                // The stream also carries silence, so judge by loudness whether Gemini is really talking.
                if (rmsOf(chunk) > 60) {
                    val now = System.currentTimeMillis()
                    lastVoiceAt = now
                    val before = voiced
                    voiced += chunk.size
                    if (before < RATE_OUT * 4 && voiced >= RATE_OUT * 4) logRoute() // once, after 2 s of voice
                    // Piece length + our buffer + Bluetooth delay to the glasses.
                    talkingUntil = now + chunk.size * 1000L / (RATE_OUT * 2) + 700
                }
                if (track.write(chunk, 0, chunk.size) < 0) { finish("sound output failed"); break }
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
        put("model", model)
        put("store", false) // required for live conversations
        put("system_instruction", INSTRUCTIONS)
        if (!bare) {
            put("tools", JSONArray().put(JSONObject().put("type", "google_search")))
            put("generation_config", JSONObject()
                .put("thinking_level", "low")
                .put("speech_config", JSONArray().put(JSONObject().put("voice", "Fola").put("language", "en-US")))
                .put("audio_config", JSONObject().put("input_stream", "audio/pcm;rate=16000")))
        }
    }

    fun send(pcm: ByteArray) {
        val s = ws ?: return
        if (closing || s.queueSize() > 256_000) return // hopelessly behind on a bad network: drop rather than lag
        s.send(JSONObject().put("event_type", "input.audio.append")
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP)).toString())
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
                if (d.isNotEmpty() && !closing) voice.trySend(Base64.decode(d, Base64.DEFAULT))
            }
            "output.interrupted" -> { // Gemini Live 1 only: throw away what it was about to say
                while (voice.tryReceive().isSuccess) { /* drop */ }
                talkingUntil = 0L
                try { track.pause(); track.flush(); track.play() } catch (x: IllegalStateException) {}
            }
            "output.transcript.start" -> { fromUser[id] = e.optString("source") == "user"; words[id] = StringBuilder() }
            "output.transcript.delta" -> {
                val t = e.optString("text")
                if (t.isNotEmpty() && e.optString("transcription_type") != "interim") {
                    val w = words.getOrPut(id) { StringBuilder() }.append(t)
                    onText(fromUser[id] == true, w.toString().trim())
                }
            }
            "output.transcript.stop" -> { fromUser.remove(id); words.remove(id) }
            "error" -> finish("Google: " + (e.optJSONObject("error")?.optString("message") ?: raw).take(200))
            "interaction.completed", "interaction.cancelled", "interaction.requires_reconnection" -> finish(type)
            "interaction.status_update" -> {
                val st = e.optString("status")
                if (st == "in_progress") ready.complete(null)
                if (st == "failed" || st == "completed" || st == "cancelled") finish("status $st")
            }
        }
    }

    private fun finish(why: String) { ready.complete(why); ended.complete(why) }

    /** Ends the conversation (and the billing) and frees the sound output. */
    fun close() {
        if (closing) return
        closing = true
        ws?.let { it.send("{\"event_type\":\"interaction.complete\"}"); it.close(1000, null) }
        ws = null
        finish("closed")
        voice.close()
        scope.cancel()
        try { track.pause(); track.flush() } catch (e: IllegalStateException) {}
        track.release()
    }

    companion object {
        const val DUPLEX = "gemini-live-duplex-1"
        const val LIVE1 = "gemini-live-1"
        private const val RATE_OUT = 24000
        private const val URL = "wss://generativelanguage.googleapis.com/v1beta/interactions/live"
        private const val INSTRUCTIONS =
            "You are a friendly voice assistant in the wearer's smart glasses. You hear them through the glasses' microphone " +
                "and they hear you in the glasses' speakers. Keep replies short and natural, usually one or two sentences, " +
                "but when they ask for something long, like a story, tell it in full. Don't mention the glasses unless they do. If they talk over you, stop and listen. Ignore background voices that aren't talking to you. " +
                "You can't see anything and can't control any devices; say so if asked."
        private val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).build()
    }
}
