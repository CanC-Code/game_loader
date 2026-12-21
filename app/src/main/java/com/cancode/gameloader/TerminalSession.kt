package com.cancode.gameloader

import android.content.Context
import android.content.Intent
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
        if (cmd.startsWith("cd")) {
            val arg = cmd.removePrefix("cd").trim()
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
