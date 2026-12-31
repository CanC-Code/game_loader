package com.cancode.gameloader

import android.content.Context
import android.content.Intent
import com.chaquo.python.Python
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.concurrent.thread

class TerminalSession(
    private val context: Context,
    initialDir: File
) {
    var cwd: File = initialDir
        private set

    private var activeProcess: Process? = null
    private val history = mutableListOf<String>()
    private val appTmpDir: File = File(context.cacheDir, "term_tmp").apply { mkdirs() }

    fun getHistory(): List<String> = history.toList()

    fun setDirectory(dir: File): Boolean {
        if (dir.exists() && dir.isDirectory) {
            cwd = dir.canonicalFile
            return true
        }
        return false
    }

    fun execute(
        rawCmd: String,
        onOutput: (String) -> Unit,
        onDone: (Int) -> Unit
    ) {
        val cmd = rawCmd.trim()
        if (cmd.isEmpty()) {
            onDone(0)
            return
        }
        history.add(cmd)

        if (cmd == "pwd") {
            onOutput(cwd.absolutePath + "\n")
            onDone(0)
            return
        }
        if (cmd == "cd" || cmd.startsWith("cd ") || cmd.startsWith("cd\t")) {
            val arg = cmd.removePrefix("cd").trim().trim('"', '\'')
            val target = when {
                arg.isEmpty() || arg == "~" -> File(context.filesDir, "games").apply { mkdirs() }
                arg.startsWith("/") -> File(arg)
                else -> File(cwd, arg)
            }
            if (setDirectory(target)) {
                onDone(0)
            } else {
                onOutput("cd: no such directory: ${target.path}\n")
                onDone(1)
            }
            return
        }
        if (cmd == "termux") {
            val launched = launchTermux()
            onOutput(if (launched) "Launched Termux.\n" else "Termux not installed.\n")
            onDone(if (launched) 0 else 1)
            return
        }

        if (cmd == "help") {
            onOutput(
                "Built-ins:\n" +
                "  python / python3 <script.py | -c 'code'>  Run via embedded Chaquopy Python 3.11\n" +
                "  cd <dir> | pwd | clear | refresh | open <file> | termux\n" +
                "Shell (/system/bin/sh): ls, cat, grep, sed, mv, cp, rm, mkdir, ...\n"
            )
            onDone(0)
            return
        }

        if (cmd == "python3" || cmd == "python" || cmd.startsWith("python3 ") || cmd.startsWith("python ")) {
            thread(start = true, name = "GameLoaderPyTerm") {
                try {
                    val py = Python.getInstance()
                    val sysMod = py.getModule("sys")
                    val ioMod = py.getModule("io")
                    val buf = ioMod.callAttr("StringIO")
                    val oldOut = sysMod["stdout"]
                    val oldErr = sysMod["stderr"]
                    val osMod = py.getModule("os")
                    val oldCwd = osMod.callAttr("getcwd").toString()
                    sysMod["stdout"] = buf
                    sysMod["stderr"] = buf
                    osMod.callAttr("chdir", cwd.absolutePath)

                    try {
                        val rest = cmd.replaceFirst(Regex("^python3?\\s*"), "").trim()
                        val builtins = py.getBuiltins()
                        when {
                            rest.isEmpty() -> {
                                onOutput("Python 3.11 (Chaquopy embedded). Use: python3 script.py  OR  python3 -c 'print(1+1)'\n")
                            }
                            rest.startsWith("-c ") -> {
                                val raw = rest.removePrefix("-c ").trim()
                                val code = if ((raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) ||
                                    (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2)
                                ) raw.substring(1, raw.length - 1) else raw
                                builtins.callAttr("exec", code)
                            }
                            else -> {
                                val parts = rest.split(Regex("\\s+"))
                                val scriptPath = File(cwd, parts[0])
                                if (!scriptPath.exists()) {
                                    onOutput("python3: can't open file '${scriptPath.path}': No such file\n")
                                    onDone(2)
                                    return@thread
                                }
                                val argv = parts.toMutableList()
                                argv[0] = scriptPath.absolutePath
                                sysMod["argv"] = py.builtins.callAttr("list", argv.toTypedArray())
                                // runner.run_script sets __name__/__file__/cwd
                                // and reports sys.exit() instead of dying.
                                val runner = py.getModule("runner")
                                val out = runner.callAttr("run_script", scriptPath.absolutePath).toString()
                                if (out.isNotEmpty()) onOutput(out)
                            }
                        }
                        val out = buf.callAttr("getvalue").toString()
                        if (out.isNotEmpty()) onOutput(out)
                        onDone(0)
                    } catch (e: Throwable) {
                        val out = buf.callAttr("getvalue").toString()
                        if (out.isNotEmpty()) onOutput(out)
                        onOutput("Python error: ${e.message}\n")
                        onDone(1)
                    } finally {
                        sysMod["stdout"] = oldOut
                        sysMod["stderr"] = oldErr
                        try { osMod.callAttr("chdir", oldCwd) } catch (_: Exception) {}
                    }
                } catch (e: Throwable) {
                    onOutput("Chaquopy error: ${e.message}\n")
                    onDone(1)
                }
            }
            return
        }

        thread(start = true, name = "GameLoaderTerm") {
            try {
                val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
                pb.directory(cwd)
                pb.redirectErrorStream(true)
                val env = pb.environment()
                env["HOME"] = context.filesDir.absolutePath
                env["TMPDIR"] = appTmpDir.absolutePath
                env["PWD"] = cwd.absolutePath
                env["TERM"] = "xterm-256color"

                val proc = pb.start()
                activeProcess = proc
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    val buf = CharArray(1024)
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        onOutput(String(buf, 0, n))
                    }
                }
                val code = proc.waitFor()
                activeProcess = null
                onDone(code)
            } catch (e: Exception) {
                activeProcess = null
                onOutput("error: ${e.message}\n")
                onDone(-1)
            }
        }
    }

    fun killActive() {
        try {
            activeProcess?.destroy()
        } catch (_: Exception) {
        } finally {
            activeProcess = null
        }
    }

    private fun launchTermux(): Boolean {
        val intent: Intent = context.packageManager.getLaunchIntentForPackage("com.termux")
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }
}
