package dev.homeagent.app.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.homeagent.app.container
import dev.homeagent.core.voice.AssistantPhase
import dev.homeagent.core.voice.WakePhrase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The single foreground service. It has the `microphone` type only while the wake phrase is on,
 * and `mediaPlayback` only while music plays.
 */
class HubService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val microphoneGranted = MutableStateFlow(false)
    private var started = false
    private var statusText = "Running"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refreshForeground()
        if (!started) {
            started = true
            observe()
        }
        // Also covers alarms that came due while the process was dead.
        scope.launch { dispatchDue() }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun observe() {
        val hub = container
        scope.launch { hub.battery.readings.collect { hub.onBattery(it) } }
        scope.launch { hub.animator.run(hub.voice.phase) }
        scope.launch {
            hub.musicPlayer.state.map { it.playing }.distinctUntilChanged().collect { refreshForeground() }
        }
        scope.launch {
            hub.settings.state.map { it.voice.wakeEnabled }.distinctUntilChanged().collect { refreshForeground() }
        }
        // Coming to the front is the only moment at which Android lets us add the microphone.
        scope.launch { hub.visible.collect { if (it) refreshForeground() } }
        scope.launch { hub.settings.state.map { it.voice.outputRouteKey }.distinctUntilChanged().collect { hub.musicPlayer.routeChanged() } }
        scope.launch {
            combine(hub.batteryReading, hub.settings.state) { _, _ -> hub.heartbeatMinutes() }.distinctUntilChanged()
                .collect { HeartbeatReceiver.schedule(this@HubService, it) }
        }
        scope.launch { hub.longPollAllowed.collectLatest { if (it) longPoll() } }
        scope.launch {
            combine(hub.wakeWanted, microphoneGranted, hub.voice.phase) { wanted, granted, phase ->
                wanted && granted && phase == AssistantPhase.IDLE
            }.distinctUntilChanged().collectLatest { if (it) listenForWakePhrase() }
        }
        scope.launch {
            combine(hub.batteryReading, hub.wakeWanted, microphoneGranted) { reading, wake, granted ->
                val battery = reading?.let { "Battery ${it.percent} %${if (it.charging) ", plugged in" else ""}" } ?: "Running"
                when {
                    !wake -> battery
                    granted -> "$battery. Listening for the wake phrase."
                    else -> "$battery. Open the app to turn the wake phrase back on."
                }
            }.distinctUntilChanged().collect {
                statusText = it
                refreshForeground()
            }
        }
    }

    private suspend fun longPoll() {
        var failures = 0
        while (true) {
            try {
                container.telegramInbox.poll(waitSeconds = 50)
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (failures == 1) container.log.error("telegram", e)
                delay((15_000L shl failures.coerceAtMost(5)).coerceAtMost(5 * 60_000))
            }
        }
    }

    /** Transcribes each utterance and checks how it begins. Holds the CPU only while active. */
    private suspend fun listenForWakePhrase() {
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeagent:wake")
        lock.setReferenceCounted(false)
        try {
            while (true) {
                lock.acquire(10 * 60_000)
                try {
                    // Returns regularly so that the lock's time limit can be renewed.
                    val clip = container.microphone.forWakePhrase.record(startTimeoutMillis = 5 * 60_000) ?: continue
                    val voice = container.settings.state.value.voice
                    val heard = container.transcriber().transcribe(clip, container.languageTag())
                    val command = WakePhrase.commandAfter(heard, voice.wakePhrase) ?: continue
                    // In the outer scope: the new phase cancels this loop, but must not cancel the answer.
                    container.scope.launch {
                        if (command.isBlank()) container.voice.listenAndAnswer() else container.voice.answer(command)
                    }
                    delay(2_000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    container.log.error("wake", e)
                    delay(30_000)
                }
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private suspend fun dispatchDue() {
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeagent:due")
        lock.acquire(2 * 60_000)
        try {
            container.dueDispatcher.dispatchDue()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun refreshForeground() {
        val hub = container
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (hub.musicPlayer.state.value.playing) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val hasPermission = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wantsMicrophone = hub.settings.state.value.voice.wakeEnabled && hasPermission
        // From the background Android refuses this type, or grants it and delivers only silence.
        val mayUseMicrophone = wantsMicrophone && (hub.visible.value || microphoneGranted.value)
        val granted = mayUseMicrophone && enterForeground(types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (!granted) enterForeground(types)
        microphoneGranted.value = granted
    }

    private fun enterForeground(types: Int): Boolean = try {
        ServiceCompat.startForeground(this, Notifications.HUB_ID, container.notifications.hub(statusText), types)
        true
    } catch (_: SecurityException) {
        false
    } catch (_: ForegroundServiceStartNotAllowedException) {
        false
    }

    companion object {
        const val ACTION_DUE = "due"

        fun start(context: Context, action: String? = null) {
            val intent = Intent(context, HubService::class.java).setAction(action)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: ForegroundServiceStartNotAllowedException) {
                // Happens without the battery exemption. The work that can't wait is done here instead.
                val container = context.container
                container.scope.launch {
                    container.log.error("service", "Android blocked the background start. Exempt the app from battery optimization.")
                    if (action == ACTION_DUE) container.dueDispatcher.dispatchDue()
                }
            }
        }
    }
}
