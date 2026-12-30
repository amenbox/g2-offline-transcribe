package com.g2transcribe

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Locates and downloads the Haas-ja-v1.5 model (q8_0 GGUF, 634 MB, Apache-2.0) used by
 * [HaasSpeechEngine]. Stored under the app's private files dir / "haas".
 */
object HaasModelManager {

    private const val TAG = "HaasModel"
    private const val MODEL_NAME = "haas-ja-v1.5-q8_0.gguf"
    private const val MODEL_URL =
        "https://huggingface.co/third-intelligence/Haas-ja-v1.5-GGUF/resolve/main/$MODEL_NAME"

    sealed class Result {
        object Success : Result()
        data class Failure(val message: String) : Result()
    }

    private fun modelDir(context: Context) = File(context.filesDir, "haas")
    fun modelFile(context: Context) = File(modelDir(context), MODEL_NAME)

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

    /** Frees the space taken by models that earlier versions of the app used. */
    fun deleteOldModels(context: Context) {
        modelDir(context).listFiles()
            ?.filterNot { it.name.startsWith(MODEL_NAME) }
            ?.forEach { it.delete() }
        File(context.filesDir, "sensevoice").deleteRecursively()
    }

    // Leaving the settings screen and coming back could start a second download while the
    // first was still writing, and two writers on one .part file break it.
    private val downloadLock = Mutex()

    /** Downloads the model, continuing a previous partial download if there is one. */
    suspend fun download(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit,
    ): Result = withContext(Dispatchers.IO) {
        val waited = downloadLock.isLocked
        downloadLock.withLock {
        // The run waited for may have finished the job: do not fetch it all again.
        if (waited && isPresent(context)) return@withContext Result.Success
        modelDir(context).mkdirs()
        val target = modelFile(context)
        val part = File(target.path + ".part")
        try {
            val total = fetch(MODEL_URL, part, onProgress)
            when {
                // The connection can end early without an error: keep the part to resume from.
                total > 0 && part.length() != total -> Result.Failure(
                    "途中で切れました（${part.length() shr 20}/${total shr 20}MB）\n\nもう一度押すと続きから再開します。"
                )
                part.renameTo(target) -> Result.Success
                // Another run may already have finished and renamed it.
                !part.exists() && target.exists() && (total <= 0 || target.length() == total) -> Result.Success
                else -> {
                    target.delete()
                    if (part.renameTo(target)) Result.Success
                    else Result.Failure("保存に失敗しました。もう一度押してください。")
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "download failed", e)
            Result.Failure(
                "通信エラー: ${e.message}\n\nもう一度押すと続きから再開します。"
            )
        }
    } }

    /** Returns the full size of the file, or 0 if the server did not say. */
    private suspend fun fetch(url: String, part: File, onProgress: (Long, Long) -> Unit): Long {
        val have = part.length()
        val request = Request.Builder().url(url)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 416) {
                // "bytes */TOTAL": the part may already be the whole file (an earlier run
                // finished downloading but did not get to rename it).
                val full = response.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                if (full != null && full == have) return full
                // Nothing left to send, or the file on the server changed: start over next time.
                part.delete()
                throw IOException("HTTP 416")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("空レスポンス")
            // A server that ignores Range answers 200 with the whole file.
            val resumed = response.code == 206
            var done = if (resumed) have else 0L
            val length = body.contentLength()
            val total = if (length >= 0) done + length else 0L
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
            return total
        }
    }
}
