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
        "C" -> allGames.filter { it.isC }
        else -> allGames
    }
    val filtered = if (activeSearchQuery.isBlank()) byType else {
        byType.filter { it.name.lowercase().contains(activeSearchQuery) }
    }
    games.addAll(filtered)
    adapter.notifyDataSetChanged()
    if (games.isEmpty() && allGames.isNotEmpty()) {
        emptyView.text = "No games match the current search/filter."
    }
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

    // 1b. Standalone scripts one folder deep (e.g. editor subfolder saves),
    // excluding project folders already listed above.
    internalGamesDir.listFiles()
        ?.filter { it.isDirectory && !File(it, "manifest.json").exists() }
        ?.sortedBy { it.name.lowercase() }
        ?.forEach { dir ->
            dir.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in setOf("py", "html", "htm", "js", "lua", "c") }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { f ->
                    if (games.none { it.localFile == f }) {
                        games.add(GameEntry("${dir.name}/${f.name}", f, null))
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
    // Assets/binaries go to the viewer, never into the text editor.
    if (entry.localFile != null && FileRoutingGuard.isImage(entry.localFile)) {
        ImageViewerDialog(this, entry.localFile).show()
        return
    }
    if (entry.ext !in setOf("py", "html", "htm", "js", "lua", "c", "h", "json", "txt", "md")) {
        outputView.text = "Not editable as text: ${entry.name}"
        return
    }
    try {
        val content = when {
            entry.localFile != null -> entry.localFile.readText()
            entry.safUri != null -> contentResolver.openInputStream(entry.safUri)
                ?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("could not open ${entry.name}")
            else -> ""
        }
        // Project entries carry a display title ("Name [PROJ]"); the editor
        // filename must be the real relative path or Save forks a new file.
        val displayName = entry.localFile?.let { f ->
            try {
                f.relativeTo(internalGamesDir).path
            } catch (_: Throwable) {
                f.name
            }
        } ?: entry.name
        editFileName.setText(displayName)
        editCodeArea.setText(content)
        val lang = when (entry.ext) {
            "htm" -> "html"
            "h" -> "c"
            else -> entry.ext
        }
        if (lang in setOf("py", "html", "js", "lua", "c")) {
            applyEditorLang?.invoke(lang, false) ?: run { editorLang = lang }
        }
        setMode(editMode = true)
    } catch (e: Throwable) {
        outputView.text = "Edit error: ${e.message ?: "could not open ${entry.name}"}"
    }
}

internal fun MainActivity.confirmDelete(entry: GameEntry) {
    val projectDir = entry.localFile?.parentFile?.takeIf { parent ->
        entry.isProject && parent != internalGamesDir && File(parent, "manifest.json").exists()
    }
    AlertDialog.Builder(this)
        .setTitle("Delete ${entry.name}?")
        .setMessage(
            if (projectDir != null) {
                "This deletes the whole project folder '${projectDir.name}' and everything in it."
            } else {
                "This will remove the file from your active games folder."
            }
        )
        .setPositiveButton("Delete") { _, _ ->
            val ok = try {
                when {
                    projectDir != null -> projectDir.deleteRecursively()
                    entry.localFile != null -> entry.localFile.delete()
                    entry.safUri != null ->
                        DocumentFile.fromSingleUri(this, entry.safUri)?.delete() == true
                    else -> false
                }
            } catch (_: Throwable) {
                false
            }
            outputView.text = if (ok) "Deleted: ${entry.name}" else "Delete failed: ${entry.name}"
            refreshList()
        }
        .setNegativeButton("Cancel", null)
        .show()
}

internal fun MainActivity.importScript(uri: Uri) {
    try {
        val rawName = resolveFileName(uri) ?: "game_${System.currentTimeMillis()}.py"
        val name = File(rawName).name.replace("..", "_").ifBlank { "game_${System.currentTimeMillis()}.py" }
        val destName = if (name.substringAfterLast('.', "").lowercase() in supportedExts) name else "$name.py"
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("could not open import stream")
        val folderUri = getSavedFolderUri()
        if (folderUri != null) {
            // Import into the active SAF folder, or the game would be
            // invisible in the library (which lists only that folder).
            val tree = DocumentFile.fromTreeUri(this, folderUri)
                ?: throw IllegalStateException("custom folder unavailable")
            val existing = tree.findFile(destName)
            val target = existing ?: tree.createFile("text/plain", destName)
                ?: throw IllegalStateException("could not create $destName in custom folder")
            val out = contentResolver.openOutputStream(target.uri, "wt")
                ?: throw IllegalStateException("could not write $destName")
            input.use { stream -> out.use { stream.copyTo(it) } }
        } else {
            val dest = File(internalGamesDir, destName)
            input.use { stream -> dest.outputStream().use { stream.copyTo(it) } }
        }
        outputView.text = "Imported: $destName"
    } catch (e: Throwable) {
        outputView.text = "Import error: ${e.message ?: "failed"}"
    }
    refreshList()
}

internal fun MainActivity.resolveFileName(uri: Uri): String? {
    contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
    }
    return null
}
