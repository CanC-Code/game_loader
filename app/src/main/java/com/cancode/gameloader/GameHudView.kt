package com.cancode.gameloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Native HUD + touch overlay. A regular View above the GLES3 SurfaceView:
 * predictable z-order, receives all gameplay touch, draws stick/buttons at
 * native refresh. Reports input state via [onInput] as JSON for the sim.
 */
class GameHudView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var onInput: ((String) -> Unit)? = null
    @Volatile var active: Boolean = false
        set(value) {
            field = value
            if (!value) {
                pressed.clear(); btnIds.clear()
                stickId = -1; aimId = -1
                stickX = 0f; stickY = 0f; aimX = 0f; aimY = 0f
            }
        }
    @Volatile var hudScore: Int = 0
    @Volatile var hudShield: Float = 1f
    @Volatile var hudHull: Float = 1f
    @Volatile var hudText: String = ""
    @Volatile var hudObjective: String = ""
    @Volatile var retX: Float = -1f
    @Volatile var retY: Float = -1f
    @Volatile var retLock: Boolean = false
    @Volatile var panelTitle: String = ""
    @Volatile var panelLines: String = ""

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.argb(160, 80, 200, 255)
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 110, 90, 230) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = 30f
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val btnFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 20, 24, 40) }

    private var stickId = -1; private var stickX = 0f; private var stickY = 0f
    private var aimId = -1; private var aimX = 0f; private var aimY = 0f
    private val pressed = mutableSetOf<String>()
    private val btnIds = mutableMapOf<Int, String>()

    private fun stickCx() = width * 0.20f
    private fun stickCy() = height * 0.84f
    private fun stickR() = min(width, height) * 0.16f
    private fun aimCx() = width * 0.855f
    private fun aimCy() = height * 0.885f
    private fun aimR() = min(width, height) * 0.115f

    private data class Btn(val name: String, val fx: Float, val fy: Float, val fr: Float, val color: Int)
    private val buttons = listOf(
        Btn("boost", 0.89f, 0.715f, 0.070f, Color.rgb(255, 170, 60)),
        Btn("brake", 0.735f, 0.79f, 0.070f, Color.rgb(90, 230, 190)),
        Btn("bomb", 0.89f, 0.79f, 0.070f, Color.rgb(255, 170, 60))
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active) return
        // native meters + status (fed via hud_state bridge action)
        val barW = width * 0.34f
        btnFill.color = Color.argb(120, 10, 14, 24)
        canvas.drawRect(16f, 92f, 16f + barW, 106f, btnFill)
        knob.color = Color.rgb(60, 200, 255)
        canvas.drawRect(16f, 92f, 16f + barW * hudShield.coerceIn(0f, 1f), 106f, knob)
        canvas.drawRect(16f, 112f, 16f + barW, 126f, btnFill)
        knob.color = Color.rgb(255, 170, 60)
        canvas.drawRect(16f, 112f, 16f + barW * hudHull.coerceIn(0f, 1f), 126f, knob)
        knob.color = Color.argb(200, 110, 90, 230)
        btnFill.color = Color.argb(70, 20, 24, 40)
        label.textAlign = Paint.Align.LEFT; label.textSize = 34f
        canvas.drawText(hudScore.toString(), 16f, 78f, label)
        label.textSize = 26f
        canvas.drawText(hudText, 16f, 158f, label)
        label.textAlign = Paint.Align.CENTER
        // objective pill + aim reticle (native-owned HUD)
        if (hudObjective.isNotEmpty()) {
            label.textAlign = Paint.Align.CENTER; label.textSize = 25f
            val maxTw = width * 0.92f - 36f
            val rawTw = label.measureText(hudObjective)
            if (rawTw > maxTw) label.textSize = 25f * maxTw / rawTw
            val tw = label.measureText(hudObjective)
            btnFill.color = Color.argb(150, 8, 12, 22)
            canvas.drawRoundRect(width/2f - tw/2f - 18f, height*0.155f, width/2f + tw/2f + 18f, height*0.155f + 44f, 18f, 18f, btnFill)
            label.color = Color.rgb(255, 190, 80)
            canvas.drawText(hudObjective, width/2f, height*0.155f + 32f, label)
            label.color = Color.WHITE
        }
        if (retX >= 0f && retY >= 0f) {
            val rx = retX * width; val ry = retY * height; val rr = min(width, height) * 0.045f
            ring.color = if (retLock) Color.rgb(255, 170, 60) else Color.rgb(60, 220, 255)
            ring.strokeWidth = 4f
            canvas.drawCircle(rx, ry, rr, ring)
            canvas.drawLine(rx - rr*1.7f, ry, rx - rr*0.5f, ry, ring)
            canvas.drawLine(rx + rr*0.5f, ry, rx + rr*1.7f, ry, ring)
            canvas.drawLine(rx, ry - rr*1.7f, rx, ry - rr*0.5f, ring)
            canvas.drawLine(rx, ry + rr*0.5f, rx, ry + rr*1.7f, ring)
            label.textAlign = Paint.Align.CENTER; label.textSize = 24f
            label.color = ring.color
            canvas.drawText(if (retLock) "LOCK" else "FREE", rx, ry + rr + 30f, label)
            label.color = Color.WHITE; ring.strokeWidth = 3f
        }
        // centre panel (shop / market / map / game over): native-owned,
        // fed via hud_state panelTitle + panel (newline-separated lines)
        if (panelTitle.isNotEmpty() || panelLines.isNotEmpty()) {
            val lines = if (panelLines.isEmpty()) emptyList() else panelLines.split("\n")
            val pw = width * 0.88f
            val ph = 64f + lines.size * 40f
            val px0 = (width - pw) / 2f; val py0 = height * 0.24f
            btnFill.color = Color.argb(205, 4, 12, 26)
            canvas.drawRoundRect(px0, py0, px0 + pw, py0 + ph, 18f, 18f, btnFill)
            ring.color = Color.argb(200, 255, 190, 80); ring.strokeWidth = 3f
            canvas.drawRoundRect(px0, py0, px0 + pw, py0 + ph, 18f, 18f, ring)
            label.textAlign = Paint.Align.CENTER; label.textSize = 30f
            label.color = Color.rgb(255, 190, 80)
            canvas.drawText(panelTitle, width / 2f, py0 + 42f, label)
            label.textAlign = Paint.Align.LEFT; label.textSize = 26f
            label.color = Color.rgb(223, 244, 255)
            lines.forEachIndexed { i, ln ->
                canvas.drawText(ln, px0 + 26f, py0 + 86f + i * 40f, label)
            }
            label.color = Color.WHITE
            btnFill.color = Color.argb(70, 20, 24, 40)
            ring.color = Color.argb(160, 80, 200, 255)
        }
        // flight stick
        canvas.drawCircle(stickCx(), stickCy(), stickR(), ring)
        canvas.drawCircle(stickCx() + stickX * stickR() * 0.55f,
            stickCy() + stickY * stickR() * 0.55f, stickR() * 0.42f, knob)
        // fire/aim stick
        canvas.drawCircle(aimCx(), aimCy(), aimR(), ring)
        canvas.drawCircle(aimCx() + aimX * aimR() * 0.5f,
            aimCy() + aimY * aimR() * 0.5f, aimR() * 0.45f, knob)
        label.textSize = aimR() * 0.34f
        canvas.drawText("FIRE", aimCx(), aimCy() + label.textSize * 0.35f, label)
        canvas.drawText("AIM", aimCx(), aimCy() + aimR() * 0.85f, label)
        for (b in buttons) {
            val cx = width * b.fx; val cy = height * b.fy; val r = min(width, height) * b.fr
            canvas.drawCircle(cx, cy, r, btnFill)
            ring.color = if (b.name in pressed) Color.WHITE else b.color
            canvas.drawCircle(cx, cy, r, ring)
            label.textSize = r * 0.36f
            canvas.drawText(b.name.uppercase(), cx, cy + label.textSize * 0.35f, label)
        }
        ring.color = Color.argb(160, 80, 200, 255)
    }

    private fun emit() {
        val json = "{\"stickX\":$stickX,\"stickY\":$stickY,\"aimX\":$aimX,\"aimY\":$aimY," +
            "\"fire\":${aimId >= 0 && hypot(aimX, aimY) > 0.28f},\"boost\":${"boost" in pressed}," +
            "\"brake\":${"brake" in pressed},\"bomb\":${"bomb" in pressed}}"
        onInput?.invoke(json)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!active) return false // menus/close stay tappable
        // Top chrome (Pad/Reload/Close, MAP/NATIVE/SAVE) must stay tappable
        // even in gameplay: never claim touches in the top quarter.
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            event.getY(event.actionIndex) < height * 0.25f) return false
        val action = event.actionMasked
        val idx = event.actionIndex
        val id = event.getPointerId(idx)
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(idx); val y = event.getY(idx)
                var handled = false
                for (b in buttons) {
                    val cx = width * b.fx; val cy = height * b.fy
                    val r = min(width, height) * b.fr * 1.5f
                    if (hypot(x - cx, y - cy) <= r) {
                        pressed.add(b.name); btnIds[id] = b.name; handled = true; break
                    }
                }
                if (!handled && y > height * 0.45f) {
                    if (x < width * 0.5f && stickId < 0) {
                        stickId = id; updateStick(x, y)
                    } else if (aimId < 0) {
                        aimId = id; updateAim(x, y)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    when (event.getPointerId(i)) {
                        stickId -> updateStick(event.getX(i), event.getY(i))
                        aimId -> updateAim(event.getX(i), event.getY(i))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                btnIds.remove(id)?.let { pressed.remove(it) }
                if (id == stickId) { stickId = -1; stickX = 0f; stickY = 0f }
                if (id == aimId) { aimId = -1; aimX = 0f; aimY = 0f }
                if (action == MotionEvent.ACTION_CANCEL) {
                    pressed.clear(); btnIds.clear()
                    stickId = -1; aimId = -1; stickX = 0f; stickY = 0f; aimX = 0f; aimY = 0f
                }
            }
        }
        emit(); invalidate()
        return true
    }

    private fun updateStick(x: Float, y: Float) {
        var dx = (x - stickCx()) / stickR(); var dy = (y - stickCy()) / stickR()
        var m = hypot(dx, dy); if (m > 1f) { dx /= m; dy /= m; m = 1f }
        val dz = 0.12f
        if (m < dz) { stickX = 0f; stickY = 0f }
        else { val s = (m - dz) / (1f - dz) / m; stickX = dx * s; stickY = dy * s }
    }
    private fun updateAim(x: Float, y: Float) {
        var dx = (x - aimCx()) / aimR(); var dy = (y - aimCy()) / aimR()
        var m = hypot(dx, dy); if (m > 1f) { dx /= m; dy /= m; m = 1f }
        val dz = 0.10f
        if (m < dz) { aimX = 0f; aimY = 0f }
        else { val s = (m - dz) / (1f - dz) / m; aimX = dx * s; aimY = dy * s }
    }
}
