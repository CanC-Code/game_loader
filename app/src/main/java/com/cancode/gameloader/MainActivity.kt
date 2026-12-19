package com.cancode.gameloader

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.method.ScrollingMovementMethod
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var gamesDir: File
    private lateinit var gameList: ListView
    private lateinit var outputView: TextView
    private lateinit var adapter: ArrayAdapter<String>
    private val games = mutableListOf<String>()

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            importScript(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }

        gamesDir = File(filesDir, "games").apply { mkdirs() }
        gameList = findViewById(R.id.gameList)
        outputView = findViewById<TextView>(R.id.outputView).apply {
            movementMethod = ScrollingMovementMethod()
        }

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, games)
        gameList.adapter = adapter

        findViewById<Button>(R.id.btnImport).setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnRunSample).setOnClickListener {
            val py = Python.getInstance().getModule("runner")
            outputView.text = py.callAttr("run_sample").toString()
        }

        gameList.setOnItemClickListener { _, _, position, _ ->
            val file = File(gamesDir, games[position])
            val py = Python.getInstance().getModule("runner")
            outputView.text = py.callAttr("run_script", file.absolutePath).toString()
        }

        refreshList()
    }

    private fun importScript(uri: Uri) {
        val name = resolveFileName(uri) ?: "game_${System.currentTimeMillis()}.py"
        val destName = if (name.endsWith(".py")) name else "$name.py"
        val dest = File(gamesDir, destName)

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

    private fun refreshList() {
        val py = Python.getInstance().getModule("runner")
        val list = py.callAttr("list_games", gamesDir.absolutePath)
            .asList()
            .map { it.toString() }
        games.clear()
        games.addAll(list)
        adapter.notifyDataSetChanged()
    }
}
