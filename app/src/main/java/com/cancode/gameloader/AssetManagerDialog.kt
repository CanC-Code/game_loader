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

internal fun MainActivity.importAssetFile(uri: Uri) {
    val fileName = resolveFileName(uri) ?: "asset_${System.currentTimeMillis()}"
    val assetsDir = File(internalGamesDir, "assets").apply { mkdirs() }
    val destFile = File(assetsDir, fileName)
    try {
        contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { out -> input.copyTo(out) }
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val snippet = when (ext) {
            "png", "jpg", "jpeg", "webp", "gif" -> "<img src=\"assets/$fileName\" style=\"max-width:100%\">"
            "mp3", "wav", "ogg" -> "new Audio(\"assets/$fileName\").play();"
            "glb", "gltf" -> "// Load 3D model: assets/$fileName"
            else -> "assets/$fileName"
        }
        outputView.text = "Imported asset: assets/$fileName\nSnippet: $snippet"
        if (editCodeArea.visibility == View.VISIBLE && editCodeArea.hasFocus()) {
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
            if (f.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")) {
                if (!FileRoutingGuard.isImage(f)) return@apply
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
                    if (editCodeArea.visibility == View.VISIBLE) {
                        val pos = editCodeArea.selectionStart.coerceAtLeast(0)
                        editCodeArea.text.insert(pos, snippet)
                    }
                }
                .setNegativeButton("Delete") { _, _ ->
                    f.delete()
                    outputView.text = "Deleted asset: ${f.name}"
                }
                .setNeutralButton("Close", null)
                .show()
        }
        .setNegativeButton("Close", null)
        .show()
}
