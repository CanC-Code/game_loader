package com.cancode.gameloader

import android.view.View
import androidx.documentfile.provider.DocumentFile
import com.chaquo.python.Python
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

internal fun MainActivity.evalLua(code: String): String {
    return try {
        val buf = ByteArrayOutputStream()
        val ps = PrintStream(buf)
        val globals = JsePlatform.standardGlobals()
        globals.STDOUT = ps
        globals.STDERR = ps
        val chunk = globals.load(code)
        val res = chunk.call()
        ps.flush()
        val printed = buf.toString("UTF-8")
        when {
            printed.isNotEmpty() -> printed
            !res.isnil() -> res.tojstring()
            else -> "(ok)"
        }
    } catch (e: Throwable) {
        "Lua error: ${e.message ?: e.javaClass.simpleName}"
    }
}

internal fun MainActivity.runReplInput() {
    val code = consoleInput.text.toString().trim()
    if (code.isEmpty()) return
    consoleInput.setText("")
    val shellVerbs = setOf("ls", "pwd", "cd", "cat", "grep", "sed", "mv", "cp", "rm", "mkdir", "clear", "open", "refresh", "help")
    val firstWord = code.substringBefore(' ').lowercase()
    if (code.startsWith("!") || code.startsWith("$") || firstWord in shellVerbs) {
        val shellCmd = code.removePrefix("!").removePrefix("$").trim()
        outputView.text = "[shell -> Terminal] $shellCmd"
        openTerminalWorkspace(currentGamesDir())
        return
    }
    currentTask = executor.submit {
        if (replLang == "LUA") {
            val result = evalLua(code)
            runOnUiThread { outputView.text = "lua> $code\n$result" }
        } else {
            val py = Python.getInstance().getModule("runner")
            val result = py.callAttr("eval_expr", code).toString()
            runOnUiThread { outputView.text = ">>> $code\n$result" }
        }
    }
}


internal fun MainActivity.runEntry(entry: GameEntry) {
    val fileToRun = when {
        entry.localFile != null -> entry.localFile
        entry.safUri != null -> {
            val dest = File(cacheRunDir, entry.name)
            contentResolver.openInputStream(entry.safUri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest
        }
        else -> return
    }

    if (entry.isWeb) {
        currentWebDir = fileToRun.parent ?: internalGamesDir.absolutePath
        val webDirFile = fileToRun.parentFile
        if (webDirFile != null && java.io.File(webDirFile, "manifest.json").exists()) {
            if (launchCartridgeManifest(webDirFile)) return
        }
        webContainer.visibility = View.VISIBLE
        if (entry.ext == "js") {
            val js = fileToRun.readText().replace("</script", "<\\/script", ignoreCase = true)
            val html = "<html><body style='background:#0f1117;color:#00d4aa;font-family:monospace;padding:16px;'><pre id='out'></pre><script>const log=(...a)=>{document.getElementById('out').textContent+=a.join(' ')+'\\n'};console.log=log;try{$js}catch(e){log(e)}</script></body></html>"
            gameWebView.loadDataWithBaseURL("file://$currentWebDir/", html, "text/html", "UTF-8", null)
        } else {
            gameWebView.loadUrl("file://${fileToRun.absolutePath}")
        }
        return
    }

    if (entry.isC) {
        outputView.text = "Running ${entry.name} (C / PicoC)..."
        currentTask = executor.submit {
            val out = try {
                runC(fileToRun.readText())
            } catch (e: Throwable) {
                "C error: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread { outputView.text = out }
        }
        return
    }

    if (entry.isLua) {
        outputView.text = "Running ${entry.name} (Lua)..."
        currentTask = executor.submit {
            val out = try {
                val buf = ByteArrayOutputStream()
                val ps = PrintStream(buf)
                val globals = JsePlatform.standardGlobals()
                globals.STDOUT = ps
                globals.STDERR = ps
                globals.loadfile(fileToRun.absolutePath).call()
                ps.flush()
                buf.toString("UTF-8").ifEmpty { "(finished with no output)" }
            } catch (e: Throwable) {
                "Lua error: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread { outputView.text = out }
        }
        return
    }

    outputView.text = "Running ${entry.name}..."
    currentTask = executor.submit {
        val py = Python.getInstance().getModule("runner")
        val result = py.callAttr("run_script", fileToRun.absolutePath).toString()
        runOnUiThread { outputView.text = result }
    }
}


internal fun MainActivity.saveEditorScript(runAfter: Boolean) {
    // Keep the editor filename inside the games folder: drop empty, "." and
    // ".." segments so absolute paths and traversal can't escape it.
    val segments = editFileName.text.toString().trim().replace("\\", "/")
        .split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
    val rawName = segments.joinToString("/")
    val lastSegment = segments.lastOrNull() ?: ""
    val fileName = when {
        rawName.isEmpty() -> "script_${System.currentTimeMillis()}.$editorLang"
        lastSegment.contains('.') && lastSegment.substringAfterLast('.').isNotEmpty() -> rawName
        else -> "$rawName.$editorLang"
    }
    val code = editCodeArea.text.toString()

    fun internalFile(): File {
        val base = internalGamesDir.canonicalFile
        val candidate = File(base, fileName).canonicalFile
        val safe = if (candidate.path.startsWith(base.path + File.separator)) {
            candidate
        } else {
            File(base, fileName.substringAfterLast('/'))
        }
        return safe.apply { parentFile?.mkdirs(); writeText(code) }
    }

    val folderUri = getSavedFolderUri()
    var savedName = fileName
    val entry = if (folderUri != null) {
        // SAF folders are flat here: save under the plain file name only.
        val safName = fileName.substringAfterLast('/')
        val tree = DocumentFile.fromTreeUri(this, folderUri)
        val existing = tree?.findFile(safName)
        val mime = if (safName.endsWith(".html") || safName.endsWith(".htm")) "text/html" else "text/plain"
        val target = existing ?: tree?.createFile(mime, safName)
        if (target != null) {
            contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                out.write(code.toByteArray())
            }
            savedName = safName
            GameEntry(safName, null, target.uri)
        } else {
            GameEntry(fileName, internalFile(), null)
        }
    } else {
        GameEntry(fileName, internalFile(), null)
    }

    editFileName.setText(savedName)
    refreshList()
    outputView.text = "Saved: $savedName"
    if (runAfter) {
        setMode(editMode = false)
        runEntry(entry)
    }
}
