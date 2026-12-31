package app.displaystream.gemini

import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.voiceinvocations.startVoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.types.actions.LaunchApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * "Hey Meta, start Gemini": Meta AI opens the app (see MainActivity) and also sends a LaunchApp
 * request on this channel, which must be answered once or Meta AI says the app isn't responding.
 * Only works with a Wearables Developer Center project (real Application ID, Beta release channel),
 * not in Developer Mode. Modeled on Meta's BirdSpotter sample: wait for registration, keep the
 * channel open, reopen with backoff when it drops.
 */
object VoiceLaunch {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    var log: (String) -> Unit = {}

    private object Dropped : CancellationException("voice channel dropped")

    fun start() {
        if (started) return
        started = true
        scope.launch {
            var wait = 500L
            var lastState = ""
            while (isActive) {
                Wearables.registrationState.first { it == RegistrationState.REGISTERED }
                val stream = Wearables.startVoiceInvocationsStream(AutoDeviceSelector())
                try {
                    coroutineScope {
                        launch {
                            stream.state.collect {
                                val s = "Hey Meta: $it"
                                if (s != lastState) { lastState = s; log(s) }
                                if (it.toString() == "STARTED") wait = 500L
                            }
                        }
                        launch {
                            stream.invocations.collect { inv ->
                                if (inv is LaunchApp) {
                                    log("Hey Meta: start received")
                                    if (!inv.responseHandle.sendSuccess(null)) log("Hey Meta: reply to Meta AI didn't go through")
                                    Glasses.launchFromGlasses(live = Glasses.voiceOpensLive())
                                } else {
                                    log("Hey Meta: unsupported request ${inv::class.simpleName}")
                                }
                            }
                        }
                        stream.errors.collect { e ->
                            log("Hey Meta channel error: ${e.name}")
                            throw Dropped
                        }
                    }
                } catch (_: Dropped) {
                } finally {
                    stream.close()
                }
                delay(wait)
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }
}
