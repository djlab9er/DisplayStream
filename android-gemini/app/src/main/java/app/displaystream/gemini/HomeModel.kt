package app.displaystream.gemini

/**
 * What the lens and the phone show for Google Home, worked out from a device list (or a failure).
 * Pure Kotlin, no Android or SDK types, so it's unit-tested on the JVM.
 */

/** A light or plug. [isOn] is null when the state couldn't be read. */
data class HomeDevice(
    val id: String, val name: String, val room: String?, val isOn: Boolean?, val online: Boolean,
    /** Brightness 1–100 %, or null if unknown / not dimmable. */
    val level: Int? = null,
    val dimmable: Boolean = false,
    /** Can show colours (red, blue…). */
    val colors: Boolean = false,
    /** Can do warm/cool white (colour temperature, or colours). */
    val whites: Boolean = false,
    /** A smart plug (on/off socket) rather than a light. */
    val plug: Boolean = false,
)

/** The room name a device is grouped under ([OTHER_ROOM] if none). */
fun roomOf(d: HomeDevice): String = d.room?.takeIf { it.isNotBlank() } ?: OTHER_ROOM

/**
 * Room On/Off switches lights, and plugs too (the user's plugs mostly power lamps), except plugs with "fan" in the name.
 */
fun inRoomSwitch(d: HomeDevice): Boolean = !d.plug || !d.name.contains("fan", ignoreCase = true)

/** Devices that room On ([on] = true) or Off would switch: online, in [room], counted by [inRoomSwitch], not already in that state. */
fun roomTargets(devices: List<HomeDevice>, room: String, on: Boolean): List<HomeDevice> =
    devices.filter { roomOf(it) == room && it.online && inRoomSwitch(it) && it.isOn != on }

/** What a scene does to one light: turn it on with an optional colour and brightness. */
data class LightSetting(val color: LightColor? = null, val pct: Int? = null)

/**
 * A scene saved in the app (Google Home doesn't expose its own scenes or light groups to apps).
 * Devices named in [set] are set; devices matching [keep] are left as they are; every other light and plug turns off.
 * Names match case-insensitively, ignoring spaces at the ends.
 */
data class Scene(val name: String, val set: Map<String, LightSetting>, val keep: (HomeDevice) -> Boolean = { false })

/** The scenes on the lens and phone. Added on request (no editor yet). */
val SCENES = listOf(
    // Bedtime (Dec 17): everything off except the fan (left as is) and the nightstand lamp, red at 10 %.
    Scene("Bedtime", set = mapOf("Nightstand lamp" to LightSetting(LightColor.RED, 10)),
        keep = { it.name.contains("fan", ignoreCase = true) }),
)

sealed interface SceneStep {
    val device: HomeDevice
    data class Off(override val device: HomeDevice) : SceneStep
    data class Set(override val device: HomeDevice, val setting: LightSetting) : SceneStep
}

/** What running [scene] would do now: offline devices are skipped, devices already off aren't switched again. */
fun scenePlan(scene: Scene, devices: List<HomeDevice>): List<SceneStep> {
    val wanted = scene.set.mapKeys { it.key.trim().lowercase() }
    return devices.filter { it.online }.mapNotNull { d ->
        val s = wanted[d.name.trim().lowercase()]
        when {
            s != null -> SceneStep.Set(d, s)
            scene.keep(d) -> null
            d.isOn == false -> null
            else -> SceneStep.Off(d)
        }
    }
}

/** Scene names in [SCENES] whose lights are missing, for the log (e.g. a renamed lamp). */
fun missingSceneLights(scene: Scene, devices: List<HomeDevice>): List<String> =
    scene.set.keys.filter { n -> devices.none { it.name.trim().equals(n.trim(), ignoreCase = true) } }

/** Whether a room gets On/Off buttons at all. */
fun roomHasSwitch(devices: List<HomeDevice>, room: String): Boolean =
    devices.any { roomOf(it) == room && it.online && inRoomSwitch(it) }

/** The colour presets on a light's screen. [mireds] for whites; [hue]/[sat] (0–254) and [x]/[y] (CIE 0–1) for colours. */
enum class LightColor(val label: String, val mireds: Int? = null, val hue: Int = 0, val sat: Int = 0, val x: Double, val y: Double) {
    WARM("Warm", mireds = 370, x = 0.4599, y = 0.4106),
    COOL("Cool", mireds = 154, x = 0.3127, y = 0.3290),
    RED("Red", hue = 0, sat = 254, x = 0.675, y = 0.322),
    ORANGE("Orange", hue = 21, sat = 254, x = 0.58, y = 0.39),
    YELLOW("Yellow", hue = 42, sat = 254, x = 0.48, y = 0.47),
    GREEN("Green", hue = 85, sat = 254, x = 0.17, y = 0.70),
    BLUE("Blue", hue = 169, sat = 254, x = 0.15, y = 0.06),
    PURPLE("Purple", hue = 198, sat = 254, x = 0.27, y = 0.11);

    val isWhite get() = mireds != null
}

/** Brightness presets on a light's screen. */
val BRIGHTNESS_PRESETS = listOf(10, 25, 50, 75, 100)

/** Matter level (1–254) to percent (1–100). */
fun levelToPercent(level: Int): Int = ((level.coerceIn(1, 254) * 100 + 127) / 254).coerceIn(1, 100)

/** Percent (1–100) to Matter level (1–254). */
fun percentToLevel(pct: Int): Int = ((pct.coerceIn(1, 100) * 254 + 50) / 100).coerceIn(1, 254)

/** Which presets a light offers. */
fun colorsFor(d: HomeDevice): List<LightColor> = LightColor.entries.filter { if (it.isWhite) d.whites || d.colors else d.colors }


sealed interface HomeState {
    object Loading : HomeState
    object NotConnected : HomeState
    data class Failed(val reason: String) : HomeState
    data class Loaded(val devices: List<HomeDevice>) : HomeState
}

/** [room] is the device's Google Home room, or "Other". Rows come grouped by room (rooms A–Z, "Other" last). */
data class Row(
    val id: String, val label: String, val status: String, val canTurnOff: Boolean, val canTurnOn: Boolean, val room: String = OTHER_ROOM,
    /** Opens its own screen (brightness/colours) instead of switching on a tap. */
    val hasControls: Boolean = false,
)

const val OTHER_ROOM = "Other"

data class HomeView(
    val title: String,
    val rows: List<Row>,
    val page: Int,
    val pageCount: Int,
    val showTurnAllOff: Boolean,
    val showRetry: Boolean,
)

/** Rows per lens page. */
const val PAGE_SIZE = 4

/** Needs a look: on, unknown, or offline (we can't promise an offline device is off). */
private fun HomeDevice.needsAttention() = isOn != false || !online

fun homeView(state: HomeState, showAll: Boolean, page: Int = 0): HomeView {
    fun message(title: String, retry: Boolean = false) = HomeView(title, emptyList(), 0, 1, showTurnAllOff = false, showRetry = retry)
    val devices = when (state) {
        HomeState.Loading -> return message("Checking…")
        HomeState.NotConnected -> return message("Open the phone app to connect Google Home")
        is HomeState.Failed -> return message("Couldn't reach Google Home", retry = true)
        is HomeState.Loaded -> state.devices
    }
    if (devices.isEmpty()) return message("No lights or plugs found", retry = true)

    val attention = devices.filter { it.needsAttention() }
    val listed = if (showAll) devices else attention
    val title = when {
        showAll -> "HOME — all devices"
        attention.isEmpty() -> "All off ✓"
        else -> {
            // Offline devices are counted separately: they may or may not be on.
            val on = attention.count { it.online }
            val offline = attention.size - on
            when {
                offline == 0 -> if (on == 1) "HOME — 1 thing on" else "HOME — $on things on"
                on == 0 -> "HOME — $offline offline"
                else -> "HOME — $on on, $offline offline"
            }
        }
    }

    // Grouped like the Google Home app: rooms A–Z, devices without a room last, names A–Z within a room.
    val grouped = listed.sortedWith(compareBy({ it.room.isNullOrBlank() }, { it.room?.lowercase() ?: "" }, { it.name.lowercase() }))
    val rows = grouped.map { d ->
        val label = d.name
        val status = when {
            !d.online -> "offline"
            d.isOn == null -> "?"
            d.isOn -> if (d.level != null && d.dimmable) "On · ${d.level}%" else "On"
            else -> "Off"
        }
        Row(d.id, label, status, canTurnOff = d.online && d.isOn != false, canTurnOn = d.online && d.isOn != true,
            room = d.room?.takeIf { it.isNotBlank() } ?: OTHER_ROOM,
            hasControls = d.online && (d.dimmable || d.colors || d.whites))
    }

    val pageCount = maxOf(1, (rows.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val p = ((page % pageCount) + pageCount) % pageCount
    return HomeView(
        title = title,
        rows = rows.drop(p * PAGE_SIZE).take(PAGE_SIZE),
        page = p,
        pageCount = pageCount,
        showTurnAllOff = attention.any { it.online },
        showRetry = false,
    )
}
