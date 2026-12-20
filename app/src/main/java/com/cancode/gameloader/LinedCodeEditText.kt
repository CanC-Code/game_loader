package com.cancode.gameloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.util.TypedValue
import androidx.appcompat.widget.AppCompatEditText

class LinedCodeEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val gutterWidthPx = (42f * density).toInt()
    private val textPadStartPx = (10f * density).toInt()

    private val gutterBgPaint = Paint().apply {
        color = Color.parseColor("#121826")
        style = Paint.Style.FILL
    }
    private val dividerPaint = Paint().apply {
        color = Color.parseColor("#334155")
        strokeWidth = 1f * density
    }
    private val rulePaint = Paint().apply {
        color = Color.parseColor("#1e293b")
        strokeWidth = 1f * density
    }
    private val lineNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748b")
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = android.graphics.Typeface.MONOSPACE
        textAlign = Paint.Align.RIGHT
    }
    private val clipRect = Rect()

    var wrapLines: Boolean = true
        set(value) {
            field = value
            setHorizontallyScrolling(!value)
            invalidate()
        }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
        isCursorVisible = true
        setTextIsSelectable(false)
        setHorizontallyScrolling(false)
        setPadding(gutterWidthPx + textPadStartPx, paddingTop, paddingRight, paddingBottom)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sx = scrollX.toFloat()
        val sy = scrollY.toFloat()

        // 1. Draw full-height gutter background & vertical divider pinned to scrollX
        canvas.drawRect(sx, sy, sx + gutterWidthPx, sy + h, gutterBgPaint)
        canvas.drawLine(sx + gutterWidthPx, sy, sx + gutterWidthPx, sy + h, dividerPaint)

        // 2. Draw horizontal ruled lines & logical line numbers aligned to text layout
        val lay = layout
        if (lay != null) {
            val count = lay.lineCount
            val txt = text ?: ""
            var logicalLine = 1

            for (i in 0 until count) {
                val top = lay.getLineTop(i) + totalPaddingTop
                val bottom = lay.getLineBottom(i) + totalPaddingTop
                val baseline = lay.getLineBaseline(i) + totalPaddingTop

                // Horizontal rule matching sketch
                canvas.drawLine(sx, bottom.toFloat(), sx + w, bottom.toFloat(), rulePaint)

                // Draw logical line number on the first visual line of each paragraph
                val startIdx = lay.getLineStart(i)
                val isNewLogicalLine = (i == 0) || (startIdx > 0 && startIdx <= txt.length && txt[startIdx - 1] == '\n')
                if (isNewLogicalLine) {
                    canvas.drawText(
                        logicalLine.toString(),
                        sx + gutterWidthPx - 8f * density,
                        baseline.toFloat(),
                        lineNumPaint
                    )
                    logicalLine++
                }
            }

            // Fill remaining viewport with empty ruled lines like the sketch
            val step = lineHeight.coerceAtLeast(1)
            var y = (if (count > 0) lay.getLineBottom(count - 1) + totalPaddingTop else totalPaddingTop) + step
            val maxY = sy + h + step
            var extraLine = logicalLine
            while (y < maxY) {
                canvas.drawLine(sx, y.toFloat(), sx + w, y.toFloat(), rulePaint)
                canvas.drawText(
                    extraLine.toString(),
                    sx + gutterWidthPx - 8f * density,
                    (y - (step * 0.25f)),
                    lineNumPaint
                )
                extraLine++
                y += step
            }
        }

        // 3. Draw actual editable text, cursor & selection handles
        super.onDraw(canvas)
    }
}
