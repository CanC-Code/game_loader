package com.cancode.gameloader

import android.net.Uri
import android.provider.OpenableColumns
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.documentfile.provider.DocumentFile
import com.chaquo.python.Python
import org.json.JSONObject
import java.io.File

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
            } else {
                val fallback = listOf("index.html", "sprite-studio.html")
                    .map { File(dir, it) }
                    .firstOrNull { it.isFile }
                if (fallback != null) {
                    games.add(GameEntry("${dir.name}/${fallback.name}", fallback, null))
                }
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
    val rawName = resolveFileName(uri) ?: "game_${System.currentTimeMillis()}.py"
    val name = File(rawName).name.replace("..", "_").ifBlank { "game_${System.currentTimeMillis()}.py" }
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
