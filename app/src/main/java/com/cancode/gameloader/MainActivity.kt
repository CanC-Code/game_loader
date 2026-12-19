package com.cancode.gameloader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.method.ScrollingMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import java.io.File
import java.util.concurrent.Executors

data class GameEntry(
    val name: String,
    val localFile: File?,
    val safUri: Uri?
) {
    val ext: String get() = name.substringAfterLast('.', "").lowercase()
    val badge: String get() = when (ext) {
        "html", "htm" -> "WEB"
        "js" -> "JS"
        else -> "PY"
    }
    val isWeb: Boolean get() = ext == "html" || ext == "htm" || ext == "js"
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

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var topBar: LinearLayout
    private lateinit var folderBanner: LinearLayout
    private lateinit var folderPathText: TextView
    private lateinit var playContainer: LinearLayout
    private lateinit var editContainer: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var gameWebView: WebView
    private lateinit var gameRecycler: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var outputView: TextView
    private lateinit var editFileName: EditText
    private lateinit var editCodeArea: EditText
    private lateinit var btnExitFullscreen: ImageButton
    private lateinit var btnModePlay: MaterialButton
    private lateinit var btnModeEdit: MaterialButton

    private lateinit var internalGamesDir: File
    private lateinit var cacheRunDir: File
    private lateinit var adapter: GameAdapter
    private val games = mutableListOf<GameEntry>()
    private val executor = Executors.newSingleThreadExecutor()
    private val supportedExts = setOf("py", "html", "htm", "js")

    private val prefs by lazy { getSharedPreferences("game_loader_prefs", MODE_PRIVATE) }
    private val keyFolderUri = "custom_folder_uri"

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
        playContainer = findViewById(R.id.playContainer)
        editContainer = findViewById(R.id.editContainer)
        webContainer = findViewById(R.id.webContainer)
        gameWebView = findViewById<WebView>(R.id.gameWebView).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
        gameRecycler = findViewById(R.id.gameRecycler)
        emptyView = findViewById(R.id.emptyView)
        outputView = findViewById<TextView>(R.id.outputView).apply {
            movementMethod = ScrollingMovementMethod()
        }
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
        findViewById<MaterialButton>(R.id.btnCloseWeb).setOnClickListener {
            gameWebView.loadUrl("about:blank")
            webContainer.visibility = View.GONE
        }

        findViewById<MaterialButton>(R.id.btnSaveScript).setOnClickListener {
            saveEditorScript(runAfter = false)
        }
        findViewById<MaterialButton>(R.id.btnSaveAndRun).setOnClickListener {
            saveEditorScript(runAfter = true)
        }

        findViewById<NavigationView>(R.id.navView).setNavigationItemSelectedListener { item ->
            drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.nav_play -> setMode(false)
                R.id.nav_edit -> setMode(true)
                R.id.nav_import -> importLauncher.launch(arrayOf("*/*"))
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

        adapter.notifyDataSetChanged()
        emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
        gameRecycler.visibility = if (games.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun loadInternalGames() {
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
            webContainer.visibility = View.VISIBLE
            if (entry.ext == "js") {
                val js = fileToRun.readText()
                val html = "<html><body style='background:#0f1117;color:#00d4aa;font-family:monospace;padding:16px;'><pre id='out'></pre><script>const log=(...a)=>{document.getElementById('out').textContent+=a.join(' ')+'\\n'};console.log=log;try{$js}catch(e){log(e)}</script></body></html>"
                gameWebView.loadDataWithBaseURL("file://${fileToRun.parent}/", html, "text/html", "UTF-8", null)
            } else {
                gameWebView.loadUrl("file://${fileToRun.absolutePath}")
            }
            return
        }

        outputView.text = "Running ${entry.name}..."
        executor.execute {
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
        val fileName = when {
            rawName.isEmpty() -> "script_${System.currentTimeMillis()}.py"
            rawName.substringAfterLast('.', "").lowercase() in supportedExts -> rawName
            else -> "$rawName.py"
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
                val fallback = File(internalGamesDir, fileName).apply { writeText(code) }
                GameEntry(fileName, fallback, null)
            }
        } else {
            val file = File(internalGamesDir, fileName).apply { writeText(code) }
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
        executor.shutdownNow()
        super.onDestroy()
    }
}
