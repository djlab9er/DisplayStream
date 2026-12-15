package app.displaystream.gemini

/**
 * What the lens and the phone show for Google Home, worked out from a device list (or a failure).
 * Pure Kotlin, no Android or SDK types, so it's unit-tested on the JVM.
 */

/** A light or plug. [isOn] is null when the state couldn't be read. */
data class HomeDevice(val id: String, val name: String, val room: String?, val isOn: Boolean?, val online: Boolean)

sealed interface HomeState {
    object Loading : HomeState
    object NotConnected : HomeState
    data class Failed(val reason: String) : HomeState
    data class Loaded(val devices: List<HomeDevice>) : HomeState
}

/** [room] is the device's Google Home room, or "Other". Rows come grouped by room (rooms A–Z, "Other" last). */
data class Row(val id: String, val label: String, val status: String, val canTurnOff: Boolean, val canTurnOn: Boolean, val room: String = OTHER_ROOM)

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
            d.isOn -> "On"
            else -> "Off"
        }
        Row(d.id, label, status, canTurnOff = d.online && d.isOn != false, canTurnOn = d.online && d.isOn != true,
            room = d.room?.takeIf { it.isNotBlank() } ?: OTHER_ROOM)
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
