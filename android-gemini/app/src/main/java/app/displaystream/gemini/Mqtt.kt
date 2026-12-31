package app.displaystream.gemini

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The few MQTT 3.1.1 packets the launcher needs (no login, QoS 0). gemini/gemini.js has the same in JavaScript. */
object Mqtt {
    const val CONNACK = 2
    const val PUBLISH = 3
    const val SUBACK = 9

    class Packet(val type: Int, val flags: Int, val body: ByteArray)

    private fun str(s: String): ByteArray {
        val b = s.toByteArray()
        return byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b
    }

    private fun packet(first: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(first)
        var n = body.size
        do {
            val b = n and 0x7F
            n = n shr 7
            out.write(if (n > 0) b or 0x80 else b)
        } while (n > 0)
        out.write(body)
        return out.toByteArray()
    }

    fun connect(clientId: String, keepAliveSec: Int) = packet(0x10,
        str("MQTT") + byteArrayOf(4, 2, (keepAliveSec shr 8).toByte(), keepAliveSec.toByte()) + str(clientId))

    fun subscribe(topic: String) = packet(0x82, byteArrayOf(0, 1) + str(topic) + byteArrayOf(0))
    fun publish(topic: String, text: String) = packet(0x30, str(topic) + text.toByteArray())
    fun ping() = packet(0xC0, ByteArray(0))

    /** Topic and text of a PUBLISH packet, or null if it is malformed. */
    fun message(p: Packet): Pair<String, String>? {
        val b = p.body
        if (p.type != PUBLISH || b.size < 2) return null
        val n = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
        val start = 2 + n + if ((p.flags shr 1) and 3 != 0) 2 else 0
        if (b.size < start) return null
        return String(b, 2, n) to String(b, start, b.size - start)
    }

    /** Cuts the incoming bytes into packets: one WebSocket message can hold part of a packet, or several. */
    class Reader {
        private var buf = ByteArray(0)

        fun feed(data: ByteArray): List<Packet> {
            buf += data
            val out = ArrayList<Packet>()
            while (true) {
                var len = 0
                var i = 1
                while (true) {
                    if (i >= buf.size) return out
                    val b = buf[i].toInt() and 0xFF
                    len = len or ((b and 0x7F) shl (7 * (i - 1)))
                    i++
                    if (b and 0x80 == 0) break
                    if (i > 4) throw IllegalArgumentException("bad packet length")
                }
                if (len > 65536) throw IllegalArgumentException("packet too big")
                if (buf.size < i + len) return out
                val first = buf[0].toInt() and 0xFF
                out += Packet(first shr 4, first and 0x0F, buf.copyOfRange(i, i + len))
                buf = buf.copyOfRange(i + len, buf.size)
            }
        }
    }
}

/**
 * What the glasses page and the phone say to each other. The relays are public and anyone can read along, so the
 * launcher code itself is never sent: the channel name is a hash of it, and every message is signed with it.
 */
class LaunchWords(private val code: String) {
    val topic = "dsgem/" + hex(MessageDigest.getInstance("SHA-256").digest("topic:$code".toByteArray())).take(24)
    val okTopic = "$topic/ok"

    sealed interface Ask {
        /** A genuine request; [id] is the same when the page repeats it or sends it over both relays. [live] = skip the menu, open Live. */
        class Go(val id: String, val live: Boolean) : Ask
        class WrongTime(val offBySec: Long) : Ask
        data object NotOurs : Ask
    }

    fun request(nowSec: Long, id: String, live: Boolean = false) = "${if (live) "live" else "go"}.$nowSec.$id".let { "$it.${sign(it)}" }
    fun ok(id: String) = "ok.$id".let { "$it.${sign(it)}" }

    fun read(text: String, nowSec: Long): Ask {
        val p = text.split(".")
        if (p.size != 4 || p[0] !in listOf("go", "live") || p[2].length !in 8..40) return Ask.NotOurs
        val t = p[1].toLongOrNull() ?: return Ask.NotOurs
        if (!MessageDigest.isEqual(sign("${p[0]}.${p[1]}.${p[2]}").toByteArray(), p[3].toByteArray())) return Ask.NotOurs
        val off = nowSec - t
        return if (off in -MAX_AGE..MAX_AGE) Ask.Go(p[2], live = p[0] == "live") else Ask.WrongTime(off)
    }

    private fun sign(s: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
        return hex(mac.doFinal(s.toByteArray())).take(32)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    companion object { const val MAX_AGE = 180L }
}
