package app.displaystream.gemini

import org.junit.Assert.*
import org.junit.Test

class MqttTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun packetsMatchTheStandard() {
        assertEquals("100e00044d5154540402005a00026162", hex(Mqtt.connect("ab", 90)))
        assertEquals("8206000100017400", hex(Mqtt.subscribe("t")))
        assertEquals("30050001746869", hex(Mqtt.publish("t", "hi")))
        assertEquals("c000", hex(Mqtt.ping()))
    }

    @Test fun readerHandlesSplitAndJoinedPackets() {
        val long = "x".repeat(300)
        val all = byteArrayOf(0x20, 2, 0, 0) + Mqtt.publish("a/b", long) + Mqtt.publish("a/b", "z")
        val r = Mqtt.Reader()
        val got = all.toList().chunked(7).flatMap { r.feed(it.toByteArray()) }
        assertEquals(listOf(Mqtt.CONNACK, Mqtt.PUBLISH, Mqtt.PUBLISH), got.map { it.type })
        assertEquals("a/b" to long, Mqtt.message(got[1]))
        assertEquals("a/b" to "z", Mqtt.message(got[2]))
        assertEquals(3, Mqtt.Reader().feed(all).size)
    }

    @Test fun onlyFreshRequestsSignedWithTheCodeCount() {
        val w = LaunchWords("ABCD2345")
        val ask = w.request(1000, "abcdefgh12")
        assertEquals("abcdefgh12", (w.read(ask, 1060) as LaunchWords.Ask.Go).id)
        assertFalse((w.read(ask, 1000) as LaunchWords.Ask.Go).live)
        val live = w.request(1000, "abcdefgh12", live = true)
        assertTrue((w.read(live, 1000) as LaunchWords.Ask.Go).live)
        assertEquals(LaunchWords.Ask.NotOurs, w.read(live.replace("live", "go"), 1000)) // can't be turned into the other
        assertTrue(w.read(ask, 1000 + 181) is LaunchWords.Ask.WrongTime)
        assertTrue(w.read(ask, 1000 - 181) is LaunchWords.Ask.WrongTime)
        assertEquals(LaunchWords.Ask.NotOurs, LaunchWords("ABCD2346").read(ask, 1000))
        assertEquals(LaunchWords.Ask.NotOurs, w.read(ask.replace("go.1000", "go.1001"), 1000))
        assertEquals(LaunchWords.Ask.NotOurs, w.read(w.ok("abcdefgh12"), 1000))
        assertEquals(LaunchWords.Ask.NotOurs, w.read("launch", 1000))
        assertFalse(w.topic.contains("ABCD2345", ignoreCase = true) || ask.contains("ABCD2345", ignoreCase = true))
    }
}
