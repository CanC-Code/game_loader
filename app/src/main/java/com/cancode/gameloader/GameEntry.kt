package com.cancode.gameloader

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.io.File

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
        ext == "py" -> "PY"
        else -> ext.uppercase().take(4).ifBlank { "FILE" }
    }
    val isWeb: Boolean get() = ext == "html" || ext == "htm" || ext == "js"
    val isLua: Boolean get() = ext == "lua"
    val isC: Boolean get() = ext == "c"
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
        holder.title.text = entry.name.removeSuffix(" [PROJ]").substringBeforeLast('.')
        val kind = when {
            entry.isProject -> "Project cartridge"
            entry.isWeb -> "Web game"
            entry.isLua -> "Lua script"
            entry.isC -> "C program"
            entry.ext == "py" -> "Python script"
            else -> entry.ext.uppercase().ifBlank { "File" }
        }
        val where = if (entry.safUri != null) "External folder" else "Internal"
        holder.meta.text = "$kind • $where"
        holder.itemView.setOnLongClickListener {
            val f = entry.localFile
            val details = buildString {
                appendLine("Name: ${entry.name}")
                appendLine("Type: $kind")
                appendLine("Location: $where")
                if (f != null && f.exists()) {
                    appendLine("Size: ${f.length() / 1024} KB")
                    appendLine("Modified: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(f.lastModified()))}")
                    if (f.isDirectory) appendLine("Files: ${f.walkTopDown().count { it.isFile }}")
                }
            }
            android.app.AlertDialog.Builder(holder.itemView.context)
                .setTitle("Details").setMessage(details)
                .setPositiveButton("Play") { _, _ -> onPlay(entry) }
                .setNeutralButton("★ Favorite") { _, _ ->
                    val prefs = holder.itemView.context.getSharedPreferences("game_loader_prefs", android.content.Context.MODE_PRIVATE)
                    val favs = (prefs.getStringSet("favorites", emptySet()) ?: emptySet()).toMutableSet()
                    if (!favs.add(entry.name)) favs.remove(entry.name)
                    prefs.edit().putStringSet("favorites", favs).apply()
                }
                .setNegativeButton("Close", null).show()
            true
        }
        holder.btnPlay.setOnClickListener { onPlay(entry) }
        holder.btnEdit.setOnClickListener { onEdit(entry) }
        holder.btnDelete.setOnClickListener { onDelete(entry) }
    }

    override fun getItemCount(): Int = items.size
}

