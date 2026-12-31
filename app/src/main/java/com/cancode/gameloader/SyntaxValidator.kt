package com.cancode.gameloader

import android.text.Spannable
import android.text.style.ForegroundColorSpan
import com.chaquo.python.Python
import org.json.JSONObject
import org.luaj.vm2.lib.jse.JsePlatform

object SyntaxValidator {
    fun runLiveValidation(code: String, lang: String): Triple<Boolean, Int, String> {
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
            "c" -> validateBrackets(code, "C")
            "html" -> validateHtmlAndBrackets(code)
            else -> Triple(true, 1, "OK")
        }
    }

    fun validateBrackets(code: String, label: String): Triple<Boolean, Int, String> {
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
            if (ch == '/' && i + 1 < code.length && code[i + 1] == '*') {
                // Block comment: apostrophes/brackets inside aren't code.
                i += 2
                while (i + 1 < code.length && !(code[i] == '*' && code[i + 1] == '/')) {
                    if (code[i] == '\n') line++
                    i++
                }
                i = minOf(i + 2, code.length)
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

    fun validateHtmlAndBrackets(code: String): Triple<Boolean, Int, String> {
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


    fun applySyntaxHighlight(editable: android.text.Editable, lang: String) {
        editable.getSpans(0, editable.length, ForegroundColorSpan::class.java)
            .forEach { editable.removeSpan(it) }
        val text = editable.toString()
        val kwRegex = when (lang) {
            "py" -> Regex("\\b(def|class|if|elif|else|for|while|return|import|from|try|except|with|as|True|False|None)\\b")
            "lua" -> Regex("\\b(local|function|if|then|elseif|else|for|while|do|end|return|true|false|nil)\\b")
            "c" -> Regex("\\b(int|char|float|double|void|if|else|for|while|return|struct|sizeof|static|const)\\b")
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

}
