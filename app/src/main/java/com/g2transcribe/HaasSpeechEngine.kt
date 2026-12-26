package com.g2transcribe

import android.content.Context
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Japanese ASR powered by Third Intelligence's Haas-ja-v1.5 (GGUF), run by the
 * official `haas-gguf` binary as a child process (see [HaasLiveProcess]).
 *
 * Uses the "draft" live method: the phrase in progress is re-read as a whole and shown as
 * a partial, then read once more and committed when the speaker pauses. The model's native
 * streaming method is much heavier per second of audio, too much for a phone CPU to assume.
 */
class HaasSpeechEngine(
    private val context: Context,
    private val listener: Listener,
) {
    /** Called on a background thread, except for failures found while starting. */
    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        /** How far recognition is behind the audio. */
        fun onDelay(seconds: Float)
        fun onUnavailable(reason: String)
    }

    private var thread: Thread? = null
    @Volatile private var running = false
    val isRunning get() = running
    @Volatile private var live: HaasLiveProcess? = null

    fun start() {
        if (running) return
        if (!HaasModelManager.isSupported(context)) {
            listener.onUnavailable("この端末またはビルドは未対応")
            return
        }
        if (!HaasModelManager.isPresent(context)) {
            listener.onUnavailable("モデル未ダウンロード（設定→ダウンロード）")
            return
        }
        running = true
        thread = Thread({ runWithRestart() }, "HaasEngine").also { it.start() }
    }

    private fun runWithRestart() {
        while (running) {
            val startedAt = System.currentTimeMillis()
            val session = newSession()
            live = session
            if (!running) return
            try {
                session.run()
                return
            } catch (e: IOException) {
                Log.e(TAG, "haas-gguf failed", e)
                // Died after working for a while (e.g. killed for memory): try again.
                // Died right away: it would only fail the same way.
                if (System.currentTimeMillis() - startedAt < MIN_UPTIME_FOR_RESTART_MS) {
                    running = false
                    listener.onUnavailable("認識の起動失敗: ${e.message}")
                }
            }
        }
    }

    private fun newSession(): HaasLiveProcess {
        val speed = HaasTuning.speed(context)
        return HaasLiveProcess(
            command = listOf(
                HaasModelManager.binary(context).absolutePath,
                "-m", HaasModelManager.modelFile(context).absolutePath,
                "--backend", "cpu",
                "--threads", HaasTuning.threads(context).toString(),
                "--live-stdin", "--method", "draft",
                "--pause", speed.pauseSeconds, "--max-phrase", speed.maxPhraseSeconds,
            ),
            // Added to haas-gguf by tools/build-haas-gguf.sh.
            environment = mapOf("HAAS_READ_INTERVAL" to speed.draftIntervalSeconds),
            callback = callback,
        )
    }

    private val callback = object : HaasLiveProcess.Callback {
        private var worstDelay = 0f
        private var lastReportAt = 0L

        override fun onReady() { Log.i(TAG, "model ready"); MicTrace.event("Haasの準備完了") }
        override fun onDraft(text: String) { listener.onPartial(text) }
        override fun onCommitted(text: String) { listener.onFinal(text) }
        override fun onDelay(seconds: Float) {
            worstDelay = maxOf(worstDelay, seconds)
            val now = System.currentTimeMillis()
            if (now - lastReportAt < DELAY_REPORT_INTERVAL_MS) return
            listener.onDelay(worstDelay)
            worstDelay = 0f
            lastReportAt = now
        }
    }

    fun acceptAudio(pcm: ByteArray) {
        if (!running) return
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        live?.feed(FloatArray(shorts.remaining()) { shorts.get(it) / 32768f })
    }

    /** Feeds silence so the sentence in progress is finished off. */
    fun feedSilence(seconds: Float) {
        if (!running) return
        live?.feed(FloatArray((seconds * 16000).toInt()))
    }

    fun stop() {
        running = false
        live?.stop()
        live = null
        thread = null
    }

    companion object {
        private const val TAG = "HaasSpeechEngine"
        private const val MIN_UPTIME_FOR_RESTART_MS = 30_000L
        private const val DELAY_REPORT_INTERVAL_MS = 1_000L
    }
}
