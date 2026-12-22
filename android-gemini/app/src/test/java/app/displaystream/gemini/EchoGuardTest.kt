package app.displaystream.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoGuardTest {
    @Test fun micAlwaysPassesWhileGeminiIsQuiet() {
        val g = EchoGuard()
        repeat(20) { assertTrue(g.pass(5, false)) }
        assertTrue(g.pass(3000, false))
    }

    @Test fun loudEchoIsBlockedButTalkingOverItPasses() {
        val g = EchoGuard()
        repeat(50) { assertFalse(g.pass(500 + (it % 3) * 60, true)) }
        assertTrue(g.pass(1600, true))
        assertTrue("short dips between words still pass", g.pass(300, true))
    }

    @Test fun normalSpeechPassesWhenTheGlassesCancelEcho() {
        val g = EchoGuard()
        repeat(30) { assertFalse(g.pass(30, true)) }
        assertTrue(g.pass(320, true))
    }

    @Test fun blocksAgainAfterTheWearerStops() {
        val g = EchoGuard()
        repeat(12) { g.pass(400, true) }
        assertTrue(g.pass(2000, true))
        repeat(8) { g.pass(400, true) }
        assertFalse(g.pass(400, true))
    }

    @Test fun chunkerKeepsEveryByteInOrder() {
        val out = mutableListOf<ByteArray>()
        val c = Chunker(10)
        val data = ByteArray(47) { it.toByte() }
        c.add(data.copyOfRange(0, 3)) { out += it }
        c.add(data.copyOfRange(3, 40)) { out += it }
        c.add(data.copyOfRange(40, 47)) { out += it }
        assertEquals(4, out.size)
        assertEquals(data.take(40), out.flatMap { it.toList() })
    }

    @Test fun rmsOfConstantSignal() {
        val v = (-1000).toShort().toInt()
        val pcm = ByteArray(200) { if (it % 2 == 0) (v and 0xFF).toByte() else (v shr 8).toByte() }
        assertEquals(1000, rmsOf(pcm))
    }
}
