package com.g2transcribe

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Locates and downloads the Haas-ja-v1.5 models (GGUF, Apache-2.0) used by
 * [HaasSpeechEngine]. Stored under the app's private files dir / "haas".
 */
object HaasModelManager {

    private const val TAG = "HaasModel"
    private const val BASE_URL =
        "https://huggingface.co/third-intelligence/Haas-ja-v1.5-GGUF/resolve/main/"
    const val PREF_MODEL = "haas_model"

    enum class Model(val id: String, val fileName: String) {
        Q8("q8_0", "haas-ja-v1.5-q8_0.gguf"),
        Q4("q4_k", "haas-ja-v1.5-q4_k.gguf"),
    }

    fun selected(context: Context): Model {
        val id = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_MODEL, null)
        return Model.entries.firstOrNull { it.id == id } ?: Model.Q8
    }

    private fun modelDir(context: Context) = File(context.filesDir, "haas")
    fun modelFile(context: Context, model: Model = selected(context)) =
        File(modelDir(context), model.fileName)

    /**
     * The `haas-gguf` executable. Android only allows running executables from the native
     * library dir, and only extracts files named lib*.so there, hence the name.
     */
    fun binary(context: Context) =
        File(context.applicationInfo.nativeLibraryDir, "libhaas_gguf.so")

    /** Whether this build contains the binary and the CPU has the instructions it uses. */
    fun isSupported(context: Context): Boolean =
        binary(context).exists() && cpuFeatures().containsAll(listOf("asimddp", "i8mm", "asimdhp"))

    private fun cpuFeatures(): Set<String> = try {
        File("/proc/cpuinfo").readLines()
            .firstOrNull { it.startsWith("Features") }
            ?.substringAfter(':')?.trim()?.split(' ')?.toSet().orEmpty()
    } catch (e: IOException) {
        Log.w(TAG, "cpuinfo: ${e.message}")
        emptySet()
    }

    // The download goes to a .part file that is renamed once complete, so the final name
    // existing means the file is whole.
    fun isPresent(context: Context): Boolean = modelFile(context).exists()

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /** Downloads [model], continuing a previous partial download if there is one. */
    suspend fun download(
        context: Context,
        model: Model,
        onProgress: (done: Long, total: Long) -> Unit,
    ): SenseVoiceModelManager.Result = withContext(Dispatchers.IO) {
        modelDir(context).mkdirs()
        val target = modelFile(context, model)
        val part = File(target.path + ".part")
        try {
            fetch(BASE_URL + model.fileName, part, onProgress)
            if (part.renameTo(target)) SenseVoiceModelManager.Result.Success
            else SenseVoiceModelManager.Result.Failure("リネーム失敗")
        } catch (e: IOException) {
            Log.w(TAG, "download failed", e)
            SenseVoiceModelManager.Result.Failure(
                "通信エラー: ${e.message}\n\nもう一度押すと続きから再開します。"
            )
        }
    }

    private suspend fun fetch(url: String, part: File, onProgress: (Long, Long) -> Unit) {
        val have = part.length()
        val request = Request.Builder().url(url)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 416) {
                // Nothing left to send, or the file on the server changed: start over next time.
                part.delete()
                throw IOException("HTTP 416")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("空レスポンス")
            // A server that ignores Range answers 200 with the whole file.
            val resumed = response.code == 206
            var done = if (resumed) have else 0L
            val total = done + body.contentLength()
            FileOutputStream(part, resumed).use { output ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var reportedMb = -1L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        done += read
                        if (done shr 20 != reportedMb) {
                            reportedMb = done shr 20
                            onProgress(done, total)
                        }
                    }
                }
            }
        }
    }
}
