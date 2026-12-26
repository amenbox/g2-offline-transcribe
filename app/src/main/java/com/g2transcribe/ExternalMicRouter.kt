package com.g2transcribe

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Finds an external mic (a Jabra speakerphone, a headset, …) connected over Bluetooth or
 * USB and keeps the system routed to it across disconnects and reconnects.
 *
 * A Bluetooth mic is only reachable through a call-style link, which has to be requested
 * with setCommunicationDevice while in MODE_IN_COMMUNICATION. USB needs neither.
 */
class ExternalMicRouter(
    context: Context,
    /** The mic to record from, or null when none is connected. Called on the main thread. */
    private val onMicChanged: (AudioDeviceInfo?) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val jabraHook = JabraHook(context)
    private var hookActive = false
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var routed = false
    private var currentId: Int? = null
    private val rerouteRunnable = Runnable { route() }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            MicTrace.event("機器追加: ${added.joinToString { (if (it.isSource) "入力 " else "出力 ") + MicTrace.describe(it) }}")
            scheduleReroute()
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            MicTrace.event("機器削除: ${removed.joinToString { (if (it.isSource) "入力 " else "出力 ") + MicTrace.describe(it) }}")
            scheduleReroute()
        }
    }

    fun start() {
        if (started) return
        started = true
        // Also fires once right away with the devices already connected.
        audio.registerAudioDeviceCallback(deviceCallback, handler)
        route()
    }

    fun stop() {
        if (!started) return
        started = false
        audio.unregisterAudioDeviceCallback(deviceCallback)
        handler.removeCallbacks(rerouteRunnable)
        releaseCallLink()
        if (hookActive) { hookActive = false; jabraHook.endCall() }
    }

    // One physical device shows up as several add/remove events in quick succession.
    private fun scheduleReroute() {
        handler.removeCallbacks(rerouteRunnable)
        handler.postDelayed(rerouteRunnable, REROUTE_DELAY_MS)
    }

    private fun route() {
        if (!started) return
        val inputs = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        MicTrace.event("マイク選び 入力一覧=${inputs.joinToString { MicTrace.describe(it) }} mode=${audio.mode}")
        val mic = inputs
            .filter { it.type in USB_TYPES || it.type in BLUETOOTH_TYPES }
            // Prefer a Jabra by name: hearing aids and earbuds can be connected too.
            .minByOrNull { mic ->
                val named = if (mic.productName.contains("jabra", ignoreCase = true)) 0 else 10
                named + if (mic.type in USB_TYPES) 0 else 1
            }

        if (mic != null && mic.type in BLUETOOTH_TYPES) requestCallLink(mic) else releaseCallLink()

        if (routed && mic?.id == currentId) MicTrace.event("同じマイクなのでそのまま")
        if (!routed || mic?.id != currentId) {
            routed = true
            currentId = mic?.id
            Log.i(TAG, "external mic: ${mic?.productName} (type ${mic?.type})")
            MicTrace.event("マイク決定（開き直す）→ ${MicTrace.describe(mic)}")
            onMicChanged(mic)
            val usbJabra = mic != null && mic.type in USB_TYPES && mic.productName.contains("jabra", ignoreCase = true)
            if (usbJabra && !hookActive) { hookActive = true; jabraHook.startCall() }
            else if (!usbJabra && hookActive) { hookActive = false; jabraHook.endCall() }
        }
    }

    private fun requestCallLink(mic: AudioDeviceInfo) {
        // The communication device list holds the output side of the same headset.
        val candidates = audio.availableCommunicationDevices.filter { it.type == mic.type }
        val target = candidates.firstOrNull { it.address == mic.address } ?: candidates.firstOrNull()
        if (target == null) {
            Log.w(TAG, "no communication device for ${mic.productName}")
            return
        }
        if (audio.communicationDevice?.id == target.id) return
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (!audio.setCommunicationDevice(target)) Log.w(TAG, "setCommunicationDevice refused")
    }

    private fun releaseCallLink() {
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }

    companion object {
        private const val TAG = "ExternalMicRouter"
        private const val REROUTE_DELAY_MS = 500L
        private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)
        private val BLUETOOTH_TYPES = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
    }
}
