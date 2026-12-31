package com.cancode.gameloader

import android.net.Uri
import android.content.pm.ActivityInfo
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

internal fun MainActivity.importZipCartridge(uri: Uri) {
    val rawName = File(resolveFileName(uri)?.substringBeforeLast('.') ?: "cart_${System.currentTimeMillis()}")
        .name.ifBlank { "cart_${System.currentTimeMillis()}" }
    // Extract to a temp folder first, then decide placement:
    //  - ZIP root has manifest.json/index.html  -> a cartridge project folder
    //  - otherwise (e.g. our own library export) -> merge into games root,
    //    so export -> import round-trips instead of hiding everything one
    //    folder too deep for the library scan.
    val tempDir = File(cacheRunDir, "zip_import_${System.currentTimeMillis()}").apply { mkdirs() }
    var count = 0
    val maxEntries = 2000
    val maxTotalBytes = 100L * 1024L * 1024L
    var totalBytes = 0L
    val buf = ByteArray(8192)
    try {
        val basePrefix = tempDir.canonicalPath + File.separator
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("could not open ZIP stream")
        input.use { stream ->
            ZipInputStream(stream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (++count > maxEntries) throw IllegalStateException("Too many ZIP entries (max $maxEntries)")
                    val outFile = File(tempDir, entry.name)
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
        // Single wrapping folder (common for shared cartridges): unwrap it.
        var root = tempDir
        val top = tempDir.listFiles()?.toList() ?: emptyList()
        if (top.size == 1 && top[0].isDirectory &&
            (File(top[0], "manifest.json").exists() || File(top[0], "index.html").exists())
        ) {
            root = top[0]
        }
        val isCartridge = File(root, "manifest.json").exists() || File(root, "index.html").exists()
        val destRoot = if (isCartridge) {
            File(internalGamesDir, if (root == tempDir) rawName else root.name).apply { mkdirs() }
        } else {
            internalGamesDir
        }
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(root).path
            val dest = File(destRoot, rel)
            if (dest.canonicalPath.startsWith(destRoot.canonicalPath + File.separator)) {
                dest.parentFile?.mkdirs()
                f.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
            }
        }
        outputView.text = if (isCartridge) {
            "Imported cartridge '$rawName' ($count files)"
        } else {
            "Imported $count files into games library"
        }
    } catch (e: Throwable) {
        outputView.text = "ZIP import error: ${e.message}"
    } finally {
        tempDir.deleteRecursively()
    }
    refreshList()
}

/** Orientation + scenes from a cartridge manifest, for non-web entries.
 *  (Web entries go through launchCartridgeManifest, which also loads.) */
internal fun MainActivity.applyCartridgeManifest(dir: File) {
    try {
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return
        val obj = JSONObject(mf.readText())
        when (obj.optString("orientation", "").lowercase()) {
            "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        val scenesObj = obj.optJSONObject("scenes")
        if (scenesObj != null) {
            sharedKv["cartridge_scenes"] = scenesObj.toString()
        }
        currentWebDir = dir.absolutePath
    } catch (_: Throwable) {
    }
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
            gameWebView.loadUrl(android.net.Uri.fromFile(entry).toString())
            outputView.text = "Loaded cartridge '$name' → ${entry.name} (pre-flight: ${cFiles.size}C, ${luaFiles.size}LUA)"
            if (cFiles.isNotEmpty() || luaFiles.isNotEmpty()) {
                executor.submit {
                    val results = mutableListOf<String>()
                    for (cf in cFiles) {
                        val out = try {
                            nativeCall("preflight:" + cf.name)
                            val src = cf.readText()
                            // Kernel sources define functions, no main():
                            // stub one so preflight validates instead of
                            // reporting "main() is not defined".
                            val runnable = if (Regex("\\bmain\\s*\\(").containsMatchIn(src)) src
                                else src + "\nint main() { return 0; }\n"
                            runC(runnable, dir.absolutePath)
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

