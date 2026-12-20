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

data class GameEntry(
    val name: String,
    val localFile: File?,
    val safUri: Uri?
) {
    val isProject: Boolean get() = name.endsWith("[PROJ]")
    val ext: String get() = (localFile?.name ?: name).substringAfterLast('.', "").lowercase()
    val badge: String get() = when {
        isProject -> "PROJ"
        ext == "html" || ext == "htm" -> "WEB"
        ext == "js" -> "JS"
        ext == "lua" -> "LUA"
        ext == "c" || ext == "cpp" || ext == "h" -> "C"
        else -> "PY"
    }
    val isWeb: Boolean get() = ext == "html" || ext == "htm" || ext == "js"
    val isLua: Boolean get() = ext == "lua"
}

class GameAdapter(
    private val items: List<GameEntry>,
    private val onPlay: (GameEntry) -> Unit,
    private val onEdit: (GameEntry) -> Unit,
    private val onDelete: (GameEntry) -> Unit
) : RecyclerView.Adapter<GameAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val badge: TextView = v.findViewById(R.id.gameBadge)
        val title: TextView = v.findViewById(R.id.gameTitle)
        val meta: TextView = v.findViewById(R.id.gameMeta)
        val btnPlay: MaterialButton = v.findViewById(R.id.btnRowPlay)
        val btnEdit: MaterialButton = v.findViewById(R.id.btnRowEdit)
        val btnDelete: MaterialButton = v.findViewById(R.id.btnRowDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_game, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = items[position]
        holder.badge.text = entry.badge
        holder.title.text = entry.name.substringBeforeLast('.')
        holder.meta.text = if (entry.safUri != null) "${entry.name} • External Folder" else "${entry.name} • Internal"
        holder.btnPlay.setOnClickListener { onPlay(entry) }
        holder.btnEdit.setOnClickListener { onEdit(entry) }
        holder.btnDelete.setOnClickListener { onDelete(entry) }
    }

    override fun getItemCount(): Int = items.size
}

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            try {
                System.loadLibrary("gameloader_native")
            } catch (_: Throwable) {
            }
        }
    }

    private external fun nativeRunC(code: String): String
    external fun nativeCall(payload: String): String
    private external fun nativeTriggerPython(payload: String)

    @Suppress("unused")
    fun onNativeEvent(jsonPayload: String) {
        scheduler.submit("native_to_py", TaskScheduler.Priority.HIGH) {
            val py = Python.getInstance().getModule("runner")
            val reply = py.callAttr("handle_bridge", jsonPayload, currentWebDir).toString()
            runOnUiThread {
                outputView.text = "[C→PY] $reply"
            }
        }
    }

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var topBar: LinearLayout
    private lateinit var folderBanner: LinearLayout
    private lateinit var folderPathText: TextView
    private lateinit var schedulerStatusText: TextView
    private lateinit var scheduler: TaskScheduler
    private lateinit var playContainer: LinearLayout
    private lateinit var editContainer: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var gameWebView: WebView
    private lateinit var gameRecycler: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var outputView: TextView
    private lateinit var consoleInput: EditText
    private lateinit var editFileName: EditText
    private lateinit var editCodeArea: EditText
    private lateinit var btnExitFullscreen: ImageButton
    private lateinit var btnModePlay: MaterialButton
    private lateinit var btnModeEdit: MaterialButton

    private lateinit var internalGamesDir: File
    private lateinit var cacheRunDir: File
    private lateinit var adapter: GameAdapter
    private val games = mutableListOf<GameEntry>()
    private val allGames = mutableListOf<GameEntry>()
    private var activeFilter: String = "ALL"
    private var replLang: String = "PY"
    private var applyEditorLang: ((String, Boolean) -> Unit)? = null
    private var editorLang: String = "py"
    private val editorUndoStack = ArrayDeque<String>()
    private val editorRedoStack = ArrayDeque<String>()
    private var ignoreUndoPush = false
    private var isAutoIndenting = false
    private var lastDiagLine: Int = 1
    private val sharedKv = ConcurrentHashMap<String, String>()
    private var previewPlayer: MediaPlayer? = null
    private val expandedDirs = mutableSetOf<String>()
    private var currentEditingFile: File? = null
    private var activeSearchQuery: String = "" 
    private val validateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var validateRunnable: Runnable? = null
    private val executor = Executors.newSingleThreadExecutor()
    private var currentTask: Future<*>? = null
    private var currentWebDir: String = ""
    private val supportedExts = setOf("py", "html", "htm", "js", "lua")

    private val prefs by lazy { getSharedPreferences("game_loader_prefs", MODE_PRIVATE) }
    private val keyFolderUri = "custom_folder_uri"

    inner class PyBridge {
        @JavascriptInterface
        fun send(jsonPayload: String) {
            scheduler.submit("bridge", TaskScheduler.Priority.HIGH) {
                val reply = try {
                    val obj = JSONObject(jsonPayload)
                    if (obj.optString("action") == "kv_set") {
                        sharedKv[obj.optString("key")] = obj.optString("value")
                        JSONObject().put("ok", true).toString()
                    } else if (obj.optString("action") == "kv_get") {
                        val k = obj.optString("key")
                        JSONObject().put("ok", true).put("key", k).put("value", sharedKv[k] ?: "").toString()
                    } else if (obj.optString("action") == "kv_del") {
                        sharedKv.remove(obj.optString("key"))
                        JSONObject().put("ok", true).toString()
                    } else if (obj.optString("action") == "kv_all") {
                        val m = JSONObject()
                        sharedKv.forEach { (k, v) -> m.put(k, v) }
                        JSONObject().put("ok", true).put("data", m).toString()
                    } else if (obj.optString("action") == "device") {
                        val cmd = obj.optString("cmd")
                        runOnUiThread {
                            when (cmd) {
                                "vibrate" -> window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                                "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                "sensor" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            }
                        }
                        JSONObject().put("ok", true).put("cmd", cmd).toString()
                    } else if (obj.optString("action") == "native") {
                        nativeCall(obj.optString("data", "ping"))
                    } else if (obj.optString("action") == "schedule") {
                        val sub = obj.optString("task", "{}")
                        val prio = when (obj.optString("priority", "NORMAL").uppercase()) {
                            "HIGH" -> TaskScheduler.Priority.HIGH
                            "LOW" -> TaskScheduler.Priority.LOW
                            else -> TaskScheduler.Priority.NORMAL
                        }
                        scheduler.submit("script_tick", prio) {
                            val py = Python.getInstance().getModule("runner")
                            py.callAttr("handle_bridge", sub, currentWebDir)
                        }
                        JSONObject().put("ok", true).put("scheduled", true).toString()
                    } else if (obj.optString("action") == "lua") {
                        val code = obj.optString("code", "")
                        val out = evalLua(code)
                        JSONObject().put("ok", true).put("runtime", "lua").put("output", out).toString()
                    } else {
                        val py = Python.getInstance().getModule("runner")
                        py.callAttr("handle_bridge", jsonPayload, currentWebDir).toString()
                    }
                } catch (e: Throwable) {
                    JSONObject().put("ok", false).put("error", e.message ?: "bridge error").toString()
                }
                val quoted = JSONObject.quote(reply)
                runOnUiThread {
                    gameWebView.evaluateJavascript(
                        "if (window.onPyMessage) window.onPyMessage(JSON.parse($quoted));",
                        null
                    )
                }
            }
        }
    }

    private val assetLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            importAssetFile(uri)
        }

    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            importZipCartridge(uri)
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            importScript(uri)
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
            prefs.edit().putString(keyFolderUri, uri.toString()).apply()
            outputView.text = "Games folder updated."
            refreshList()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }

        internalGamesDir = File(filesDir, "games").apply { mkdirs() }
        cacheRunDir = File(filesDir, "run_cache").apply { mkdirs() }

        drawerLayout = findViewById(R.id.drawerLayout)
        topBar = findViewById(R.id.topBar)
        folderBanner = findViewById(R.id.folderBanner)
        folderPathText = findViewById(R.id.folderPathText)
        schedulerStatusText = findViewById(R.id.schedulerStatusText)
        scheduler = TaskScheduler(frameBudgetMs = 8L) { q, ms, status, err ->
            runOnUiThread {
                val errPart = if (err != null) " | ERR" else ""
                schedulerStatusText.text = "SCHED: $status | Q: $q | ${ms}ms$errPart"
            }
        }
        playContainer = findViewById(R.id.playContainer)
        editContainer = findViewById(R.id.editContainer)
        webContainer = findViewById(R.id.webContainer)
        gameWebView = findViewById<WebView>(R.id.gameWebView).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            addJavascriptInterface(PyBridge(), "GameBridge")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val line = "[JS ${msg.messageLevel()}] ${msg.message()} (:${msg.lineNumber()})"
                    runOnUiThread {
                        val prev = outputView.text.toString()
                        outputView.text = if (prev.isEmpty()) line else "$prev\n$line"
                    }
                    return true
                }
            }
        }
        gameRecycler = findViewById(R.id.gameRecycler)
        emptyView = findViewById(R.id.emptyView)
        outputView = findViewById<TextView>(R.id.outputView).apply {
            movementMethod = ScrollingMovementMethod()
        }
        consoleInput = findViewById(R.id.consoleInput)
        editFileName = findViewById(R.id.editFileName)
        editCodeArea = findViewById(R.id.editCodeArea)
        btnExitFullscreen = findViewById(R.id.btnExitFullscreen)
        btnModePlay = findViewById(R.id.btnModePlay)
        btnModeEdit = findViewById(R.id.btnModeEdit)

        adapter = GameAdapter(
            games,
            onPlay = { runEntry(it) },
            onEdit = { openInEditor(it) },
            onDelete = { confirmDelete(it) }
        )
        gameRecycler.layoutManager = LinearLayoutManager(this)
        gameRecycler.adapter = adapter

        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.START)
        }
        btnModePlay.setOnClickListener { setMode(editMode = false) }
        btnModeEdit.setOnClickListener { setMode(editMode = true) }
        findViewById<ImageButton>(R.id.btnFullscreen).setOnClickListener { setFullscreen(true) }
        btnExitFullscreen.setOnClickListener { setFullscreen(false) }
        findViewById<TextView>(R.id.btnChangeFolderQuick).setOnClickListener {
            folderPickerLauncher.launch(null)
        }
        findViewById<TextView>(R.id.btnClearConsole).setOnClickListener {
            outputView.text = ""
        }
        findViewById<TextView>(R.id.btnStopRun).setOnClickListener {
            currentTask?.cancel(true)
            scheduler.clearAll()
            outputView.text = "${outputView.text}\n[Stopped & Queue Cleared]"
        }
        val btnReplLang = findViewById<MaterialButton>(R.id.btnReplLang)
        btnReplLang.setOnClickListener {
            replLang = if (replLang == "PY") "LUA" else "PY"
            btnReplLang.text = replLang
            consoleInput.hint = if (replLang == "PY") ">>> Python expr (e.g. 2+2)" else "lua> Lua code (e.g. print(2+2))"
        }
        findViewById<MaterialButton>(R.id.btnConsoleSend).setOnClickListener {
            runReplInput()
        }
        findViewById<MaterialButton>(R.id.btnCloseWeb).setOnClickListener {
            gameWebView.loadUrl("about:blank")
            webContainer.visibility = View.GONE
        }
        findViewById<MaterialButton>(R.id.btnReloadWeb).setOnClickListener {
            gameWebView.reload()
        }

        val gamepadOverlay = findViewById<FrameLayout>(R.id.gamepadOverlay)
        findViewById<MaterialButton>(R.id.btnTogglePad).setOnClickListener {
            gamepadOverlay.visibility =
                if (gamepadOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        val padMap = listOf(
            R.id.padUp to "ArrowUp",
            R.id.padDown to "ArrowDown",
            R.id.padLeft to "ArrowLeft",
            R.id.padRight to "ArrowRight",
            R.id.padA to "KeyZ",
            R.id.padB to "KeyX"
        )
        padMap.forEach { (id, key) ->
            findViewById<MaterialButton>(id).setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        gameWebView.evaluateJavascript(
                            "window.dispatchEvent(new KeyboardEvent('keydown',{key:'$key',code:'$key'}));",
                            null
                        )
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        gameWebView.evaluateJavascript(
                            "window.dispatchEvent(new KeyboardEvent('keyup',{key:'$key',code:'$key'}));",
                            null
                        )
                    }
                }
                true
            }
        }

        val filterBtns = mapOf(
            "ALL" to findViewById<MaterialButton>(R.id.filterAll),
            "PY" to findViewById<MaterialButton>(R.id.filterPy),
            "WEB" to findViewById<MaterialButton>(R.id.filterWeb),
            "LUA" to findViewById<MaterialButton>(R.id.filterLua)
        )
        filterBtns.forEach { (key, btn) ->
            btn.setOnClickListener {
                activeFilter = key
                filterBtns.forEach { (k, b) ->
                    b.setTextColor(getColor(if (k == activeFilter) R.color.accent_secondary else R.color.text_secondary))
                }
                applyFilter()
            }
        }

        findViewById<MaterialButton>(R.id.btnSaveScript).setOnClickListener {
            saveEditorScript(runAfter = false)
        }
        findViewById<MaterialButton>(R.id.btnSaveAndRun).setOnClickListener {
            saveEditorScript(runAfter = true)
        }

        findViewById<MaterialButton>(R.id.btnNewFile).setOnClickListener {
            val options = arrayOf(
                "Blank File",
                "Python CLI Script (.py)",
                "HTML5 Canvas Game (.html)",
                "Hybrid Python ↔ JS App (.html)",
                "Lua Script (.lua)"
            )
            AlertDialog.Builder(this)
                .setTitle("Create New Game / App")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            editFileName.setText("")
                            editCodeArea.setText("")
                        }
                        1 -> {
                            editFileName.setText("my_script.py")
                            editCodeArea.setText("print(\"Hello from my new Python app!\")\n")
                        }
                        2 -> {
                            editFileName.setText("my_canvas_game.html")
                            editCodeArea.setText("<!DOCTYPE html>\n<html><body style='margin:0;background:#0f1117;color:#00d4aa;font-family:monospace'>\n<canvas id='c'></canvas>\n<script>\nconst c=document.getElementById('c'),x=c.getContext('2d');\nc.width=innerWidth;c.height=innerHeight;\nx.fillStyle='#7c5cff';x.fillRect(40,40,120,120);\n</script></body></html>")
                        }
                        3 -> {
                            editFileName.setText("my_hybrid_app.html")
                            editCodeArea.setText("<!DOCTYPE html>\n<html><body style='background:#0f1117;color:#fff;font-family:monospace;padding:20px'>\n<button onclick=\"GameBridge.send(JSON.stringify({action:'ping'}))\">Ping Python</button>\n<pre id='out'></pre>\n<script>window.onPyMessage=r=>document.getElementById('out').textContent=JSON.stringify(r,null,2);</script>\n</body></html>")
                        }
                        4 -> {
                            editFileName.setText("my_script.lua")
                            editCodeArea.setText("print(\"Hello from Lua!\")\n")
                        }
                    }
                    editFileName.requestFocus()
                }
                .show()
        }

        val symbolBar = findViewById<LinearLayout>(R.id.symbolBar)
        val editorStatsText = findViewById<TextView>(R.id.editorStatsText)
        val langButtons = mapOf(
            "py" to findViewById<MaterialButton>(R.id.langPy),
            "html" to findViewById<MaterialButton>(R.id.langHtml),
            "js" to findViewById<MaterialButton>(R.id.langJs),
            "lua" to findViewById<MaterialButton>(R.id.langLua)
        )

        fun rebuildSymbolBar(lang: String) {
            symbolBar.removeAllViews()
            val items = when (lang) {
                "py" -> listOf(
                    "Tab" to "    ", "def" to "def ", "print" to "print()", ":" to ":",
                    "(" to "(", ")" to ")", "[" to "[", "]" to "]", "{" to "{", "}" to "}",
                    "\"" to "\"", "'" to "'", "#" to "#", "=" to "="
                )
                "html" -> listOf(
                    "Tab" to "  ", "<div>" to "<div></div>", "<script>" to "<script>\n\n</script>",
                    "<canvas>" to "<canvas id=\"c\"></canvas>", "<style>" to "<style>\n\n</style>",
                    "<" to "<", ">" to ">", "/" to "/", "=" to "=", "\"" to "\""
                )
                "js" -> listOf(
                    "Tab" to "  ", "let" to "let ", "fn" to "function () {\n  \n}",
                    "=>" to " => ", "log" to "console.log()", "(" to "(", ")" to ")",
                    "{" to "{", "}" to "}", ";" to ";", "\"" to "\"", "=" to "="
                )
                "lua" -> listOf(
                    "Tab" to "  ", "local" to "local ", "fn" to "function()\n  \nend",
                    "then" to "then", "end" to "end", "print" to "print()",
                    ".." to " .. ", "{" to "{", "}" to "}", "\"" to "\"", "=" to "="
                )
                else -> listOf("Tab" to "    ", "(" to "(", ")" to ")", "=" to "=")
            }
            items.forEach { (label, insert) ->
                val btn = MaterialButton(this).apply {
                    text = label
                    textSize = 11f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (8 * resources.displayMetrics.density).toInt()
                    setPadding(18, 0, 18, 0)
                    setOnClickListener {
                        val start = editCodeArea.selectionStart.coerceAtLeast(0)
                        val end = editCodeArea.selectionEnd.coerceAtLeast(0)
                        editCodeArea.text.replace(minOf(start, end), maxOf(start, end), insert)
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (34 * resources.displayMetrics.density).toInt()
                ).apply { marginEnd = 6 }
                symbolBar.addView(btn, lp)
            }
        }

        fun updateEditorStats() {
            val txt = editCodeArea.text?.toString() ?: ""
            val lines = if (txt.isEmpty()) 1 else txt.count { it == '\n' } + 1
            editorStatsText.text = "${editorLang.uppercase()} | $lines line${if (lines == 1) "" else "s"} | ${txt.length} chars"
            // Line numbers now rendered directly inside LinedCodeEditText
        }

        fun setEditorLanguage(lang: String, renameExtension: Boolean) {
            editorLang = lang
            langButtons.forEach { (k, b) ->
                val active = (k == lang)
                b.setTextColor(getColor(if (active) R.color.accent_secondary else R.color.text_secondary))
                b.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    android.graphics.Color.parseColor(if (active) "#2d2f45" else "#00000000")
                )
            }
            if (renameExtension) {
                val cur = editFileName.text.toString().trim()
                val base = if (cur.isEmpty()) "main" else cur.substringBeforeLast('.')
                editFileName.setText("$base.$lang")
            }
            editCodeArea.hint = when (lang) {
                "py" -> "# Python 3.11 script..."
                "html" -> "<!-- HTML5 / Canvas / Hybrid App -->"
                "js" -> "// JavaScript code..."
                "lua" -> "-- Lua 5.2 script..."
                else -> "// Code..."
            }
            rebuildSymbolBar(lang)
            editCodeArea.text?.let { applySyntaxHighlight(it, lang) }
            updateEditorStats()
        }

        langButtons.forEach { (lang, btn) ->
            btn.setOnClickListener { setEditorLanguage(lang, renameExtension = true) }
        }

        editCodeArea.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (!ignoreUndoPush && s != null) {
                    val snap = s.toString()
                    if (editorUndoStack.lastOrNull() != snap) {
                        if (editorUndoStack.size >= 40) editorUndoStack.removeFirst()
                        editorUndoStack.addLast(snap)
                    }
                }
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isAutoIndenting || s == null || count != 1 || s[start] != '\n') return
                val textBefore = s.subSequence(0, start).toString()
                val prevLineStart = textBefore.lastIndexOf('\n') + 1
                val prevLine = textBefore.substring(prevLineStart)
                val baseIndent = prevLine.takeWhile { it == ' ' || it == '\t' }
                val trimmed = prevLine.trimEnd()
                val shouldIndent = when (editorLang) {
                    "py" -> trimmed.endsWith(":")
                    "js" -> trimmed.endsWith("{")
                    "lua" -> trimmed.endsWith("then") || trimmed.endsWith("do") || trimmed.startsWith("function")
                    else -> false
                }
                val extra = if (shouldIndent) (if (editorLang == "py") "    " else "  ") else ""
                val insertIndent = baseIndent + extra
                if (insertIndent.isNotEmpty()) {
                    isAutoIndenting = true
                    editCodeArea.text.insert(start + 1, insertIndent)
                    isAutoIndenting = false
                }
            }
            override fun afterTextChanged(s: Editable?) {
                updateEditorStats()
                validateRunnable?.let { validateHandler.removeCallbacks(it) }
                val codeSnapshot = s?.toString() ?: ""
                val langSnapshot = editorLang
                val r = Runnable {
                    scheduler.submit("lint_$langSnapshot", TaskScheduler.Priority.LOW) {
                        val (ok, line, msg) = runLiveValidation(codeSnapshot, langSnapshot)
                        runOnUiThread {
                            val diag = findViewById<TextView>(R.id.editorDiagText)
                            lastDiagLine = line
                            val editable = editCodeArea.text
                            if (editable != null) {
                                editable.getSpans(0, editable.length, BackgroundColorSpan::class.java)
                                    .forEach { editable.removeSpan(it) }
                            }
                            if (ok) {
                                if (editable != null) applySyntaxHighlight(editable, langSnapshot)
                                diag.text = "✓ $msg"
                                diag.setTextColor(android.graphics.Color.parseColor("#00d4aa"))
                            } else {
                                if (editable != null) applySyntaxHighlight(editable, langSnapshot)
                                diag.text = "✗ L$line: $msg  (tap to jump)"
                                diag.setTextColor(android.graphics.Color.parseColor("#ff6b6b"))
                                if (editable != null) {
                                    val full = editable.toString()
                                    val lines = full.split('\n')
                                    val targetIdx = (line - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
                                    var lStart = 0
                                    for (i in 0 until targetIdx) lStart += lines[i].length + 1
                                    val lEnd = (lStart + (lines.getOrNull(targetIdx)?.length ?: 0)).coerceIn(lStart, editable.length)
                                    if (lEnd > lStart) {
                                        editable.setSpan(
                                            BackgroundColorSpan(android.graphics.Color.parseColor("#44ff4d4d")),
                                            lStart,
                                            lEnd,
                                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                validateRunnable = r
                validateHandler.postDelayed(r, 400L)
            }
        })

        findViewById<TextView>(R.id.btnEditorFiles)?.setOnClickListener {
            showFileExplorerDialog()
        }

        findViewById<TextView>(R.id.btnEditorWrap)?.let { wrapBtn ->
            wrapBtn.setOnClickListener {
                val editor = editCodeArea as? LinedCodeEditText
                if (editor != null) {
                    editor.wrapLines = !editor.wrapLines
                    wrapBtn.text = if (editor.wrapLines) "Wrap: ON" else "Wrap: OFF"
                    wrapBtn.setTextColor(android.graphics.Color.parseColor(if (editor.wrapLines) "#00d4aa" else "#94a3b8"))
                }
            }
        }

        findViewById<TextView>(R.id.btnEditorTemplate).setOnClickListener {
            val tpl = when (editorLang) {
                "py" -> "def main():\n    print(\"Hello from Python 3.11!\")\n\nif __name__ == \"__main__\":\n    main()\n"
                "html" -> "<!DOCTYPE html>\n<html>\n<body style=\"margin:0;background:#0d111a;color:#00d4aa;font-family:monospace;padding:16px\">\n  <h2>HTML5 Canvas Ready</h2>\n  <canvas id=\"c\" width=\"320\" height=\"200\" style=\"border:1px solid #00d4aa\"></canvas>\n  <script>\n    const ctx = document.getElementById('c').getContext('2d');\n    ctx.fillStyle = '#c792ea';\n    ctx.fillRect(40, 40, 80, 80);\n  </script>\n</body>\n</html>\n"
                "js" -> "console.log('JS runtime ready');\nlet score = 0;\nfunction add(pts) { score += pts; return score; }\nconsole.log('Score:', add(10));\n"
                "lua" -> "local function greet(name)\n  print('Hello from Lua, ' .. name)\nend\n\ngreet('Game Loader')\n"
                else -> ""
            }
            if (tpl.isNotEmpty()) {
                editorUndoStack.addLast(editCodeArea.text.toString())
                editCodeArea.setText(tpl)
                editCodeArea.setSelection(tpl.length)
            }
        }

        findViewById<TextView>(R.id.btnEditorRedo).setOnClickListener {
            if (editorRedoStack.isNotEmpty()) {
                ignoreUndoPush = true
                editorUndoStack.addLast(editCodeArea.text.toString())
                val next = editorRedoStack.removeLast()
                editCodeArea.setText(next)
                editCodeArea.setSelection(next.length)
                ignoreUndoPush = false
            }
        }

        findViewById<TextView>(R.id.btnEditorUndo).setOnClickListener {
            if (editorUndoStack.isNotEmpty()) {
                editorRedoStack.addLast(editCodeArea.text.toString())
            }
            if (editorUndoStack.isNotEmpty()) {
                ignoreUndoPush = true
                val prev = editorUndoStack.removeLast()
                editCodeArea.setText(prev)
                editCodeArea.setSelection(prev.length)
                ignoreUndoPush = false
            }
        }

        findViewById<TextView>(R.id.btnEditorClear).setOnClickListener {
            if (editCodeArea.text.isNotEmpty()) {
                editorUndoStack.addLast(editCodeArea.text.toString())
                editCodeArea.setText("")
            }
        }

        findViewById<TextView>(R.id.editorDiagText).setOnClickListener {
            val txt = editCodeArea.text?.toString() ?: return@setOnClickListener
            val lines = txt.split('\n')
            var pos = 0
            val targetIdx = (lastDiagLine - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
            for (i in 0 until targetIdx) pos += lines[i].length + 1
            editCodeArea.requestFocus()
            editCodeArea.setSelection(pos.coerceIn(0, txt.length))
        }

        editCodeArea.isEnabled = true
        editCodeArea.isFocusable = true
        editCodeArea.isFocusableInTouchMode = true
        editCodeArea.isCursorVisible = true
        editCodeArea.setOnClickListener {
            editCodeArea.requestFocus()
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(editCodeArea, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }

        // Scroll & line sync handled natively by LinedCodeEditText

        findViewById<EditText>(R.id.librarySearchInput)?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                activeSearchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                refreshList()
            }
        })

        refreshEditorFileTabs()
        applyEditorLang = { l, r -> setEditorLanguage(l, r) }
        setEditorLanguage("py", renameExtension = false)

        findViewById<NavigationView>(R.id.navView).setNavigationItemSelectedListener { item ->
            drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.nav_play -> setMode(false)
                R.id.nav_edit -> setMode(true)
                R.id.nav_templates -> installStarterTemplates()
                R.id.nav_import -> importLauncher.launch(arrayOf("*/*"))
                R.id.nav_import_zip -> zipLauncher.launch(arrayOf("application/zip", "*/*"))
                R.id.nav_import_asset -> assetLauncher.launch(arrayOf("*/*"))
                R.id.nav_browse_assets -> showAssetsDialog()
                R.id.nav_export_zip -> exportGamesAsZip()
                R.id.nav_set_folder -> folderPickerLauncher.launch(null)
                R.id.nav_reset_folder -> {
                    prefs.edit().remove(keyFolderUri).apply()
                    outputView.text = "Switched back to internal games folder."
                    refreshList()
                }
                R.id.nav_sample -> {
                    setMode(false)
                    val py = Python.getInstance().getModule("runner")
                    outputView.text = py.callAttr("run_sample").toString()
                }
            }
            true
        }

        refreshList()
    }

    private fun evalLua(code: String): String {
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

    private fun runReplInput() {
        val code = consoleInput.text.toString().trim()
        if (code.isEmpty()) return
        consoleInput.setText("")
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

    private fun installStarterTemplates() {
        val pyHello = """
            import platform
            print("Hello from Python", platform.python_version())
            for i in range(1, 6):
                print(f"Tick {i}/5")
        """.trimIndent()

        val multiLayerHtml = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
            <style>
              body { margin:0; background:#0f1117; overflow:hidden; font-family:monospace; color:#00d4aa; }
              canvas { position:absolute; inset:0; width:100vw; height:100vh; }
              #hud { pointer-events:none; }
            </style>
            </head>
            <body>
            <canvas id="bg"></canvas>
            <canvas id="world"></canvas>
            <canvas id="hud"></canvas>
            <script>
              const ids = ["bg","world","hud"];
              const ctx = {};
              let w, h, x = 80, y = 120, vx = 3.2, vy = 2.6, taps = 0;
              function resize() {
                w = window.innerWidth; h = window.innerHeight;
                ids.forEach(id => {
                  const c = document.getElementById(id);
                  c.width = w; c.height = h;
                  ctx[id] = c.getContext("2d");
                });
                ctx.bg.fillStyle = "#0f1117";
                ctx.bg.fillRect(0, 0, w, h);
                ctx.bg.strokeStyle = "#1d2230";
                for (let gx = 0; gx < w; gx += 32) { ctx.bg.beginPath(); ctx.bg.moveTo(gx,0); ctx.bg.lineTo(gx,h); ctx.bg.stroke(); }
                for (let gy = 0; gy < h; gy += 32) { ctx.bg.beginPath(); ctx.bg.moveTo(0,gy); ctx.bg.lineTo(w,gy); ctx.bg.stroke(); }
              }
              window.addEventListener("resize", resize);
              window.addEventListener("pointerdown", e => { x = e.clientX; y = e.clientY; taps++; });
              resize();
              function loop() {
                ctx.world.clearRect(0, 0, w, h);
                x += vx; y += vy;
                if (x < 20 || x > w - 20) vx *= -1;
                if (y < 20 || y > h - 20) vy *= -1;
                ctx.world.fillStyle = "#7c5cff";
                ctx.world.beginPath(); ctx.world.arc(x, y, 20, 0, Math.PI * 2); ctx.world.fill();
                ctx.hud.clearRect(0, 0, w, h);
                ctx.hud.fillStyle = "#00d4aa";
                ctx.hud.font = "16px monospace";
                ctx.hud.fillText("3-Layer Canvas | Tap to move | Taps: " + taps, 16, 36);
                requestAnimationFrame(loop);
              }
              loop();
            </script>
            </body>
            </html>
        """.trimIndent()

        val hybridHtml = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              body { background:#0f1117; color:#f1f3f9; font-family:monospace; padding:24px; text-align:center; }
              button { background:#7c5cff; color:#fff; border:none; border-radius:10px; padding:12px 20px; font-size:16px; margin:8px; }
              pre { background:#090b10; color:#00d4aa; padding:14px; border-radius:10px; text-align:left; overflow:auto; }
            </style>
            </head>
            <body>
              <h2>Python ↔ JS Hybrid Bridge</h2>
              <button onclick="send({action:'ping'})">Ping Python</button>
              <button onclick="send({action:'step',delta:1,input:'tap'})">Step +1 in Python</button>
              <pre id="log">Waiting for Python...</pre>
              <script>
                function send(obj) {
                  if (window.GameBridge) window.GameBridge.send(JSON.stringify(obj));
                  else document.getElementById("log").textContent = "GameBridge unavailable";
                }
                window.onPyMessage = function(res) {
                  document.getElementById("log").textContent = JSON.stringify(res, null, 2);
                };
              </script>
            </body>
            </html>
        """.trimIndent()

        File(internalGamesDir, "hello_python.py").writeText(pyHello)
        File(internalGamesDir, "multilayer_canvas.html").writeText(multiLayerHtml)
        val luaHello = """
            print("Hello from Lua 5.2 (LuaJ)!")
            for i = 1, 5 do
                print("Lua tick " .. i .. "/5")
            end
        """.trimIndent()

        File(internalGamesDir, "hybrid_bridge.html").writeText(hybridHtml)
        File(internalGamesDir, "hello_lua.lua").writeText(luaHello)

        setMode(editMode = false)
        outputView.text = "Added 4 starter templates:\n• hello_python.py\n• multilayer_canvas.html\n• hybrid_bridge.html\n• hello_lua.lua"
        refreshList()
    }

    private fun setMode(editMode: Boolean) {
        playContainer.visibility = if (editMode) View.GONE else View.VISIBLE
        editContainer.visibility = if (editMode) View.VISIBLE else View.GONE
        btnModePlay.setTextColor(getColor(if (editMode) R.color.text_secondary else R.color.text_primary))
        btnModeEdit.setTextColor(getColor(if (editMode) R.color.text_primary else R.color.text_secondary))
    }

    private fun setFullscreen(enabled: Boolean) {
        topBar.visibility = if (enabled) View.GONE else View.VISIBLE
        folderBanner.visibility = if (enabled) View.GONE else View.VISIBLE
        btnExitFullscreen.visibility = if (enabled) View.VISIBLE else View.GONE

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun getSavedFolderUri(): Uri? {
        val raw = prefs.getString(keyFolderUri, null) ?: return null
        return Uri.parse(raw)
    }

    private fun refreshList() {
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

    private fun applyFilter() {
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

    private fun loadInternalGames() {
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

    private fun runEntry(entry: GameEntry) {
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
            webContainer.visibility = View.VISIBLE
            if (entry.ext == "js") {
                val js = fileToRun.readText()
                val html = "<html><body style='background:#0f1117;color:#00d4aa;font-family:monospace;padding:16px;'><pre id='out'></pre><script>const log=(...a)=>{document.getElementById('out').textContent+=a.join(' ')+'\\n'};console.log=log;try{$js}catch(e){log(e)}</script></body></html>"
                gameWebView.loadDataWithBaseURL("file://$currentWebDir/", html, "text/html", "UTF-8", null)
            } else {
                gameWebView.loadUrl("file://${fileToRun.absolutePath}")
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

    private fun openInEditor(entry: GameEntry) {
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

    private fun confirmDelete(entry: GameEntry) {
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

    private fun saveEditorScript(runAfter: Boolean) {
        val rawName = editFileName.text.toString().trim()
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

    private fun importScript(uri: Uri) {
        val name = resolveFileName(uri) ?: "game_${System.currentTimeMillis()}.py"
        val destName = if (name.substringAfterLast('.', "").lowercase() in supportedExts) name else "$name.py"
        val dest = File(internalGamesDir, destName)
        contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        outputView.text = "Imported: $destName"
        refreshList()
    }

    private fun resolveFileName(uri: Uri): String? {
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

    private fun importZipCartridge(uri: Uri) {
        val rawName = resolveFileName(uri)?.substringBeforeLast('.') ?: "cart_${System.currentTimeMillis()}"
        val destDir = File(internalGamesDir, rawName).apply { mkdirs() }
        var count = 0
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(destDir, entry.name)
                        if (outFile.canonicalPath.startsWith(destDir.canonicalPath)) {
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                outFile.outputStream().use { out -> zis.copyTo(out) }
                                count++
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

    private fun runLiveValidation(code: String, lang: String): Triple<Boolean, Int, String> {
        if (code.isBlank()) return Triple(true, 1, "Empty buffer")
        return when (lang) {
            "py" -> {
                try {
                    val py = Python.getInstance().getModule("runner")
                    val raw = py.callAttr("validate_code", code, "py").toString()
                    val obj = JSONObject(raw)
                    Triple(
                        obj.optBoolean("ok", true),
                        obj.optInt("line", 1),
                        obj.optString("message", "OK")
                    )
                } catch (e: Throwable) {
                    Triple(false, 1, e.message ?: "Python validator error")
                }
            }
            "lua" -> {
                try {
                    val globals = JsePlatform.standardGlobals()
                    globals.load(code)
                    Triple(true, 1, "Syntax OK (LuaJ compiler)")
                } catch (e: Throwable) {
                    val msg = e.message ?: "Lua syntax error"
                    val match = Regex(":(\\d+):").find(msg)
                    val line = match?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    Triple(false, line, msg.substringAfterLast(':').trim())
                }
            }
            "js" -> validateBrackets(code, "JS")
            "html" -> validateHtmlAndBrackets(code)
            else -> Triple(true, 1, "OK")
        }
    }

    private fun validateBrackets(code: String, label: String): Triple<Boolean, Int, String> {
        val stack = ArrayDeque<Pair<Char, Int>>()
        var line = 1
        var inStr: Char? = null
        var i = 0
        while (i < code.length) {
            val ch = code[i]
            if (ch == '\n') line++
            if (inStr != null) {
                if (ch == '\\' && i + 1 < code.length) { i += 2; continue }
                if (ch == inStr) inStr = null
                i++; continue
            }
            if (ch == '/' && i + 1 < code.length && code[i + 1] == '/') {
                while (i < code.length && code[i] != '\n') i++
                continue
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                inStr = ch
            } else if (ch == '(' || ch == '[' || ch == '{') {
                stack.addLast(ch to line)
            } else if (ch == ')' || ch == ']' || ch == '}') {
                if (stack.isEmpty()) return Triple(false, line, "Unmatched '$ch' ($label)")
                val (open, _) = stack.removeLast()
                val match = (open == '(' && ch == ')') || (open == '[' && ch == ']') || (open == '{' && ch == '}')
                if (!match) return Triple(false, line, "Mismatched '$open' vs '$ch' ($label)")
            }
            i++
        }
        if (inStr != null) return Triple(false, line, "Unclosed string literal ($label)")
        if (stack.isNotEmpty()) {
            val (open, openLine) = stack.last()
            return Triple(false, openLine, "Unclosed '$open' ($label)")
        }
        return Triple(true, 1, "Syntax OK ($label brackets/strings balanced)")
    }

    private fun validateHtmlAndBrackets(code: String): Triple<Boolean, Int, String> {
        val tagRegex = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)[^>]*?(/?)>")
        val voidTags = setOf("meta", "link", "br", "hr", "img", "input", "source", "area", "base", "col", "embed", "param", "track", "wbr")
        val stack = ArrayDeque<Pair<String, Int>>()
        for (m in tagRegex.findAll(code)) {
            val isClose = m.groupValues[1] == "/"
            val name = m.groupValues[2].lowercase()
            val isSelf = m.groupValues[3] == "/"
            if (name in voidTags || isSelf) continue
            val line = code.substring(0, m.range.first).count { it == '\n' } + 1
            if (!isClose) {
                stack.addLast(name to line)
            } else {
                if (stack.isEmpty()) return Triple(false, line, "Unexpected closing </$name>")
                val (open, _) = stack.removeLast()
                if (open != name) return Triple(false, line, "Expected </$open> before </$name>")
            }
        }
        if (stack.isNotEmpty()) {
            val (open, openLine) = stack.last()
            return Triple(false, openLine, "Unclosed <$open> tag")
        }
        return Triple(true, 1, "HTML structure OK")
    }

    private fun importAssetFile(uri: Uri) {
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

    private fun showAssetsDialog() {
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

    @Suppress("unused")
    private fun launchCartridgeManifest(dir: File): Boolean {
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return false
        return try {
            val obj = JSONObject(mf.readText())
            when (obj.optString("orientation", "").lowercase()) {
                "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            val entry = File(dir, obj.optString("entry", "index.html"))
            if (entry.exists()) {
                outputView.text = "Loaded cartridge '${obj.optString("name", dir.name)}' → ${entry.name}"
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("unused")
    private fun applySyntaxHighlight(editable: android.text.Editable, lang: String) {
        editable.getSpans(0, editable.length, ForegroundColorSpan::class.java)
            .forEach { editable.removeSpan(it) }
        val text = editable.toString()
        val kwRegex = when (lang) {
            "py" -> Regex("\\b(def|class|if|elif|else|for|while|return|import|from|try|except|with|as|True|False|None)\\b")
            "lua" -> Regex("\\b(local|function|if|then|elseif|else|for|while|do|end|return|true|false|nil)\\b")
            else -> Regex("\\b(let|const|var|function|if|else|for|while|return|true|false|null|new)\\b")
        }
        val kwColor = android.graphics.Color.parseColor("#c792ea")
        val strColor = android.graphics.Color.parseColor("#c3e88d")
        val comColor = android.graphics.Color.parseColor("#546e7a")

        kwRegex.findAll(text).forEach {
            editable.setSpan(ForegroundColorSpan(kwColor), it.range.first, it.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        Regex("(\"[^\"\\n]*\"|'[^'\\n]*')").findAll(text).forEach {
            editable.setSpan(ForegroundColorSpan(strColor), it.range.first, it.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val comRegex = when (lang) {
            "py" -> Regex("#[^\\n]*")
            "lua" -> Regex("--[^\\n]*")
            else -> Regex("//[^\\n]*")
        }
        comRegex.findAll(text).forEach {
            editable.setSpan(ForegroundColorSpan(comColor), it.range.first, it.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun refreshEditorFileTabs() {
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

    private fun exportGamesAsZip() {
        val stamp = System.currentTimeMillis()
        val outFile = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "game_loader_export_$stamp.zip")
        var count = 0
        try {
            ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
                internalGamesDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(internalGamesDir).path
                    zos.putNextEntry(ZipEntry(rel))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                    count++
                }
            }
            outputView.text = "Exported $count files → ${outFile.absolutePath}"
        } catch (e: Throwable) {
            outputView.text = "ZIP export error: ${e.message}"
        }
    }

    private fun showFileExplorerDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }

        // Action bar: + File | + Folder | Expand All | Collapse All
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 12)
        }
        fun mkBtn(label: String, colorHex: String, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 11f
                setPadding(18, 10, 18, 10)
                setTextColor(android.graphics.Color.parseColor(colorHex))
                setBackgroundColor(android.graphics.Color.parseColor("#1e293b"))
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
            }

        lateinit var dialog: AlertDialog
        val treeContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun rebuildTree() {
            treeContainer.removeAllViews()
            fun addDir(dir: File, depth: Int) {
                val children = dir.listFiles()?.sortedWith(
                    compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
                ) ?: emptyList()

                for (f in children) {
                    val rel = f.relativeTo(internalGamesDir).path
                    val row = TextView(this).apply {
                        textSize = 13f
                        typeface = android.graphics.Typeface.MONOSPACE
                        setPadding(depth * 36 + 12, 14, 12, 14)
                        val isCurrent = (currentEditingFile?.absolutePath == f.absolutePath)
                        setBackgroundColor(
                            android.graphics.Color.parseColor(
                                if (isCurrent) "#2d2f45" else "#0f172a"
                            )
                        )
                        if (f.isDirectory) {
                            val expanded = expandedDirs.contains(rel)
                            text = "${if (expanded) "▾" else "▸"} 📁 ${f.name}/"
                            setTextColor(android.graphics.Color.parseColor("#38bdf8"))
                            setOnClickListener {
                                if (expanded) expandedDirs.remove(rel) else expandedDirs.add(rel)
                                rebuildTree()
                            }
                            setOnLongClickListener {
                                showFolderActionsDialog(f) { rebuildTree() }
                                true
                            }
                        } else {
                            text = "   📄 ${f.name}  (${f.length()}B)"
                            setTextColor(android.graphics.Color.parseColor(if (isCurrent) "#00d4aa" else "#e2e8f0"))
                            setOnClickListener {
                                openFileInEditor(f)
                                dialog.dismiss()
                            }
                            setOnLongClickListener {
                                showFileActionsDialog(f) { rebuildTree() }
                                true
                            }
                        }
                    }
                    treeContainer.addView(row, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 2 })

                    if (f.isDirectory && expandedDirs.contains(rel)) {
                        addDir(f, depth + 1)
                    }
                }
            }
            addDir(internalGamesDir, 0)
            if (treeContainer.childCount == 0) {
                treeContainer.addView(TextView(this).apply {
                    text = "No files yet. Tap + File or + Folder."
                    setTextColor(android.graphics.Color.parseColor("#64748b"))
                    setPadding(12, 24, 12, 24)
                })
            }
        }

        actionRow.addView(mkBtn("+ File", "#00d4aa") {
            promptCreateEntry(internalGamesDir, isDir = false) { rebuildTree() }
        })
        actionRow.addView(mkBtn("+ Folder", "#c792ea") {
            promptCreateEntry(internalGamesDir, isDir = true) { rebuildTree() }
        })
        actionRow.addView(mkBtn("Expand", "#e2e8f0") {
            internalGamesDir.walkTopDown().filter { it.isDirectory && it != internalGamesDir }.forEach {
                expandedDirs.add(it.relativeTo(internalGamesDir).path)
            }
            rebuildTree()
        })
        actionRow.addView(mkBtn("Collapse", "#94a3b8") {
            expandedDirs.clear()
            rebuildTree()
        })

        val scroll = android.widget.ScrollView(this).apply {
            addView(treeContainer)
        }
        container.addView(actionRow)
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.55).toInt()
        ))

        rebuildTree()
        dialog = AlertDialog.Builder(this)
            .setTitle("Project Files (Tap open • Hold manage)")
            .setView(container)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    private fun openFileInEditor(f: File) {
        currentEditingFile = f
        val rel = f.relativeTo(internalGamesDir).path
        editFileName.setText(rel)
        try {
            editCodeArea.setText(f.readText())
        } catch (e: Throwable) {
            outputView.text = "Read error: ${e.message}"
        }
        val ext = f.extension.lowercase()
        if (ext in setOf("py", "html", "js", "lua")) {
            editorLang = ext
        }
        refreshEditorFileTabs()
    }

    private fun showFolderActionsDialog(dir: File, onChanged: () -> Unit) {
        val options = arrayOf("New File Here", "New Subfolder Here", "Delete Folder")
        AlertDialog.Builder(this)
            .setTitle("Folder: ${dir.name}/")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> promptCreateEntry(dir, isDir = false, onChanged)
                    1 -> promptCreateEntry(dir, isDir = true, onChanged)
                    2 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Delete ${dir.name}/?")
                            .setMessage("This will permanently delete this folder and all files inside it.")
                            .setPositiveButton("Delete") { _, _ ->
                                dir.deleteRecursively()
                                expandedDirs.remove(dir.relativeTo(internalGamesDir).path)
                                refreshEditorFileTabs()
                                refreshList()
                                onChanged()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showFileActionsDialog(file: File, onChanged: () -> Unit) {
        val rel = file.relativeTo(internalGamesDir).path
        val options = arrayOf("Open / Edit", "Rename", "Info", "Delete")
        AlertDialog.Builder(this)
            .setTitle(rel)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openFileInEditor(file)
                    1 -> {
                        val input = EditText(this).apply { setText(file.name) }
                        AlertDialog.Builder(this)
                            .setTitle("Rename File")
                            .setView(input)
                            .setPositiveButton("Rename") { _, _ ->
                                val name = input.text.toString().trim()
                                if (name.isNotEmpty() && !name.contains("/")) {
                                    val dest = File(file.parentFile, name)
                                    if (file.renameTo(dest)) {
                                        if (currentEditingFile?.absolutePath == file.absolutePath) {
                                            currentEditingFile = dest
                                            editFileName.setText(dest.relativeTo(internalGamesDir).path)
                                        }
                                        refreshEditorFileTabs()
                                        refreshList()
                                        onChanged()
                                    }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    2 -> {
                        val lines = try { file.readLines().size } catch (_: Throwable) { 0 }
                        AlertDialog.Builder(this)
                            .setTitle(file.name)
                            .setMessage("Path: $rel\nSize: ${file.length()} bytes\nLines: $lines")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    3 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Delete $rel?")
                            .setPositiveButton("Delete") { _, _ ->
                                file.delete()
                                if (currentEditingFile?.absolutePath == file.absolutePath) {
                                    currentEditingFile = null
                                }
                                refreshEditorFileTabs()
                                refreshList()
                                onChanged()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun promptCreateEntry(parentDir: File, isDir: Boolean, onChanged: () -> Unit) {
        val input = EditText(this).apply {
            hint = if (isDir) "folder_name" else "file_name.py / .html / .js / .lua"
        }
        AlertDialog.Builder(this)
            .setTitle(if (isDir) "New Folder in /${parentDir.relativeTo(internalGamesDir).path}" else "New File in /${parentDir.relativeTo(internalGamesDir).path}")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty() && !name.contains("..")) {
                    val target = File(parentDir, name)
                    if (isDir) {
                        target.mkdirs()
                        expandedDirs.add(target.relativeTo(internalGamesDir).path)
                    } else {
                        target.parentFile?.mkdirs()
                        if (!target.exists()) target.writeText("")
                        openFileInEditor(target)
                    }
                    refreshEditorFileTabs()
                    refreshList()
                    onChanged()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
