package com.g2transcribe

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * Reads PCM from the phone's built-in mic (or whatever the OS routes as the
 * VOICE_RECOGNITION source — includes wired/BLE headsets) and hands 16 kHz mono
 * 16-bit chunks to the caller. Format matches the speech engine's input
 * so the STT engine can be swapped in transparently.
 *
 * With [preferredDevice] set, records from that mic instead.
 */
class PhoneMicSource(
    private val preferredDevice: AudioDeviceInfo? = null,
    private val onPcm: (ByteArray) -> Unit,
) {

    @Volatile private var running = false
    private var thread: Thread? = null
    private var recorder: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val bufBytes = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CFG, ENCODING),
            CHUNK_BYTES * 2,
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            CHANNEL_CFG,
            ENCODING,
            bufBytes,
        )
        MicTrace.event("AudioRecordを作成 希望=${MicTrace.describe(preferredDevice)}")
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            MicTrace.event("AudioRecordの初期化に失敗")
            Log.e(TAG, "AudioRecord failed to initialize")
            rec.release()
            return
        }
        if (preferredDevice != null && !rec.setPreferredDevice(preferredDevice)) {
            Log.w(TAG, "setPreferredDevice refused: ${preferredDevice.productName}")
            MicTrace.event("setPreferredDeviceが拒否された")
        }
        rec.addOnRoutingChangedListener(android.media.AudioRouting.OnRoutingChangedListener { r ->
            MicTrace.event("経路が変わった → ${MicTrace.describe(r.routedDevice)}")
        }, null)
        recorder = rec
        running = true
        rec.startRecording()
        MicTrace.opened()
        MicTrace.event("録音開始 状態=${rec.recordingState} 実際の経路=${MicTrace.describe(rec.routedDevice)}")
        thread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            var gotData = false
            var gotSound = false
            var chunks = 0
            var badReads = 0
            var levelLine = StringBuilder()
            while (running) {
                val readStart = android.os.SystemClock.elapsedRealtime()
                val n = rec.read(buf, 0, buf.size)
                val readMs = android.os.SystemClock.elapsedRealtime() - readStart
                if (readMs > 500) MicTrace.event("read() が ${readMs}ms 待った（n=$n）")
                if (n == AudioRecord.ERROR_DEAD_OBJECT) {
                    MicTrace.event("録音が死んだ（ERROR_DEAD_OBJECT）")
                    Log.w(TAG, "recorder died")
                    break
                }
                if (n <= 0) {
                    badReads++
                    if (badReads <= 5 || badReads % 50 == 0) MicTrace.event("read() 失敗 n=$n（${badReads}回目）")
                    continue
                }
                if (!gotData) { gotData = true; MicTrace.firstData() }
                // Loudest sample of this 100 ms chunk, 0–32767.
                var peak = 0
                var i = 0
                while (i + 1 < n) {
                    val v = kotlin.math.abs(((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt())
                    if (v > peak) peak = v
                    i += 2
                }
                if (!gotSound && peak > 300) { gotSound = true; MicTrace.firstSound(peak) }
                // Levels for the first 30 s, one line per second.
                if (chunks < 300) {
                    levelLine.append(peak).append(' ')
                    if (chunks % 10 == 9) { MicTrace.event("音量 ${levelLine.toString().trim()}"); levelLine = StringBuilder() }
                }
                chunks++
                val out = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                onPcm(out)
            }
        }, "PhoneMicPump").also { it.start() }
        Log.d(TAG, "Phone mic started ($SAMPLE_RATE Hz mono 16-bit)")
    }

    fun stop() {
        if (!running) return
        running = false
        MicTrace.event("録音を閉じる")
        try { recorder?.stop() } catch (e: Exception) { Log.w(TAG, "stop: ${e.message}") }
        try { recorder?.release() } catch (e: Exception) { Log.w(TAG, "release: ${e.message}") }
        recorder = null
        try { thread?.join(500) } catch (_: InterruptedException) {}
        thread = null
        Log.d(TAG, "Phone mic stopped")
    }

    companion object {
        private const val TAG = "PhoneMicSource"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CFG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        // 100 ms per read — matches the LC3 frame cadence roughly and keeps
        // latency low without oversampling the STT pipe.
        private const val CHUNK_BYTES = SAMPLE_RATE * 2 / 10
    }
}
