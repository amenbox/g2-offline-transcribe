package com.g2transcribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.preference.PreferenceManager
import com.mentra.bluetoothsdk.Device
import com.mentra.bluetoothsdk.DeviceModel
import com.mentra.bluetoothsdk.DeviceStore
import com.mentra.bluetoothsdk.MentraBluetoothScanCallback
import com.mentra.bluetoothsdk.MentraBluetoothSdk
import com.mentra.bluetoothsdk.MentraBluetoothSdkCallback
import com.mentra.bluetoothsdk.MicPcmEvent
import com.mentra.bluetoothsdk.ScanSession
import com.mentra.bluetoothsdk.TouchEvent
import com.mentra.bluetoothsdk.GlassesRuntimeState
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

class TranscribeService : LifecycleService() {

    companion object {
        private const val TAG = "TranscribeService"
        private const val NOTIF_ID = 1001
        private const val CHANNEL_ID = "g2transcribe"
        private const val SCAN_TIMEOUT_MS = 10_000L
        private const val PCM_TIMEOUT_MS = 8_000L
        private const val PREF_GLASSES_NAME = "g2_device_name"
        private const val RETRY_DELAY_MS = 1_000L
        private const val STALE_DROP_MS = 500L
        // Longer than a healthy connection takes, so that one is never cut short.
        private const val ATTEMPT_TIMEOUT_MS = 15_000L
        private const val SLOW_ATTEMPT_MS = 60_000L
        private const val FAST_ATTEMPTS = 8
        private const val SLOW_DELAY_SECONDS = 2.5f
        private const val DOUBLE_TAP_WINDOW_MS = 400L
        private const val DOUBLE_TAP_REPEAT_MS = 1_000L
        private const val PAUSE_MESSAGE_DELAY_MS = 300L
        private const val PAUSE_MESSAGE_MS = 2_000L
        private const val MIC_CHECK_INTERVAL_MS = 500L
        private const val MIC_SILENT_MS = 3_000L
        // How long a caption or message stays before the mic warning may replace it.
        private const val MIC_WARNING_HOLD_MS = 3_000L
        private const val MIC_WARNING_MS = 2_000L
        const val ACTION_SHUTDOWN = "com.g2transcribe.SHUTDOWN"
        const val ACTION_CLEAR_SESSION = "com.g2transcribe.CLEAR_SESSION"
        const val ACTION_TOGGLE_PAUSE = "com.g2transcribe.TOGGLE_PAUSE"

        @Volatile var running = false
            private set
        @Volatile var paused = false
            private set

        fun togglePauseIntent(context: Context): Intent =
            Intent(context, TranscribeService::class.java).setAction(ACTION_TOGGLE_PAUSE)

        @Volatile var connectionStatus = "接続中…"
        @Volatile var latestText = ""
        @Volatile var lastTimestamp = ""
        @Volatile var needsCaseReset = false
        // Extra status shown after the connection state; empty when there is nothing to say.
        @Volatile private var micStatus = ""
        @Volatile private var delayStatus = ""
        @Volatile private var micWarning = ""
        @Volatile private var micLevels = "" // Investigation build only
        @Volatile private var connectTimeStatus = ""

        /** Connection state plus mic and recognition delay, for the phone screen. */
        fun statusLine(): String =
            listOf(if (paused) "一時停止中" else "", connectionStatus, connectTimeStatus, micStatus, micWarning, micLevels, delayStatus).filter { it.isNotEmpty() }.joinToString("\n")

        val transcriptHistory: MutableList<TranscriptEntry> =
            Collections.synchronizedList(mutableListOf())
        @Volatile var lastEntryFinalized = true

        fun snapshotHistory(): List<TranscriptEntry> =
            synchronized(transcriptHistory) { transcriptHistory.toList() }

        // callback: status, text, startsNewEntry
        var uiUpdateCallback: ((String, String, Boolean) -> Unit)? = null
        // Fired when the session is cleared (stop button or temple tap); UI should reset its list.
        var clearTranscriptCallback: (() -> Unit)? = null
    }

    private lateinit var sdk: MentraBluetoothSdk
    private lateinit var speech: HaasSpeechEngine
    private lateinit var prefs: SharedPreferences
    private var phoneMic: PhoneMicSource? = null
    // The mic phoneMic records from; null for the phone's own.
    private var micDevice: AudioDeviceInfo? = null
    private var levelLog: MicLevelLog? = null
    private var externalMic: ExternalMicRouter? = null
    // True when audio comes from the phone side (built-in or external mic), not the glasses.
    private var usePhoneMic = false
    private var useExternalMic = false
    private var scanSession: ScanSession? = null
    @Volatile private var scanCancelled = false
    private var connectStartedAt = 0L
    private var attemptStartedAt = 0L
    @Volatile private var connectAttempts = 0
    private val connectRunnable = Runnable { attemptConnection() }
    @Volatile private var glassesConnected = false
    @Volatile private var pcmEverReceived = false
    @Volatile private var reconnectAttempted = false
    private val watchdog = Handler(Looper.getMainLooper())
    private val pcmWatchdogRunnable = Runnable { onPcmTimeout() }
    private val displayClearRunnable = Runnable { clearG2Display() }
    private val singleTapRunnable = Runnable { clearSession() }
    private val pauseMessageRunnable = Runnable { showPauseMessage() }
    private val micCheckRunnable = Runnable { checkMicSound() }
    @Volatile private var micWarningOnGlasses = false
    // Shown once per silence, so that muting on purpose is not nagged about.
    private var micWarningShown = false
    @Volatile private var lastDisplayAt = 0L
    private var lastDoubleTapAt = 0L

    // The SDK sends the glasses a heartbeat every 5 s from a timer that stands still while the
    // CPU sleeps, and the glasses then announce a lost connection. Recording keeps the CPU
    // awake by itself; while paused nothing else does.
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "g2transcribe:glasses")
            .apply { setReferenceCounted(false) }
    }
    private var logWriter: FileWriter? = null
    private val timestampFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val sessionStartTime = System.currentTimeMillis()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_SHUTDOWN -> { shutdownGracefully(); return START_NOT_STICKY }
            ACTION_CLEAR_SESSION -> { clearSession() }
            ACTION_TOGGLE_PAUSE -> { setPaused(!paused) }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType(contentText: String) {
        val notification = buildNotification(contentText)
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification, types)
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")

        prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        paused = false

        createNotificationChannel()
        startForegroundWithType(getString(R.string.notif_connecting))

        if (prefs.getBoolean("save_log", false)) {
            openLogFile()
        }

        val micSource = prefs.getString("mic_source", "g2")
        useExternalMic = micSource == "external"
        usePhoneMic = useExternalMic || micSource == "phone"
        micStatus = ""
        delayStatus = ""
        micWarning = ""
        micLevels = ""
        if (usePhoneMic) levelLog = MicLevelLog(applicationContext) { summary ->
            micLevels = summary
            watchdog.post { uiUpdateCallback?.invoke(statusLine(), "", false) }
        }

        HaasModelManager.deleteOldModels(applicationContext)
        startListening()

        sdk = MentraBluetoothSdk.create(applicationContext, SdkCallback())
        registerReceiver(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        running = true
        beginConnecting()
        PauseTileService.refresh(this)
        Log.d(TAG, "TranscribeService started")
    }

    /** Creates the speech engine and opens the phone-side mic, if one is used. */
    private fun startListening() {
        startEngine()

        if (useExternalMic) {
            externalMic = ExternalMicRouter(applicationContext) { onExternalMicChanged(it) }
                .also { it.start() }
        } else if (usePhoneMic) {
            startPhoneMic(null)
        }
        if (usePhoneMic) watchdog.postDelayed(micCheckRunnable, MIC_CHECK_INTERVAL_MS)
    }

    /** A fresh engine each time: a stopped one may still be winding down its process. */
    private fun startEngine() {
        speech = HaasSpeechEngine(applicationContext, object : HaasSpeechEngine.Listener {
            override fun onPartial(text: String) = onTranscription(text, false)
            override fun onFinal(text: String) = onTranscription(text, true)
            override fun onDelay(seconds: Float) {
                delayStatus = getString(
                    if (seconds < SLOW_DELAY_SECONDS) R.string.status_delay else R.string.status_delay_slow,
                    seconds,
                )
                uiUpdateCallback?.invoke(statusLine(), "", false)
            }
            override fun onUnavailable(reason: String) {
                Log.w(TAG, "speech engine unavailable: $reason")
                connectionStatus = "音声エンジン使用不可: $reason"
                updateNotification(connectionStatus)
                uiUpdateCallback?.invoke(statusLine(), "", false)
            }
        })
        speech.start()
    }

    /** Releases the mic and the speech engine, including the memory its model takes. */
    private fun stopListening() {
        watchdog.removeCallbacks(micCheckRunnable)
        externalMic?.stop()
        externalMic = null
        phoneMic?.stop()
        phoneMic = null
        speech.stop()
        levelLog?.close()
        levelLog = null
    }

    // ---- Temple gestures ----

    private fun onGesture(gesture: String) {
        when (gesture) {
            // Held back briefly in case it is the first half of a double tap.
            "single_tap" -> {
                watchdog.removeCallbacks(singleTapRunnable)
                watchdog.postDelayed(singleTapRunnable, DOUBLE_TAP_WINDOW_MS)
            }
            "double_tap" -> {
                watchdog.removeCallbacks(singleTapRunnable)
                // Both temples can report the same tap.
                val now = SystemClock.elapsedRealtime()
                if (now - lastDoubleTapAt < DOUBLE_TAP_REPEAT_MS) return
                lastDoubleTapAt = now
                setPaused(!paused)
            }
        }
    }

    // ---- Pause ----

    // Stays connected to the glasses and keeps the service in the foreground, so that
    // resuming is quick and is allowed to reopen the mic while the app is off screen.
    private fun setPaused(value: Boolean) {
        if (paused == value) return
        Log.d(TAG, if (value) "pausing" else "resuming")
        paused = value
        levelLog?.event(if (value) "一時停止" else "再開")
        delayStatus = ""
        // The speech engine stops to save battery, but an external mic stays open: closing it
        // puts a Jabra back into mute, and then a resume heard nothing until its button was pressed.
        // Its audio is dropped while paused. The phone's own mic has no such problem and is closed.
        if (value) {
            watchdog.removeCallbacks(pcmWatchdogRunnable)
            lastEntryFinalized = true
            speech.stop()
            if (micDevice == null) {
                phoneMic?.stop()
                phoneMic = null
            }
            micWarning = ""
            micWarningShown = false
        }
        // Also clears an engine error left over from before the pause.
        onConnectionState(if (glassesConnected) "CONNECTED" else "DISCONNECTED")
        if (!value) {
            startEngine()
            if (usePhoneMic && phoneMic == null) startPhoneMic(micDevice)
        }
        micWarningOnGlasses = false
        if (glassesConnected) {
            applyGlassesMic()
            // The SDK redraws an empty page right after reporting a double tap, so wait for that.
            watchdog.removeCallbacks(pauseMessageRunnable)
            watchdog.postDelayed(pauseMessageRunnable, PAUSE_MESSAGE_DELAY_MS)
        }
        PauseTileService.refresh(this)
    }

    /** Streams from the glasses mic only while it is the one in use. */
    private fun applyGlassesMic() {
        val enabled = !usePhoneMic && !paused
        try {
            sdk.setMicState(enabled = enabled, useGlassesMic = true)
        } catch (e: Exception) { Log.w(TAG, "glasses mic: ${e.message}") }
        if (enabled) {
            pcmEverReceived = false
            armPcmWatchdog()
        }
    }

    private fun startPhoneMic(device: AudioDeviceInfo?) {
        phoneMic?.stop()
        phoneMic = null
        micDevice = device
        if (paused && device == null) return // Opened on resume
        phoneMic = PhoneMicSource(device) { pcm ->
            levelLog?.add(pcm)
            if (!paused) speech.acceptAudio(pcm)
        }.also { it.start() }
        levelLog?.event("マイクを開いた: ${device?.productName ?: "本体"}")
    }

    // ---- No sound from the mic ----

    /**
     * Warns while the external or phone mic delivers a flat signal or none: muted, blocked
     * by Android, or dead. The glasses mic is left out; it has its own watchdog. Captions always
     * win over the warning, and recognition is not touched. The glasses show it once, briefly;
     * the phone screen keeps it until sound returns.
     */
    private fun checkMicSound() {
        watchdog.postDelayed(micCheckRunnable, MIC_CHECK_INTERVAL_MS)
        if (paused) return
        val now = SystemClock.elapsedRealtime()
        val silent = phoneMic?.let { now - it.lastSoundAt > MIC_SILENT_MS } ?: false
        if (silent != micWarning.isNotEmpty()) {
            levelLog?.event(if (silent) "警告を出す（G2接続=$glassesConnected）" else "警告を消す")
            Log.i(TAG, if (silent) "no sound from the mic" else "mic delivers sound again")
            micWarning = if (silent) getString(R.string.status_mic_silent) else ""
            uiUpdateCallback?.invoke(statusLine(), "", false)
        }
        if (silent && !micWarningShown && glassesConnected && now - lastDisplayAt > MIC_WARNING_HOLD_MS) {
            watchdog.removeCallbacks(displayClearRunnable)
            micWarningShown = true
            micWarningOnGlasses = true
            try { sdk.displayText(micWarning) } catch (e: Exception) { Log.w(TAG, "mic warning: ${e.message}") }
            watchdog.postDelayed(displayClearRunnable, MIC_WARNING_MS)
        } else if (!silent) {
            micWarningShown = false
            if (micWarningOnGlasses) clearG2Display()
        }
    }

    /** Switches to the external mic, or to the phone's own while none is connected. */
    private fun onExternalMicChanged(device: AudioDeviceInfo?) {
        startPhoneMic(device)
        micStatus = if (device != null) getString(R.string.status_external_mic, device.productName)
                    else getString(R.string.status_external_mic_missing)
        uiUpdateCallback?.invoke(statusLine(), "", false)
    }

    // ---- Connecting to the glasses ----
    //
    // Left alone, the SDK waits 30 s before retrying a failed first attempt, and gives up for
    // good if a scan finds nothing. So the retries are driven from here: go straight to the
    // glasses used last time, and start over quickly when that fails.

    private fun beginConnecting() {
        connectStartedAt = SystemClock.elapsedRealtime()
        connectAttempts = 0
        attemptConnection()
    }

    private fun attemptConnection() {
        watchdog.removeCallbacks(connectRunnable)
        if (glassesConnected) return
        stopScan()

        val btAdapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter?.isEnabled != true) {
            Log.w(TAG, "Bluetooth not enabled — waiting")
            onConnectionState("BT_OFF")
            return // btStateReceiver starts over
        }

        connectAttempts++
        attemptStartedAt = SystemClock.elapsedRealtime()
        val known = prefs.getString(PREF_GLASSES_NAME, null)
        // Every third attempt looks around instead, in case the remembered address is stale.
        val search = known == null || connectAttempts % 3 == 0
        Log.d(TAG, "connection attempt $connectAttempts (${if (search) "search" else "direct"})")
        try {
            if (search) searchAndConnect(known)
            else sdk.connect(Device(model = DeviceModel.G2, name = known!!))
        } catch (e: Exception) {
            Log.w(TAG, "connect failed: ${e.message}")
        }
        // Glasses that stay away (in their case, out of range) are retried less often.
        scheduleAttempt(if (connectAttempts <= FAST_ATTEMPTS) ATTEMPT_TIMEOUT_MS else SLOW_ATTEMPT_MS)
    }

    private fun scheduleAttempt(delayMs: Long) {
        watchdog.removeCallbacks(connectRunnable)
        watchdog.postDelayed(connectRunnable, delayMs)
    }

    private fun searchAndConnect(known: String?) {
        var connecting = false
        var other: Device? = null
        fun connect(device: Device) {
            connecting = true
            Log.d(TAG, "found ${device.name} — connecting")
            // Must end first: when it times out it also stops the scan connecting relies on.
            stopScan()
            attemptStartedAt = SystemClock.elapsedRealtime()
            sdk.connect(device)
            scheduleAttempt(ATTEMPT_TIMEOUT_MS)
        }
        scanSession = sdk.scan(
            DeviceModel.G2,
            object : MentraBluetoothScanCallback() {
                override fun onResults(devices: List<Device>) {
                    if (connecting) return
                    val glasses = devices.filter { it.model == DeviceModel.G2 }
                    val match = if (known == null) glasses.firstOrNull()
                                else glasses.firstOrNull { it.name == known }
                    if (match != null) connect(match) else other = glasses.firstOrNull()
                }

                // Only settle for a different pair once the usual one had its chance.
                override fun onComplete(devices: List<Device>) {
                    val device = other ?: return
                    if (!connecting && !glassesConnected && !scanCancelled) connect(device)
                }
            },
            SCAN_TIMEOUT_MS,
        )
    }

    private fun stopScan() {
        scanCancelled = true
        try { scanSession?.stop() } catch (e: Exception) { Log.w(TAG, "scan stop: ${e.message}") }
        scanSession = null
        scanCancelled = false
    }

    /** The SDK only reports a failed attempt in its log; start over without its 30 s wait. */
    private fun onAttemptDropped() {
        if (glassesConnected || !running) return
        // Starting an attempt tears down the previous one, which can be reported late.
        if (SystemClock.elapsedRealtime() - attemptStartedAt < STALE_DROP_MS) return
        scheduleAttempt(minOf(RETRY_DELAY_MS * connectAttempts, ATTEMPT_TIMEOUT_MS))
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON && !glassesConnected) {
                Log.d(TAG, "Bluetooth turned on — retrying scan")
                beginConnecting()
            }
        }
    }

    override fun onDestroy() {
        watchdog.removeCallbacks(pcmWatchdogRunnable)
        watchdog.removeCallbacks(displayClearRunnable)
        watchdog.removeCallbacks(singleTapRunnable)
        watchdog.removeCallbacks(pauseMessageRunnable)
        try { unregisterReceiver(btStateReceiver) } catch (e: Exception) { Log.w(TAG, "unregister: ${e.message}") }
        stopScan()
        try { sdk.close() } catch (e: Exception) { Log.w(TAG, "sdk close: ${e.message}") }
        stopListening()
        running = false
        // After closing the SDK, which may still report a disconnect.
        watchdog.removeCallbacks(connectRunnable)
        if (wakeLock.isHeld) wakeLock.release()
        paused = false
        PauseTileService.refresh(this)
        closeLogFile()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        Log.d(TAG, "TranscribeService stopped")
        super.onDestroy()
    }

    private fun shutdownGracefully() {
        try {
            if (this::sdk.isInitialized) {
                sdk.clearDisplay()
                sdk.setScreenDisabled(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "shutdown display off failed: ${e.message}")
        }
        watchdog.postDelayed({ stopSelf() }, 400)
    }

    // ---- PCM watchdog ----

    private fun armPcmWatchdog() {
        watchdog.removeCallbacks(pcmWatchdogRunnable)
        watchdog.postDelayed(pcmWatchdogRunnable, PCM_TIMEOUT_MS)
    }

    private fun onPcmTimeout() {
        if (pcmEverReceived || !glassesConnected) return
        if (!reconnectAttempted) {
            reconnectAttempted = true
            Log.w(TAG, "PCM watchdog: no audio — trying BLE disconnect+reconnect")
            try { sdk.disconnect() } catch (e: Exception) { Log.w(TAG, "disconnect: ${e.message}") }
            scheduleAttempt(RETRY_DELAY_MS)
            armPcmWatchdog()
        } else {
            Log.w(TAG, "PCM watchdog: still no audio — prompting case reset")
            needsCaseReset = true
            connectionStatus = getString(R.string.status_needs_reset)
            try { sdk.displayText("ケースで開け直して") } catch (_: Exception) {}
            uiUpdateCallback?.invoke(statusLine(), "", false)
            updateNotification(getString(R.string.notif_needs_reset))
        }
    }

    // ---- G2 display auto-clear ----

    private fun scheduleDisplayClear() {
        watchdog.removeCallbacks(displayClearRunnable)
        val seconds = prefs.getInt("display_timeout", 5)
        if (seconds > 0) {
            watchdog.postDelayed(displayClearRunnable, seconds * 1000L)
        }
    }

    private fun showPauseMessage() {
        noteDisplay()
        try {
            sdk.displayText(getString(if (paused) R.string.status_paused else R.string.display_resumed))
            watchdog.removeCallbacks(displayClearRunnable)
            watchdog.postDelayed(displayClearRunnable, PAUSE_MESSAGE_MS)
        } catch (e: Exception) { Log.w(TAG, "pause display: ${e.message}") }
    }

    /** Something other than the mic warning is about to be shown on the glasses. */
    private fun noteDisplay() {
        lastDisplayAt = SystemClock.elapsedRealtime()
        micWarningOnGlasses = false
    }

    private fun clearG2Display() {
        micWarningOnGlasses = false
        try { sdk.clearDisplay() } catch (_: Exception) {}
    }

    // ---- SDK callbacks ----

    private inner class SdkCallback : MentraBluetoothSdkCallback() {
        override fun onDeviceDiscovered(device: Device) {
            Log.d(TAG, "discovered ${device.name}")
        }

        override fun onGlassesChanged(glasses: GlassesRuntimeState) {
            val nowConnected = glasses.connected
            if (nowConnected && !glassesConnected) {
                glassesConnected = true
                noteDisplay()
                wakeLock.acquire()
                needsCaseReset = false
                watchdog.removeCallbacks(connectRunnable)
                sdk.getDefaultDevice()?.takeIf { it.model == DeviceModel.G2 }?.let {
                    prefs.edit().putString(PREF_GLASSES_NAME, it.name).apply()
                }
                val seconds = (SystemClock.elapsedRealtime() - connectStartedAt) / 1000f
                connectTimeStatus = getString(R.string.status_connect_time, seconds, connectAttempts)
                Log.i(TAG, connectTimeStatus)
                Log.d(TAG, if (usePhoneMic) "G2 connected — display-only (phone mic in use)"
                           else "G2 connected — enabling glasses mic")
                onConnectionState("CONNECTED")
                try {
                    DeviceStore.apply("bluetooth", "contextual_dashboard", false)
                    sdk.setScreenDisabled(false)
                    sdk.clearDisplay()
                } catch (e: Exception) { Log.w(TAG, "display: ${e.message}") }
                applyGlassesMic()
                // SDK sends "MentraOS Connected" to the glasses just after onGlassesChanged
                // fires. Overwrite it with our app name briefly, then let the auto-clear
                // timer take it away so the display is ready for transcription.
                val appName = getString(R.string.app_name)
                watchdog.postDelayed({
                    noteDisplay()
                    try {
                        sdk.displayText(appName)
                        scheduleDisplayClear()
                    } catch (e: Exception) { Log.w(TAG, "welcome: ${e.message}") }
                }, 1200)
            } else if (!nowConnected && glassesConnected) {
                glassesConnected = false
                // Long enough for the quick retries; glasses that stay away may let the CPU sleep.
                wakeLock.acquire(ATTEMPT_TIMEOUT_MS * FAST_ATTEMPTS)
                connectTimeStatus = ""
                onConnectionState("DISCONNECTED")
                connectStartedAt = SystemClock.elapsedRealtime()
                connectAttempts = 0
                scheduleAttempt(RETRY_DELAY_MS)
            }
        }

        override fun onMicPcm(event: MicPcmEvent) {
            if (usePhoneMic || paused) return // Ignore any BLE audio when phone mic is authoritative
            if (!pcmEverReceived) {
                pcmEverReceived = true
                watchdog.removeCallbacks(pcmWatchdogRunnable)
                Log.d(TAG, "first PCM received — mic stream healthy")
            }
            speech.acceptAudio(event.pcm)
        }

        override fun onLog(message: String) {
            if (message.contains("G2: Disconnected")) watchdog.post { onAttemptDropped() }
        }

        override fun onTouch(event: TouchEvent) {
            val gesture = event.gestureName ?: return
            Log.d(TAG, "gesture: $gesture")
            watchdog.post { onGesture(gesture) }
        }
    }

    // ---- Transcription + UI ----

    private fun clearSession() {
        Log.d(TAG, "clearSession requested")
        synchronized(transcriptHistory) {
            transcriptHistory.clear()
            lastEntryFinalized = true
        }
        latestText = ""
        lastTimestamp = ""
        // Rotate the log file so each session ends up as its own file.
        closeLogFile()
        if (prefs.getBoolean("save_log", false)) openLogFile()
        watchdog.removeCallbacks(displayClearRunnable)
        clearG2Display()
        clearTranscriptCallback?.invoke()
        uiUpdateCallback?.invoke(statusLine(), "", false)
    }

    private fun onTranscription(text: String, isFinal: Boolean) {
        if (paused) return // A result that was still in flight when the engine stopped
        latestText = text
        val elapsed = (System.currentTimeMillis() - sessionStartTime) / 1000
        lastTimestamp = String.format("%02d:%02d:%02d", elapsed / 3600, (elapsed % 3600) / 60, elapsed % 60)

        val entry = TranscriptEntry(lastTimestamp, text)
        val startsNew: Boolean
        synchronized(transcriptHistory) {
            if (transcriptHistory.isEmpty() || lastEntryFinalized) {
                transcriptHistory.add(entry)
                startsNew = true
            } else {
                transcriptHistory[transcriptHistory.size - 1] = entry
                startsNew = false
            }
            lastEntryFinalized = isFinal
        }

        noteDisplay()
        try {
            sdk.displayText(text)
            scheduleDisplayClear()
        } catch (e: Exception) { Log.w(TAG, "displayText: ${e.message}") }

        if (isFinal) {
            writeLog(lastTimestamp, text)
        }
        uiUpdateCallback?.invoke(statusLine(), text, startsNew)
    }

    private fun onConnectionState(state: String) {
        val base = when (state) {
            "CONNECTED"  -> getString(R.string.status_connected)
            "CONNECTING" -> getString(R.string.status_connecting)
            "SCANNING"   -> getString(R.string.status_scanning)
            "BT_OFF"     -> getString(R.string.status_bt_off)
            else         -> getString(R.string.status_disconnected)
        }
        connectionStatus = if (usePhoneMic && !useExternalMic && state == "CONNECTED")
            base + getString(R.string.status_phone_mic_suffix)
        else base
        Log.d(TAG, "Connection: $connectionStatus")
        updateNotification(
            when (state) {
                "CONNECTED" -> getString(R.string.notif_running)
                "BT_OFF"    -> getString(R.string.status_bt_off)
                else        -> getString(R.string.notif_connecting)
            }
        )
        uiUpdateCallback?.invoke(statusLine(), "", false)
    }

    // ---- Log file ----

    private fun openLogFile() {
        try {
            val dir = File(getExternalFilesDir(null), "logs")
            dir.mkdirs()
            val name = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault()).format(Date())
            logWriter = FileWriter(File(dir, "$name.txt"), true)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open log file: ${e.message}")
        }
    }

    private fun writeLog(ts: String, text: String) {
        try { logWriter?.apply { write("$ts\t$text\n"); flush() } } catch (_: Exception) {}
    }

    private fun closeLogFile() {
        try { logWriter?.close() } catch (_: Exception) {}
        logWriter = null
    }

    // ---- Notifications ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this, 0, togglePauseIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (paused) getString(R.string.notif_paused) else contentText)
            .setContentIntent(tapIntent)
            .addAction(0, getString(if (paused) R.string.resume_label else R.string.pause_label), pauseIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(contentText: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(contentText))
    }
}
