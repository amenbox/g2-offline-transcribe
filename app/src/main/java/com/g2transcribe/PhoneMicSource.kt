package com.g2transcribe

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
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

    /**
     * When the mic last delivered a signal that moves at all (elapsedRealtime). A live mic in a
     * quiet room still flickers by a few units. A muted Jabra repeats one value (0 when just
     * opened, 1 when muted in use), a mic Android has blocked repeats 0, and a dead one delivers
     * nothing. Starts [START_GRACE_MS] in the future.
     */
    @Volatile var lastSoundAt = SystemClock.elapsedRealtime() + START_GRACE_MS
        private set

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
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            rec.release()
            return
        }
        if (preferredDevice != null && !rec.setPreferredDevice(preferredDevice)) {
            Log.w(TAG, "setPreferredDevice refused: ${preferredDevice.productName}")
        }
        recorder = rec
        running = true
        rec.startRecording()
        thread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n == AudioRecord.ERROR_DEAD_OBJECT) {
                    Log.w(TAG, "recorder died")
                    break
                }
                if (n <= 0) continue
                if (!isFlat(buf, n)) lastSoundAt = SystemClock.elapsedRealtime()
                val out = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                onPcm(out)
            }
        }, "PhoneMicPump").also { it.start() }
        Log.d(TAG, "Phone mic started ($SAMPLE_RATE Hz mono 16-bit)")
    }

    /** Whether every 16-bit sample in the chunk has the same value. */
    private fun isFlat(buf: ByteArray, n: Int): Boolean =
        (2 until n).all { buf[it] == buf[it - 2] }

    fun stop() {
        if (!running) return
        running = false
        try { recorder?.stop() } catch (e: Exception) { Log.w(TAG, "stop: ${e.message}") }
        try { recorder?.release() } catch (e: Exception) { Log.w(TAG, "release: ${e.message}") }
        recorder = null
        try { thread?.join(500) } catch (_: InterruptedException) {}
        thread = null
        Log.d(TAG, "Phone mic stopped")
    }

    companion object {
        // A mic that was just opened can deliver zeros for a moment.
        private const val START_GRACE_MS = 3_000L
        private const val TAG = "PhoneMicSource"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CFG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        // 100 ms per read — matches the LC3 frame cadence roughly and keeps
        // latency low without oversampling the STT pipe.
        private const val CHUNK_BYTES = SAMPLE_RATE * 2 / 10
    }
}
