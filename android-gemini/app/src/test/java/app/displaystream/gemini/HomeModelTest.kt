package app.displaystream.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeModelTest {
    private fun dev(name: String, on: Boolean?, room: String? = null, online: Boolean = true) =
        HomeDevice(id = "$name/$room", name = name, room = room, isOn = on, online = online)

    @Test fun loadedWithTwoOn_listsOnlyThoseTwo() {
        val v = homeView(HomeState.Loaded(listOf(dev("Couch lamp", true), dev("bedroom fan", true), dev("Den Lamp", false))), showAll = false)
        assertEquals("HOME — 2 things on", v.title)
        assertEquals(listOf("bedroom fan", "Couch lamp"), v.rows.map { it.label })
        assertTrue(v.rows.all { it.status == "On" && it.canTurnOff })
        assertTrue(v.showTurnAllOff)
    }

    @Test fun oneOn_usesSingular() {
        val v = homeView(HomeState.Loaded(listOf(dev("Couch lamp", true), dev("Den Lamp", false))), showAll = false)
        assertEquals("HOME — 1 thing on", v.title)
    }

    @Test fun allOff_saysAllOff() {
        val v = homeView(HomeState.Loaded(listOf(dev("Couch lamp", false), dev("Den Lamp", false))), showAll = false)
        assertEquals("All off ✓", v.title)
        assertTrue(v.rows.isEmpty())
        assertFalse(v.showTurnAllOff)
    }

    @Test fun failed_neverSaysAllOff() {
        val v = homeView(HomeState.Failed("timeout"), showAll = false)
        assertEquals("Couldn't reach Google Home", v.title)
        assertTrue(v.showRetry)
        assertNotEquals("All off ✓", v.title)
    }

    @Test fun notConnected_pointsToPhone() {
        assertEquals("Open the phone app to connect Google Home", homeView(HomeState.NotConnected, showAll = false).title)
    }

    @Test fun loading_saysChecking() {
        assertEquals("Checking…", homeView(HomeState.Loading, showAll = false).title)
    }

    @Test fun emptyHome_isNotAllOff() {
        val v = homeView(HomeState.Loaded(emptyList()), showAll = false)
        assertEquals("No lights or plugs found", v.title)
    }

    @Test fun offlineDevice_isListedNotAssumedOff() {
        val v = homeView(HomeState.Loaded(listOf(dev("Den Lamp", false, online = false), dev("Couch lamp", false))), showAll = false)
        assertEquals(listOf("Den Lamp"), v.rows.map { it.label })
        assertEquals("offline", v.rows[0].status)
        assertEquals("HOME — 1 offline", v.title)
    }

    @Test fun onAndOffline_countedSeparately() {
        val v = homeView(HomeState.Loaded(listOf(dev("Couch lamp", true), dev("table lamp", true), dev("lamp", false, online = false))), showAll = false)
        assertEquals("HOME — 2 on, 1 offline", v.title)
        assertEquals(3, v.rows.size)
    }

    @Test fun unknownState_isListed() {
        val v = homeView(HomeState.Loaded(listOf(dev("lamp", null), dev("Couch lamp", false))), showAll = false)
        assertEquals(listOf("lamp"), v.rows.map { it.label })
        assertEquals("?", v.rows[0].status)
        assertTrue(v.rows[0].canTurnOff)
        assertNotEquals("All off ✓", v.title)
    }

    @Test fun groupedByRoom_roomsAlphabetical_noRoomLast() {
        val v = homeView(HomeState.Loaded(listOf(
            dev("Couch lamp", true, "Living Room"), dev("lamp", true), dev("bedroom fan", true, "Bedroom"),
            dev("Basement lights", true, "Basement"),
        )), showAll = false)
        assertEquals(listOf("Basement lights", "bedroom fan", "Couch lamp", "lamp"), v.rows.map { it.label })
        assertEquals(listOf("Basement", "Bedroom", "Living Room", "Other"), v.rows.map { it.room })
    }

    @Test fun duplicateNames_groupedUnderTheirRooms() {
        val v = homeView(HomeState.Loaded(listOf(dev("lamp", true, "Den"), dev("lamp", true, "Bedroom"))), showAll = false)
        assertEquals(listOf("lamp", "lamp"), v.rows.map { it.label })
        assertEquals(listOf("Bedroom", "Den"), v.rows.map { it.room })
    }

    @Test fun showAll_listsEverythingWithState() {
        val v = homeView(HomeState.Loaded(listOf(dev("Couch lamp", true), dev("Den Lamp", false))), showAll = true)
        assertEquals("HOME — all devices", v.title)
        assertEquals(listOf("Couch lamp", "Den Lamp"), v.rows.map { it.label })
        assertEquals(listOf("On", "Off"), v.rows.map { it.status })
        assertTrue(v.rows[1].canTurnOn)
        assertFalse(v.rows[1].canTurnOff)
        assertTrue(v.showTurnAllOff)
    }

    @Test fun paging() {
        val devices = (1..6).map { dev("Light $it", true) }
        val p0 = homeView(HomeState.Loaded(devices), showAll = false, page = 0)
        assertEquals(4, p0.rows.size)
        assertEquals(2, p0.pageCount)
        val p1 = homeView(HomeState.Loaded(devices), showAll = false, page = 1)
        assertEquals(listOf("Light 5", "Light 6"), p1.rows.map { it.label })
        assertEquals(1, p1.page)
        // Past the end wraps back to the first page.
        assertEquals(0, homeView(HomeState.Loaded(devices), showAll = false, page = 2).page)
    }

    @Test fun levelPercent_roundTrips() {
        assertEquals(1, levelToPercent(1))
        assertEquals(100, levelToPercent(254))
        assertEquals(50, levelToPercent(127))
        assertEquals(254, percentToLevel(100))
        assertEquals(25, levelToPercent(percentToLevel(25)))
        assertEquals(percentToLevel(1), percentToLevel(0)) // 0 % is treated as 1 %
    }

    @Test fun dimmableOnLight_showsPercentAndHasControls() {
        val d = HomeDevice("a", "Couch lamp", "Living Room", isOn = true, online = true, level = 75, dimmable = true, colors = true, whites = true)
        val r = homeView(HomeState.Loaded(listOf(d)), showAll = true).rows.single()
        assertEquals("On · 75%", r.status)
        assertTrue(r.hasControls)
    }

    @Test fun plug_hasNoControls() {
        val r = homeView(HomeState.Loaded(listOf(dev("bedroom fan", true, "Bedroom"))), showAll = true).rows.single()
        assertEquals("On", r.status)
        assertFalse(r.hasControls)
    }

    @Test fun offlineColorLight_hasNoControls() {
        val d = HomeDevice("a", "lamp", null, isOn = false, online = false, colors = true)
        assertFalse(homeView(HomeState.Loaded(listOf(d)), showAll = true).rows.single().hasControls)
    }

    @Test fun colorsFor_whitesOnlyLight() {
        val d = HomeDevice("a", "x", null, true, true, whites = true)
        assertEquals(listOf(LightColor.WARM, LightColor.COOL), colorsFor(d))
        assertEquals(8, colorsFor(d.copy(colors = true)).size)
        assertTrue(colorsFor(d.copy(whites = false)).isEmpty())
    }

    @Test fun dragToPercent_usesBiggerAxisAndClamps() {
        assertEquals(60, dragToPercent(50, sumDx = 40f, sumDy = 3f))     // pixel-like units: 0.25 % each
        assertEquals(70, dragToPercent(50, sumDx = 0.2f, sumDy = 0.05f)) // normalised units: 100 % per unit
        assertEquals(60, dragToPercent(50, sumDx = 1f, sumDy = -40f))    // up (negative y) = brighter
        assertEquals(100, dragToPercent(90, sumDx = 400f, sumDy = 0f))
        assertEquals(1, dragToPercent(10, sumDx = -400f, sumDy = 0f))
    }
}
