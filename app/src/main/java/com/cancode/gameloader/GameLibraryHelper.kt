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

internal fun MainActivity.refreshList() {
    games.clear()
    val folderUri = getSavedFolderUri()
    if (folderUri != null) {
        val tree = DocumentFile.fromTreeUri(this, folderUri)
        if (tree != null && tree.canRead()) {
            folderPathText.text = "Folder: ${tree.name ?: "Custom Folder"}"
            tree.listFiles()
                .filter { doc ->
                    val ext = doc.name?.substringAfterLast('.', "")?.lowercase() ?: ""
                    doc.isFile && ext in supportedExts
                }
                .sortedBy { it.name?.lowercase() }
                .forEach { doc ->
                    games.add(GameEntry(doc.name ?: "script.py", null, doc.uri))
                }
        } else {
            folderPathText.text = "Folder: Internal (/games)"
            loadInternalGames()
        }
    } else {
        folderPathText.text = "Folder: Internal (/games)"
        loadInternalGames()
    }

    allGames.clear()
    allGames.addAll(games)
    applyFilter()
}

internal fun MainActivity.applyFilter() {
    games.clear()
    val byType = when (activeFilter) {
        "PY" -> allGames.filter { it.badge == "PY" }
        "WEB" -> allGames.filter { it.isWeb }
        "LUA" -> allGames.filter { it.isLua }
        else -> allGames
    }
    val filtered = if (activeSearchQuery.isBlank()) byType else {
        byType.filter { it.name.lowercase().contains(activeSearchQuery) }
    }
    games.addAll(filtered)
    adapter.notifyDataSetChanged()
    emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
    gameRecycler.visibility = if (games.isEmpty()) View.GONE else View.VISIBLE
}

internal fun MainActivity.loadInternalGames() {
    // 1. Detect project subfolders containing manifest.json
    internalGamesDir.listFiles()
        ?.filter { it.isDirectory }
        ?.sortedBy { it.name.lowercase() }
        ?.forEach { dir ->
            val manifest = File(dir, "manifest.json")
            if (manifest.exists()) {
                try {
                    val json = org.json.JSONObject(manifest.readText())
                    val entryName = json.optString("entry", "index.html")
                    val entryFile = File(dir, entryName)
                    if (entryFile.exists()) {
                        val title = json.optString("name", dir.name)
                        games.add(GameEntry("$title [PROJ]", entryFile, null))
                    }
                } catch (_: Throwable) {}
            }
        }

    // 2. Load top-level standalone scripts via Python runner
    val py = Python.getInstance().getModule("runner")
    py.callAttr("list_games", internalGamesDir.absolutePath)
        .asList()
        .map { it.toString() }
        .forEach { name ->
            games.add(GameEntry(name, File(internalGamesDir, name), null))
        }
}

internal fun MainActivity.openInEditor(entry: GameEntry) {
    val content = when {
        entry.localFile != null -> entry.localFile.readText()
        entry.safUri != null -> contentResolver.openInputStream(entry.safUri)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        else -> ""
    }
    editFileName.setText(entry.name)
    editCodeArea.setText(content)
    setMode(editMode = true)
}

internal fun MainActivity.confirmDelete(entry: GameEntry) {
    AlertDialog.Builder(this)
        .setTitle("Delete ${entry.name}?")
        .setMessage("This will remove the file from your active games folder.")
        .setPositiveButton("Delete") { _, _ ->
            if (entry.localFile != null) {
                entry.localFile.delete()
            } else if (entry.safUri != null) {
                DocumentFile.fromSingleUri(this, entry.safUri)?.delete()
            }
            outputView.text = "Deleted: ${entry.name}"
            refreshList()
        }
        .setNegativeButton("Cancel", null)
        .show()
}

internal fun MainActivity.importScript(uri: Uri) {
    val name = resolveFileName(uri) ?: "game_${System.currentTimeMillis()}.py"
    val destName = if (name.substringAfterLast('.', "").lowercase() in supportedExts) name else "$name.py"
    val dest = File(internalGamesDir, destName)
    contentResolver.openInputStream(uri)?.use { input ->
        dest.outputStream().use { output -> input.copyTo(output) }
    }
    outputView.text = "Imported: $destName"
    refreshList()
}

internal fun MainActivity.resolveFileName(uri: Uri): String? {
    contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
    }
    return null
}

override fun onDestroy() {
    scheduler.shutdown()
    executor.shutdownNow()
    super.onDestroy()
}

@Suppress("unused")
internal fun MainActivity.refreshEditorFileTabs() {
    val bar = findViewById<LinearLayout>(R.id.editorFileTabs) ?: return
    bar.removeAllViews()
    val files = internalGamesDir.listFiles()
        ?.filter { it.isFile && it.extension.lowercase() in setOf("py", "html", "js", "lua", "json", "txt", "c", "h") }
        ?.sortedBy { it.name } ?: emptyList()
    if (files.isEmpty()) return
    files.forEach { file ->
        val tab = TextView(this).apply {
            text = file.name
            textSize = 11f
            setPadding(24, 10, 24, 10)
            setTextColor(android.graphics.Color.parseColor("#e2e8f0"))
            setBackgroundColor(android.graphics.Color.parseColor("#1e2235"))
            setOnClickListener {
                editFileName.setText(file.name)
                editCodeArea.setText(file.readText())
                val ext = file.extension.lowercase()
                if (ext in setOf("py", "html", "js", "lua")) {
                    applyEditorLang?.invoke(ext, false) ?: run { editorLang = ext }
                }
            }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = 6 }
        bar.addView(tab, lp)
    }
}

