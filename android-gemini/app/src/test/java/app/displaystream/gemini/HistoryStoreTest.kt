package app.displaystream.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HistoryStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun recorder(s: HistoryStore, id: Long) = TalkRecorder(Talk(id, "Live")) { i, j -> s.save(i, j) }

    @Test fun aConversationIsKeptInOrder() {
        val s = HistoryStore(tmp.root)
        val r = recorder(s, 1)
        r.heard("Give me an omelette recipe.")
        r.said("x", "Whisk", false); r.said("x", "Whisk two eggs.", false); r.said("x", "Whisk two eggs.", true)
        r.heard("Send that to my phone")
        r.note("Sent to your phone: \"Easy\" Omelette")
        r.said("y", "Sent", false) // cut off: no end of the line ever comes
        r.end()
        val t = s.all().single()
        assertEquals(listOf("you", "gemini", "you", "note", "gemini"), t.turns.map { it.who })
        assertEquals("Whisk two eggs.", t.turns[1].text)
        assertEquals("Sent to your phone: \"Easy\" Omelette", t.turns[3].text)
        assertEquals("Sent", t.turns[4].text)
        assertEquals("Give me an omelette recipe.", t.title)
    }

    @Test fun lateWordsStayWithTheirOwnLine() {
        val s = HistoryStore(tmp.root)
        val r = recorder(s, 1)
        r.heard("One"); r.said("a", "Sure", false); r.heard("Two"); r.said("a", "Sure thing", true); r.said("b", "Sure thing again", true)
        assertEquals(listOf("One", "Sure thing", "Two", "Sure thing again"), s.all().single().turns.map { it.text })
    }

    @Test fun nothingSaidIsNotKept() {
        val s = HistoryStore(tmp.root)
        recorder(s, 1).apply { note("Took a photo"); end() }
        assertEquals(0, s.count())
    }

    @Test fun searchNeedsEveryWordAnywhere() {
        val t = Talk(1, "Live", mutableListOf(Turn("you", "Best paring knife?"), Turn("gemini", "The Victorinox Swiss Classic.")))
        assertTrue(t.matches("")); assertTrue(t.matches("KNIFE victor")); assertTrue(t.matches("live"))
        assertFalse(t.matches("knife fork"))
    }

    @Test fun previewSkipsFillers() {
        val t = Talk(1, "Live", mutableListOf(Turn("you", "Can you read this?"), Turn("gemini", "Hmm... let's see..."), Turn("gemini", "It says hello.")))
        assertEquals("It says hello.", t.preview)
        assertEquals(null, Talk(1, "Look", mutableListOf(Turn("gemini", "STOVE\n• A pan"))).preview)
    }

    @Test fun newestFirstAndOldestDropped() {
        val s = HistoryStore(tmp.root, max = 3)
        for (i in listOf(5L, 900L, 20L, 1000L, 7L)) recorder(s, i).heard("Talk $i")
        assertEquals(listOf(1000L, 900L, 20L), s.all().map { it.id })
        s.delete(900); assertEquals(listOf(1000L, 20L), s.all().map { it.id })
        s.clear(); assertEquals(0, s.count())
    }

    @Test fun aBrokenFileIsSkipped() {
        val s = HistoryStore(tmp.root)
        recorder(s, 2).heard("Fine")
        File(tmp.root, "3.json").writeText("{oops")
        assertEquals(listOf(2L), s.all().map { it.id })
    }
}
