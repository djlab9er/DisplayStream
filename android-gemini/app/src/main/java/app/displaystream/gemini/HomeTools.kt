package app.displaystream.gemini

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** The home controls Gemini can use during a live conversation: list, switch/dim/colour, and saved scenes. */
object HomeTools {
    private val lock = Mutex()

    private fun prop(type: String, about: String) = JSONObject().put("type", type).put("description", about)
    private fun names(about: String) = JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", about)

    /** Tool descriptions sent to Gemini when the conversation starts. */
    fun declarations(): List<JSONObject> = listOf(
        JSONObject().put("type", "function").put("name", "list_home_devices")
            .put("description", "Lists the wearer's lights and smart plugs with room, on/off state, brightness and what each can do. " +
                "Use it for questions about what is on, or when unsure which device is meant.")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
        JSONObject().put("type", "function").put("name", "control_home_devices")
            .put("description", "Turns the wearer's lights and smart plugs on or off, or sets brightness or colour. " +
                "Only call this when the wearer clearly asks for it. Choose targets with device_names, rooms, all_lights or everything.")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                .put("device_names", names("Names of single devices, e.g. den lamp, bedroom fan"))
                .put("rooms", names("Whole rooms, e.g. Bedroom. Switches the lights there, not fans"))
                .put("all_lights", prop("boolean", "Every light in the home, not fans"))
                .put("everything", prop("boolean", "Every light, plug and fan. Only if the wearer says everything"))
                .put("on", prop("boolean", "true = turn on, false = turn off. Leave out when only setting brightness or colour"))
                .put("brightness", prop("integer", "1 to 100 percent"))
                .put("color", JSONObject().put("type", "string").put("enum", JSONArray(LightColor.entries.map { it.label.lowercase() }))
                    .put("description", "Light colour; warm and cool are whites")))),
        JSONObject().put("type", "function").put("name", "run_home_scene")
            .put("description", "Runs a scene the wearer saved, when they ask for it by name.")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                .put("name", JSONObject().put("type", "string").put("enum", JSONArray(SCENES.map { it.name }))))
                .put("required", JSONArray().put("name"))),
    )

    /** Runs one call. Always returns something Gemini can explain; [Pair.first] is true for an error. */
    suspend fun run(name: String, args: JSONObject): Pair<Boolean, JSONObject> = lock.withLock {
        fun fail(why: String) = true to JSONObject().put("error", why)
        try {
            HomeWake.hold() // Google Home only answers while the phone is awake and unlocked
            if (!HomeControl.isConnected()) return@withLock fail("Google Home isn't connected. The wearer can connect it in the Gemini Glasses phone app.")
            when (name) {
                "list_home_devices" -> false to JSONObject().put("devices", JSONArray(HomeControl.devices().map { describe(it) }))
                "control_home_devices" -> control(args)
                "run_home_scene" -> {
                    val want = args.optString("name")
                    val sc = SCENES.firstOrNull { it.name.equals(want, ignoreCase = true) } ?: return@withLock fail("No scene called $want")
                    val failed = HomeControl.runScene(sc)
                    false to JSONObject().put("scene", sc.name).put("did_not_respond", JSONArray(failed))
                }
                else -> fail("Unknown function $name")
            }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) fail(unreachable()) else throw e
        } catch (e: Exception) {
            HomeControl.log("Home: voice order failed: ${e.message}")
            fail(unreachable())
        }
    }

    private fun unreachable() = if (HomeWake.locked()) "The phone is locked, so Google Home didn't answer. Unlock it and try again." else "Google Home didn't answer."

    private fun describe(d: HomeDevice) = JSONObject().put("name", d.name.trim()).put("room", roomOf(d))
        .put("state", if (!d.online) "offline" else when (d.isOn) { true -> "on"; false -> "off"; null -> "unknown" })
        .apply {
            if (d.level != null && d.isOn == true) put("brightness", d.level)
            put("can_dim", d.dimmable); put("can_change_color", d.colors)
        }

    private fun JSONObject.strings(key: String): List<String> {
        val a = optJSONArray(key) ?: return optString(key).takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    private suspend fun control(args: JSONObject): Pair<Boolean, JSONObject> {
        val order = HomeOrder(
            names = args.strings("device_names"), rooms = args.strings("rooms"),
            allLights = args.optBoolean("all_lights"), everything = args.optBoolean("everything"),
            on = if (args.has("on") && !args.isNull("on")) args.optBoolean("on") else null,
            pct = if (args.has("brightness") && !args.isNull("brightness")) args.optInt("brightness", 50).coerceIn(0, 100) else null,
            color = LightColor.entries.firstOrNull { it.label.equals(args.optString("color"), ignoreCase = true) },
        ).let { if (it.pct == 0) it.copy(on = false, pct = null) else it }
        if (order.on == null && order.pct == null && order.color == null)
            return true to JSONObject().put("error", "Say what to do: on, brightness or color.")
        val devices = HomeControl.devices()
        val plan = planOrder(order, devices)
        val results = coroutineScope { plan.act.map { d -> async { d.name.trim() to apply(d, order) } }.awaitAll() }
        val out = JSONObject()
            .put("done", JSONArray(results.filter { it.second }.map { it.first }))
            .put("did_not_respond", JSONArray(results.filter { !it.second }.map { it.first }))
        if (plan.already.isNotEmpty()) out.put("already_that_way", JSONArray(plan.already))
        if (plan.offline.isNotEmpty()) out.put("offline_so_not_changed", JSONArray(plan.offline))
        if (plan.cannot.isNotEmpty()) out.put("cannot_do_that", JSONArray(plan.cannot))
        if (plan.unknown.isNotEmpty() || (plan.act.isEmpty() && plan.already.isEmpty() && plan.offline.isEmpty() && plan.cannot.isEmpty())) {
            out.put("not_found", JSONArray(plan.unknown)).put("available_devices", JSONArray(devices.map { "${it.name.trim()} (${roomOf(it)})" }))
        }
        return (results.none { it.second } && plan.already.isEmpty()) to out
    }

    private suspend fun apply(d: HomeDevice, o: HomeOrder): Boolean {
        if (o.on == false) return HomeControl.setOn(d.id, false)
        if (o.pct == null && o.color == null) return HomeControl.setOn(d.id, true)
        var ok = true
        o.color?.let { ok = HomeControl.setColor(d.id, it) }
        o.pct?.let { ok = HomeControl.setLevel(d.id, it) && ok }
        return ok
    }
}
