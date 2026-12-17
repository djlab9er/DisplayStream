package app.displaystream.gemini

import android.content.Context
import androidx.activity.ComponentActivity
import com.google.home.ConnectivityState
import com.google.home.DeviceType
import com.google.home.DeviceTypeFactory
import com.google.home.FactoryRegistry
import com.google.home.Home
import com.google.home.HomeClient
import com.google.home.HomeConfig
import com.google.home.PermissionsResultStatus
import com.google.home.PermissionsState
import com.google.home.matter.standard.ColorTemperatureLightDevice
import com.google.home.matter.standard.DimmableLightDevice
import com.google.home.matter.standard.DimmablePlugInUnitDevice
import com.google.home.matter.standard.ExtendedColorLightDevice
import com.google.home.google.ExtendedMediaPlayback
import com.google.home.google.GoogleCameraDevice
import com.google.home.google.GoogleDeviceGroupDevice
import com.google.home.google.GoogleDisplayDevice
import com.google.home.google.GoogleHubDevice
import com.google.home.google.GoogleRoutineDevice
import com.google.home.google.GoogleSceneDevice
import com.google.home.google.GoogleSetTopBoxDevice
import com.google.home.google.GoogleSpeakerGroupDevice
import com.google.home.google.GoogleSpeakerPairDevice
import com.google.home.google.GoogleStreamingBoxDevice
import com.google.home.google.GoogleStreamingStickDevice
import com.google.home.google.GoogleTVDevice
import com.google.home.google.MediaActivityState
import com.google.home.google.Scene
import com.google.home.google.Volume
import com.google.home.matter.standard.ColorControl
import com.google.home.matter.standard.MediaPlayback
import com.google.home.matter.standard.SpeakerDevice
import com.google.home.matter.standard.ColorControlTrait
import com.google.home.matter.standard.LevelControl
import com.google.home.matter.standard.LevelControlTrait
import com.google.home.matter.standard.OnOff
import com.google.home.matter.standard.OnOffLightDevice
import com.google.home.matter.standard.OnOffPluginUnitDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import com.google.home.HomeDevice as SdkDevice

/** What the screens need from Google Home. Lets the model and screens stay free of SDK types. */
interface HomeSource {
    suspend fun isConnected(): Boolean
    suspend fun devices(): List<HomeDevice>
    suspend fun setOn(id: String, on: Boolean): Boolean
}

/**
 * The only code that talks to Google's Home APIs SDK. Lights and plugs, on/off only.
 * Every call is logged so test logs show what happened.
 */
object HomeControl : HomeSource {
    var log: (String) -> Unit = {}

    /** Light and plug types the app asks Google Home for. */
    private val TYPES: List<DeviceTypeFactory<out DeviceType>> = listOf(
        ExtendedColorLightDevice, ColorTemperatureLightDevice, DimmableLightDevice, OnOffLightDevice,
        DimmablePlugInUnitDevice, OnOffPluginUnitDevice,
    )

    /** Extra types registered only so discovery can name them (groups, scenes, TV, speakers…). Not used by Devices yet. */
    private val DISCOVERY_TYPES: List<DeviceTypeFactory<out DeviceType>> = listOf(
        GoogleDeviceGroupDevice, GoogleSceneDevice, GoogleRoutineDevice, GoogleTVDevice, GoogleSpeakerGroupDevice,
        GoogleSpeakerPairDevice, SpeakerDevice, GoogleDisplayDevice, GoogleStreamingStickDevice, GoogleStreamingBoxDevice,
        GoogleSetTopBoxDevice, GoogleHubDevice, GoogleCameraDevice,
    )

    private lateinit var client: HomeClient
    private var appCtx: Context? = null

    /** For the log: was the phone screen on? (Testing whether reads fail when it's off.) */
    private fun screen(): String {
        val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return "?"
        return if (pm.isInteractive) "screen on" else "screen off"
    }
    private val sdkDevices = java.util.concurrent.ConcurrentHashMap<String, SdkDevice>()

    fun init(context: Context) {
        appCtx = context.applicationContext
        val registry = FactoryRegistry(
            traits = listOf(OnOff, LevelControl, ColorControl, Scene, Volume, MediaPlayback, ExtendedMediaPlayback, MediaActivityState),
            types = TYPES + DISCOVERY_TYPES,
        )
        client = Home.getClient(context.applicationContext, HomeConfig(coroutineContext = Dispatchers.IO, factoryRegistry = registry))
    }

    /** Must be called from the activity's onCreate, before it starts, so Google's permission screen can open. */
    fun attach(activity: ComponentActivity) = client.registerActivityResultCallerForPermissions(activity)

    /** Shows Google's "pick your home" screen. Returns null on success, or a short reason. */
    suspend fun requestPermission(): String? {
        // forceLaunch: always show Google's screen, so the user can re-pick their home.
        val r = try { client.requestPermissions(forceLaunch = true) } catch (e: Exception) { log("Home: permission error: ${e.message}"); return e.message ?: "error" }
        log("Home: permission result ${r.status} ${r.errorMessage.orEmpty()}")
        return if (r.status == PermissionsResultStatus.SUCCESS) null else (r.errorMessage ?: r.status.name)
    }

    override suspend fun isConnected(): Boolean = try {
        withTimeout(5_000) { client.hasPermissions().first { it != PermissionsState.PERMISSIONS_STATE_UNINITIALIZED } } == PermissionsState.GRANTED
    } catch (e: TimeoutCancellationException) { log("Home: permission check timed out"); false
    } catch (e: CancellationException) { throw e // the caller moved on; don't report "not connected"
    } catch (e: Exception) { log("Home: permission check failed: ${e.message}"); false }

    /** Reads every light and plug in the first home. Throws on failure or after 10 s. */
    override suspend fun devices(): List<HomeDevice> = try { readAll() } catch (e: Exception) {
        if (e !is CancellationException || e is TimeoutCancellationException) log("Home: read failed (${screen()}): ${e.message}")
        throw e
    }

    private suspend fun readAll(): List<HomeDevice> = withTimeout(10_000) {
        // The SDK's first answer can be empty while it's still connecting; wait for a real one.
        val structure = client.structures().first { it.isNotEmpty() }.first()
        val all = structure.devices().first { it.isNotEmpty() }
        val found = coroutineScope { all.map { d -> async { read(d) } }.awaitAll() }.filterNotNull()
        // Not cleared first: the phone app and the glasses share this map, and a command may be in flight.
        found.forEach { (sdk, dev) -> sdkDevices[dev.id] = sdk }
        log("Home: read ${found.size} lights/plugs of ${all.size} devices; on: ${found.count { it.second.isOn == true }} (${screen()})")
        found.map { it.second }.sortedWith(compareBy({ it.room ?: "" }, { it.name.lowercase() }))
    }

    /** The device's on/off control, or null if it isn't a light or plug. Most specific type first. */
    private suspend fun onOffOf(d: SdkDevice): OnOff? = when {
        d.has(ExtendedColorLightDevice) -> d.type(ExtendedColorLightDevice).first().standardTraits.onOff
        d.has(ColorTemperatureLightDevice) -> d.type(ColorTemperatureLightDevice).first().standardTraits.onOff
        d.has(DimmableLightDevice) -> d.type(DimmableLightDevice).first().standardTraits.onOff
        d.has(OnOffLightDevice) -> d.type(OnOffLightDevice).first().standardTraits.onOff
        d.has(DimmablePlugInUnitDevice) -> d.type(DimmablePlugInUnitDevice).first().standardTraits.onOff
        d.has(OnOffPluginUnitDevice) -> d.type(OnOffPluginUnitDevice).first().standardTraits.onOff
        else -> null
    }

    private fun isLightOrPlug(d: SdkDevice) =
        d.has(ExtendedColorLightDevice) || d.has(ColorTemperatureLightDevice) || d.has(DimmableLightDevice) ||
            d.has(OnOffLightDevice) || d.has(DimmablePlugInUnitDevice) || d.has(OnOffPluginUnitDevice)

    /** A light or plug whose state can't be read is kept with an unknown state ("?"), never dropped, so the lens can't wrongly say "All off". */
    private suspend fun read(d: SdkDevice): Pair<SdkDevice, HomeDevice>? {
        if (!isLightOrPlug(d)) return null
        val id = d.id.toString()
        return try {
            val onOff = onOffOf(d)
            val state = d.sourceConnectivity.connectivityState
            val room = try { d.room()?.name } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val lc = levelOf(d)
            val cc = colorOf(d)
            val caps = try { cc?.colorCapabilities } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val pct = try { lc?.currentLevel?.toInt()?.let { if (it > 0) levelToPercent(it) else null } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            // Capabilities unknown (cloud devices may not report them): trust the device type.
            val colors = cc != null && (caps == null || caps.hueSaturation || caps.xy) && d.has(ExtendedColorLightDevice)
            val whites = cc != null && (caps == null || caps.colorTemperature || caps.xy)
            d to HomeDevice(id = id, name = d.name, room = room, isOn = onOff?.onOff, online = state != ConnectivityState.OFFLINE,
                level = pct, dimmable = lc != null, colors = colors, whites = whites)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            log("Home: couldn't read ${d.name}: ${e.message}")
            d to HomeDevice(id = id, name = d.name, room = null, isOn = null, online = true)
        }
    }

    /** Brightness control of a light, or null. Plugs are left as on/off only. */
    private suspend fun levelOf(d: SdkDevice): LevelControl? = when {
        d.has(ExtendedColorLightDevice) -> d.type(ExtendedColorLightDevice).first().standardTraits.levelControl
        d.has(ColorTemperatureLightDevice) -> d.type(ColorTemperatureLightDevice).first().standardTraits.levelControl
        d.has(DimmableLightDevice) -> d.type(DimmableLightDevice).first().standardTraits.levelControl
        else -> null
    }

    private suspend fun colorOf(d: SdkDevice): ColorControl? = when {
        d.has(ExtendedColorLightDevice) -> d.type(ExtendedColorLightDevice).first().standardTraits.colorControl
        d.has(ColorTemperatureLightDevice) -> d.type(ColorTemperatureLightDevice).first().standardTraits.colorControl
        else -> null
    }

    /** Runs a command with logging and an 8 s timeout. Returns true on success. */
    private suspend fun command(d: SdkDevice, what: String, block: suspend () -> Unit): Boolean = try {
        withTimeout(8_000) { block() }
        log("Home: ${d.name} -> $what")
        true
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        log("Home: ${d.name} -> $what failed (${screen()}): ${e.message}"); false
    }

    /** Sets brightness 1–100 % (turns the light on too). */
    suspend fun setLevel(id: String, pct: Int): Boolean {
        val d = sdkDevices[id] ?: run { log("Home: unknown device $id"); return false }
        return command(d, "brightness $pct%") {
            val lc = levelOf(d) ?: error("no brightness control")
            val opts = LevelControlTrait.OptionsBitmap(executeIfOff = true, coupleColorTempToLevel = false)
            lc.moveToLevelWithOnOff(percentToLevel(pct).toUByte(), 4.toUShort(), opts, opts)
        }
    }

    /**
     * Sets a colour preset (turns the light on first). Whites use colour temperature when the light supports it,
     * colours use hue/saturation; either falls back to x/y if the first way fails (cloud lights differ).
     */
    suspend fun setColor(id: String, c: LightColor): Boolean {
        val d = sdkDevices[id] ?: run { log("Home: unknown device $id"); return false }
        val cc = try { colorOf(d) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            ?: run { log("Home: ${d.name} has no colour control"); return false }
        try { onOffOf(d)?.on() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        val opts = ColorControlTrait.OptionsBitmap(executeIfOff = true)
        val caps = try { cc.colorCapabilities } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val first = when {
            c.isWhite && caps?.colorTemperature != false -> command(d, "${c.label} (temperature)") {
                cc.moveToColorTemperature(c.mireds!!.toUShort(), 4.toUShort(), opts, opts)
            }
            !c.isWhite && caps?.hueSaturation != false -> command(d, "${c.label} (hue)") {
                cc.moveToHueAndSaturation(c.hue.toUByte(), c.sat.toUByte(), 4.toUShort(), opts, opts)
            }
            else -> false
        }
        if (first) return true
        return command(d, "${c.label} (xy)") {
            cc.moveToColor((c.x * 65536).toInt().coerceIn(0, 65279).toUShort(), (c.y * 65536).toInt().coerceIn(0, 65279).toUShort(), 4.toUShort(), opts, opts)
        }
    }

    override suspend fun setOn(id: String, on: Boolean): Boolean {
        val d = sdkDevices[id] ?: run { log("Home: unknown device $id"); return false }
        return try {
            withTimeout(8_000) { val t = onOffOf(d) ?: error("no on/off"); if (on) t.on() else t.off() }
            log("Home: ${d.name} -> ${if (on) "on" else "off"}")
            true
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            log("Home: ${d.name} -> ${if (on) "on" else "off"} failed (${screen()}): ${e.message}"); false
        }
    }

    /**
     * Discovery (spike): logs every device Google Home gives the app, with its room, types and the media/scene
     * traits it has, then the household automations. Used to decide what groups, scenes and TV/speaker control can do.
     */
    suspend fun discover() {
        try {
            withTimeout(20_000) {
                val structure = client.structures().first { it.isNotEmpty() }.first()
                val all = structure.devices().first { it.isNotEmpty() }
                log("DISCOVER: home \"${structure.name}\", ${all.size} devices")
                for (d in all) {
                    val types = try { d.types().first().joinToString { t -> t.javaClass.simpleName.removeSuffix("Impl") + if (t.metadata.isPrimaryType) "*" else "" } } catch (e: CancellationException) { throw e } catch (e: Exception) { "types? ${e.message}" }
                    val room = try { d.room()?.name } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    val traits = listOf("OnOff" to d.has(OnOff), "Level" to d.has(LevelControl), "Color" to d.has(ColorControl),
                        "Scene" to d.has(Scene), "Volume" to d.has(Volume), "Playback" to d.has(MediaPlayback),
                        "ExtPlayback" to d.has(ExtendedMediaPlayback), "MediaState" to d.has(MediaActivityState))
                        .filter { it.second }.joinToString(",") { it.first }
                    log("DISCOVER: ${d.name} | ${room ?: "-"} | ${d.sourceConnectivity.connectivityState} | $types | $traits")
                }
            }
        } catch (e: CancellationException) { if (e is TimeoutCancellationException) log("DISCOVER: devices timed out") else throw e
        } catch (e: Exception) { log("DISCOVER: devices failed: ${e.message}") }
        try {
            withTimeout(15_000) {
                val structure = client.structures().first { it.isNotEmpty() }.first()
                val autos = structure.automations().first()
                log("DISCOVER: ${autos.size} automations")
                for (a in autos) log("DISCOVER: automation \"${a.name}\" manual=${a.manuallyExecutable} valid=${a.isValid} sdk=${a.compatibleWithSdk}")
            }
        } catch (e: CancellationException) { if (e is TimeoutCancellationException) log("DISCOVER: automations timed out") else throw e
        } catch (e: Exception) { log("DISCOVER: automations failed: ${e.message}") }
    }

    /** Turns off every light and plug that isn't known-off. Returns how many failed. */
    suspend fun allOff(): Int {
        val targets = devices().filter { it.online && it.isOn != false }
        val results = coroutineScope { targets.map { async { setOn(it.id, false) } }.awaitAll() }
        return results.count { !it }
    }
}
