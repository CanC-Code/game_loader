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
    val rawName = editFileName.text.toString().trim().replace("\\", "/").replace("..", "")
    val lastSegment = rawName.substringAfterLast('/')
    val fileName = when {
        rawName.isEmpty() -> "script_${System.currentTimeMillis()}.$editorLang"
        lastSegment.contains('.') && lastSegment.substringAfterLast('.').isNotEmpty() -> rawName
        else -> "$rawName.$editorLang"
    }
    val code = editCodeArea.text.toString()

    val folderUri = getSavedFolderUri()
    val entry = if (folderUri != null) {
        val tree = DocumentFile.fromTreeUri(this, folderUri)
        val existing = tree?.findFile(fileName)
        val mime = if (fileName.endsWith(".html") || fileName.endsWith(".htm")) "text/html" else "text/plain"
        val target = existing ?: tree?.createFile(mime, fileName)
        if (target != null) {
            contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                out.write(code.toByteArray())
            }
            GameEntry(fileName, null, target.uri)
        } else {
            val fallback = File(internalGamesDir, fileName).apply { parentFile?.mkdirs(); writeText(code) }
            GameEntry(fileName, fallback, null)
        }
    } else {
        val file = File(internalGamesDir, fileName).apply { parentFile?.mkdirs(); writeText(code) }
        GameEntry(fileName, file, null)
    }

    editFileName.setText(fileName)
    refreshList()
    outputView.text = "Saved: $fileName"
    if (runAfter) {
        setMode(editMode = false)
        runEntry(entry)
    }
}

