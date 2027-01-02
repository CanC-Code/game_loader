package com.cancode.gameloader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap
import android.view.HapticFeedbackConstants
import android.content.pm.ActivityInfo
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.webkit.JavascriptInterface
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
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
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.navigation.NavigationView
import org.json.JSONObject
import java.io.File
import android.media.MediaPlayer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import androidx.core.view.ViewCompat

// Bridge input validation (engine 4.6): cartridge JSON is untrusted input.
// NaN/Inf or absurd magnitudes reaching JNI/GLES poisoned matrices and
// buffers silently; oversized grids/kv values were allocation hazards.
// Every numeric bridge field now passes bridgeFiniteF (finite or default,
// then clamped) and text/kv payloads are capped.
internal fun bridgeFiniteF(v: Double, def: Float, lo: Float, hi: Float): Float =
    if (v.isNaN() || v.isInfinite()) def else v.toFloat().coerceIn(lo, hi)

internal fun bridgeCapText(s: String, max: Int): String =
    if (s.length > max) s.substring(0, max) else s

// SQL bridge caps (engine 5.1): statement/arg bounds so a cartridge cannot
// allocate unbounded rows or text through the SQLite path.
internal fun bridgeSqlOk(stmt: String, argCount: Int): Boolean =
    stmt.isNotBlank() && stmt.length <= 4096 && argCount in 0..32

internal fun bridgeSqlArg(s: String): String = bridgeCapText(s, 512)

// KV bridge bounds (engine 5.2): same caps the handler always applied,
// factored out so they are unit-tested like the SQL caps.
internal fun bridgeKvOk(key: String, valueLength: Int, isNew: Boolean, count: Int): Boolean =
    key.isNotBlank() && key.length <= 128 && valueLength <= 1_000_000 &&
        (!isNew || count < 512)

// Streaming script output + stdin (engine 5.3): run_file/eval may carry
// stream:true + a stream id and a queued stdin string. Bounds keep a
// cartridge from queueing unbounded input or addressing an absurd id;
// streamed chunks are additionally capped in the emitter below.
internal fun bridgeStreamOk(streamId: String, stdinLength: Int): Boolean =
    streamId.isNotBlank() && streamId.length <= 64 && stdinLength in 0..65_536

// Rust bridge allowlist (engine 5.7): only the seven exported kernels may
// be named, with at most the two args the JNI call takes. Before this any
// fn string (unbounded) and extra args reached nativeRustCall unchecked
// and an unknown fn surfaced only as a NaN from the native strcmp chain.
// Native GL pacing (engine 5.8): the stored user fps_cap always wins
// over a cartridge gl_fps request (0 = uncapped on either side, both
// clamped to 0..240). Extracted from the gl_fps handler so the contract
// is unit-tested; the cartridge now sends its stored cap on engage
// instead of a hardcoded 60 that defeated >60 / uncapped settings.
internal fun bridgeGlFps(requested: Int, cap: Int): Int {
    val fps = requested.coerceIn(0, 240)
    val c = cap.coerceIn(0, 240)
    return if (c > 0 && (fps == 0 || fps > c)) c else fps
}
// Stored fps_cap (engine 5.9): an unset preference is NOT uncapped.
// Native loop and cartridge both default to 60, but prefs.getInt(...,0)
// made every fresh install flip to uncapped on the settings reply, with
// no settings UI to change it. Only an explicitly stored 0 is uncapped.
internal fun bridgeStoredFpsCap(present: Boolean, value: Int): Int =
    if (present) value.coerceIn(0, 240) else 60
internal fun bridgeRustOk(fn: String, argCount: Int): Boolean =
    argCount in 0..2 && fn in setOf(
        // 5.34 generic math kernels; legacy game-named aliases kept so
        // pre-5.34 cartridges keep working (compat shim, no new logic).
        "version", "falloff_curve", "fov_curve", "skill_curve",
        "charge_curve", "separation", "grade_curve",
        "bomb_damage", "warp_fov", "ai_skill",
        "charge_damage", "landing_grade")

/** C source with the stdin guard macro (engine 5.5): __STDIN_QUEUED is
 *  defined only when input was actually queued, so cartridge C can guard
 *  fgets/scanf with #ifdef and older engines (macro absent) compile the
 *  read out instead of blocking on the app's real stdin. */
internal fun cStdinSource(code: String, stdinText: String): String =
    if (stdinText.isEmpty()) code else "#define __STDIN_QUEUED 1\n" + code

/** Python (runner.py) calls emitter.emit(chunk) per printed line while a
 *  streamed script runs; each chunk is forwarded to the cartridge as
 *  {id, stream:true, done:false, chunk} before the final reply. */
class BridgeStreamEmitter(private val onChunk: (String) -> Unit) {
    fun emit(chunk: String) = onChunk(chunk)
}


// ---- Generic HUD declaration parsing (engine 5.34) ----
// Cartridges declare meters/buttons/reticle/banner; the engine only
// draws what was declared. Colours arrive as 0xRRGGBB numbers or
// [r,g,b] 0..255 arrays. Ids are restricted so emit JSON stays safe.
internal fun bridgeHudColor(v: Any?, def: Int): Int = when (v) {
    is Number -> android.graphics.Color.rgb(
        (v.toInt() shr 16) and 0xFF, (v.toInt() shr 8) and 0xFF, v.toInt() and 0xFF)
    is org.json.JSONArray -> if (v.length() >= 3) android.graphics.Color.rgb(
        v.optInt(0, 255).coerceIn(0, 255), v.optInt(1, 255).coerceIn(0, 255),
        v.optInt(2, 255).coerceIn(0, 255)) else def
    else -> def
}
internal fun bridgeHudId(s: String): String =
    s.filter { it.isLetterOrDigit() || it == '_' }.take(24)
internal fun bridgeHudMeters(arr: org.json.JSONArray?): List<HudMeter> {
    if (arr == null) return emptyList()
    val out = mutableListOf<HudMeter>()
    for (i in 0 until minOf(arr.length(), 12)) {
        val m = arr.optJSONObject(i) ?: continue
        out.add(HudMeter(
            bridgeCapText(m.optString("label", ""), 16),
            bridgeFiniteF(m.optDouble("value", 0.0), 0f, 0f, 1f),
            bridgeHudColor(m.opt("color"), android.graphics.Color.WHITE),
            if (m.has("warnColor")) bridgeHudColor(m.opt("warnColor"), 0) else 0,
            bridgeFiniteF(m.optDouble("warnAbove", 2.0), 2f, 0f, 2f),
            m.optBoolean("big", false)))
    }
    return out
}
internal fun bridgeHudButtons(arr: org.json.JSONArray?): List<HudBtn> {
    if (arr == null) return emptyList()
    val out = mutableListOf<HudBtn>()
    for (i in 0 until minOf(arr.length(), 24)) {
        val b = arr.optJSONObject(i) ?: continue
        val id = bridgeHudId(b.optString("id", ""))
        if (id.isEmpty() || out.any { it.id == id }) continue
        fun ctxSet(key: String): Set<String> {
            val a = b.optJSONArray(key) ?: return emptySet()
            return (0 until minOf(a.length(), 16))
                .map { bridgeCapText(a.optString(it, ""), 24) }
                .filter { it.isNotEmpty() }.toSet()
        }
        out.add(HudBtn(id,
            bridgeCapText(b.optString("label", id.uppercase()), 16),
            bridgeFiniteF(b.optDouble("x", 0.5), 0.5f, 0f, 1f),
            bridgeFiniteF(b.optDouble("y", 0.5), 0.5f, 0f, 1f),
            bridgeFiniteF(b.optDouble("r", 0.05), 0.05f, 0.01f, 0.2f),
            bridgeHudColor(b.opt("color"), android.graphics.Color.WHITE),
            ctxSet("show"), ctxSet("hide"), b.optBoolean("hideOnPanel", false)))
    }
    return out
}
// Legacy compat shim: pre-5.34 cartridges sent fixed hud_state fields
// (score/shield/hull/boost/heat/emp/charge/progress/objective/lock +
// context phase) and relied on engine-baked buttons/meters. Map those
// fields onto the generic declaration so old zips render identically.
// New cartridges declare everything themselves and never touch this.
internal fun legacyHudMeters(obj: JSONObject): List<HudMeter> {
    val out = mutableListOf(
        HudMeter("", bridgeFiniteF(obj.optDouble("shield", 1.0), 1f, 0f, 1f), android.graphics.Color.rgb(60, 200, 255), big = true),
        HudMeter("", bridgeFiniteF(obj.optDouble("hull", 1.0), 1f, 0f, 1f), android.graphics.Color.rgb(255, 170, 60), big = true))
    fun add(key: String, label: String, col: Int, warn: Int = 0, warnAbove: Float = 2f) {
        val v = bridgeFiniteF(obj.optDouble(key, -1.0), -1f, -1f, 1f)
        if (v >= 0f) out.add(HudMeter(label, v, col, warn, warnAbove))
    }
    add("boost", "BOOST", android.graphics.Color.rgb(80, 230, 255))
    add("heat", "HEAT", android.graphics.Color.rgb(255, 110, 170), android.graphics.Color.rgb(255, 60, 60), 0.7f)
    add("emp", "EMP", android.graphics.Color.rgb(255, 200, 80))
    add("charge", "CHG", android.graphics.Color.rgb(255, 213, 79))
    val prog = bridgeFiniteF(obj.optDouble("progress", -1.0), -1f, -1f, 1f)
    if (prog >= 0f) out.add(HudMeter(
        bridgeCapText(obj.optString("progressLabel", "TASK"), 24).ifEmpty { "TASK" },
        prog, android.graphics.Color.rgb(120, 255, 140)))
    return out
}
internal fun legacyHudButtons(): List<HudBtn> {
    val load = setOf("descent", "landed") // hidden contexts (legacy rule)
    return listOf(
        HudBtn("pause", "PAUSE", 0.89f, 0.565f, 0.048f, android.graphics.Color.rgb(255, 190, 110)),
        HudBtn("cam", "CAM", 0.89f, 0.64f, 0.048f, android.graphics.Color.rgb(170, 140, 255)),
        HudBtn("wing", "WING", 0.735f, 0.64f, 0.048f, android.graphics.Color.rgb(255, 140, 190),
            hide = setOf("descent", "landed", "space", "approach")),
        HudBtn("emp", "EMP", 0.735f, 0.715f, 0.048f, android.graphics.Color.rgb(0, 229, 255), hide = setOf("landed")),
        HudBtn("boost", "BOOST", 0.89f, 0.715f, 0.060f, android.graphics.Color.rgb(255, 170, 60)),
        HudBtn("brake", "BRAKE", 0.735f, 0.79f, 0.060f, android.graphics.Color.rgb(90, 230, 190)),
        HudBtn("bomb", "BOMB", 0.89f, 0.79f, 0.060f, android.graphics.Color.rgb(255, 170, 60), hide = setOf("landed")),
        HudBtn("rollL", "<ROLL", 0.11f, 0.645f, 0.048f, android.graphics.Color.rgb(105, 240, 174), hide = setOf("landed")),
        HudBtn("rollR", "ROLL>", 0.29f, 0.645f, 0.048f, android.graphics.Color.rgb(105, 240, 174), hide = setOf("landed")),
        HudBtn("dodge", "DODGE", 0.20f, 0.56f, 0.048f, android.graphics.Color.rgb(255, 64, 129), hide = setOf("landed")),
        HudBtn("stress", "LOAD", 0.11f, 0.30f, 0.048f, android.graphics.Color.rgb(255, 64, 129),
            hide = load, hideOnPanel = true),
        HudBtn("fleet", "FLEET", 0.11f, 0.385f, 0.048f, android.graphics.Color.rgb(120, 170, 255),
            hide = setOf("descent", "landed", "space", "approach"), hideOnPanel = true),
        HudBtn("bench", "BENCH", 0.11f, 0.47f, 0.048f, android.graphics.Color.rgb(170, 120, 255),
            hide = setOf("descent", "landed", "space", "approach"), hideOnPanel = true))
}
// Legacy instance material shim: pre-5.34 items carried a tint code
// whose palette + shader kind lived in the engine. Map code ->
// [r,g,b,kind,alpha] generic material so old zips render identically.
internal fun legacyInstanceMaterial(tint: Float): FloatArray = when {
    tint < 0.5f -> floatArrayOf(0.88f, 0.15f, 0.12f, 0f, 1f)
    tint < 1.5f -> floatArrayOf(0.10f, 0.65f, 0.85f, 0f, 1f)
    tint < 2.5f -> floatArrayOf(0.38f, 0.34f, 0.30f, 0f, 1f)
    tint < 3.5f -> floatArrayOf(0.65f, 0.95f, 1.10f, 2f, 1f)
    tint < 4.5f -> floatArrayOf(1.05f, 0.55f, 0.18f, 2f, 1f)
    tint < 5.5f -> floatArrayOf(0.08f, 0.40f, 0.16f, 0f, 1f)
    tint < 6.5f -> floatArrayOf(1.00f, 0.62f, 0.08f, 0f, 1f)
    tint < 7.5f -> floatArrayOf(0.25f, 0.75f, 1.00f, 2f, 1f)
    tint < 8.5f -> floatArrayOf(0.30f, 0.48f, 0.34f, 1f, 1f)
    tint < 9.5f -> floatArrayOf(0.62f, 0.66f, 0.72f, 3f, 0.5f)
    else -> floatArrayOf(0.30f, 0.48f, 0.34f, 4f, 1f)
}

class MainActivity : AppCompatActivity() {

    companion object {
        // False when the native library failed to load (e.g. unsupported ABI).
        // Lifecycle/surface cleanup must check this before calling into JNI,
        // otherwise cleanup itself throws UnsatisfiedLinkError.
        val nativeLoaded: Boolean = try {
            System.loadLibrary("gameloader_native")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun setNativeSurfaceSafely(surface: android.view.Surface?) {
        if (!nativeLoaded) return
        try {
            nativeSetSurface(surface)
        } catch (_: Throwable) {
        }
    }

    private fun stopNativeGlLoopSafely() {
        if (!nativeLoaded) return
        try {
            nativeStopGlLoop()
        } catch (_: Throwable) {
        }
    }

    private external fun nativeRunC(
        code: String, workDir: String, stdinText: String,
        emitter: BridgeStreamEmitter?
    ): String
    private external fun nativeSetSurface(surface: android.view.Surface?)
    private external fun nativeBlitClear(argb: Int): Boolean
    private external fun nativeDrawBatch(clearArgb: Int, rects: IntArray): Boolean
    private external fun nativeInspectGltf(path: String): String
    private external fun nativeStartGlLoop(): Boolean
    private external fun nativeStopGlLoop()
    private external fun nativeGetSurfaceSize(): String
    private external fun nativeSetGlShader(vert: String?, frag: String?): Boolean
    private external fun nativeLoadGlMesh(path: String): Boolean
    private external fun nativeLoadGlMeshSlot(path: String, slot: Int): Boolean
    private external fun nativeSetGlTerrain(heights: FloatArray, grid: Int, extent: Float, slot: Int): Boolean
    private external fun nativeDeformGlMesh(cx: Float, cy: Float, cz: Float, radius: Float, depth: Float): Boolean
    private external fun nativeSetGlInstances(data: FloatArray?): Boolean
    private external fun nativeSetGlTargetFps(fps: Int)
    private external fun nativeSetGlAtmo(r: Float, g: Float, b: Float, gr: Float, gg: Float, gb: Float, fog: Float, water: Float, gravity: Float, aurora: Float, depth: Float, horizon: Float)
    private external fun nativeSetGlTexture(px: ByteArray, w: Int, h: Int): Boolean
    private external fun nativeSetGlAnim(slot: Int, clip: Int, time: Float, speed: Float): Boolean
    private external fun nativeSetGlState(
        camX: Float, camY: Float, camZ: Float,
        rotX: Float, rotY: Float, rotZ: Float,
        scale: Float, autoSpin: Boolean,
        lookX: Float, lookY: Float, lookZ: Float, fov: Float
    )
    internal fun runC(
        code: String,
        workDir: String = currentWebDir,
        stdinText: String = "",
        onChunk: ((String) -> Unit)? = null
    ): String =
        if (nativeLoaded) nativeRunC(
            cStdinSource(code, stdinText), workDir, stdinText,
            onChunk?.let { BridgeStreamEmitter(it) })
        else "C error: native library unavailable"

    /** Chunk poster for streamed script output (engine 5.6 C path):
     *  forwards each chunk to the cartridge as {id, stream, done:false,
     *  chunk}, capped at 1 MB like the Python/Lua emitters. */
    private fun streamPoster(streamId: String): (String) -> Unit {
        var streamedBytes = 0
        return { chunk: String ->
            if (streamedBytes < 1_000_000) {
                streamedBytes += chunk.length
                val m = JSONObject().put("id", streamId)
                    .put("stream", true).put("done", false)
                    .put("chunk", chunk).toString()
                val q = JSONObject.quote(m)
                runOnUiThread {
                    gameWebView.evaluateJavascript(
                        "if (window.onPyMessage) window.onPyMessage(JSON.parse($q));",
                        null)
                }
            }
        }
    }
    external fun nativeCall(payload: String): String
    private external fun nativeRustAvailable(): Boolean
    private external fun nativeRustCall(fn: String, a: Float, b: Float): Float
    private external fun nativeTriggerPython(payload: String)

    @Suppress("unused")
    fun onNativeEvent(jsonPayload: String) {
        scheduler.submit("native_to_py", TaskScheduler.Priority.HIGH) {
            val reply = try {
                val py = Python.getInstance().getModule("runner")
                py.callAttr("handle_bridge", jsonPayload, currentWebDir).toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "native event error").toString()
            }
            val quoted = JSONObject.quote(reply)
            runOnUiThread {
                outputView.text = "[C→PY] $reply"
                if (::gameWebView.isInitialized) {
                    gameWebView.evaluateJavascript(
                        "if (window.onPyMessage) window.onPyMessage(JSON.parse($quoted));",
                        null
                    )
                }
            }
        }
    }

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var topBar: LinearLayout
    private lateinit var folderBanner: LinearLayout
    internal lateinit var folderPathText: TextView
    internal lateinit var schedulerStatusText: TextView
    internal lateinit var scheduler: TaskScheduler
    internal lateinit var playContainer: LinearLayout
    internal lateinit var editContainer: LinearLayout
    internal lateinit var webContainer: FrameLayout
    internal lateinit var nativeSurface: android.view.SurfaceView
    internal lateinit var gameHud: GameHudView
    internal lateinit var gameWebView: WebView
    internal lateinit var gameRecycler: RecyclerView
    internal lateinit var emptyView: TextView
    internal fun copyToClipboard(label: String, text: String) {
        if (text.isEmpty()) {
            android.widget.Toast.makeText(this, "Nothing to copy", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        android.widget.Toast.makeText(
            this, "Copied ${text.length} chars to clipboard", android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    internal lateinit var outputView: TextView
    internal lateinit var consoleInput: EditText
    internal lateinit var editFileName: EditText
    internal lateinit var editCodeArea: EditText
    private lateinit var btnExitFullscreen: ImageButton
    internal lateinit var btnModePlay: MaterialButton
    internal lateinit var btnModeEdit: MaterialButton

    internal lateinit var internalGamesDir: File
    internal lateinit var cacheRunDir: File
    internal lateinit var adapter: GameAdapter
    internal val games = mutableListOf<GameEntry>()
    internal val allGames = mutableListOf<GameEntry>()
    internal var activeFilter: String = "ALL"
    internal var replLang: String = "PY"
    internal var applyEditorLang: ((String, Boolean) -> Unit)? = null
    internal var editorLang: String = "py"
    private val editorUndoStack = ArrayDeque<String>()
    @Volatile internal var editorDirty: Boolean = false
    private val editorRedoStack = ArrayDeque<String>()
    private var ignoreUndoPush = false
    private var isAutoIndenting = false
    private var lastDiagLine: Int = 1
    internal val sharedKv = ConcurrentHashMap<String, String>()
    // Persistent KV (engine 5.2): was in-memory only, so a cartridge save
    // mirrored via kv_set never survived relaunch. Loaded once from a
    // dedicated prefs file on first kv access; write-through on set/del.
    @Volatile private var kvLoaded = false
    private val kvLock = Any()
    private val kvPrefs by lazy {
        getSharedPreferences("cartridge_kv", MODE_PRIVATE) }
    internal fun kvEnsureLoaded() {
        if (kvLoaded) return
        synchronized(kvLock) {
            if (kvLoaded) return
            for ((k, v) in kvPrefs.all) if (v is String) sharedKv.putIfAbsent(k, v)
            kvLoaded = true
        }
    }
    internal fun kvRemove(key: String) {
        kvEnsureLoaded(); sharedKv.remove(key)
        kvPrefs.edit().remove(key).apply()
    }
    internal var previewPlayer: MediaPlayer? = null
    internal val expandedDirs = mutableSetOf<String>()
    internal var currentEditingFile: File? = null
    internal var activeSearchQuery: String = "" 
    private val validateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var validateRunnable: Runnable? = null
    internal val executor = Executors.newSingleThreadExecutor()
    internal var currentTask: Future<*>? = null
    internal var currentWebDir: String = ""
    @Volatile internal var glLoopDesired: Boolean = false
    internal val supportedExts = setOf("py", "html", "htm", "js", "lua", "c", "h", "glb", "gltf", "obj", "mtl", "bin", "png", "jpg", "jpeg", "webp", "wav", "ogg", "mp3", "json")

    // Cached SQLite connection (engine 5.1): was open+close per statement,
    // six opens per cartridge sync. Guarded by sqlLock; reopened if closed.
    @Volatile private var sqlDb: android.database.sqlite.SQLiteDatabase? = null
    private val sqlLock = Any()

    private val prefs by lazy { getSharedPreferences("game_loader_prefs", MODE_PRIVATE) }
    private val keyFolderUri = "custom_folder_uri"

    inner class PyBridge {
        @JavascriptInterface
        fun send(jsonPayload: String) {
            scheduler.submit("bridge", TaskScheduler.Priority.HIGH) {
                val reply = try {
                    val obj = JSONObject(jsonPayload)
                    if (obj.optString("action") == "kv_set") {
                        kvEnsureLoaded()
                        val kvKey = obj.optString("key")
                        val kvVal = obj.optString("value")
                        if (!bridgeKvOk(kvKey, kvVal.length, !sharedKv.containsKey(kvKey), sharedKv.size)) {
                            JSONObject().put("ok", false).put("error", "kv key/value rejected").toString()
                        } else {
                            sharedKv[kvKey] = kvVal
                            kvPrefs.edit().putString(kvKey, kvVal).apply()
                            JSONObject().put("ok", true).put("persistent", true).toString()
                        }
                    } else if (obj.optString("action") == "kv_get") {
                        kvEnsureLoaded()
                        val k = obj.optString("key")
                        JSONObject().put("ok", true).put("key", k).put("value", sharedKv[k] ?: "").toString()
                    } else if (obj.optString("action") == "kv_del") {
                        kvRemove(obj.optString("key"))
                        JSONObject().put("ok", true).toString()
                    } else if (obj.optString("action") == "kv_all") {
                        kvEnsureLoaded()
                        val m = JSONObject()
                        sharedKv.forEach { (k, v) -> m.put(k, v) }
                        JSONObject().put("ok", true).put("data", m).toString()
                                        } else if (obj.optString("action") == "sql") {
                        // SQLite: persistent structured state for cartridges.
                        try {
                            val stmt = obj.optString("sql", "")
                            val argsArr = obj.optJSONArray("args")
                            val argCount = argsArr?.length() ?: 0
                            if (!bridgeSqlOk(stmt, argCount)) {
                                JSONObject().put("ok", false).put("error", "sql statement rejected").toString()
                            } else synchronized(sqlLock) {
                                val db = sqlDb?.takeIf { it.isOpen } ?: run {
                                    val dbFile = java.io.File(filesDir, "cartridge_state.db")
                                    android.database.sqlite.SQLiteDatabase
                                        .openOrCreateDatabase(dbFile, null).also { sqlDb = it }
                                }
                                val args = Array(argCount) { i -> bridgeSqlArg(argsArr!!.optString(i)) }
                                val trimmed = stmt.trimStart().lowercase()
                                val out = JSONObject().put("ok", true)
                                if (trimmed.startsWith("select") || trimmed.startsWith("pragma")) {
                                    val cur = db.rawQuery(stmt, args)
                                    val rows = org.json.JSONArray()
                                    while (rows.length() < 512 && cur.moveToNext()) {
                                        val row = JSONObject()
                                        for (c in 0 until cur.columnCount) row.put(cur.getColumnName(c), cur.getString(c) ?: "")
                                        rows.put(row)
                                    }
                                    cur.close(); out.put("rows", rows)
                                } else {
                                    db.execSQL(stmt, args); out.put("rows", org.json.JSONArray())
                                }
                                out.toString()
                            }
                        } catch (e: Throwable) {
                            JSONObject().put("ok", false).put("error", e.message ?: "sql error").toString()
                        }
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
                    } else if (obj.optString("action") == "rust") {
                        // Rust kernels staticlib (CI cargo build, CMake-linked).
                        // {fn,args:[a,b]} -> {ok,runtime:"rust",fn,value,available}
                        val fn = obj.optString("fn", "")
                        val argsArr = obj.optJSONArray("args")
                        val a = bridgeFiniteF(argsArr?.optDouble(0, 0.0) ?: 0.0, 0f, -1e6f, 1e6f)
                        val b = bridgeFiniteF(argsArr?.optDouble(1, 0.0) ?: 0.0, 0f, -1e6f, 1e6f)
                        val avail = nativeLoaded && try { nativeRustAvailable() } catch (_: Throwable) { false }
                        if (!bridgeRustOk(fn, argsArr?.length() ?: 0)) {
                            JSONObject().put("ok", false).put("runtime", "rust")
                                .put("fn", bridgeCapText(fn, 32)).put("available", avail)
                                .put("error", "rust fn rejected").toString()
                        } else if (!avail) {
                            JSONObject().put("ok", false).put("runtime", "rust")
                                .put("fn", fn).put("available", false)
                                .put("error", "rust kernels not linked in this build").toString()
                        } else {
                            val v = nativeRustCall(fn, a, b)
                            if (v.isNaN()) JSONObject().put("ok", false).put("runtime", "rust")
                                .put("fn", fn).put("available", true)
                                .put("error", "unknown rust fn: $fn").toString()
                            else JSONObject().put("ok", true).put("runtime", "rust")
                                .put("fn", fn).put("available", true)
                                .put("value", v.toDouble()).toString()
                        }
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
                            val result = try {
                                val py = Python.getInstance().getModule("runner")
                                py.callAttr("handle_bridge", sub, currentWebDir).toString()
                            } catch (e: Throwable) {
                                JSONObject().put("ok", false)
                                    .put("error", e.message ?: "scheduled task error").toString()
                            }
                            val quotedResult = JSONObject.quote(result)
                            runOnUiThread {
                                gameWebView.evaluateJavascript(
                                    "if (window.onPyMessage) window.onPyMessage({event:'scheduled_result',result:JSON.parse($quotedResult)});",
                                    null
                                )
                            }
                        }
                        JSONObject().put("ok", true).put("scheduled", true).toString()
                    } else if (obj.optString("action") == "c") {
                        // C stdin (5.5) + streamed output (5.6): same
                        // stream/id/stdin contract as Python/Lua.
                        val code = obj.optString("code", "")
                        val stdinText = obj.optString("stdin", "")
                        val streamId = obj.optString("id", "")
                        val wantStream = obj.optBoolean("stream", false)
                        if (!bridgeStreamOk(streamId.ifBlank { "c" },
                                stdinText.length)) {
                            JSONObject().put("ok", false)
                                .put("error", "stream id/stdin rejected").toString()
                        } else {
                            val out = runC(code, stdinText = stdinText,
                                onChunk = if (wantStream)
                                    streamPoster(streamId) else null)
                            val reply = JSONObject()
                                .put("ok", !out.startsWith("Error:") && !out.startsWith("C error"))
                                .put("runtime", "c").put("output", out)
                            if (wantStream) reply.put("stream", true).put("done", true)
                            reply.toString()
                        }
                    } else if (obj.optString("action") == "native_surface") {
                        val visible = obj.optBoolean("visible", true)
                        val transparentWeb = obj.optBoolean("transparent_web", visible)
                        val clearHex = obj.optString("clear", "")
                        runOnUiThread {
                            nativeSurface.visibility = if (visible) View.VISIBLE else View.GONE
                            gameHud.visibility = if (visible) View.VISIBLE else View.GONE
                            gameHud.active = visible
                            if (visible) gameHud.bringToFront()
                            gameWebView.setBackgroundColor(
                                if (transparentWeb) android.graphics.Color.TRANSPARENT
                                else android.graphics.Color.parseColor("#0f1117")
                            )
                        }
                        val blitted = if (clearHex.isNotBlank()) {
                            try {
                                nativeBlitClear(android.graphics.Color.parseColor(clearHex))
                            } catch (_: Throwable) {
                                false
                            }
                        } else false
                        JSONObject()
                            .put("ok", true)
                            .put("visible", visible)
                            .put("blitted", blitted)
                            .toString()
                    } else if (obj.optString("action") == "native_frame") {
                        val clearHex = obj.optString("clear", "#090b10")
                        val clearColor = try {
                            android.graphics.Color.parseColor(clearHex)
                        } catch (_: Throwable) {
                            android.graphics.Color.parseColor("#090b10")
                        }
                        val arr = obj.optJSONArray("rects")
                        val rectCount = arr?.length() ?: 0
                        val packed = IntArray(rectCount * 5)
                        var idx = 0
                        if (arr != null) {
                            for (i in 0 until rectCount) {
                                val r = arr.optJSONArray(i) ?: continue
                                if (r.length() < 5) continue
                                packed[idx++] = r.optInt(0, 0)
                                packed[idx++] = r.optInt(1, 0)
                                packed[idx++] = r.optInt(2, 0)
                                packed[idx++] = r.optInt(3, 0)
                                val colStr = r.optString(4, "#00d4aa")
                                packed[idx++] = try {
                                    android.graphics.Color.parseColor(colStr)
                                } catch (_: Throwable) {
                                    android.graphics.Color.parseColor("#00d4aa")
                                }
                            }
                        }
                        val payloadArr = if (idx == packed.size) packed else packed.copyOf(idx)
                        val ok = nativeDrawBatch(clearColor, payloadArr)
                        JSONObject()
                            .put("ok", ok)
                            .put("runtime", "native")
                            .put("rects", idx / 5)
                            .toString()
                    } else if (obj.optString("action") == "asset_list") {
                        if (currentWebDir.isBlank()) {
                            JSONObject().put("ok", false).put("error", "no active cartridge").toString()
                        } else {
                            val baseDir = File(currentWebDir).canonicalFile
                            val items = org.json.JSONArray()
                            baseDir.walkTopDown().filter { it.isFile }.forEach { f ->
                                val rel = f.relativeTo(baseDir).path
                                items.put(
                                    JSONObject()
                                        .put("path", rel)
                                        .put("ext", f.extension.lowercase())
                                        .put("size", f.length())
                                )
                            }
                            JSONObject().put("ok", true).put("assets", items).toString()
                        }
                    } else if (obj.optString("action") == "asset_info") {
                        val rel = obj.optString("path", "")
                        if (currentWebDir.isBlank() || rel.isBlank()) {
                            JSONObject().put("ok", false).put("error", "missing cartridge or path").toString()
                        } else {
                            val baseDir = File(currentWebDir).canonicalFile
                            val basePrefix = baseDir.path + File.separator
                            val target = File(baseDir, rel).canonicalFile
                            if (!target.path.startsWith(basePrefix) || !target.exists() || !target.isFile) {
                                JSONObject().put("ok", false).put("error", "asset not found or outside cartridge").toString()
                            } else {
                                JSONObject()
                                    .put("ok", true)
                                    .put("path", rel)
                                    .put("abs_path", target.absolutePath)
                                    .put("ext", target.extension.lowercase())
                                    .put("size", target.length())
                                    .toString()
                            }
                        }
                    } else if (obj.optString("action") == "gl_deform") {
                        val ok = nativeDeformGlMesh(
                            bridgeFiniteF(obj.optDouble("x", 0.0), 0f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("y", 0.0), 0f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("z", 0.0), 0f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("radius", 1.2), 1.2f, 0f, 100f),
                            bridgeFiniteF(obj.optDouble("depth", 0.45), 0.45f, -10f, 10f)
                        )
                        JSONObject().put("ok", ok).put("runtime", "gles3").put("deformed", ok).toString()
                    } else if (obj.optString("action") == "hud_layout") {
                        // 5.34 cartridge-declared HUD layout (buttons/sticks).
                        gameHud.buttons = bridgeHudButtons(obj.optJSONArray("buttons"))
                        gameHud.stickLabel = bridgeCapText(obj.optString("stickLabel", ""), 16)
                        gameHud.aimLabel = bridgeCapText(obj.optString("aimLabel", ""), 16)
                        gameHud.aimSubLabel = bridgeCapText(obj.optString("aimSubLabel", ""), 16)
                        gameHud.aimFireThreshold =
                            bridgeFiniteF(obj.optDouble("aimFireThreshold", 0.28), 0.28f, 0f, 1f)
                        runOnUiThread { gameHud.invalidate() }
                        JSONObject().put("ok", true).put("buttons", gameHud.buttons.size).toString()
                    } else if (obj.optString("action") == "hud_state") {
                        // Generic (5.34): headline/meters/banner/reticle declared
                        // by the cartridge. Legacy fields map via the shim above.
                        val generic = obj.has("meters") || obj.has("headline") ||
                            obj.has("banner") || obj.has("reticle")
                        gameHud.headline = if (obj.has("headline"))
                            bridgeCapText(obj.optString("headline", ""), 64)
                            else obj.optInt("score", 0).coerceAtLeast(0).toString()
                        gameHud.meters = if (obj.has("meters"))
                            bridgeHudMeters(obj.optJSONArray("meters"))
                            else legacyHudMeters(obj)
                        if (obj.has("buttons"))
                            gameHud.buttons = bridgeHudButtons(obj.optJSONArray("buttons"))
                        else if (!generic && gameHud.buttons.isEmpty()) {
                            gameHud.buttons = legacyHudButtons()
                            gameHud.aimLabel = "FIRE"; gameHud.aimSubLabel = "AIM"
                        }
                        gameHud.hudText = bridgeCapText(obj.optString("text", ""), 512)
                        gameHud.banner = bridgeCapText(
                            obj.optString("banner", obj.optString("objective", "")), 512)
                        if (obj.has("bannerColor"))
                            gameHud.bannerColor = bridgeHudColor(obj.opt("bannerColor"), gameHud.bannerColor)
                        gameHud.hudContext = bridgeCapText(obj.optString("context", ""), 24)
                        gameHud.panelTitle = bridgeCapText(obj.optString("panelTitle", ""), 512)
                        gameHud.panelLines = bridgeCapText(obj.optString("panel", ""), 4096)
                        val ret = obj.optJSONObject("reticle")
                        if (ret != null) {
                            gameHud.retX = bridgeFiniteF(ret.optDouble("x", -1.0), -1f, -1f, 2f)
                            gameHud.retY = bridgeFiniteF(ret.optDouble("y", -1.0), -1f, -1f, 2f)
                            gameHud.retScale = bridgeFiniteF(ret.optDouble("scale", 1.0), 1f, 0.4f, 1.5f)
                            gameHud.retLabel = bridgeCapText(ret.optString("label", ""), 16)
                            gameHud.retColor = bridgeHudColor(ret.opt("color"),
                                android.graphics.Color.rgb(60, 220, 255))
                        } else {
                            gameHud.retX = bridgeFiniteF(obj.optDouble("retX", -1.0), -1f, -1f, 2f)
                            gameHud.retY = bridgeFiniteF(obj.optDouble("retY", -1.0), -1f, -1f, 2f)
                            gameHud.retScale = bridgeFiniteF(obj.optDouble("reticleScale", 1.0), 1f, 0.4f, 1.5f)
                            val locked = obj.optBoolean("lock", false)
                            gameHud.retLabel = if (gameHud.retX >= 0f) (if (locked) "LOCK" else "FREE") else ""
                            gameHud.retColor = if (locked) android.graphics.Color.rgb(255, 170, 60)
                                else android.graphics.Color.rgb(60, 220, 255)
                        }
                        if (obj.has("active")) {
                            val hudActive = obj.optBoolean("active", true)
                            // Layout is declared before/with activation; clearing
                            // on deactivate happens in the view setter, so apply
                            // active=false only, never wipe a just-declared layout.
                            if (!hudActive) {
                                gameHud.active = false
                                runOnUiThread { gameHud.visibility = View.GONE }
                            } else gameHud.active = true
                        }
                        runOnUiThread { gameHud.invalidate() }
                        JSONObject().put("ok", true).toString()
                    } else if (obj.optString("action") == "gl_instances") {
                        // Instance item: [x,y,z,scale,material,yaw,pitch,slot]
                        // legacy (material = tint code, shim-mapped), or extended
                        // generic material appended: [..., r,g,b,kind,alpha]
                        // declared by the cartridge (engine 5.34).
                        val arr = obj.optJSONArray("items")
                        if (arr == null || arr.length() == 0) {
                            nativeSetGlInstances(null)
                            JSONObject().put("ok", true).put("count", 0).toString()
                        } else {
                            val n = minOf(arr.length(), 4096)
                            val buf = FloatArray(n * 13)
                            var k = 0
                            for (i in 0 until n) {
                                val it = arr.optJSONArray(i) ?: continue
                                if (it.length() < 4) continue
                                buf[k++] = bridgeFiniteF(it.optDouble(0, 0.0), 0f, -100000f, 100000f)
                                buf[k++] = bridgeFiniteF(it.optDouble(1, 0.0), 0f, -100000f, 100000f)
                                buf[k++] = bridgeFiniteF(it.optDouble(2, 0.0), 0f, -100000f, 100000f)
                                buf[k++] = bridgeFiniteF(it.optDouble(3, 0.25), 0.25f, 0f, 1000f)
                                buf[k++] = bridgeFiniteF(it.optDouble(4, 0.0), 0f, 0f, 16f) // legacy tint / reserved
                                buf[k++] = bridgeFiniteF(it.optDouble(5, 999.0), 999f, -10000f, 10000f) // yaw; 999=auto-spin
                                buf[k++] = bridgeFiniteF(it.optDouble(6, 0.0), 0f, -100f, 100f) // pitch
                                buf[k++] = bridgeFiniteF(it.optDouble(7, 0.0), 0f, 0f, 15f) // mesh slot
                                if (it.length() >= 12) {
                                    buf[k++] = bridgeFiniteF(it.optDouble(8, 1.0), 1f, 0f, 4f)
                                    buf[k++] = bridgeFiniteF(it.optDouble(9, 1.0), 1f, 0f, 4f)
                                    buf[k++] = bridgeFiniteF(it.optDouble(10, 1.0), 1f, 0f, 4f)
                                    buf[k++] = bridgeFiniteF(it.optDouble(11, 0.0), 0f, 0f, 16f) // shader kind (cartridge-defined)
                                    buf[k++] = if (it.length() >= 13)
                                        bridgeFiniteF(it.optDouble(12, 1.0), 1f, 0f, 1f) else 1f
                                } else {
                                    val mat = legacyInstanceMaterial(buf[k - 4])
                                    for (v in mat) buf[k++] = v
                                }
                            }
                            val payload = if (k == buf.size) buf else buf.copyOf(k)
                            nativeSetGlInstances(payload)
                            JSONObject().put("ok", true).put("count", k / 13).toString()
                        }
                    } else if (obj.optString("action") == "gl_terrain") {
                        val arr = obj.optJSONArray("heights")
                        val grid = obj.optInt("grid", 0)
                        if (arr == null || grid < 2 || grid > 129 || arr.length() < grid * grid) {
                            JSONObject().put("ok", false).put("error", "bad terrain").toString()
                        } else {
                            val h = FloatArray(grid * grid) {
                                bridgeFiniteF(arr.optDouble(it, 0.0), 0f, -1000f, 1000f) }
                            val ok = nativeLoaded && nativeSetGlTerrain(h, grid,
                                bridgeFiniteF(obj.optDouble("extent", 30.0), 30f, 1f, 1000f),
                                obj.optInt("slot", 4).coerceIn(0, 15))
                            JSONObject().put("ok", ok).put("runtime", "gles3").put("terrain", grid).toString()
                        }
                    } else if (obj.optString("action") == "gl_mesh") {
                        val rel = obj.optString("path", "").trim()
                        if (currentWebDir.isBlank() || rel.isEmpty()) {
                            JSONObject().put("ok", false).put("error", "missing cartridge or path").toString()
                        } else {
                            val baseDir = File(currentWebDir).canonicalFile
                            val basePrefix = baseDir.path + File.separator
                            val target = File(baseDir, rel).canonicalFile
                            if (!target.path.startsWith(basePrefix) || !target.exists() || !target.isFile) {
                                JSONObject().put("ok", false).put("error", "asset not found or outside cartridge").toString()
                            } else {
                                val slot = obj.optInt("slot", 0).coerceIn(0, 15)
                                val ok = if (slot > 0) nativeLoadGlMeshSlot(target.absolutePath, slot) else nativeLoadGlMesh(target.absolutePath)
                                JSONObject().put("ok", ok).put("runtime", "gles3").put("mesh", rel).toString()
                            }
                        }
                    } else if (obj.optString("action") == "gl_anim") {
                        // 5.31 skeletal animation: {slot, clip, time, speed}
                        val ok = nativeLoaded && nativeSetGlAnim(
                            obj.optInt("slot", 0).coerceIn(0, 15),
                            obj.optInt("clip", 0).coerceIn(0, 63),
                            bridgeFiniteF(obj.optDouble("time", -1.0), -1f, -1f, 3600f), // -1 = keep playing
                            bridgeFiniteF(obj.optDouble("speed", 1.0), 1f, -4f, 4f))
                        JSONObject().put("ok", ok).put("runtime", "gles3").put("anim", ok).toString()
                    } else if (obj.optString("action") == "gltf_inspect") {
                        val rel = obj.optString("path", "")
                        if (currentWebDir.isBlank() || rel.isBlank()) {
                            JSONObject().put("ok", false).put("error", "missing cartridge or path").toString()
                        } else {
                            val baseDir = File(currentWebDir).canonicalFile
                            val basePrefix = baseDir.path + File.separator
                            val target = File(baseDir, rel).canonicalFile
                            if (!target.path.startsWith(basePrefix) || !target.exists() || !target.isFile) {
                                JSONObject().put("ok", false).put("error", "asset not found or outside cartridge").toString()
                            } else {
                                nativeInspectGltf(target.absolutePath)
                            }
                        }
                    } else if (obj.optString("action") == "settings") {
                        // User settings persisted in prefs: fps_cap (0=uncapped), native_default.
                        // Type-guarded writes (5.8): junk types must not
                        // overwrite stored settings (optInt("abc")=0 used
                        // to silently uncap fps; optBoolean junk -> true).
                        if (obj.opt("fps_cap") is Number) prefs.edit().putInt("fps_cap", obj.optInt("fps_cap", 0).coerceIn(0, 240)).apply()
                        if (obj.opt("native_default") is Boolean) prefs.edit().putBoolean("native_default", obj.optBoolean("native_default", true)).apply()
                        JSONObject().put("ok", true)
                            .put("fps_cap", bridgeStoredFpsCap(prefs.contains("fps_cap"), prefs.getInt("fps_cap", 60)))
                            .put("native_default", prefs.getBoolean("native_default", true))
                            .put("recent", prefs.getString("recent_game", "") ?: "").toString()
                    } else if (obj.optString("action") == "gl_fps") {
                        val cap = bridgeStoredFpsCap(prefs.contains("fps_cap"), prefs.getInt("fps_cap", 60))
                        val fps = bridgeGlFps(obj.optInt("fps", 60), cap)
                        nativeSetGlTargetFps(fps)
                        JSONObject().put("ok", true).put("fps", fps).put("cap", cap).toString()
                    } else if (obj.optString("action") == "gl_loop") {
                        val enabled = obj.optBoolean("enabled", true)
                        glLoopDesired = enabled
                        if (enabled) {
                            val ok = nativeLoaded && nativeStartGlLoop()
                            JSONObject().put("ok", ok).put("runtime", "gles3").put("running", ok).toString()
                        } else {
                            stopNativeGlLoopSafely()
                            JSONObject().put("ok", true).put("runtime", "gles3").put("running", false).toString()
                        }
                    } else if (obj.optString("action") == "native_size") {
                        nativeGetSurfaceSize()
                    } else if (obj.optString("action") == "gl_shader") {
                        val vs = obj.optString("vert", "").ifBlank { null }
                        val fs = obj.optString("frag", "").ifBlank { null }
                        val ok = nativeSetGlShader(vs, fs)
                        JSONObject().put("ok", ok).put("runtime", "gles3").put("shader", "queued").toString()
                    } else if (obj.optString("action") == "gl_state") {
                        nativeSetGlState(
                            bridgeFiniteF(obj.optDouble("camX", 0.0), 0f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("camY", 0.0), 0f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("camZ", 4.0), 4f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("rotX", 0.4), 0.4f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("rotY", 0.0), 0f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("rotZ", 0.0), 0f, -100f, 100f),
                            bridgeFiniteF(obj.optDouble("scale", 1.0), 1f, 0f, 1000f),
                            obj.optBoolean("autoSpin", true),
                            bridgeFiniteF(obj.optDouble("lookX", 0.0), 0f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("lookY", -0.4), -0.4f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("lookZ", -6.0), -6f, -100000f, 100000f),
                            bridgeFiniteF(obj.optDouble("fov", 62.0), 62f, 40f, 90f)
                        )
                        JSONObject().put("ok", true).put("runtime", "gles3").toString()
                    } else if (obj.optString("action") == "file_mtime") {
                        // Hot-reload groundwork: cartridge polls mtime, reloads on change.
                        val rel = obj.optString("path", "")
                        val base = java.io.File(currentWebDir).canonicalFile
                        val f = java.io.File(base, rel).canonicalFile
                        val okPath = f.path.startsWith(base.path)
                        JSONObject().put("ok", okPath && f.exists())
                            .put("mtime", if (okPath && f.exists()) f.lastModified() else 0L).toString()
                    } else if (obj.optString("action") == "gl_texture") {
                        val rel = obj.optString("path", "").trim()
                        val baseDir = File(currentWebDir).canonicalFile
                        val target = File(baseDir, rel).canonicalFile
                        if (currentWebDir.isBlank() || rel.isEmpty() ||
                            !target.path.startsWith(baseDir.path + File.separator) || !target.isFile) {
                            JSONObject().put("ok", false).put("error", "texture not found or outside cartridge").toString()
                        } else {
                            val bmp = android.graphics.BitmapFactory.decodeFile(target.absolutePath)
                            if (bmp == null) {
                                JSONObject().put("ok", false).put("error", "texture decode failed").toString()
                            } else {
                                val scaled = if (bmp.width > 1024 || bmp.height > 1024)
                                    android.graphics.Bitmap.createScaledBitmap(bmp, 1024, 1024, true) else bmp
                                val buf = java.nio.ByteBuffer.allocate(scaled.width * scaled.height * 4)
                                scaled.copyPixelsToBuffer(buf)
                                val ok = nativeLoaded && nativeSetGlTexture(buf.array(), scaled.width, scaled.height)
                                JSONObject().put("ok", ok).put("runtime", "gles3")
                                    .put("texture", rel).put("w", scaled.width).put("h", scaled.height).toString()
                            }
                        }
                    } else if (obj.optString("action") == "gl_atmo" || obj.optString("action") == "gl_env") {
                        // gl_env (5.34 generic): {sky:[r,g,b], ground:[r,g,b],
                        // fog, params:[p0..p4]} cartridge-defined env params.
                        // gl_atmo legacy fields map onto the same slots.
                        val skyA = obj.optJSONArray("sky"); val gndA = obj.optJSONArray("ground")
                        val parA = obj.optJSONArray("params")
                        fun envF(arr: org.json.JSONArray?, idx: Int, key: String,
                                 def: Double, lo: Float, hi: Float): Float =
                            bridgeFiniteF(arr?.optDouble(idx, def) ?: obj.optDouble(key, def),
                                def.toFloat(), lo, hi)
                        if (nativeLoaded) nativeSetGlAtmo(
                            envF(skyA, 0, "r", 0.05, 0f, 2f),
                            envF(skyA, 1, "g", 0.10, 0f, 2f),
                            envF(skyA, 2, "b", 0.18, 0f, 2f),
                            envF(gndA, 0, "gr", 0.30, 0f, 2f),
                            envF(gndA, 1, "gg", 0.48, 0f, 2f),
                            envF(gndA, 2, "gb", 0.34, 0f, 2f),
                            bridgeFiniteF(obj.optDouble("fog", 0.016), 0.016f, 0f, 0.2f),
                            envF(parA, 0, "water", 0.0, 0f, 1f),
                            envF(parA, 1, "gravity", 1.0, 0.2f, 3f),
                            envF(parA, 2, "aurora", 0.0, 0f, 1f),
                            envF(parA, 3, "depth", 0.0, 0f, 1f),
                            envF(parA, 4, "horizon", 0.52, 0.05f, 0.95f))
                        JSONObject().put("ok", true).put("runtime", "gles3").toString()
                    } else if (obj.optString("action") == "lua" || obj.optString("action") == "c_file" || obj.optString("action") == "lua_file") {
                        // lua_file/c_file: execute a cartridge-contained source file
                        // (optional "call" snippet appended, e.g. to invoke a returned
                        // table's function) so shipped .lua/.c files are the code that
                        // actually runs, not inline duplicates. Containment mirrors
                        // scene/gl_texture: canonical path must stay in cartridge dir.
                        val act = obj.optString("action")
                        val code = if (act == "lua") obj.optString("code", "") else {
                            val rel = obj.optString("file", "")
                            val baseDir = if (currentWebDir.isBlank()) null else File(currentWebDir).canonicalFile
                            val target = if (baseDir == null || rel.isBlank()) null
                                else File(baseDir, rel).canonicalFile
                            if (baseDir == null || target == null ||
                                !target.path.startsWith(baseDir.path + File.separator) ||
                                !target.isFile) ""
                            else {
                                val src = target.readText()
                                val call = obj.optString("call", "")
                                // Lua modules end in `return Table`; wrap so the
                                // call snippet can use it as __m after the return.
                                if (act == "lua_file" && call.isNotBlank())
                                    "local __m = (function()\n" + src + "\nend)()\n" + call
                                else src + "\n" + call
                            }
                        }
                        if (code.isBlank()) {
                            JSONObject().put("ok", false)
                                .put("error", "source file missing or outside cartridge").toString()
                        } else if (act == "c_file") {
                            // C streamed output (engine 5.6): drain
                            // thread posts pipe chunks as printed.
                            val stdinText = obj.optString("stdin", "")
                            val streamId = obj.optString("id", "")
                            val wantStream = obj.optBoolean("stream", false)
                            if (!bridgeStreamOk(streamId.ifBlank { "c_file" },
                                    stdinText.length)) {
                                JSONObject().put("ok", false)
                                    .put("error", "stream id/stdin rejected").toString()
                            } else {
                                val out = runC(code, stdinText = stdinText,
                                    onChunk = if (wantStream)
                                        streamPoster(streamId) else null)
                                val reply = JSONObject()
                                    .put("ok", !out.startsWith("Error:") && !out.startsWith("C error"))
                                    .put("runtime", "c").put("output", out)
                                if (wantStream) reply.put("stream", true).put("done", true)
                                reply.toString()
                            }
                        } else {
                            // Lua streaming + stdin (engine 5.4), same
                            // contract as Python: line chunks posted as
                            // printed, final reply stream/done + output.
                            val streamId = obj.optString("id", "")
                            val stdinText = obj.optString("stdin", "")
                            val wantStream = obj.optBoolean("stream", false)
                            if (!bridgeStreamOk(streamId.ifBlank { "stream" },
                                    stdinText.length)) {
                                JSONObject().put("ok", false)
                                    .put("error", "stream id/stdin rejected").toString()
                            } else {
                                var streamedBytes = 0
                                val onChunk: ((String) -> Unit)? =
                                    if (!wantStream) null else { chunk: String ->
                                        if (streamedBytes < 1_000_000) {
                                            streamedBytes += chunk.length
                                            val m = JSONObject().put("id", streamId)
                                                .put("stream", true).put("done", false)
                                                .put("chunk", chunk).toString()
                                            val q = JSONObject.quote(m)
                                            runOnUiThread {
                                                gameWebView.evaluateJavascript(
                                                    "if (window.onPyMessage) window.onPyMessage(JSON.parse($q));",
                                                    null)
                                            }
                                        }
                                    }
                                val out = evalLua(code, stdinText, onChunk)
                                val reply = JSONObject()
                                    .put("ok", !out.startsWith("Lua error"))
                                    .put("runtime", "lua").put("output", out)
                                if (wantStream) reply.put("stream", true).put("done", true)
                                reply.toString()
                            }
                        }
                    } else if (obj.optString("action") == "scene") {
                        val sceneName = obj.optString("name", "")
                        val scenesJson = sharedKv["cartridge_scenes"]
                        if (currentWebDir.isBlank() || scenesJson.isNullOrBlank()) {
                            JSONObject().put("ok", false).put("error", "no active cartridge scenes").toString()
                        } else {
                            val scenesObj = JSONObject(scenesJson)
                            val rel = scenesObj.optString(sceneName, "")
                            if (rel.isBlank()) {
                                JSONObject().put("ok", false).put("error", "unknown scene: $sceneName").toString()
                            } else {
                                val baseDir = File(currentWebDir).canonicalFile
                                val basePrefix = baseDir.path + File.separator
                                val target = File(baseDir, rel).canonicalFile
                                if (!target.path.startsWith(basePrefix) || !target.exists() || !target.isFile) {
                                    JSONObject().put("ok", false).put("error", "scene file missing or outside cartridge").toString()
                                } else {
                                    runOnUiThread {
                                        gameWebView.loadUrl(android.net.Uri.fromFile(target).toString())
                                    }
                                    JSONObject().put("ok", true).put("scene", sceneName).put("file", rel).toString()
                                }
                            }
                        }
                    } else if (obj.optString("action") == "run_file" ||
                        obj.optString("action") == "eval") {
                        // Streaming output + stdin (engine 5.3): chunks are
                        // posted to JS as Python prints each line; the final
                        // reply carries stream/done + full output so a
                        // cartridge can fall back if no chunk applied.
                        val streamId = obj.optString("id", "")
                        val stdinLen = obj.optString("stdin", "").length
                        val wantStream = obj.optBoolean("stream", false)
                        if (!bridgeStreamOk(streamId.ifBlank { "stream" }, stdinLen)) {
                            JSONObject().put("ok", false)
                                .put("error", "stream id/stdin rejected").toString()
                        } else {
                            var streamedBytes = 0
                            val emitter = if (!wantStream) null else BridgeStreamEmitter { chunk ->
                                if (streamedBytes < 1_000_000) {
                                    streamedBytes += chunk.length
                                    val m = JSONObject().put("id", streamId)
                                        .put("stream", true).put("done", false)
                                        .put("chunk", chunk).toString()
                                    val q = JSONObject.quote(m)
                                    runOnUiThread {
                                        gameWebView.evaluateJavascript(
                                            "if (window.onPyMessage) window.onPyMessage(JSON.parse($q));",
                                            null)
                                    }
                                }
                            }
                            val py = Python.getInstance().getModule("runner")
                            val out = py.callAttr("handle_bridge_stream",
                                jsonPayload, currentWebDir, emitter).toString()
                            if (wantStream) try {
                                JSONObject(out).put("stream", true)
                                    .put("done", true).toString()
                            } catch (_: Throwable) { out } else out
                        }
                    } else {
                        val py = Python.getInstance().getModule("runner")
                        py.callAttr("handle_bridge", jsonPayload, currentWebDir).toString()
                    }
                } catch (e: Throwable) {
                    JSONObject().put("ok", false).put("error", e.message ?: "bridge error").toString()
                }
                // Echo request id so cartridges can route direct (non-Python) replies.
                val replyWithId = try {
                    val reqId = JSONObject(jsonPayload).optString("id", "")
                    if (reqId.isNotEmpty()) JSONObject(reply).put("id", reqId).toString() else reply
                } catch (e: Throwable) { reply }
                val quoted = JSONObject.quote(replyWithId)
                runOnUiThread {
                    gameWebView.evaluateJavascript(
                        "if (window.onPyMessage) window.onPyMessage(JSON.parse($quoted));",
                        null
                    )
                }
            }
        }
    }

    private var webFilePathCallback: ValueCallback<Array<Uri>>? = null

    private val webFileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris: Array<Uri>? = if (result.resultCode == RESULT_OK) {
                val data = result.data
                when {
                    data?.clipData != null -> {
                        val cd = data.clipData!!
                        Array(cd.itemCount) { i -> cd.getItemAt(i).uri }
                    }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            } else {
                null
            }
            webFilePathCallback?.onReceiveValue(uris)
            webFilePathCallback = null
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

    internal val exportZipLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
            uri ?: return@registerForActivityResult
            exportGamesAsZipToUri(uri)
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
        applyKeyboardInsets()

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
        nativeSurface = findViewById<android.view.SurfaceView>(R.id.nativeSurface).apply {
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            setZOrderMediaOverlay(false)
            holder.addCallback(object : android.view.SurfaceHolder.Callback {
                override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                    setNativeSurfaceSafely(holder.surface)
                    // Surface recreation (background/visibility) stopped the
                    // loop; restart it if the game still wants it running.
                    if (glLoopDesired && nativeLoaded) {
                        try { nativeStartGlLoop() } catch (_: Throwable) {}
                    }
                }
                override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {
                    setNativeSurfaceSafely(holder.surface)
                }
                override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                    stopNativeGlLoopSafely()
                    setNativeSurfaceSafely(null)
                }
            })
        }
        gameHud = findViewById<GameHudView>(R.id.gameHud).apply {
            onInput = { json ->
                runOnUiThread {
                    try { gameWebView.evaluateJavascript("window.onNativeInput && window.onNativeInput($json)", null) } catch (_: Throwable) {}
                }
            }
        }
        gameWebView = findViewById<WebView>(R.id.gameWebView).apply {
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            // Cartridges load sibling assets (level.json, sprites) via XHR.
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(PyBridge(), "GameBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    resetNativeOverlay()
                }

                // GameBridge exposes Python/Lua/C execution: never hand it to
                // a remote origin. Local cartridge pages only.
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "file" && scheme != "about" && scheme != "data"
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    // A failed cartridge load must say so, not sit black.
                    if (request?.isForMainFrame == true) {
                        val msg = "Web load error: ${error?.description ?: "unknown"} (${request.url})"
                        outputView.text = msg
                        android.widget.Toast.makeText(
                            this@MainActivity, msg, android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    webFilePathCallback?.onReceiveValue(null)
                    webFilePathCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent()
                            ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                        webFileChooserLauncher.launch(intent)
                        true
                    } catch (_: Throwable) {
                        webFilePathCallback = null
                        false
                    }
                }

                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val srcName = msg.sourceId()?.substringAfterLast('/')?.ifBlank { "web" } ?: "web"
                    val line = "[JS ${msg.messageLevel()}] $srcName:${msg.lineNumber()} — ${msg.message()}"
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
        findViewById<TextView>(R.id.btnCopyConsole).setOnClickListener {
            copyToClipboard("Game Loader console", outputView.text?.toString().orEmpty())
        }
        findViewById<TextView>(R.id.btnStopRun).setOnClickListener {
            currentTask?.cancel(true)
            scheduler.clearAll()
            glLoopDesired = false
            stopNativeGlLoopSafely()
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
        consoleInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                runReplInput(); true
            } else false
        }
        findViewById<MaterialButton>(R.id.btnCloseWeb).setOnClickListener {
            gameWebView.loadUrl("about:blank")
            webContainer.visibility = View.GONE
            // Reset per-game state so it doesn't leak into the next cartridge.
            resetNativeOverlay()
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            currentWebDir = ""
            kvRemove("cartridge_scenes")
            kvRemove("cartridge_preflight")
        }
        findViewById<MaterialButton>(R.id.btnReloadWeb).setOnClickListener {
            resetNativeOverlay()
            gameWebView.reload()
        }

        val gamepadOverlay = findViewById<FrameLayout>(R.id.gamepadOverlay)
        findViewById<MaterialButton>(R.id.btnTogglePad).setOnClickListener {
            gamepadOverlay.visibility =
                if (gamepadOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        // key / code / keyCode triples matching real keyboards, dispatched
        // on the focused element (bubbling) so document/canvas listeners —
        // the common pattern — actually receive gamepad input.
        val padMap = listOf(
            Triple(R.id.padUp, "ArrowUp", 38),
            Triple(R.id.padDown, "ArrowDown", 40),
            Triple(R.id.padLeft, "ArrowLeft", 37),
            Triple(R.id.padRight, "ArrowRight", 39),
            Triple(R.id.padA, "z", 90),
            Triple(R.id.padB, "x", 88)
        )
        padMap.forEach { (id, key, keyCode) ->
            val code = if (key.length == 1) "Key" + key.uppercase() else key
            findViewById<MaterialButton>(id).setOnTouchListener { v, event ->
                val type = when (event.action) {
                    MotionEvent.ACTION_DOWN -> "keydown"
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> "keyup"
                    else -> null
                }
                if (type != null) {
                    v.isPressed = type == "keydown"
                    gameWebView.evaluateJavascript(
                        "(function(){var e=new KeyboardEvent('$type',{key:'$key',code:'$code',bubbles:true,cancelable:true});" +
                            "Object.defineProperty(e,'keyCode',{get:function(){return $keyCode}});" +
                            "Object.defineProperty(e,'which',{get:function(){return $keyCode}});" +
                            "(document.activeElement||document.body||window).dispatchEvent(e);})();",
                        null
                    )
                }
                true
            }
        }

        val filterBtns = mapOf(
            "ALL" to findViewById<MaterialButton>(R.id.filterAll),
            "PY" to findViewById<MaterialButton>(R.id.filterPy),
            "WEB" to findViewById<MaterialButton>(R.id.filterWeb),
            "LUA" to findViewById<MaterialButton>(R.id.filterLua),
            "C" to findViewById<MaterialButton>(R.id.filterC)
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
            if (editorDirty) {
                AlertDialog.Builder(this)
                    .setTitle("Unsaved changes")
                    .setMessage("You have unsaved edits. Save before creating a new file?")
                    .setPositiveButton("Save") { _, _ -> saveEditorScript(runAfter = false) }
                    .setNegativeButton("Discard") { _, _ -> editorDirty = false; findViewById<MaterialButton>(R.id.btnNewFile).performClick() }
                    .setNeutralButton("Cancel", null)
                    .show()
                return@setOnClickListener
            }
            val options = arrayOf(
                "Blank File",
                "Python CLI Script (.py)",
                "HTML5 Canvas Game (.html)",
                "Hybrid Python ↔ JS App (.html)",
                "Lua Script (.lua)",
                "C Program (.c)"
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
                            applyEditorLang?.invoke("py", false)
                        }
                        2 -> {
                            editFileName.setText("my_canvas_game.html")
                            editCodeArea.setText("<!DOCTYPE html>\n<html><body style='margin:0;background:#0f1117;color:#00d4aa;font-family:monospace'>\n<canvas id='c'></canvas>\n<script>\nconst c=document.getElementById('c'),x=c.getContext('2d');\nc.width=innerWidth;c.height=innerHeight;\nx.fillStyle='#7c5cff';x.fillRect(40,40,120,120);\n</script></body></html>")
                            applyEditorLang?.invoke("html", false)
                        }
                        3 -> {
                            editFileName.setText("my_hybrid_app.html")
                            editCodeArea.setText("<!DOCTYPE html>\n<html><body style='background:#0f1117;color:#fff;font-family:monospace;padding:20px'>\n<button onclick=\"GameBridge.send(JSON.stringify({action:'ping'}))\">Ping Python</button>\n<pre id='out'></pre>\n<script>window.onPyMessage=r=>document.getElementById('out').textContent=JSON.stringify(r,null,2);</script>\n</body></html>")
                            applyEditorLang?.invoke("html", false)
                        }
                        4 -> {
                            editFileName.setText("my_script.lua")
                            editCodeArea.setText("print(\"Hello from Lua!\")\n")
                            applyEditorLang?.invoke("lua", false)
                        }
                        5 -> {
                            editFileName.setText("my_program.c")
                            editCodeArea.setText("#include <stdio.h>\n\nint main() {\n    printf(\"Hello from C!\\n\");\n    return 0;\n}\n")
                            applyEditorLang?.invoke("c", false)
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
            "lua" to findViewById<MaterialButton>(R.id.langLua),
            "c" to findViewById<MaterialButton>(R.id.langC)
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
                "c" -> listOf(
                    "Tab" to "    ", "#include" to "#include <stdio.h>\n", "main" to "int main() {\n  \n  return 0;\n}",
                    "printf" to "printf(\"\\n\");", "{" to "{", "}" to "}", ";" to ";", "(" to "(", ")" to ")"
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
            editorStatsText.text = "${editorLang.uppercase()} | ${lines}L · ${txt.length}C"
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
                "c" -> "// C (PicoC) program..."
                else -> "// Code..."
            }
            rebuildSymbolBar(lang)
            editCodeArea.text?.let { SyntaxValidator.applySyntaxHighlight(it, lang) }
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
                editorDirty = true
                updateEditorStats()
                validateRunnable?.let { validateHandler.removeCallbacks(it) }
                val codeSnapshot = s?.toString() ?: ""
                val langSnapshot = editorLang
                val r = Runnable {
                    scheduler.submit("lint_$langSnapshot", TaskScheduler.Priority.LOW) {
                        val (ok, line, msg) = SyntaxValidator.runLiveValidation(codeSnapshot, langSnapshot)
                        runOnUiThread {
                            val diag = findViewById<TextView>(R.id.editorDiagText)
                            lastDiagLine = line
                            val editable = editCodeArea.text
                            if (editable != null) {
                                editable.getSpans(0, editable.length, BackgroundColorSpan::class.java)
                                    .forEach { editable.removeSpan(it) }
                            }
                            if (ok) {
                                if (editable != null) SyntaxValidator.applySyntaxHighlight(editable, langSnapshot)
                                diag.text = "✓ $msg"
                                diag.setTextColor(android.graphics.Color.parseColor("#00d4aa"))
                            } else {
                                if (editable != null) SyntaxValidator.applySyntaxHighlight(editable, langSnapshot)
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
                applyFilter()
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
                R.id.nav_terminal -> openTerminalWorkspace(currentGamesDir())
                R.id.nav_viewer -> openAssetViewerPicker()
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

    // Native surface + HUD overlay are gameplay-only state owned by the
    // running cartridge. Any page/cartridge change must clear them, or a
    // stale active overlay from the previous session eats menu touches
    // in the next cartridge (v68 menu lockout).
    internal fun resetNativeOverlay() {
        glLoopDesired = false
        stopNativeGlLoopSafely()
        if (::gameHud.isInitialized) {
            gameHud.active = false
            gameHud.visibility = View.GONE
        }
        if (::nativeSurface.isInitialized) nativeSurface.visibility = View.GONE
        if (::gameWebView.isInitialized) {
            gameWebView.setBackgroundColor(android.graphics.Color.parseColor("#0f1117"))
        }
    }

    internal fun setMode(editMode: Boolean) {
        playContainer.visibility = if (editMode) View.GONE else View.VISIBLE
        editContainer.visibility = if (editMode) View.VISIBLE else View.GONE
        btnModePlay.setTextColor(getColor(if (editMode) R.color.text_secondary else R.color.text_primary))
        btnModeEdit.setTextColor(getColor(if (editMode) R.color.text_primary else R.color.text_secondary))
    }

    internal fun setFullscreen(enabled: Boolean) {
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

    internal fun getSavedFolderUri(): Uri? {
        val raw = prefs.getString(keyFolderUri, null) ?: return null
        return Uri.parse(raw)
    }


    override fun onDestroy() {
        validateRunnable?.let { validateHandler.removeCallbacks(it) }
        terminalDialog?.dismiss()
        previewPlayer?.release()
        previewPlayer = null
        stopNativeGlLoopSafely()
        setNativeSurfaceSafely(null)
        if (::gameWebView.isInitialized) {
            // PyBridge is an inner class holding this Activity; detach it and
            // destroy the WebView so neither outlives the Activity.
            (gameWebView.parent as? android.view.ViewGroup)?.removeView(gameWebView)
            gameWebView.stopLoading()
            gameWebView.removeJavascriptInterface("GameBridge")
            gameWebView.loadUrl("about:blank")
            gameWebView.destroy()
        }
        currentTask?.cancel(true)
        if (::scheduler.isInitialized) scheduler.shutdown()
        executor.shutdownNow()
        super.onDestroy()
    }

    internal fun refreshEditorFileTabs() {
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
                    val ext = file.extension.lowercase()
                    if (ext in setOf("py", "html", "js", "lua", "c")) {
                        applyEditorLang?.invoke(ext, false) ?: run { editorLang = ext }
                    }
                    editFileName.setText(file.name)
                    editCodeArea.setText(file.readText())
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 6 }
            bar.addView(tab, lp)
        }
    }

    internal fun currentGamesDir(): java.io.File {
        return try {
            val f = java.io.File(filesDir, "games")
            f.mkdirs()
            f
        } catch (_: Exception) {
            filesDir
        }
    }

    private fun applyKeyboardInsets() {
        val root = findViewById<android.view.View>(R.id.drawerLayout) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(ime.bottom, sys.bottom))
            insets
        }
    }

    private var terminalDialog: android.app.Dialog? = null


    private fun refreshGamesLibrary() {
        try {
            refreshList()
        } catch (_: Throwable) {
            try {
                if (::adapter.isInitialized) adapter.notifyDataSetChanged()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun openTerminalWorkspace(dir: java.io.File, seedPath: java.io.File? = null, seedCommand: String? = null) {
        terminalDialog?.dismiss()
        val tv = TerminalView(
            this,
            dir,
            onAssetChanged = {
                try {
                    refreshGamesLibrary()
                } catch (_: Exception) {
                }
            },
            onOpenFile = { target ->
                runOnUiThread {
                    when {
                        FileRoutingGuard.isImage(target) -> {
                            ImageViewerDialog(this, target) { f ->
                                openTerminalWorkspace(f.parentFile ?: dir, f)
                            }.show()
                        }
                        FileRoutingGuard.isBinary(target) -> {
                            android.widget.Toast.makeText(
                                this,
                                "Binary file skipped in editor: ${target.name}",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> {
                            terminalDialog?.dismiss()
                            openFileInEditor(target)
                        }
                    }
                }
            }
        )
        if (seedPath != null) {
            tv.append("# Selected: ${seedPath.absolutePath}\n")
        }
        val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val wrapper = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor("#0A0E17"))
        }
        val bar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor("#111827"))
            setPadding(16, 10, 16, 10)
        }
        val title = android.widget.TextView(this).apply {
            text = "TERMINAL  •  ${dir.absolutePath}"
            setTextColor(android.graphics.Color.parseColor("#7DD3FC"))
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val closeBtn = android.widget.Button(this).apply {
            text = "Close"
            textSize = 11f
            setAllCaps(false)
            setOnClickListener {
                tv.session.killActive()
                dlg.dismiss()
            }
        }
        bar.addView(title, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(closeBtn)
        wrapper.addView(bar)
        wrapper.addView(tv, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        dlg.setContentView(wrapper)
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.setOnDismissListener { tv.session.killActive() }
        terminalDialog = dlg
        dlg.show()
        if (!seedCommand.isNullOrBlank()) {
            tv.post { tv.runCommand(seedCommand) }
        }
    }

    private fun openImageFileSafely(file: java.io.File): Boolean {
        if (!FileRoutingGuard.isImage(file)) return false
        ImageViewerDialog(this, file) { target ->
            openTerminalWorkspace(target.parentFile ?: currentGamesDir(), target)
        }.show()
        return true
    }

    private fun openAssetViewerPicker() {
        val dir = currentGamesDir()
        val imgs = dir.walkTopDown()
            .filter { it.isFile && FileRoutingGuard.isImage(it) }
            .toList()
            .sortedBy { it.name.lowercase() }
        if (imgs.isEmpty()) {
            android.widget.Toast.makeText(this, "No images found in ${dir.absolutePath}", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val names = imgs.map { it.relativeTo(dir).path }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Image / Asset Viewer")
            .setItems(names) { _, which ->
                openImageFileSafely(imgs[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

}
