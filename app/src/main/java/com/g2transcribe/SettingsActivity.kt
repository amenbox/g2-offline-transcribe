package com.g2transcribe

import android.app.AlarmManager
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private var needsRestart = false
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "stt_engine" || key == "mic_source") needsRestart = true
        if (key == HaasModelManager.PREF_MODEL || key == HaasTuning.PREF_SPEED) markRestartIfHaas()
    }
    private var senseVoiceStatusView: TextView? = null
    private var senseVoiceButton: Button? = null
    @Volatile private var senseVoiceDownloading = false
    private var haasStatusView: TextView? = null
    private var haasButton: Button? = null
    private var haasMeasureButton: Button? = null
    private var haasBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
            setBackgroundColor(0xFF121212.toInt())
        }

        val titleView = TextView(this).apply {
            text = getString(R.string.settings_title)
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, 32)
        }
        layout.addView(titleView)

        val saveLogSwitch = Switch(this).apply {
            text = getString(R.string.pref_save_log)
            setTextColor(0xFFFFFFFF.toInt())
            isChecked = prefs.getBoolean("save_log", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("save_log", checked).apply()
            }
        }
        layout.addView(saveLogSwitch)

        val openLogsButton = Button(this).apply {
            text = getString(R.string.pref_open_logs)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF1F3D5C.toInt())
            setOnClickListener { startActivity(Intent(this@SettingsActivity, LogsActivity::class.java)) }
        }
        layout.addView(openLogsButton)

        val timeoutLabel = TextView(this).apply {
            val sec = prefs.getInt("display_timeout", 5)
            text = "${getString(R.string.pref_display_timeout)}: ${if (sec == 0) "OFF" else "${sec}秒"}"
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 48, 0, 8)
        }
        layout.addView(timeoutLabel)

        val timeoutHint = TextView(this).apply {
            text = getString(R.string.pref_display_timeout_off)
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        }
        layout.addView(timeoutHint)

        val timeoutSeek = SeekBar(this).apply {
            max = 30
            progress = prefs.getInt("display_timeout", 5)
            setPadding(0, 16, 0, 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    prefs.edit().putInt("display_timeout", value).apply()
                    timeoutLabel.text = "${getString(R.string.pref_display_timeout)}: ${if (value == 0) "OFF" else "${value}秒"}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(timeoutSeek)

        val engineLabel = TextView(this).apply {
            text = getString(R.string.pref_stt_engine)
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 64, 0, 8)
        }
        layout.addView(engineLabel)

        val current = prefs.getString("stt_engine", DEFAULT_ENGINE) ?: DEFAULT_ENGINE
        val engineOptions = buildList {
            add("android" to getString(R.string.pref_stt_engine_android))
            if (isPixel10()) add("mlkit" to getString(R.string.pref_stt_engine_mlkit))
            add("sensevoice" to getString(R.string.pref_stt_engine_sensevoice))
            if (HaasModelManager.isSupported(this@SettingsActivity)) {
                add("haas" to getString(R.string.pref_stt_engine_haas))
            }
        }
        val engineGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            engineOptions.forEach { (value, label) ->
                addView(RadioButton(this@SettingsActivity).apply {
                    id = value.hashCode()
                    text = label
                    setTextColor(0xFFFFFFFF.toInt())
                    tag = value
                    isChecked = (value == current)
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                val tag = group.findViewById<RadioButton>(checkedId)?.tag as? String
                if (tag != null) {
                    prefs.edit().putString("stt_engine", tag).apply()
                }
            }
        }
        layout.addView(engineGroup)

        val micLabel = TextView(this).apply {
            text = getString(R.string.pref_mic_source)
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 48, 0, 8)
        }
        layout.addView(micLabel)

        val micHint = TextView(this).apply {
            text = getString(R.string.pref_mic_source_summary)
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, 8)
        }
        layout.addView(micHint)

        val currentMic = prefs.getString("mic_source", DEFAULT_MIC_SOURCE) ?: DEFAULT_MIC_SOURCE
        val micGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            listOf(
                "g2"    to getString(R.string.pref_mic_source_g2),
                "phone" to getString(R.string.pref_mic_source_phone),
                "external" to getString(R.string.pref_mic_source_external),
            ).forEach { (value, label) ->
                addView(RadioButton(this@SettingsActivity).apply {
                    id = ("mic_" + value).hashCode()
                    text = label
                    setTextColor(0xFFFFFFFF.toInt())
                    tag = value
                    isChecked = (value == currentMic)
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                val tag = group.findViewById<RadioButton>(checkedId)?.tag as? String
                if (tag != null) {
                    prefs.edit().putString("mic_source", tag).apply()
                }
            }
        }
        layout.addView(micGroup)

        // ---- SenseVoice model management ----
        val svLabel = TextView(this).apply {
            text = getString(R.string.pref_sensevoice_model)
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 48, 0, 8)
        }
        layout.addView(svLabel)

        val svHint = TextView(this).apply {
            text = getString(R.string.pref_sensevoice_model_summary)
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, 8)
        }
        layout.addView(svHint)

        senseVoiceStatusView = TextView(this).apply {
            text = senseVoiceStatusText()
            textSize = 13f
            setTextColor(0xFFAAAAAA.toInt())
            setPadding(0, 0, 0, 8)
        }
        layout.addView(senseVoiceStatusView)

        senseVoiceButton = Button(this).apply {
            text = if (SenseVoiceModelManager.isPresent(this@SettingsActivity))
                getString(R.string.pref_sensevoice_redownload)
            else
                getString(R.string.pref_sensevoice_download)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF1F3D5C.toInt())
            setOnClickListener { startSenseVoiceDownload() }
        }
        layout.addView(senseVoiceButton)

        if (HaasModelManager.isSupported(this)) addHaasSection(layout)

        // ScrollView wrap so bottom controls stay reachable as engine sections grow.
        val scroll = ScrollView(this).apply { addView(layout) }
        setContentView(scroll)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (haasBusy) {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.pref_haas_leave_title)
                        .setMessage(R.string.pref_haas_leave_message)
                        .setPositiveButton(R.string.pref_haas_leave_stay, null)
                        .setNegativeButton(R.string.pref_sensevoice_dl_leave_cancel) { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                } else if (senseVoiceDownloading) {
                    // Leaving mid-download would kill the coroutine, leaving
                    // partial files. Give the user an explicit choice; if they
                    // still leave, the next launch will clean up via the
                    // marker check in SenseVoiceModelManager.
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.pref_sensevoice_dl_leave_title)
                        .setMessage(R.string.pref_sensevoice_dl_leave_message)
                        .setPositiveButton(R.string.pref_sensevoice_dl_leave_stay, null)
                        .setNegativeButton(R.string.pref_sensevoice_dl_leave_cancel) { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                } else if (needsRestart) {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.engine_switch_title)
                        .setMessage(R.string.engine_switch_message)
                        .setPositiveButton(R.string.engine_switch_restart_now) { _, _ -> restartForEngineSwap() }
                        .setNegativeButton(R.string.engine_switch_later) { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                } else {
                    finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onPause() {
        super.onPause()
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    private fun restartForEngineSwap() {
        startService(Intent(this, TranscribeService::class.java).apply {
            action = TranscribeService.ACTION_SHUTDOWN
        })
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val pi = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        (getSystemService(ALARM_SERVICE) as AlarmManager)
            .set(AlarmManager.RTC, System.currentTimeMillis() + 1500, pi)
        finishAffinity()
        Process.killProcess(Process.myPid())
    }

    private fun senseVoiceStatusText(): String {
        return if (SenseVoiceModelManager.isPresent(this)) {
            val mb = SenseVoiceModelManager.totalSizeBytes(this) / 1_048_576
            getString(R.string.pref_sensevoice_status_present, mb)
        } else {
            getString(R.string.pref_sensevoice_status_absent)
        }
    }

    private fun startSenseVoiceDownload() {
        val button = senseVoiceButton ?: return
        val status = senseVoiceStatusView ?: return
        button.isEnabled = false
        button.text = getString(R.string.pref_sensevoice_downloading)
        senseVoiceDownloading = true
        lifecycleScope.launch {
            val result = try {
                SenseVoiceModelManager.downloadAll(
                    this@SettingsActivity,
                    object : SenseVoiceModelManager.ProgressListener {
                        override fun onProgress(message: String, bytesDownloaded: Long, totalBytes: Long) {
                            val mb = bytesDownloaded / 1_048_576
                            val totalMb = if (totalBytes > 0) totalBytes / 1_048_576 else -1
                            val text = if (totalMb > 0) "$message ${mb}/${totalMb}MB" else "$message ${mb}MB"
                            runOnUiThread { button.text = text }
                        }
                    },
                )
            } finally {
                senseVoiceDownloading = false
            }
            withContext(Dispatchers.Main) {
                button.isEnabled = true
                when (result) {
                    is SenseVoiceModelManager.Result.Success -> {
                        button.text = getString(R.string.pref_sensevoice_redownload)
                        status.text = senseVoiceStatusText()
                        if (PreferenceManager.getDefaultSharedPreferences(this@SettingsActivity)
                                .getString("stt_engine", DEFAULT_ENGINE) == "sensevoice") {
                            needsRestart = true
                        }
                    }
                    is SenseVoiceModelManager.Result.Failure -> {
                        button.text = getString(R.string.pref_sensevoice_download)
                        AlertDialog.Builder(this@SettingsActivity)
                            .setTitle(R.string.pref_sensevoice_download_failed)
                            .setMessage(result.message)
                            .setPositiveButton(R.string.dialog_close, null)
                            .show()
                    }
                }
            }
        }
    }

    // ---- Haas model and speed ----

    private fun addHaasSection(layout: LinearLayout) {
        layout.addView(sectionTitle(R.string.pref_haas_model))
        layout.addView(sectionHint(R.string.pref_haas_model_summary))
        layout.addView(choiceGroup(
            HaasModelManager.PREF_MODEL, HaasModelManager.selected(this).id,
            listOf(
                HaasModelManager.Model.Q8.id to getString(R.string.pref_haas_model_q8),
                HaasModelManager.Model.Q4.id to getString(R.string.pref_haas_model_q4),
            ),
        ) { refreshHaasSection() })
        haasStatusView = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFAAAAAA.toInt())
            setPadding(0, 0, 0, 8)
        }
        layout.addView(haasStatusView)
        haasButton = actionButton { startHaasDownload() }
        layout.addView(haasButton)

        layout.addView(sectionTitle(R.string.pref_haas_speed))
        layout.addView(choiceGroup(
            HaasTuning.PREF_SPEED, HaasTuning.speed(this).id,
            listOf(
                HaasTuning.Speed.FAST.id to getString(R.string.pref_haas_speed_fast),
                HaasTuning.Speed.ACCURATE.id to getString(R.string.pref_haas_speed_accurate),
            ),
        ) {})
        layout.addView(sectionHint(R.string.pref_haas_measure_summary))
        haasMeasureButton = actionButton { startHaasMeasurement() }
        layout.addView(haasMeasureButton)
        refreshHaasSection()
    }

    private fun sectionTitle(textRes: Int) = TextView(this).apply {
        text = getString(textRes)
        textSize = 16f
        setTextColor(0xFFFFFFFF.toInt())
        setPadding(0, 48, 0, 8)
    }

    private fun sectionHint(textRes: Int) = TextView(this).apply {
        text = getString(textRes)
        textSize = 12f
        setTextColor(0xFF888888.toInt())
        setPadding(0, 0, 0, 8)
    }

    private fun actionButton(onClick: () -> Unit) = Button(this).apply {
        setTextColor(0xFFFFFFFF.toInt())
        setBackgroundColor(0xFF1F3D5C.toInt())
        setOnClickListener { onClick() }
    }

    private fun choiceGroup(
        prefKey: String,
        current: String,
        options: List<Pair<String, String>>,
        onChanged: () -> Unit,
    ) = RadioGroup(this).apply {
        orientation = RadioGroup.VERTICAL
        options.forEach { (value, label) ->
            addView(RadioButton(this@SettingsActivity).apply {
                id = "$prefKey/$value".hashCode()
                text = label
                setTextColor(0xFFFFFFFF.toInt())
                tag = value
                isChecked = (value == current)
            })
        }
        setOnCheckedChangeListener { group, checkedId ->
            val value = group.findViewById<RadioButton>(checkedId)?.tag as? String
            if (value != null) {
                PreferenceManager.getDefaultSharedPreferences(this@SettingsActivity)
                    .edit().putString(prefKey, value).apply()
                onChanged()
            }
        }
    }

    private fun refreshHaasSection() {
        val present = HaasModelManager.isPresent(this)
        haasStatusView?.text = if (present) {
            val mb = HaasModelManager.modelFile(this).length() / 1_048_576
            getString(R.string.pref_sensevoice_status_present, mb)
        } else {
            getString(R.string.pref_sensevoice_status_absent)
        }
        // The buttons show progress while a job runs; leave them alone until it ends.
        if (haasBusy) return
        haasButton?.isEnabled = true
        haasButton?.text = getString(
            if (present) R.string.pref_sensevoice_redownload else R.string.pref_haas_download
        )
        haasMeasureButton?.isEnabled = present
        haasMeasureButton?.text = getString(R.string.pref_haas_measure)
    }

    private fun startHaasDownload() {
        val button = haasButton ?: return
        val model = HaasModelManager.selected(this)
        button.isEnabled = false
        button.text = getString(R.string.pref_sensevoice_downloading)
        haasMeasureButton?.isEnabled = false
        haasBusy = true
        lifecycleScope.launch {
            val result = try {
                HaasModelManager.download(this@SettingsActivity, model) { done, total ->
                    runOnUiThread { button.text = "${model.id} ${done shr 20}/${total shr 20}MB" }
                }
            } finally {
                haasBusy = false
            }
            refreshHaasSection()
            when (result) {
                is SenseVoiceModelManager.Result.Success -> markRestartIfHaas()
                is SenseVoiceModelManager.Result.Failure ->
                    showMessage(R.string.pref_sensevoice_download_failed, result.message)
            }
        }
    }

    private fun startHaasMeasurement() {
        val button = haasMeasureButton ?: return
        button.isEnabled = false
        haasButton?.isEnabled = false
        haasBusy = true
        lifecycleScope.launch {
            val results = try {
                HaasTuning.measure(this@SettingsActivity) { threads ->
                    runOnUiThread { button.text = getString(R.string.pref_haas_measuring, threads) }
                }
            } finally {
                haasBusy = false
            }
            refreshHaasSection()
            val best = results.maxByOrNull { it.timesRealTime }
            if (best == null) {
                showMessage(R.string.pref_haas_measure, getString(R.string.pref_haas_measure_failed))
            } else {
                markRestartIfHaas()
                val lines = results.joinToString("\n") {
                    getString(R.string.pref_haas_measure_line, it.threads, it.timesRealTime) +
                        if (it == best) " ←" else ""
                }
                showMessage(R.string.pref_haas_measure_done, lines)
            }
        }
    }

    private fun markRestartIfHaas() {
        val engine = PreferenceManager.getDefaultSharedPreferences(this)
            .getString("stt_engine", DEFAULT_ENGINE)
        if (engine == "haas") needsRestart = true
    }

    private fun showMessage(titleRes: Int, message: String) {
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.dialog_close, null)
            .show()
    }

    private fun isPixel10(): Boolean {
        // Pixel 10 family — enables ML Kit GenAI Speech Recognition Advanced mode.
        // Basic mode is intentionally not offered because it's the same SODA engine
        // as the standard Android option, so it would add nothing.
        val model = android.os.Build.MODEL ?: ""
        return model.startsWith("Pixel 10", ignoreCase = true)
    }

    companion object {
        const val DEFAULT_ENGINE = "android"
        const val DEFAULT_MIC_SOURCE = "g2"
    }
}
