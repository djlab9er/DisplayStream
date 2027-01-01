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

    @Test fun questionsAboutWhatTheWearerSees() {
        for (q in listOf("What am I looking at?", "Hey, what am I looking at right now?", "What does this say?", "Okay and what does that sign say?",
            "What do you see?", "Can you read this for me?", "Take a look at this", "Look at this.", "What's this?", "What kind of plant is this?",
            "I'm at the store. What does this label say?", "What’s in front of me?",
            "Can you translate this?", "Translate this sign into English, please.", "Could you translate the menu for me?"))
            assertTrue(q, LiveWords.asksToLook(q))
    }

    @Test fun ordinaryTalkDoesNotStartTheCamera() {
        for (q in listOf("Does this look sturdy to you?", "What do you think is gonna be made from this?", "What did he say?", "I want to look at this movie tonight",
            "Turn off the lights", "What are some ideas for a Christmas present?", "What does the Bible say about this?", "Don't look at this",
            "What is this song about?", "Can you provide me a link for that?", "I don't know what I'm looking at in my life", "Run bedtime",
            "Translate that to Spanish", "How do you translate this word into French?", "Translate good morning to Japanese"))
            assertFalse(q, LiveWords.asksToLook(q))
    }

    @Test fun readingNeedsASharperPhoto() {
        assertTrue(LiveWords.needsSharpText("What does this say?"))
        assertTrue(LiveWords.needsSharpText("How about this? What does the text on the phone screen say?"))
        assertTrue(LiveWords.needsSharpText("Can you translate this?"))
        assertFalse(LiveWords.needsSharpText("What am I looking at?"))
        assertFalse(LiveWords.needsSharpText("What color is this?"))
    }
}
