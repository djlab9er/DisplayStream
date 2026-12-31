package app.displaystream.gemini

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Waits for the Gemini web app on the glasses (gemini/gemini.js) to ask for a start, on two free public MQTT relays
 * at once so either can be down. [onLaunch] runs once per request and the page gets an OK back.
 * Both callbacks come from a background thread.
 *
 * Earlier relays that stopped working (Dec 2026): ntfy.sh refuses messages from web pages, and PeerJS's broker
 * refuses some mobile networks.
 */
class LaunchListener(
    /** One launcher code per web app on the glasses (each keeps its own), separated by a space. */
    codes: String,
    private val log: (String) -> Unit,
    relays: Map<String, String> = RELAYS,
    private val onLaunch: (live: Boolean) -> Unit,
) {
    private val words = codes.split(" ").filter { it.isNotEmpty() }.distinct().map { LaunchWords(it) }
    private val client = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val links = relays.map { (name, url) -> Link(name, url) }
    private val seen = LinkedHashSet<String>()
    private var stopped = false
    private var wasReady: Boolean? = null
    private var gap: ScheduledFuture<*>? = null

    fun start() = run { links.forEach { it.open() } }

    fun stop() {
        run {
            stopped = true
            links.forEach { it.drop() }
            client.dispatcher.executorService.shutdown()
            worker.shutdownNow()
        }
    }

    /** Everything below happens on the worker thread, so no locks are needed. */
    private fun run(job: () -> Unit) { try { worker.execute { if (!stopped) job() } } catch (_: RejectedExecutionException) {} }
    private fun later(sec: Long, job: () -> Unit): ScheduledFuture<*> =
        worker.schedule({ if (!stopped) job() }, sec, TimeUnit.SECONDS)

    /** Logs when the launcher becomes reachable, and when it has been unreachable for a while; not every reconnect. */
    private fun report(why: String) {
        val up = links.filter { it.ready }
        if (up.isNotEmpty()) {
            gap?.cancel(false); gap = null
            if (wasReady != true) log("Glasses launcher: ready (${up.joinToString { it.name }})")
            wasReady = true
        } else if (wasReady != false && gap == null && links.all { it.tried }) {
            gap = later(GAP_WORTH_LOGGING) { gap = null; wasReady = false; log("Glasses launcher: offline, retrying ($why)") }
        }
    }

    private fun heard(link: Link, words: LaunchWords, text: String) {
        when (val ask = words.read(text, System.currentTimeMillis() / 1000)) {
            is LaunchWords.Ask.Go -> {
                link.send(Mqtt.publish(words.okTopic, words.ok(ask.id)))
                if (!seen.add(ask.id)) return
                if (seen.size > 50) seen.remove(seen.first())
                onLaunch(ask.live)
            }
            is LaunchWords.Ask.WrongTime -> if (seen.add(text)) log("Glasses launcher: ignored a request whose clock is off by ${ask.offBySec} s")
            LaunchWords.Ask.NotOurs -> {}
        }
    }

    private inner class Link(val name: String, private val url: String) {
        var ready = false
        var tried = false
        private var ws: WebSocket? = null
        private var fails = 0
        private var beat: ScheduledFuture<*>? = null

        fun send(b: ByteArray) { ws?.send(b.toByteString()) }

        fun open() {
            val reader = Mqtt.Reader()
            val req = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "mqtt").build()
            ws = client.newWebSocket(req, object : WebSocketListener() {
                private fun mine(w: WebSocket, job: () -> Unit) = run { if (ws === w) job() }

                override fun onOpen(webSocket: WebSocket, response: Response) = mine(webSocket) {
                    send(Mqtt.connect("dsg" + java.util.UUID.randomUUID().toString().replace("-", "").take(16), KEEP_ALIVE))
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = mine(webSocket) {
                    try { reader.feed(bytes.toByteArray()).forEach { got(it) } } catch (e: Exception) { lost("$name: $e") }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = mine(webSocket) { lost("$name closed $code $reason".trim()) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    mine(webSocket) { lost("$name: ${response?.code ?: t.javaClass.simpleName} ${t.message.orEmpty()}".trim()) }
            })
        }

        private fun got(p: Mqtt.Packet) {
            when (p.type) {
                Mqtt.CONNACK -> {
                    val refused = p.body.getOrNull(1)?.toInt() ?: -1
                    if (refused != 0) return lost("$name refused $refused")
                    words.forEach { send(Mqtt.subscribe(it.topic)) }
                }
                Mqtt.SUBACK -> {
                    if (p.body.lastOrNull() == 0x80.toByte()) return lost("$name refused the channel")
                    ready = true; tried = true; fails = 0
                    ping()
                    report("")
                }
                Mqtt.PUBLISH -> Mqtt.message(p)?.let { (t, text) -> words.find { it.topic == t }?.let { heard(this, it, text) } }
            }
        }

        private fun ping() { beat?.cancel(false); beat = later(PING_EVERY) { if (ready) { send(Mqtt.ping()); ping() } } }

        fun drop() {
            beat?.cancel(false); beat = null
            ready = false
            val old = ws; ws = null
            old?.cancel()
        }

        private fun lost(why: String) {
            drop()
            tried = true
            fails++
            report(why)
            later(minOf(3L * fails, 20L)) { if (ws == null) open() }
        }
    }

    companion object {
        /**
         * How long a relay should put up with silence (it allows 1.5 times this). Long, because a sleeping phone doesn't
         * run our timers: with 90 s the relays hung up every couple of minutes, all night.
         */
        private const val KEEP_ALIVE = 1800
        private const val PING_EVERY = 60L
        /** Short gaps are normal (the page keeps asking for 25 s), so only longer ones are worth a log line. */
        private const val GAP_WORTH_LOGGING = 60L
        /** Keep in step with RELAYS in gemini/gemini.js. */
        val RELAYS = mapOf("emqx" to "https://broker.emqx.io:8084/mqtt", "hivemq" to "https://broker.hivemq.com:8884/mqtt")
    }
}
