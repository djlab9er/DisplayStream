package app.displaystream.gemini

/**
 * Works out which lights and plugs a spoken order means. Pure Kotlin, unit-tested; [HomeTools] runs the result.
 * Names come from speech recognition via Gemini, so small differences ("bedboard light", "night stand lamp") must match.
 */
data class HomeOrder(
    /** Device names as said. */
    val names: List<String> = emptyList(),
    /** Rooms as said: their lights and lamp plugs, not fans (like room On/Off on the lens). */
    val rooms: List<String> = emptyList(),
    /** Every light and lamp plug in the home, not fans. */
    val allLights: Boolean = false,
    /** Everything, fans too (like "Turn all off" on the lens). */
    val everything: Boolean = false,
    val on: Boolean? = null,
    val pct: Int? = null,
    val color: LightColor? = null,
)

data class HomeOrderPlan(
    /** Devices to send commands to. */
    val act: List<HomeDevice>,
    val already: List<String> = emptyList(),
    val offline: List<String> = emptyList(),
    /** Can't do that (e.g. a colour on a plug). */
    val cannot: List<String> = emptyList(),
    /** Said, but matches nothing, or more than one thing. */
    val unknown: List<String> = emptyList(),
)

private val SMALL_WORDS = setOf("the", "my", "a", "in", "on", "of")
private val GENERIC = setOf("lamp", "plug", "lamps", "plugs")

private fun nameWords(s: String): List<String> =
    s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in SMALL_WORDS }

private fun compact(s: String) = nameWords(s).joinToString("")

/** "light" and "lamp" are used for the same things in speech. */
private fun loose(s: String) = nameWords(s).map { if (it == "light" || it == "lights") "lamp" else it }

/** The devices [said] could mean: one = found, none or several = not clear. */
fun matchDevices(said: String, devices: List<HomeDevice>): List<HomeDevice> {
    val c = compact(said)
    if (c.isEmpty()) return emptyList()
    devices.filter { compact(it.name) == c }.let { if (it.isNotEmpty()) return it.take(1) }
    val w = loose(said)
    if (w.all { it in GENERIC }) return emptyList() // just "the light": could be any of them
    devices.filter { loose(it.name).joinToString("") == w.joinToString("") }.let { if (it.size == 1) return it }
    val some = devices.filter { d -> val n = loose(d.name); n.any { it !in GENERIC } && (n.containsAll(w) || w.containsAll(n)) }
    return some
}

fun matchRoom(said: String, devices: List<HomeDevice>): String? {
    val c = compact(said).removeSuffix("room")
    return devices.map { roomOf(it) }.distinct().firstOrNull { compact(it).removeSuffix("room") == c }
}

fun planOrder(o: HomeOrder, devices: List<HomeDevice>): HomeOrderPlan {
    val unknown = mutableListOf<String>()
    val named = o.names.flatMap { n ->
        val m = matchDevices(n, devices)
        if (m.size == 1) m else {
            unknown += if (m.isEmpty()) n else "$n (could be ${m.joinToString(" or ") { it.name.trim() }})"
            emptyList()
        }
    }
    val grouped = mutableListOf<HomeDevice>()
    o.rooms.forEach { r ->
        val room = matchRoom(r, devices)
        if (room == null) unknown += "room $r" else grouped += devices.filter { roomOf(it) == room && inRoomSwitch(it) }
    }
    if (o.allLights) grouped += devices.filter { inRoomSwitch(it) }
    if (o.everything) grouped += devices

    val setting = o.on != false && (o.pct != null || o.color != null)
    fun able(d: HomeDevice) = !setting ||
        ((o.pct == null || d.dimmable) && (o.color == null || o.color in colorsFor(d)))

    // Dimming or colouring a group: only what can do it, and only what's already on (unless nothing is).
    var group = grouped.distinctBy { it.id }.filter { it.online }
    if (setting) {
        group = group.filter { able(it) }
        group.filter { it.isOn == true }.let { if (it.isNotEmpty()) group = it }
    }
    val direct = named.distinctBy { it.id }
    // Offline devices of a room or the whole home count too, unless they were last seen the way the wearer wants them:
    // otherwise "turn everything off" would sound complete while an unreachable lamp may still be on.
    val groupOffline = grouped.filter { !it.online && (if (setting) able(it) else it.isOn != (o.on ?: true)) }
    val offline = (direct.filter { !it.online } + groupOffline).distinctBy { it.id }.map { it.name.trim() }
    val online = direct.filter { it.online }
    val cannot = online.filter { !able(it) }.map { it.name.trim() }
    val all = (online.filter { able(it) } + group).distinctBy { it.id }
    val already = if (setting) emptyList() else all.filter { it.isOn == (o.on ?: true) }
    return HomeOrderPlan(all - already.toSet(), already.map { it.name.trim() }, offline, cannot, unknown)
}
