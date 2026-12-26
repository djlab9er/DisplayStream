package app.displaystream.gemini

import org.junit.Assert.assertTrue
import org.junit.Test

class RetroFloorTest {
    @Test fun orbsComeCloser() {
        val a = RetroFloor.orbs(0f).last() // the nearest one
        val b = RetroFloor.orbs(0.5f).last()
        assertTrue(b.r > a.r)
        assertTrue(b.shadowY > a.shadowY)
    }

    @Test fun onlyTheFloorIsPainted() {
        val px = IntArray(RetroFloor.W * RetroFloor.H)
        RetroFloor.paint(px, 3.3f)
        assertTrue(px.take(RetroFloor.W * RetroFloor.HORIZON).all { it == 0 })
        assertTrue(px.drop(RetroFloor.W * RetroFloor.HORIZON).all { it ushr 24 == 255 })
    }
}
