package com.cancode.gameloader

import java.io.File

object FileRoutingGuard {
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif", "ppm")
    private val TEXT_EXTS = setOf(
        "py", "html", "htm", "js", "mjs", "css", "json", "lua",
        "c", "h", "cpp", "txt", "md", "xml", "gradle", "kts", "pxseq", "seq", "sh"
    )

    fun isImage(file: File): Boolean {
        val ext = file.extension.lowercase()
        if (ext in IMAGE_EXTS) return true
        return hasImageMagic(file)
    }

    fun isBinary(file: File): Boolean {
        if (!file.isFile) return false
        if (file.extension.lowercase() in IMAGE_EXTS) return true
        return try {
            file.inputStream().use { ins ->
                val buf = ByteArray(2048)
                val n = ins.read(buf)
                if (n <= 0) return false
                for (i in 0 until n) {
                    if (buf[i].toInt() == 0) return true
                }
                false
            }
        } catch (_: Exception) {
            true
        }
    }

    fun isSafeText(file: File): Boolean {
        if (!file.isFile) return false
        if (isImage(file)) return false
        if (file.extension.lowercase() in TEXT_EXTS && !isBinary(file)) return true
        return !isBinary(file)
    }

    private fun hasImageMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return try {
            file.inputStream().use { ins ->
                val h = ByteArray(8)
                val n = ins.read(h)
                if (n >= 4 && h[0] == 0x89.toByte() && h[1] == 'P'.code.toByte() &&
                    h[2] == 'N'.code.toByte() && h[3] == 'G'.code.toByte()
                ) return true
                if (n >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte()) return true
                if (n >= 2 && h[0] == 'P'.code.toByte() && (h[1] == '3'.code.toByte() || h[1] == '6'.code.toByte())) return true
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
