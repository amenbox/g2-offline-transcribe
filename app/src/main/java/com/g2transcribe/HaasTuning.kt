package com.g2transcribe

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/** Speed settings for [HaasSpeechEngine], and the measurement that picks the thread count. */
object HaasTuning {

    private const val TAG = "HaasTuning"
    const val PREF_SPEED = "haas_speed"
    private const val DEFAULT_THREADS = 4

    /** How a live stream is cut into phrases and how often the open phrase is re-read. */
    enum class Speed(
        val id: String,
        val pauseSeconds: String,
        val maxPhraseSeconds: String,
        val draftIntervalSeconds: String,
    ) {
        FAST("fast", "0.5", "5", "0.8"),
        ACCURATE("accurate", "0.6", "8", "0.25"),
    }

    fun speed(context: Context): Speed {
        val id = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_SPEED, null)
        return Speed.entries.firstOrNull { it.id == id } ?: Speed.FAST
    }

    private fun threadsKey(model: HaasModelManager.Model) = "haas_threads_${model.id}"

    fun threads(context: Context, model: HaasModelManager.Model): Int =
        PreferenceManager.getDefaultSharedPreferences(context).getInt(threadsKey(model), DEFAULT_THREADS)

    data class Measurement(val threads: Int, val timesRealTime: Float)

    /**
     * Times the selected model with different thread counts and saves the fastest. The best
     * count depends on the mix of big and small cores, so it has to be measured.
     */
    suspend fun measure(
        context: Context,
        onProgress: (threads: Int) -> Unit,
    ): List<Measurement> = withContext(Dispatchers.IO) {
        val model = HaasModelManager.selected(context)
        val wav = File(context.cacheDir, "haas-benchmark.wav")
        wav.writeBytes(noiseWav(seconds = 5))
        val cores = Runtime.getRuntime().availableProcessors()
        val results = (3..minOf(cores, 7)).mapNotNull { threads ->
            onProgress(threads)
            timesRealTime(context, model, wav, threads)?.let { Measurement(threads, it) }
        }
        wav.delete()
        results.maxByOrNull { it.timesRealTime }?.let { best ->
            PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putInt(threadsKey(model), best.threads).apply()
        }
        results
    }

    private fun timesRealTime(
        context: Context, model: HaasModelManager.Model, wav: File, threads: Int,
    ): Float? = try {
        val process = ProcessBuilder(
            HaasModelManager.binary(context).absolutePath,
            "-m", HaasModelManager.modelFile(context, model).absolutePath,
            "-f", wav.absolutePath,
            "--backend", "cpu", "--threads", "$threads", "--warmup", "1", "--repeat", "5",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor()
        Log.i(TAG, "threads=$threads: ${output.trim()}")
        RTFX.find(output)?.groupValues?.get(1)?.toFloatOrNull()
    } catch (e: IOException) {
        Log.w(TAG, "measure failed", e)
        null
    }

    private val RTFX = Regex("""RTFx ([0-9.]+)""")

    // Nearly all the time goes into the encoder, whose cost depends only on the audio length.
    private fun noiseWav(seconds: Int): ByteArray {
        val rate = 16_000
        val dataBytes = seconds * rate * 2
        val random = Random(0)
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1)                    // PCM, mono
            putInt(rate); putInt(rate * 2)
            putShort(2); putShort(16)                   // block align, bits per sample
            put("data".toByteArray()); putInt(dataBytes)
            repeat(seconds * rate) { putShort(random.nextInt(-2000, 2000).toShort()) }
        }.array()
    }
}
