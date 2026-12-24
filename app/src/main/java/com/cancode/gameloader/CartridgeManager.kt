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

internal fun MainActivity.importZipCartridge(uri: Uri) {
    val rawName = resolveFileName(uri)?.substringBeforeLast('.') ?: "cart_${System.currentTimeMillis()}"
    val destDir = File(internalGamesDir, rawName).apply { mkdirs() }
    var count = 0
    val maxEntries = 2000
    val maxTotalBytes = 100L * 1024L * 1024L
    var totalBytes = 0L
    val buf = ByteArray(8192)
    try {
        val basePrefix = destDir.canonicalPath + File.separator
        contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (++count > maxEntries) throw IllegalStateException("Too many ZIP entries (max $maxEntries)")
                    val outFile = File(destDir, entry.name)
                    if (outFile.canonicalPath.startsWith(basePrefix)) {
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    totalBytes += n
                                    if (totalBytes > maxTotalBytes) throw IllegalStateException("ZIP exceeds max extracted size")
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        outputView.text = "Imported cartridge '$rawName' ($count files)"
    } catch (e: Throwable) {
        outputView.text = "ZIP import error: ${e.message}"
    }
    refreshList()
}

internal fun MainActivity.launchCartridgeManifest(dir: File): Boolean {
    val mf = File(dir, "manifest.json")
    if (!mf.exists()) return false
    return try {
        val obj = JSONObject(mf.readText())
        when (obj.optString("orientation", "").lowercase()) {
            "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        val baseDir = dir.canonicalFile
        val basePrefix = baseDir.path + File.separator
        val launcherRel = obj.optString("launcher").ifBlank { obj.optString("entry", "index.html") }
        val entry = File(dir, launcherRel).canonicalFile
        val scenesObj = obj.optJSONObject("scenes")
        if (scenesObj != null) {
            sharedKv["cartridge_scenes"] = scenesObj.toString()
        } else {
            sharedKv.remove("cartridge_scenes")
        }
        if (entry.path.startsWith(basePrefix) && entry.exists()) {
            val name = obj.optString("name", dir.name)
            val sources = obj.optJSONArray("sources")
            val cFiles = mutableListOf<File>()
            val luaFiles = mutableListOf<File>()
            if (sources != null) {
                for (i in 0 until sources.length()) {
                    val rel = sources.optString(i, "")
                    if (rel.isBlank()) continue
                    val f = File(dir, rel).canonicalFile
                    if (!f.path.startsWith(basePrefix) || !f.exists() || !f.isFile) continue
                    when (f.extension.lowercase()) {
                        "c" -> cFiles.add(f)
                        "lua" -> luaFiles.add(f)
                    }
                }
            }
            currentWebDir = baseDir.absolutePath
            webContainer.visibility = View.VISIBLE
            gameWebView.loadUrl("file://${entry.absolutePath}")
            outputView.text = "Loaded cartridge '$name' → ${entry.name} (pre-flight: ${cFiles.size}C, ${luaFiles.size}LUA)"
            if (cFiles.isNotEmpty() || luaFiles.isNotEmpty()) {
                executor.submit {
                    val results = mutableListOf<String>()
                    for (cf in cFiles) {
                        val out = try {
                            nativeCall("preflight:" + cf.name)
                            runC(cf.readText())
                        } catch (e: Throwable) {
                            "C err: ${e.message ?: e.javaClass.simpleName}"
                        }
                        results.add("C:${cf.name}=>${out.lineSequence().firstOrNull() ?: "ok"}")
                    }
                    for (lf in luaFiles) {
                        val out = evalLua(lf.readText())
                        results.add("LUA:${lf.name}=>${out.lineSequence().firstOrNull() ?: "ok"}")
                    }
                    val summary = results.joinToString(" | ")
                    sharedKv["cartridge_preflight"] = summary
                    val payload = JSONObject()
                        .put("ok", true)
                        .put("event", "cartridge_preflight")
                        .put("cartridge", name)
                        .put("summary", summary)
                        .toString()
                    val quoted = JSONObject.quote(payload)
                    runOnUiThread {
                        outputView.text = "[$name] $summary"
                        gameWebView.evaluateJavascript(
                            "if (window.onPyMessage) window.onPyMessage(JSON.parse($quoted));",
                            null
                        )
                    }
                }
            }
            true
        } else {
            false
        }
    } catch (_: Throwable) {
        false
    }
}


internal fun MainActivity.exportGamesAsZip() {
    val input = android.widget.EditText(this).apply {
        setText("game_loader_export_${System.currentTimeMillis()}.zip")
        hint = "export_name.zip"
    }
    android.app.AlertDialog.Builder(this)
        .setTitle("Export Games Bundle (.zip)")
        .setView(input)
        .setPositiveButton("Choose Folder") { _, _ ->
            var name = input.text.toString().trim().ifEmpty { "game_loader_export.zip" }
            if (!name.lowercase().endsWith(".zip")) name += ".zip"
            exportZipLauncher.launch(name)
        }
        .setNegativeButton("Cancel", null)
        .show()
}

internal fun MainActivity.exportGamesAsZipToUri(uri: Uri) {
    var count = 0
    try {
        val os = contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Could not open output stream")
        os.use { rawOut ->
            ZipOutputStream(rawOut.buffered()).use { zos ->
                internalGamesDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(internalGamesDir).path
                    zos.putNextEntry(ZipEntry(rel))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                    count++
                }
            }
        }
        outputView.text = "Exported $count files → ${resolveFileName(uri) ?: uri.lastPathSegment ?: "export.zip"}"
    } catch (e: Throwable) {
        outputView.text = "ZIP export error: ${e.message}"
    }
}

