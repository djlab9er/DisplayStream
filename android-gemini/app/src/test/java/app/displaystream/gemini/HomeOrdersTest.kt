package app.displaystream.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeOrdersTest {
    private fun light(name: String, room: String, on: Boolean = true, online: Boolean = true, colors: Boolean = true) =
        HomeDevice(name, name, room, on, online, level = 80, dimmable = true, colors = colors, whites = colors)
    private fun plug(name: String, room: String, on: Boolean = true) = HomeDevice(name, name, room, on, true, plug = true)
    private val home = listOf(
        light("Den Lamp", "Basement"), light("lamp", "Basement", online = false, colors = false),
        plug("bed board light", "Bedroom"), plug("Bed Plug", "Bedroom", on = false), plug("bedroom fan", "Bedroom"),
        light("Nightstand lamp ", "Bedroom"), light("table lamp", "Bedroom", on = false), light("Couch lamp", "Living Room", online = false),
    )
    private fun act(o: HomeOrder) = planOrder(o, home).act.map { it.name.trim() }

    @Test fun namesMatchDespiteSpeechDifferences() {
        fun one(s: String) = matchDevices(s, home).map { it.name.trim() }
        assertEquals(listOf("Den Lamp"), one("the den lamp"))
        assertEquals(listOf("bed board light"), one("Bedboard Light"))
        assertEquals(listOf("Nightstand lamp"), one("night stand light"))
        assertEquals(listOf("Nightstand lamp"), one("nightstand"))
        assertEquals(listOf("bedroom fan"), one("fan"))
        assertEquals(listOf("lamp"), one("lamp"))
        assertTrue("could be any light", one("the light").isEmpty())
        assertTrue(one("garage light").isEmpty())
    }

    @Test fun roomOffLeavesTheFanAlone() {
        assertEquals(listOf("bed board light", "Nightstand lamp"), act(HomeOrder(rooms = listOf("bedroom"), on = false)))
    }

    @Test fun livingRoomMatchesWithOrWithoutRoom() {
        assertEquals("Living Room", matchRoom("living room", home))
        assertEquals("Bedroom", matchRoom("my bedroom", home))
        assertNull(matchRoom("garage", home))
    }

    @Test fun allLightsKeepsTheFanEverythingDoesNot() {
        assertEquals(listOf("Den Lamp", "bed board light", "Nightstand lamp"), act(HomeOrder(allLights = true, on = false)))
        assertTrue("bedroom fan" in act(HomeOrder(everything = true, on = false)))
    }

    @Test fun everythingOffMentionsOfflineLampsThatMayStillBeOn() {
        // From the Dec 22 log: all online devices were off, but an offline lamp was last seen on.
        val devices = listOf(light("Den Lamp", "Basement", on = false), light("Couch lamp", "Living Room", on = true, online = false),
            light("lamp", "Basement", on = false, online = false))
        val p = planOrder(HomeOrder(everything = true, on = false), devices)
        assertTrue(p.act.isEmpty())
        assertEquals(listOf("Den Lamp"), p.already)
        assertEquals(listOf("Couch lamp"), p.offline)
    }

    @Test fun dimmingARoomOnlyTouchesLightsThatAreOn() {
        assertEquals(listOf("Nightstand lamp"), act(HomeOrder(rooms = listOf("Bedroom"), pct = 20)))
    }

    @Test fun saysWhyNothingHappened() {
        val off = planOrder(HomeOrder(names = listOf("table lamp", "couch lamp", "garage"), on = false), home)
        assertTrue(off.act.isEmpty())
        assertEquals(listOf("table lamp"), off.already)
        assertEquals(listOf("Couch lamp"), off.offline)
        assertEquals(listOf("garage"), off.unknown)
        assertEquals(listOf("bedroom fan"), planOrder(HomeOrder(names = listOf("fan"), color = LightColor.RED), home).cannot)
    }

    @Test fun unclearNamesAreNotGuessed() {
        val p = planOrder(HomeOrder(names = listOf("bed"), on = false), home)
        assertTrue(p.act.isEmpty())
        assertTrue(p.unknown.single().startsWith("bed (could be"))
    }
}
