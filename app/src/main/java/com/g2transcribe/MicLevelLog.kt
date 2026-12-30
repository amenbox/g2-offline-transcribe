package com.g2transcribe

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Investigation build only: one line per second with what the phone-side mic delivers, to find
 * out how a muted Jabra differs from a quiet room. Written to the logs folder.
 */
class MicLevelLog(context: Context, private val onSummary: (String) -> Unit) {
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val writer: FileWriter? = try {
        val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        FileWriter(File(dir, "マイク調査-$name.txt"), true)
    } catch (e: Exception) { Log.w("MicLevelLog", "log file: ${e.message}"); null }

    private var samples = 0
    private var nonZero = 0
    private var peak = 0
    private var sum = 0L
    private var changes = 0
    private var last = 0
    private var lines = 0

    @Synchronized
    fun add(pcm: ByteArray) {
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
            val a = kotlin.math.abs(v)
            if (v != 0) nonZero++
            if (v != last) changes++
            if (a > peak) peak = a
            sum += a
            last = v
            samples++
            i += 2
        }
        if (samples < 16_000) return
        val summary = String.format(
            Locale.US, "最大%d 平均%.2f 0以外%.1f%% 変化%.1f%%",
            peak, sum.toDouble() / samples, 100.0 * nonZero / samples, 100.0 * changes / samples,
        )
        samples = 0; nonZero = 0; peak = 0; sum = 0; changes = 0
        event(summary)
        onSummary("調査: $summary")
    }

    @Synchronized
    fun event(text: String) {
        if (lines++ > 3_600) return
        try { writer?.apply { write("${clock.format(Date())}  $text\n"); flush() } } catch (_: Exception) {}
    }

    @Synchronized
    fun close() { try { writer?.close() } catch (_: Exception) {} }
}
