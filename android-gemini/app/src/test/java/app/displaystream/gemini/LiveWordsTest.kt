package app.displaystream.gemini

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWordsTest {
    private val story = "Once upon a time there was a small brown dog named Biscuit. He lived by the sea, and he loved to chase the waves."

    @Test fun geminisOwnWordsAreEcho() {
        assertTrue(LiveWords.isEcho("there was a small brown dog", story))
        assertTrue("one misheard word", LiveWords.isEcho("a small brown dog named basket", story))
        assertTrue(LiveWords.isEcho("Biscuit", story))
        assertTrue(LiveWords.isEcho("", story))
    }

    @Test fun theWearerIsNotEcho() {
        assertFalse(LiveWords.isEcho("make the dog a cat instead", story))
        assertFalse(LiveWords.isEcho("what's the weather", story))
        assertFalse(LiveWords.isEcho("tell me a story", ""))
    }

    @Test fun stopWords() {
        assertTrue(LiveWords.isStop("Stop."))
        assertTrue(LiveWords.isStop("Okay, stop talking please"))
        assertFalse(LiveWords.isStop("stop the story and tell me a joke"))
        assertFalse(LiveWords.isStop("okay"))
    }

    @Test fun interrupting() {
        assertTrue(LiveWords.interrupts("stop", story))
        assertTrue(LiveWords.interrupts("what about cats", story))
        assertFalse("a single stray word", LiveWords.interrupts("mm", story))
        assertFalse(LiveWords.interrupts("he loved to chase", story))
    }
}
