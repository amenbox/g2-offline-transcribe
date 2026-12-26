package com.g2transcribe

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Investigation build only: a timeline of what the mic does from the moment listening starts,
 * written to the logs folder (so it can be exported from the log screen) and summarised on the
 * phone screen. Times are seconds since [begin].
 */
object MicTrace {
    private const val TAG = "MicTrace"
    private var t0 = 0L
    private var writer: FileWriter? = null
    @Volatile var summary = ""
        private set
    private var opened = ""
    private var firstData = ""
    private var firstSound = ""
    var onChanged: (() -> Unit)? = null
    /** Set by [begin]: the next data and the next real sound get timed again. */
    @Volatile var needData = false
    @Volatile var needSound = false

    @Synchronized
    fun begin(context: Context, why: String) {
        t0 = SystemClock.elapsedRealtime()
        opened = ""; firstData = ""; firstSound = ""
        needData = true; needSound = true
        if (writer == null) {
            try {
                val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
                val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                writer = FileWriter(File(dir, "マイク調査-$name.txt"), true)
            } catch (e: Exception) { Log.w(TAG, "log file: ${e.message}") }
        }
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        write("==== $why ($clock) ====")
        updateSummary()
    }

    fun elapsed(): String = String.format(Locale.US, "%.2f", (SystemClock.elapsedRealtime() - t0) / 1000f)

    @Synchronized
    fun event(text: String) = write("${elapsed()}s  $text")

    /** On resume, the mic was never closed. */
    fun keptOpen() { opened = "継続"; updateSummary() }

    fun opened() { opened = elapsed(); event("録音を開いた"); updateSummary() }
    fun firstData() { needData = false; firstData = elapsed(); event("最初のデータが届いた"); updateSummary() }
    fun firstSound(level: Int) { needSound = false; firstSound = elapsed(); event("最初の音（無音でない）が届いた level=$level"); updateSummary() }

    fun describe(d: AudioDeviceInfo?): String =
        if (d == null) "なし" else "${d.productName}(type=${d.type} id=${d.id} addr=${d.address})"

    private fun updateSummary() {
        summary = "調査: 開く ${opened.ifEmpty { "-" }}s / データ ${firstData.ifEmpty { "-" }}s / 音 ${firstSound.ifEmpty { "-" }}s"
        onChanged?.invoke()
    }

    private fun write(line: String) {
        Log.i(TAG, line)
        try { writer?.apply { write(line + "\n"); flush() } } catch (_: Exception) {}
    }
}
