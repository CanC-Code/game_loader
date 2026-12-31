package com.cancode.gameloader

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.io.File

class TerminalView(
    context: Context,
    initialDir: File,
    private val onAssetChanged: (() -> Unit)? = null,
    private val onOpenFile: ((File) -> Unit)? = null
) : LinearLayout(context) {

    val session = TerminalSession(context, initialDir)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scrollView = ScrollView(context)
    private val outputText = TextView(context)
    private val promptLabel = TextView(context)
    private val inputEdit = EditText(context)
    private var histIdx = -1

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#0A0E17"))

        outputText.apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(16, 12, 16, 12)
            setTextIsSelectable(true)
            text = "Game Loader Terminal (no /tmp; TMPDIR=cache/term_tmp)\nType 'help', 'ls -la', 'cat', 'grep', 'sed', or 'termux'.\n\n"
        }
        // Header: title + Copy all / Clear for the full terminal output
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(16, 6, 8, 6)
        }
        header.addView(TextView(context).apply {
            text = "TERMINAL"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(context).apply {
            text = "Copy all"
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor("#00D4AA"))
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0; minimumWidth = 0
            setPadding(20, 4, 20, 4)
            setOnClickListener { copyAllOutput() }
        })
        header.addView(Button(context).apply {
            text = "Clear"
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor("#7DD3FC"))
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0; minimumWidth = 0
            setPadding(20, 4, 20, 4)
            setOnClickListener { outputText.text = "" }
        })
        addView(header)

        scrollView.addView(outputText)
        addView(scrollView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Extra-key strip (Termux-style)
        val keyStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(8, 4, 8, 4)
        }
        val extraKeys = listOf("ESC", "TAB", "/", "-", "|", "~", "ls -la", "python3 ", "cat ", "grep ", "sed ", "mv ", "cp ", "rm ", "mkdir ", "clear", "↑", "CTRL+C")
        for (k in extraKeys) {
            val btn = Button(context).apply {
                text = k
                textSize = 10f
                setAllCaps(false)
                setTextColor(Color.parseColor("#7DD3FC"))
                setBackgroundColor(Color.parseColor("#1E293B"))
                minWidth = 0
                minimumWidth = 0
                setPadding(18, 6, 18, 6)
                setOnClickListener { handleExtraKey(k) }
            }
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                setMargins(4, 0, 4, 0)
            }
            keyStrip.addView(btn, lp)
        }
        addView(HorizontalScrollView(context).apply { addView(keyStrip) })

        // Prompt + input bar
        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(12, 6, 12, 6)
        }
        promptLabel.apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(Color.parseColor("#00D4AA"))
            text = "${session.cwd.name} $ "
        }
        inputEdit.apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            hint = "Enter shell command..."
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setBackgroundColor(Color.TRANSPARENT)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    runInput()
                    true
                } else false
            }
        }
        val runBtn = Button(context).apply {
            text = "Run"
            textSize = 11f
            setAllCaps(false)
            setOnClickListener { runInput() }
        }
        inputRow.addView(promptLabel)
        inputRow.addView(inputEdit, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(runBtn)
        addView(inputRow)
    }

    fun copyAllOutput() {
        val text = outputText.text?.toString().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(context, "Nothing to copy", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Game Loader terminal", text))
        Toast.makeText(context, "Copied ${text.length} chars to clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun handleExtraKey(k: String) {
        when (k) {
            "CTRL+C" -> {
                session.killActive()
                append("^C\n")
            }
            "↑" -> {
                val h = session.getHistory()
                if (h.isNotEmpty()) {
                    if (histIdx < 0) histIdx = h.lastIndex else histIdx = (histIdx - 1).coerceAtLeast(0)
                    inputEdit.setText(h[histIdx])
                    inputEdit.setSelection(inputEdit.text.length)
                }
            }
            "ESC" -> inputEdit.setText("")
            "TAB" -> inputEdit.append("  ")
            else -> {
                inputEdit.append(k)
                inputEdit.setSelection(inputEdit.text.length)
            }
        }
    }

    /** Run a command as if typed (used when REPL shell input routes here). */
    fun runCommand(cmd: String) {
        inputEdit.setText(cmd)
        runInput()
    }

    private fun runInput() {
        val cmd = inputEdit.text.toString()
        inputEdit.setText("")
        histIdx = -1
        val trimmed = cmd.trim()
        if (trimmed == "clear") {
            outputText.text = ""
            return
        }
        if (trimmed == "refresh") {
            append("${session.cwd.name} $ refresh\n")
            onAssetChanged?.invoke()
            append("[library refreshed]\n")
            return
        }
        if (trimmed.startsWith("open ")) {
            val arg = trimmed.removePrefix("open ").trim().trim('"', '\'')
            val target = if (arg.startsWith("/")) File(arg) else File(session.cwd, arg)
            append("${session.cwd.name} $ $cmd\n")
            if (!target.exists()) {
                append("open: not found: ${target.path}\n")
            } else if (target.isDirectory) {
                session.setDirectory(target)
                promptLabel.text = "${session.cwd.name} $ "
                append("[cd ${target.path}]\n")
            } else if (onOpenFile != null) {
                onOpenFile.invoke(target)
            } else {
                append("open: handler not attached\n")
            }
            return
        }
        append("${session.cwd.name} $ $cmd\n")
        session.execute(
            cmd,
            onOutput = { chunk -> mainHandler.post { append(chunk) } },
            onDone = { code ->
                mainHandler.post {
                    promptLabel.text = "${session.cwd.name} $ "
                    if (code != 0) append("[exit $code]\n")
                    if (cmd.contains("mv ") || cmd.contains("cp ") || cmd.contains("rm ") || cmd.contains("mkdir ")) {
                        onAssetChanged?.invoke()
                    }
                }
            }
        )
    }

    fun append(text: String) {
        outputText.append(text)
        // Cap scrollback so `yes`/large `cat` can't jank or OOM the dialog.
        val maxChars = 120_000
        val len = outputText.text.length
        if (len > maxChars) {
            outputText.text = outputText.text.subSequence(len - maxChars, len)
        }
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
