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
import com.google.home.matter.standard.OnOff
import com.google.home.matter.standard.OnOffLightDevice
import com.google.home.matter.standard.OnOffPluginUnitDevice
import kotlinx.coroutines.Dispatchers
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

    private lateinit var client: HomeClient
    private val sdkDevices = java.util.concurrent.ConcurrentHashMap<String, SdkDevice>()

    fun init(context: Context) {
        val registry = FactoryRegistry(traits = listOf(OnOff), types = TYPES)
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
    } catch (e: Exception) { log("Home: permission check failed: ${e.message}"); false }

    /** Reads every light and plug in the first home. Throws on failure or after 10 s. */
    override suspend fun devices(): List<HomeDevice> = withTimeout(10_000) {
        val structure = client.structures().list().firstOrNull() ?: error("no home found")
        val all = structure.devices().list()
        val found = coroutineScope { all.map { d -> async { read(d) } }.awaitAll() }.filterNotNull()
        sdkDevices.clear()
        found.forEach { (sdk, dev) -> sdkDevices[dev.id] = sdk }
        log("Home: read ${found.size} lights/plugs of ${all.size} devices; on: ${found.count { it.second.isOn == true }}")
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

    private suspend fun read(d: SdkDevice): Pair<SdkDevice, HomeDevice>? = try {
        val onOff = onOffOf(d)
        if (onOff == null) null else {
            val state = d.sourceConnectivity.connectivityState
            val room = try { d.room()?.name } catch (_: Exception) { null }
            d to HomeDevice(id = d.id.toString(), name = d.name, room = room, isOn = onOff.onOff, online = state != ConnectivityState.OFFLINE)
        }
    } catch (e: Exception) { log("Home: couldn't read ${d.name}: ${e.message}"); null }

    override suspend fun setOn(id: String, on: Boolean): Boolean {
        val d = sdkDevices[id] ?: run { log("Home: unknown device $id"); return false }
        return try {
            withTimeout(8_000) { val t = onOffOf(d) ?: error("no on/off"); if (on) t.on() else t.off() }
            log("Home: ${d.name} -> ${if (on) "on" else "off"}")
            true
        } catch (e: Exception) { log("Home: ${d.name} -> ${if (on) "on" else "off"} failed: ${e.message}"); false }
    }

    /** Turns off every light and plug that isn't known-off. Returns how many failed. */
    suspend fun allOff(): Int {
        val targets = devices().filter { it.online && it.isOn != false }
        val results = coroutineScope { targets.map { async { setOn(it.id, false) } }.awaitAll() }
        return results.count { !it }
    }
}
