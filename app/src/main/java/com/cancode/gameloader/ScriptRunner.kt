package com.cancode.gameloader

import android.view.View
import androidx.documentfile.provider.DocumentFile
import com.chaquo.python.Python
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PrintStream

/** Lua globals with os.exit intercepted: LuaJ's OsLib.exit calls
 *  System.exit, which would kill the whole app when a game quits. */
internal fun makeLuaGlobals(workDir: String? = null): org.luaj.vm2.Globals {
    val globals = JsePlatform.standardGlobals()
    val os = globals.get("os")
    if (!os.isnil()) {
        os.set("exit", object : org.luaj.vm2.lib.OneArgFunction() {
            override fun call(arg: org.luaj.vm2.LuaValue): org.luaj.vm2.LuaValue {
                throw org.luaj.vm2.LuaError(
                    "os.exit(${if (arg.isnil()) "" else arg.tojstring()}) intercepted by Game Loader"
                )
            }
        })
    }
    if (!workDir.isNullOrBlank()) {
        // require()/dofile() resolve next to the script, like Python imports.
        val pkg = globals.get("package")
        if (!pkg.isnil()) {
            val old = pkg.get("path").optjstring("")
            pkg.set("path", "$workDir/?.lua;$workDir/?/init.lua;$old")
        }
    }
    return globals
}

/** Line-buffered Lua output forwarder (engine 5.4): every byte still
 *  lands in [sink] for the final reply, and each completed line is also
 *  handed to [onChunk] as produced so the cartridge sees streamed Lua
 *  print output, mirroring the Python line writer. */
internal class LuaLineForwarder(
    private val sink: ByteArrayOutputStream,
    private val onChunk: ((String) -> Unit)?
) : OutputStream() {
    private val pending = ByteArrayOutputStream()
    override fun write(b: Int) {
        sink.write(b)
        pending.write(b)
        if (b == '\n'.code) flushPending()
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        for (i in off until off + len) write(b[i].toInt() and 0xFF)
    }
    fun flushPending() {
        if (pending.size() > 0) {
            val s = pending.toString("UTF-8")
            pending.reset()
            onChunk?.invoke(s)
        }
    }
}

// Persistent REPL/bridge Lua state (x=1 then print(x) works, like Python).
private var luaReplGlobals: org.luaj.vm2.Globals? = null

internal fun MainActivity.evalLua(
    code: String,
    stdinText: String = "",
    onChunk: ((String) -> Unit)? = null
): String {
    val buf = ByteArrayOutputStream()
    val forwarder = LuaLineForwarder(buf, onChunk)
    val ps = PrintStream(forwarder)
    return try {
        val globals = luaReplGlobals ?: makeLuaGlobals().also { luaReplGlobals = it }
        globals.STDOUT = ps
        globals.STDERR = ps
        // Queued stdin (engine 5.4): io.read consumes this string then
        // EOFs; never the app's real stdin. __stdin_queued lets scripts
        // guard the read so older engines (flag absent) cannot block.
        globals.STDIN = ByteArrayInputStream(stdinText.toByteArray(Charsets.UTF_8))
        globals.set("__stdin_queued",
            org.luaj.vm2.LuaValue.valueOf(stdinText.isNotEmpty()))
        // Watchdog: instruction-count hook aborts runaway Lua loops.
        try {
            val dbg = globals.get("debug")
            if (!dbg.isnil()) {
                var ticks = 0
                val hook = object : org.luaj.vm2.lib.ZeroArgFunction() {
                    override fun call(): org.luaj.vm2.LuaValue {
                        if (++ticks > 2000) throw org.luaj.vm2.LuaError("Lua watchdog: instruction limit (possible infinite loop)")
                        return org.luaj.vm2.LuaValue.NIL
                    }
                }
                dbg.get("sethook").call(hook, org.luaj.vm2.LuaValue.valueOf(""), org.luaj.vm2.LuaValue.valueOf(100000))
            }
        } catch (_: Throwable) {}
        val chunk = globals.load(code)
        val res = try { chunk.call() } finally {
            try { globals.get("debug").get("sethook").call() } catch (_: Throwable) {}
        }
        ps.flush()
        forwarder.flushPending()
        val printed = buf.toString("UTF-8")
        when {
            printed.isNotEmpty() && !res.isnil() -> printed + res.tojstring() + "\n"
            printed.isNotEmpty() -> printed
            !res.isnil() -> res.tojstring()
            else -> "(ok)"
        }
    } catch (e: Throwable) {
        ps.flush()
        forwarder.flushPending()
        val printed = buf.toString("UTF-8")
        printed + "Lua error: ${e.message ?: e.javaClass.simpleName}"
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
        // Actually execute the command in the terminal, don't just open it.
        openTerminalWorkspace(currentGamesDir(), seedCommand = shellCmd)
        return
    }
    currentTask = executor.submit {
        val result = try {
            if (replLang == "LUA") {
                "lua> $code\n" + evalLua(code)
            } else {
                val py = Python.getInstance().getModule("runner")
                ">>> $code\n" + py.callAttr("eval_expr", code).toString()
            }
        } catch (e: Throwable) {
            "REPL error: ${e.message ?: e.javaClass.simpleName}"
        }
        runOnUiThread { outputView.text = result }
    }
}


internal fun MainActivity.runEntry(entry: GameEntry) {
    getSharedPreferences("game_loader_prefs", android.content.Context.MODE_PRIVATE).edit().putString("recent_game", entry.name).putLong("recent_at", System.currentTimeMillis()).apply()
    // Explicit dispatch: assets/binaries are not Python scripts.
    val runnableExts = setOf("py", "lua", "c", "html", "htm", "js")
    if (entry.ext !in runnableExts) {
        if (entry.localFile != null && FileRoutingGuard.isImage(entry.localFile)) {
            ImageViewerDialog(this, entry.localFile).show()
        } else {
            outputView.text = "Not runnable: ${entry.name} (${entry.ext.ifBlank { "no extension" }}). " +
                "Play supports .py, .lua, .c, .html, .js; use Edit/View for assets."
        }
        return
    }

    val fileToRun = when {
        entry.localFile != null -> entry.localFile
        entry.safUri != null -> {
            // Copy the entry AND its siblings so multi-file games keep their
            // imports/assets; fail loudly instead of running a stale copy.
            val runDir = File(cacheRunDir, "saf_run").apply { mkdirs() }
            val dest = File(runDir, entry.name)
            try {
                val doc = DocumentFile.fromSingleUri(this, entry.safUri)
                val parent = try { doc?.parentFile } catch (_: Throwable) { null }
                parent?.listFiles()?.forEach { sibling ->
                    val sName = sibling.name ?: return@forEach
                    if (sibling.isFile && sName != entry.name) {
                        contentResolver.openInputStream(sibling.uri)?.use { input ->
                            File(runDir, File(sName).name).outputStream().use { input.copyTo(it) }
                        }
                    }
                }
                val input = contentResolver.openInputStream(entry.safUri)
                    ?: throw IllegalStateException("could not open ${entry.name} in custom folder")
                input.use { stream ->
                    dest.outputStream().use { output -> stream.copyTo(output) }
                }
            } catch (e: Throwable) {
                outputView.text = "Run error: ${e.message ?: "could not copy SAF file"}"
                return
            }
            dest
        }
        else -> return
    }

    // Cartridge manifest (orientation/scenes) applies to every entry type.
    val parentDir = fileToRun.parentFile
    if (parentDir != null && File(parentDir, "manifest.json").exists() && !entry.isWeb) {
        applyCartridgeManifest(parentDir)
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
            gameWebView.loadDataWithBaseURL(
                android.net.Uri.fromFile(File(currentWebDir)).toString() + "/",
                html, "text/html", "UTF-8", null
            )
        } else {
            gameWebView.loadUrl(android.net.Uri.fromFile(fileToRun).toString())
        }
        return
    }

    if (entry.isC) {
        outputView.text = "Running ${entry.name} (C / PicoC)..."
        currentTask = executor.submit {
            val out = try {
                runC(fileToRun.readText(), fileToRun.parent ?: "")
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
            val buf = ByteArrayOutputStream()
            val ps = PrintStream(buf)
            val out = try {
                val globals = makeLuaGlobals(fileToRun.parent)
                globals.STDOUT = ps
                globals.STDERR = ps
                globals.loadfile(fileToRun.absolutePath).call()
                ps.flush()
                buf.toString("UTF-8").ifEmpty { "(finished with no output)" }
            } catch (e: Throwable) {
                ps.flush()
                buf.toString("UTF-8") + "Lua error: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread { outputView.text = out }
        }
        return
    }

    outputView.text = "Running ${entry.name}..."
    currentTask = executor.submit {
        val result = try {
            val py = Python.getInstance().getModule("runner")
            py.callAttr("run_script", fileToRun.absolutePath).toString()
        } catch (e: Throwable) {
            "Python error: ${e.message ?: e.javaClass.simpleName}"
        }
        runOnUiThread { outputView.text = result }
    }
}


internal fun MainActivity.saveEditorScript(runAfter: Boolean) {
    editorDirty = false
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
        val outStream = target?.let { contentResolver.openOutputStream(it.uri, "wt") }
        if (target != null && outStream != null) {
            outStream.use { out -> out.write(code.toByteArray()) }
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
    refreshEditorFileTabs()
    outputView.text = "Saved: $savedName"
    // Save is usually pressed in Edit mode, where the console isn't visible.
    android.widget.Toast.makeText(this, "Saved: $savedName", android.widget.Toast.LENGTH_SHORT).show()
    if (runAfter) {
        setMode(editMode = false)
        runEntry(entry)
    }
}
