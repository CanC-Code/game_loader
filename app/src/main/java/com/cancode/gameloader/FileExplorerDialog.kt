package com.cancode.gameloader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ImageView
import android.graphics.BitmapFactory
import java.util.concurrent.ConcurrentHashMap
import android.text.style.ForegroundColorSpan
import android.view.HapticFeedbackConstants
import android.content.pm.ActivityInfo
import android.provider.OpenableColumns
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.method.ScrollingMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.navigation.NavigationView
import org.json.JSONObject
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import android.media.MediaPlayer
import java.io.PrintStream
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal fun MainActivity.showFileExplorerDialog() {
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(24, 16, 24, 16)
    }

    // Action bar: + File | + Folder | Expand All | Collapse All
    val actionRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, 0, 0, 12)
    }
    fun mkBtn(label: String, colorHex: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 11f
            setPadding(18, 10, 18, 10)
            setTextColor(android.graphics.Color.parseColor(colorHex))
            setBackgroundColor(android.graphics.Color.parseColor("#1e293b"))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8 }
        }

    lateinit var dialog: AlertDialog
    val treeContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun rebuildTree() {
        treeContainer.removeAllViews()
        fun addDir(dir: File, depth: Int) {
            val children = dir.listFiles()?.sortedWith(
                compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
            ) ?: emptyList()

            for (f in children) {
                val rel = f.relativeTo(internalGamesDir).path
                val row = TextView(this).apply {
                    textSize = 13f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setPadding(depth * 36 + 12, 14, 12, 14)
                    val isCurrent = (currentEditingFile?.absolutePath == f.absolutePath)
                    setBackgroundColor(
                        android.graphics.Color.parseColor(
                            if (isCurrent) "#2d2f45" else "#0f172a"
                        )
                    )
                    if (f.isDirectory) {
                        val expanded = expandedDirs.contains(rel)
                        text = "${if (expanded) "▾" else "▸"} 📁 ${f.name}/"
                        setTextColor(android.graphics.Color.parseColor("#38bdf8"))
                        setOnClickListener {
                            if (expanded) expandedDirs.remove(rel) else expandedDirs.add(rel)
                            rebuildTree()
                        }
                        setOnLongClickListener {
                            showFolderActionsDialog(f) { rebuildTree() }
                            true
                        }
                    } else {
                        text = "   📄 ${f.name}  (${f.length()}B)"
                        setTextColor(android.graphics.Color.parseColor(if (isCurrent) "#00d4aa" else "#e2e8f0"))
                        setOnClickListener {
                            openFileInEditor(f)
                            dialog.dismiss()
                        }
                        setOnLongClickListener {
                            showFileActionsDialog(f) { rebuildTree() }
                            true
                        }
                    }
                }
                treeContainer.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 2 })

                if (f.isDirectory && expandedDirs.contains(rel)) {
                    addDir(f, depth + 1)
                }
            }
        }
        addDir(internalGamesDir, 0)
        if (treeContainer.childCount == 0) {
            treeContainer.addView(TextView(this).apply {
                text = "No files yet. Tap + File or + Folder."
                setTextColor(android.graphics.Color.parseColor("#64748b"))
                setPadding(12, 24, 12, 24)
            })
        }
    }

    actionRow.addView(mkBtn("+ File", "#00d4aa") {
        promptCreateEntry(internalGamesDir, isDir = false) { rebuildTree() }
    })
    actionRow.addView(mkBtn("+ Folder", "#c792ea") {
        promptCreateEntry(internalGamesDir, isDir = true) { rebuildTree() }
    })
    actionRow.addView(mkBtn("Expand", "#e2e8f0") {
        internalGamesDir.walkTopDown().filter { it.isDirectory && it != internalGamesDir }.forEach {
            expandedDirs.add(it.relativeTo(internalGamesDir).path)
        }
        rebuildTree()
    })
    actionRow.addView(mkBtn("Collapse", "#94a3b8") {
        expandedDirs.clear()
        rebuildTree()
    })

    val scroll = android.widget.ScrollView(this).apply {
        addView(treeContainer)
    }
    container.addView(actionRow)
    container.addView(scroll, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        (resources.displayMetrics.heightPixels * 0.55).toInt()
    ))

    rebuildTree()
    dialog = AlertDialog.Builder(this)
        .setTitle("Project Files (Tap open • Hold manage)")
        .setView(container)
        .setNegativeButton("Close", null)
        .create()
    dialog.show()
}

internal fun MainActivity.openFileInEditor(f: File) {
    currentEditingFile = f
    val rel = f.relativeTo(internalGamesDir).path
    editFileName.setText(rel)
    try {
        if (FileRoutingGuard.isImage(f)) {
                        ImageViewerDialog(this, f).show()
                    } else if (FileRoutingGuard.isBinary(f)) {
                        android.widget.Toast.makeText(this, "Binary file skipped in editor: ${f.name}", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        editCodeArea.setText(f.readText())
                    }
    } catch (e: Throwable) {
        outputView.text = "Read error: ${e.message}"
    }
    val ext = f.extension.lowercase()
    if (ext in setOf("py", "html", "js", "lua")) {
        editorLang = ext
    }
    refreshEditorFileTabs()
}

internal fun MainActivity.showFolderActionsDialog(dir: File, onChanged: () -> Unit) {
    val options = arrayOf("New File Here", "New Subfolder Here", "Delete Folder")
    AlertDialog.Builder(this)
        .setTitle("Folder: ${dir.name}/")
        .setItems(options) { _, which ->
            when (which) {
                0 -> promptCreateEntry(dir, isDir = false, onChanged)
                1 -> promptCreateEntry(dir, isDir = true, onChanged)
                2 -> {
                    AlertDialog.Builder(this)
                        .setTitle("Delete ${dir.name}/?")
                        .setMessage("This will permanently delete this folder and all files inside it.")
                        .setPositiveButton("Delete") { _, _ ->
                            dir.deleteRecursively()
                            expandedDirs.remove(dir.relativeTo(internalGamesDir).path)
                            refreshEditorFileTabs()
                            refreshList()
                            onChanged()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }
        .show()
}

internal fun MainActivity.showFileActionsDialog(file: File, onChanged: () -> Unit) {
    val rel = file.relativeTo(internalGamesDir).path
    val options = arrayOf("Open / Edit", "Rename", "Info", "Delete")
    AlertDialog.Builder(this)
        .setTitle(rel)
        .setItems(options) { _, which ->
            when (which) {
                0 -> openFileInEditor(file)
                1 -> {
                    val input = EditText(this).apply { setText(file.name) }
                    AlertDialog.Builder(this)
                        .setTitle("Rename File")
                        .setView(input)
                        .setPositiveButton("Rename") { _, _ ->
                            val name = input.text.toString().trim()
                            if (name.isNotEmpty() && !name.contains("/") && !name.contains("\\") && !name.contains("..") && name != ".") {
                                val dest = File(file.parentFile, name)
                                if (file.renameTo(dest)) {
                                    if (currentEditingFile?.absolutePath == file.absolutePath) {
                                        currentEditingFile = dest
                                        editFileName.setText(dest.relativeTo(internalGamesDir).path)
                                    }
                                    refreshEditorFileTabs()
                                    refreshList()
                                    onChanged()
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                2 -> {
                    val lines = try { file.readLines().size } catch (_: Throwable) { 0 }
                    AlertDialog.Builder(this)
                        .setTitle(file.name)
                        .setMessage("Path: $rel\nSize: ${file.length()} bytes\nLines: $lines")
                        .setPositiveButton("OK", null)
                        .show()
                }
                3 -> {
                    AlertDialog.Builder(this)
                        .setTitle("Delete $rel?")
                        .setPositiveButton("Delete") { _, _ ->
                            file.delete()
                            if (currentEditingFile?.absolutePath == file.absolutePath) {
                                currentEditingFile = null
                            }
                            refreshEditorFileTabs()
                            refreshList()
                            onChanged()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }
        .show()
}

internal fun MainActivity.promptCreateEntry(parentDir: File, isDir: Boolean, onChanged: () -> Unit) {
    val input = EditText(this).apply {
        hint = if (isDir) "folder_name" else "file_name.py / .html / .js / .lua"
    }
    AlertDialog.Builder(this)
        .setTitle(if (isDir) "New Folder in /${parentDir.relativeTo(internalGamesDir).path}" else "New File in /${parentDir.relativeTo(internalGamesDir).path}")
        .setView(input)
        .setPositiveButton("Create") { _, _ ->
            val name = input.text.toString().trim()
            if (name.isNotEmpty() && !name.contains("..")) {
                val target = File(parentDir, name)
                if (isDir) {
                    target.mkdirs()
                    expandedDirs.add(target.relativeTo(internalGamesDir).path)
                } else {
                    target.parentFile?.mkdirs()
                    if (!target.exists()) target.writeText("")
                    openFileInEditor(target)
                }
                refreshEditorFileTabs()
                refreshList()
                onChanged()
            }
        }
        .setNegativeButton("Cancel", null)
        .show()
}
