package com.g2transcribe

import java.io.BufferedReader
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Drives one `haas-gguf --live-stdin` child process. No Android dependencies, so the
 * protocol can be exercised on a desktop JVM.
 *
 * Protocol (Haas-ASR ondevice/gguf): the child prints `READY`, then answers every audio
 * frame (uint32 sample count + float32 samples, little-endian) with exactly one line,
 * `committed<TAB>draft`. `committed` is everything finalized so far and only ever grows.
 *
 * The next frame is sent only after the previous answer arrived, and carries ALL audio
 * queued meanwhile. The child re-reads its draft at most once per frame, so a slow phone
 * gets fewer draft updates instead of falling further and further behind.
 */
class HaasLiveProcess(
    private val command: List<String>,
    private val environment: Map<String, String>,
    private val callback: Callback,
) {
    interface Callback {
        fun onReady()
        fun onDraft(text: String)
        fun onCommitted(text: String)
        /** Seconds from a sample being queued to its answer arriving. */
        fun onDelay(seconds: Float)
    }

    private val lock = Object()
    private val pending = ArrayDeque<FloatArray>()
    private var pendingSamples = 0
    private var pendingSince = 0L
    private var process: Process? = null
    private val stderrTail = ArrayDeque<String>()

    @Volatile private var stopped = false

    /** Queue audio. Never blocks; the oldest audio is dropped past [MAX_PENDING_SAMPLES]. */
    fun feed(samples: FloatArray) {
        if (samples.isEmpty()) return
        synchronized(lock) {
            if (stopped) return
            if (pending.isEmpty()) pendingSince = System.nanoTime()
            pending.addLast(samples)
            pendingSamples += samples.size
            while (pendingSamples > MAX_PENDING_SAMPLES && pending.size > 1) {
                pendingSamples -= pending.removeFirst().size
            }
            lock.notifyAll()
        }
    }

    /** Runs the child until [stop]. Throws [IOException] if it fails or dies on its own. */
    fun run() {
        val p = ProcessBuilder(command).apply { environment().putAll(environment) }.start()
        synchronized(lock) {
            process = p
            if (stopped) p.destroy()
        }
        val stderrThread = Thread({ drainStderr(p.errorStream.bufferedReader()) }, "HaasStderr")
            .apply { isDaemon = true; start() }
        try {
            val answers = p.inputStream.bufferedReader(Charsets.UTF_8)
            val ready = answers.readLine()
            if (ready != "READY") throw IOException("no READY")
            callback.onReady()

            var committedLength = 0
            var lastDraft = ""
            while (true) {
                val (frame, queuedAt) = takeFrame() ?: return
                p.outputStream.write(encode(frame))
                p.outputStream.flush()
                val line = answers.readLine() ?: throw IOException("end of output")
                callback.onDelay((System.nanoTime() - queuedAt) / 1e9f)

                val committed = line.substringBefore('\t')
                val draft = line.substringAfter('\t', "").trim()
                if (committed.length > committedLength) {
                    val added = committed.substring(committedLength).trim()
                    committedLength = committed.length
                    if (added.isNotEmpty()) callback.onCommitted(added)
                    lastDraft = ""
                }
                if (draft != lastDraft) {
                    lastDraft = draft
                    if (draft.isNotEmpty()) callback.onDraft(draft)
                }
            }
        } catch (e: IOException) {
            if (stopped) return
            // Let a dying child finish writing its reason before destroy() closes the pipe.
            stderrThread.join(500)
            val reason = synchronized(stderrTail) { stderrTail.lastOrNull() } ?: e.message
            throw IOException("認識プロセスが停止しました ($reason)", e)
        } finally {
            p.destroy()
        }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            pending.clear()
            pendingSamples = 0
            process?.destroy()
            lock.notifyAll()
        }
    }

    private fun takeFrame(): Pair<FloatArray, Long>? = synchronized(lock) {
        while (pending.isEmpty() && !stopped) lock.wait()
        if (stopped) return null
        val out = FloatArray(pendingSamples)
        var offset = 0
        for (chunk in pending) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        pending.clear()
        pendingSamples = 0
        out to pendingSince
    }

    private fun encode(frame: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(4 + frame.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(frame.size)
        buf.asFloatBuffer().put(frame)
        return buf.array()
    }

    // The child blocks if its stderr pipe fills up, so it must always be drained.
    private fun drainStderr(reader: BufferedReader) {
        try {
            reader.forEachLine { line ->
                synchronized(stderrTail) {
                    stderrTail.addLast(line)
                    if (stderrTail.size > 20) stderrTail.removeFirst()
                }
            }
        } catch (_: IOException) {
            // Stream closed by destroy().
        }
    }

    companion object {
        // 20 s at 16 kHz. Also covers speech that arrives while the model is loading.
        // Must stay below the child's 60 s frame limit.
        private const val MAX_PENDING_SAMPLES = 16_000 * 20
    }
}
