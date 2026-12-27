package dev.homeagent.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dev.homeagent.core.voice.AudioRoute
import dev.homeagent.core.voice.AudioRouter
import dev.homeagent.core.voice.RouteKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lists microphones and speakers and switches Bluetooth between its two modes: A2DP plays music in
 * good quality without a microphone, SCO carries the microphone in call quality. A headset can't do
 * both, so SCO is active only while we record.
 */
class AndroidAudioRouter(context: Context) : AudioRouter {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val mutableInputs = MutableStateFlow(emptyList<AudioRoute>())
    private val mutableOutputs = MutableStateFlow(emptyList<AudioRoute>())
    override val inputs: StateFlow<List<AudioRoute>> = mutableInputs.asStateFlow()
    override val outputs: StateFlow<List<AudioRoute>> = mutableOutputs.asStateFlow()

    init {
        manager.registerAudioDeviceCallback(
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
                override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
            },
            Handler(Looper.getMainLooper()),
        )
        refresh()
    }

    fun refresh() {
        mutableInputs.value = inputDevices().map(::route).distinctBy { it.key }
        mutableOutputs.value = outputDevices().map(::route).distinctBy { it.key }
    }

    /** Null means the default: the phone's own microphone. */
    fun inputDevice(key: String?): AudioDeviceInfo? =
        inputDevices().find { route(it).key == key }
            ?: inputDevices().find { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    /** Falls back to the phone's speaker while the chosen one is disconnected. */
    fun outputDevice(key: String?): AudioDeviceInfo? =
        outputDevices().find { route(it).key == key }
            ?: outputDevices().find { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    fun isBluetooth(device: AudioDeviceInfo?) = device != null && device.type in BLUETOOTH

    /** Runs [block] with the Bluetooth microphone link open, if [device] needs one. */
    suspend fun <T> withInputLink(device: AudioDeviceInfo?, block: suspend () -> T): T {
        if (!isBluetooth(device)) return block()
        val target = manager.availableCommunicationDevices.find { it.type in BLUETOOTH && it.productName == device?.productName }
            ?: throw IllegalStateException("The Bluetooth microphone isn't available")
        val previousMode = manager.mode
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            check(manager.setCommunicationDevice(target)) { "The Bluetooth microphone couldn't be opened" }
            withTimeoutOrNull(LINK_TIMEOUT_MILLIS) {
                while (manager.communicationDevice?.id != target.id) delay(50)
            } ?: throw IllegalStateException("The Bluetooth microphone didn't answer")
            return block()
        } finally {
            // Gives the headset back to A2DP, so that the reply plays in full quality.
            manager.clearCommunicationDevice()
            manager.mode = previousMode
        }
    }

    /** Pauses or ducks other audio while [block] runs. Being refused is no reason to stay silent. */
    suspend fun <T> withFocus(gain: Int, attributes: AudioAttributes, block: suspend () -> T): T {
        val request = AudioFocusRequest.Builder(gain).setAudioAttributes(attributes).setOnAudioFocusChangeListener {}.build()
        manager.requestAudioFocus(request)
        try {
            return block()
        } finally {
            manager.abandonAudioFocusRequest(request)
        }
    }

    private fun inputDevices() = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type in INPUT_TYPES }
    private fun outputDevices() = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in OUTPUT_TYPES }

    private fun route(device: AudioDeviceInfo): AudioRoute {
        val name = device.productName?.toString().orEmpty()
        val label = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headset"
            else -> name.ifBlank { "Audio device" }
        }
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> RouteKind.BUILT_IN
            in BLUETOOTH -> RouteKind.BLUETOOTH
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            -> RouteKind.WIRED
            else -> RouteKind.OTHER
        }
        // Built-in devices have no useful name, and the numeric ID changes with every reconnect.
        val key = if (kind == RouteKind.BUILT_IN) "${device.type}" else "${device.type}|$name"
        return AudioRoute(key, label, kind)
    }

    private companion object {
        const val LINK_TIMEOUT_MILLIS = 5_000L
        val BLUETOOTH = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
        val INPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
        val OUTPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
    }
}
