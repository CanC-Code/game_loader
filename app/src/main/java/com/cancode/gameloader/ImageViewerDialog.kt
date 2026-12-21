package com.cancode.gameloader

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import java.io.File

class ImageViewerDialog(
    context: Context,
    private val imageFile: File,
    private val onOpenInTerminal: ((File) -> Unit)? = null
) : Dialog(context) {

    private var pixelated = true
    private var zoomScale = 4f
    private var bitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#0D111A")))

        bitmap = decodeImage(imageFile)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#0D111A"))
        }

        val dims = bitmap?.let { "${it.width}x${it.height}" } ?: "decode failed"
        val header = TextView(context).apply {
            text = "${imageFile.name}  [$dims | ${imageFile.length()} B]"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, 12)
        }
        root.addView(header)

        val hScroll = HorizontalScrollView(context)
        val vScroll = ScrollView(context)
        val imgView = PixelImageView(context).apply {
            setImageBitmap(bitmap)
        }

        fun applyZoom() {
            val bm = bitmap ?: return
            val w = (bm.width * zoomScale).toInt().coerceAtLeast(1)
            val h = (bm.height * zoomScale).toInt().coerceAtLeast(1)
            imgView.pixelated = pixelated
            imgView.layoutParams = FrameLayout.LayoutParams(w, h)
            imgView.invalidate()
        }

        val frame = FrameLayout(context).apply {
            addView(imgView)
        }
        vScroll.addView(frame)
        hScroll.addView(vScroll)
        root.addView(
            hScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 16, 0, 0)
        }

        fun addBtn(label: String, onClick: () -> Unit) {
            val b = Button(context).apply {
                text = label
                textSize = 11f
                setAllCaps(false)
                minWidth = 0
                minimumWidth = 0
                setPadding(20, 8, 20, 8)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(4, 0, 4, 0) }
            controls.addView(b, lp)
        }

        addBtn("1x") { zoomScale = 1f; applyZoom() }
        addBtn("4x") { zoomScale = 4f; applyZoom() }
        addBtn("8x") { zoomScale = 8f; applyZoom() }
        addBtn("Pixel") { pixelated = !pixelated; applyZoom() }
        addBtn("Copy") {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("path", imageFile.absolutePath))
            Toast.makeText(context, "Path copied", Toast.LENGTH_SHORT).show()
        }
        if (onOpenInTerminal != null) {
            addBtn("Term") {
                onOpenInTerminal.invoke(imageFile)
                dismiss()
            }
        }
        addBtn("Close") { dismiss() }

        root.addView(HorizontalScrollView(context).apply { addView(controls) })
        setContentView(root)
        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        applyZoom()
    }

    private fun decodeImage(file: File): Bitmap? {
        if (!file.exists()) return null
        if (file.extension.equals("ppm", ignoreCase = true)) {
            return decodePpm(file)
        }
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    private fun decodePpm(file: File): Bitmap? {
        return try {
            val bytes = file.readBytes()
            var i = 0
            fun nextTok(): String {
                while (i < bytes.size) {
                    val c = bytes[i].toInt().toChar()
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++
                    else if (c == '#') {
                        while (i < bytes.size && bytes[i] != '\n'.code.toByte()) i++
                    } else break
                }
                val start = i
                while (i < bytes.size) {
                    val c = bytes[i].toInt().toChar()
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '#') break
                    i++
                }
                return String(bytes, start, i - start, Charsets.US_ASCII)
            }
            val magic = nextTok()
            val w = nextTok().toInt()
            val h = nextTok().toInt()
            val maxv = nextTok().toInt().coerceAtLeast(1)
            val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(w * h)
            if (magic == "P3") {
                for (p in pixels.indices) {
                    val r = (nextTok().toInt() * 255 / maxv).coerceIn(0, 255)
                    val g = (nextTok().toInt() * 255 / maxv).coerceIn(0, 255)
                    val b = (nextTok().toInt() * 255 / maxv).coerceIn(0, 255)
                    pixels[p] = Color.argb(255, r, g, b)
                }
            } else if (magic == "P6") {
                while (i < bytes.size && (bytes[i] == ' '.code.toByte() || bytes[i] == '\n'.code.toByte() || bytes[i] == '\r'.code.toByte())) i++
                for (p in pixels.indices) {
                    val off = i + p * 3
                    if (off + 2 >= bytes.size) break
                    val r = (bytes[off].toInt() and 0xFF) * 255 / maxv
                    val g = (bytes[off + 1].toInt() and 0xFF) * 255 / maxv
                    val b = (bytes[off + 2].toInt() and 0xFF) * 255 / maxv
                    pixels[p] = Color.argb(255, r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
                }
            } else return null
            bm.setPixels(pixels, 0, w, 0, 0, w, h)
            bm
        } catch (_: Exception) {
            null
        }
    }

    private class PixelImageView(context: Context) : android.view.View(context) {
        var pixelated: Boolean = true
        private var bmp: Bitmap? = null
        private val checkerA = Paint().apply { color = Color.parseColor("#1E293B") }
        private val checkerB = Paint().apply { color = Color.parseColor("#334155") }
        private val imgPaint = Paint()

        fun setImageBitmap(b: Bitmap?) {
            bmp = b
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cell = 16
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val p = if (((x / cell) + (y / cell)) % 2 == 0) checkerA else checkerB
                    canvas.drawRect(x.toFloat(), y.toFloat(), (x + cell).toFloat(), (y + cell).toFloat(), p)
                    x += cell
                }
                y += cell
            }
            bmp?.let {
                imgPaint.isFilterBitmap = !pixelated
                canvas.drawBitmap(it, null, Rect(0, 0, width, height), imgPaint)
            }
        }
    }
}
