package com.g2transcribe

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.ViewGroup
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lists transcript log files written by [TranscribeService] when the "save log"
 * preference is enabled. Tap a file to view; long-press to delete a single file;
 * use the "全部削除" button to clear all at once. The ticked logs can be
 * exported as one text file, saved to a chosen place or shared with another app.
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var listContainer: LinearLayout
    private lateinit var deleteAllButton: Button
    private lateinit var selectAllButton: Button
    private lateinit var exportButton: Button
    private val selected = mutableSetOf<String>() // File names

    // The export waiting for the user to pick where to save it.
    private var exportName: String? = null
    private val saveExport =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri != null) writeExportTo(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.logs_title)
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, 16)
        })

        exportName = savedInstanceState?.getString(STATE_EXPORT_NAME)

        savedInstanceState?.getStringArrayList(STATE_SELECTED)?.let { selected.addAll(it) }

        selectAllButton = Button(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF333333.toInt())
            setOnClickListener {
                val names = logFiles().map { it.name }
                if (selected.containsAll(names)) selected.clear() else selected.addAll(names)
                rebuildList()
            }
        }
        root.addView(selectAllButton)

        exportButton = Button(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF1F3D5C.toInt())
            setOnClickListener { export(logFiles().filter { it.name in selected }) }
        }
        root.addView(exportButton)

        deleteAllButton = Button(this).apply {
            text = getString(R.string.logs_delete_all)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF6E1F1F.toInt())
            setOnClickListener { confirmDeleteAll() }
        }
        root.addView(deleteAllButton)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 24, 0, 0)
        }
        root.addView(listContainer)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF121212.toInt())
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(root)
        }
        setContentView(scroll)

        rebuildList()
    }

    private fun logFiles(): List<File> {
        val dir = File(getExternalFilesDir(null), "logs")
        return dir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    private fun rebuildList() {
        listContainer.removeAllViews()
        val files = logFiles()
        val buttons = if (files.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        deleteAllButton.visibility = buttons
        selectAllButton.visibility = buttons
        exportButton.visibility = buttons
        selected.retainAll(files.map { it.name }.toSet())
        updateSelectionButtons(files.size)

        if (files.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = getString(R.string.logs_empty)
                setTextColor(0xFF888888.toInt())
                textSize = 14f
                setPadding(0, 24, 0, 0)
            })
            return
        }
        files.forEach { file ->
            listContainer.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(buildCheckBox(file, files.size))
                addView(buildFileRow(file), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
    }

    private fun buildCheckBox(file: File, total: Int) = CheckBox(this).apply {
        contentDescription = file.nameWithoutExtension
        buttonTintList = android.content.res.ColorStateList.valueOf(0xFF5CFF9D.toInt())
        isChecked = file.name in selected
        setOnCheckedChangeListener { _, checked ->
            if (checked) selected.add(file.name) else selected.remove(file.name)
            updateSelectionButtons(total)
        }
    }

    private fun updateSelectionButtons(total: Int) {
        selectAllButton.setText(
            if (selected.size == total) R.string.logs_select_none else R.string.logs_select_all
        )
        exportButton.isEnabled = selected.isNotEmpty()
        exportButton.alpha = if (selected.isEmpty()) 0.4f else 1f
        exportButton.text = getString(R.string.logs_export_selected, selected.size)
    }

    private fun buildFileRow(file: File): TextView {
        val relativeTime = DateUtils.getRelativeTimeSpanString(
            file.lastModified(),
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
        )
        return TextView(this).apply {
            text = "${file.nameWithoutExtension}\n$relativeTime · ${file.length()}B"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            setLineSpacing(8f, 1f)
            setPadding(20, 28, 20, 28)
            val attrs = intArrayOf(android.R.attr.selectableItemBackground)
            val ta = context.obtainStyledAttributes(attrs)
            setBackgroundResource(ta.getResourceId(0, 0))
            ta.recycle()
            isClickable = true
            isFocusable = true
            setOnClickListener { showFileContent(file) }
            setOnLongClickListener {
                confirmDeleteOne(file)
                true
            }
        }
    }

    private fun showFileContent(file: File) {
        val body = try { file.readText() } catch (e: Exception) { "(読み込み失敗: ${e.message})" }
        val tv = TextView(this).apply {
            text = if (body.isBlank()) "(空のログ)" else body
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(32, 32, 32, 32)
        }
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle(file.nameWithoutExtension)
            .setView(sv)
            .setPositiveButton(getString(R.string.dialog_close), null)
            .setNegativeButton(getString(R.string.logs_export)) { _, _ ->
                export(listOf(file))
            }
            .setNeutralButton(getString(R.string.logs_delete_one)) { _, _ -> confirmDeleteOne(file) }
            .show()
    }

    // ---- Export ----

    private fun exportFile(name: String) = File(File(cacheDir, "export"), name)

    /** Puts [files] into one text file, oldest first, and asks what to do with it. */
    private fun export(files: List<File>) {
        // A single log is named after when it was recorded, several after when they are exported.
        val name = files.singleOrNull()?.let { "文字起こし_${it.name}" } ?: run {
            val now = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault()).format(Date())
            "文字起こし_${now}_${files.size}件.txt"
        }
        val target = exportFile(name)
        try {
            target.parentFile?.deleteRecursively() // Conversations shouldn't pile up in the cache
            target.parentFile?.mkdirs()
            target.bufferedWriter().use { out ->
                files.sortedBy { it.name }.forEach { file ->
                    val body = file.readText()
                    if (body.isBlank()) return@forEach
                    out.write("■ ${file.nameWithoutExtension}\n")
                    out.write(body.trimEnd() + "\n\n")
                }
            }
        } catch (e: IOException) {
            showExportError(e)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.logs_export))
            .setItems(arrayOf(getString(R.string.logs_export_save), getString(R.string.logs_export_share))) { _, which ->
                if (which == 0) {
                    exportName = name
                    saveExport.launch(name)
                } else {
                    share(target)
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    private fun writeExportTo(uri: Uri) {
        val source = exportFile(exportName ?: return)
        try {
            val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("no stream")
            output.use { out -> source.inputStream().use { it.copyTo(out) } }
            Toast.makeText(this, R.string.logs_export_saved, Toast.LENGTH_SHORT).show()
        } catch (e: IOException) {
            showExportError(e)
        }
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.export", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(null, uri)
        startActivity(Intent.createChooser(send, null))
    }

    private fun showExportError(e: IOException) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.logs_export_failed))
            .setMessage(e.message)
            .setPositiveButton(getString(R.string.dialog_close), null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_EXPORT_NAME, exportName)
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected))
    }

    private fun confirmDeleteOne(file: File) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.logs_delete_one_title))
            .setMessage(file.nameWithoutExtension)
            .setPositiveButton(getString(R.string.logs_delete_one)) { _, _ ->
                file.delete()
                rebuildList()
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    private fun confirmDeleteAll() {
        val count = logFiles().size
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.logs_delete_all_title))
            .setMessage(getString(R.string.logs_delete_all_message, count))
            .setPositiveButton(getString(R.string.logs_delete_all)) { _, _ ->
                logFiles().forEach { it.delete() }
                rebuildList()
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    companion object {
        private const val STATE_EXPORT_NAME = "export_name"
        private const val STATE_SELECTED = "selected"
    }
}
