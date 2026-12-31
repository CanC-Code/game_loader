package com.cancode.gameloader

import android.net.Uri
import android.widget.ImageView
import android.graphics.BitmapFactory
import android.view.View
import androidx.appcompat.app.AlertDialog
import java.io.File
import android.media.MediaPlayer

internal fun MainActivity.importAssetFile(uri: Uri) {
    val fileName = File(resolveFileName(uri) ?: "asset_${System.currentTimeMillis()}").name
        .ifBlank { "asset_${System.currentTimeMillis()}" }
    val assetsDir = File(internalGamesDir, "assets").apply { mkdirs() }
    val destFile = File(assetsDir, fileName)
    try {
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open asset stream")
        input.use { stream ->
            destFile.outputStream().use { out -> stream.copyTo(out) }
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val snippet = when (ext) {
            "png", "jpg", "jpeg", "webp", "gif" -> "<img src=\"assets/$fileName\" style=\"max-width:100%\">"
            "mp3", "wav", "ogg" -> "new Audio(\"assets/$fileName\").play();"
            "glb", "gltf" -> "// Load 3D model: assets/$fileName"
            else -> "assets/$fileName"
        }
        outputView.text = "Imported asset: assets/$fileName\nSnippet: $snippet"
        if (editContainer.visibility == View.VISIBLE) {
            val pos = editCodeArea.selectionStart.coerceAtLeast(0)
            editCodeArea.text.insert(pos, snippet)
        }
    } catch (e: Throwable) {
        outputView.text = "Asset import error: ${e.message}"
    }
}

internal fun MainActivity.showAssetsDialog() {
    val assetsDir = File(internalGamesDir, "assets").apply { mkdirs() }
    val files = assetsDir.listFiles()?.sortedBy { it.name } ?: emptyList()
    if (files.isEmpty()) {
        AlertDialog.Builder(this)
            .setTitle("Assets Folder")
            .setMessage("No assets imported yet. Use Drawer → Import Asset.")
            .setPositiveButton("OK", null)
            .show()
        return
    }
    val names = files.map { "${it.name} (${it.length() / 1024} KB)" }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("Assets (${files.size})")
        .setItems(names) { _, which ->
            val f = files[which]
            val dlgBuilder = AlertDialog.Builder(this)
                .setTitle(f.name)
                .setMessage("Path: assets/${f.name}\nSize: ${f.length()} bytes")
            if (f.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif") && FileRoutingGuard.isImage(f)) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, opts)
                var sample = 1
                while (opts.outWidth / sample > 512 || opts.outHeight / sample > 512) sample *= 2
                val bmp = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                if (bmp != null) {
                    val iv = ImageView(this).apply {
                        setImageBitmap(bmp)
                        adjustViewBounds = true
                        maxHeight = (240 * resources.displayMetrics.density).toInt()
                        setPadding(32, 16, 32, 16)
                    }
                    dlgBuilder.setView(iv)
                }
            }
            dlgBuilder
                .apply {
                    if (f.extension.lowercase() in setOf("mp3", "wav", "ogg")) {
                        setNeutralButton("Play Audio") { _, _ ->
                            try {
                                previewPlayer?.release()
                                previewPlayer = MediaPlayer().apply {
                                    setDataSource(f.absolutePath)
                                    prepare()
                                    start()
                                }
                                outputView.text = "Playing audio: ${f.name}"
                            } catch (e: Throwable) {
                                outputView.text = "Audio preview error: ${e.message}"
                            }
                        }
                    }
                }
                .setPositiveButton("Insert Path") { _, _ ->
                    val ext = f.extension.lowercase()
                    val snippet = when (ext) {
                        "png", "jpg", "jpeg", "webp", "gif" -> "<img src=\"assets/${f.name}\">"
                        "mp3", "wav", "ogg" -> "new Audio(\"assets/${f.name}\").play();"
                        else -> "assets/${f.name}"
                    }
                    outputView.text = "Snippet: $snippet"
                    if (editContainer.visibility == View.VISIBLE) {
                        val pos = editCodeArea.selectionStart.coerceAtLeast(0)
                        editCodeArea.text.insert(pos, snippet)
                    }
                }
                .setNegativeButton("Delete") { _, _ ->
                    f.delete()
                    outputView.text = "Deleted asset: ${f.name}"
                }
                .apply {
                    if (f.extension.lowercase() !in setOf("mp3", "wav", "ogg")) {
                        setNeutralButton("Close", null)
                    }
                }
                .show()
        }
        .setNegativeButton("Close", null)
        .show()
}
