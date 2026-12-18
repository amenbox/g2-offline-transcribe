package com.g2transcribe

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Locates and downloads the Haas-ja-v1.5 model (q4_k GGUF, 344 MB, Apache-2.0) used by
 * [HaasSpeechEngine]. Stored under the app's private files dir / "haas".
 */
object HaasModelManager {

    private const val TAG = "HaasModel"
    private const val MODEL_NAME = "haas-ja-v1.5-q4_k.gguf"
    private const val MODEL_URL =
        "https://huggingface.co/third-intelligence/Haas-ja-v1.5-GGUF/resolve/main/$MODEL_NAME"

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
    fun totalSizeBytes(context: Context): Long = modelFile(context).length()

    suspend fun download(
        context: Context,
        progress: SenseVoiceModelManager.ProgressListener,
    ): SenseVoiceModelManager.Result = withContext(Dispatchers.IO) {
        modelDir(context).mkdirs()
        try {
            SenseVoiceModelManager.downloadTo(MODEL_URL, modelFile(context), "Haas", progress)
        } catch (e: IOException) {
            Log.w(TAG, "download failed", e)
            SenseVoiceModelManager.Result.Failure("通信エラー: ${e.message}")
        }
    }
}
