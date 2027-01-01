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
// Panel line hit-test: lines start 48px below panel top, 40px each
// (mirrors onDraw). Returns 1-based line, or 0 outside the line area.
internal fun panelTapLine(offsetY: Float, lineCount: Int): Int {
    if (lineCount <= 0 || offsetY < 48f) return 0
    val line = ((offsetY - 48f) / 40f).toInt() + 1
    return if (line in 1..lineCount) line else 0
}

internal data class HudBtn(val name: String, val fx: Float, val fy: Float, val fr: Float, val color: Int)
// EMP/CAM/WING (v100), PAUSE (v102) and ROLL/DODGE (v103, Q/E/Shift)
// were keyboard-only in the cartridge, so touch players could never
// reach them; they ride the same emit JSON (edge-triggered booleans
// the cartridge latches, roll held). PAUSE sits above CAM in the
// right column; ROLL/DODGE sit above the flight stick on the left.
// LOAD/FLEET/BENCH (v108, X/B/T) were the last keyboard-only actions;
// they stack down the left edge and hide while a centre panel (shop/
// map) is open so they never cover panel lines or steal panel taps.
internal val HUD_BUTTONS = listOf(
    HudBtn("pause", 0.89f, 0.565f, 0.048f, Color.rgb(255, 190, 110)),
    HudBtn("cam", 0.89f, 0.64f, 0.048f, Color.rgb(170, 140, 255)),
    HudBtn("wing", 0.735f, 0.64f, 0.048f, Color.rgb(255, 140, 190)),
    HudBtn("emp", 0.735f, 0.715f, 0.048f, Color.rgb(0, 229, 255)),
    HudBtn("boost", 0.89f, 0.715f, 0.060f, Color.rgb(255, 170, 60)),
    HudBtn("brake", 0.735f, 0.79f, 0.060f, Color.rgb(90, 230, 190)),
    HudBtn("bomb", 0.89f, 0.79f, 0.060f, Color.rgb(255, 170, 60)),
    HudBtn("rollL", 0.11f, 0.645f, 0.048f, Color.rgb(105, 240, 174)),
    HudBtn("rollR", 0.29f, 0.645f, 0.048f, Color.rgb(105, 240, 174)),
    HudBtn("dodge", 0.20f, 0.56f, 0.048f, Color.rgb(255, 64, 129)),
    HudBtn("stress", 0.11f, 0.30f, 0.048f, Color.rgb(255, 64, 129)),
    HudBtn("fleet", 0.11f, 0.385f, 0.048f, Color.rgb(120, 170, 255)),
    HudBtn("bench", 0.11f, 0.47f, 0.048f, Color.rgb(170, 120, 255))
)
internal val LOAD_BUTTONS = setOf("stress", "fleet", "bench")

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
    // Resource meters (hud_state boost/heat/emp/charge, 0..1); -1 = not sent, hidden.
    @Volatile var hudBoost: Float = -1f
    @Volatile var hudHeat: Float = -1f
    @Volatile var hudEmp: Float = -1f
    // Charge-shot meter (hud_state charge, engine 5.16): dedicated key so
    // cartridges need not append a charge tag to the objective pill text
    // (which auto-shrinks to fit, shrinking all objective text with it).
    @Volatile var hudCharge: Float = -1f
    // Task progress (hud_state progress 0..1 + progressLabel); -1 hidden.
    @Volatile var hudProgress: Float = -1f
    @Volatile var hudProgressLabel: String = "TASK"
    @Volatile var hudText: String = ""
    @Volatile var hudObjective: String = ""
    @Volatile var retX: Float = -1f
    @Volatile var retY: Float = -1f
    @Volatile var retLock: Boolean = false
    @Volatile var panelTitle: String = ""
    @Volatile var panelLines: String = ""
    @Volatile var hudContext: String = "" // 5.29 cartridge phase for context buttons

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
    @Volatile private var pillTop = 0f
    private var pendingPanelTap = 0; private var pendingPanelFrac = 0f
    private val btnIds = mutableMapOf<Int, String>()

    private fun stickCx() = width * 0.20f
    private fun stickCy() = height * 0.84f
    private fun stickR() = min(width, height) * 0.13f
    private fun aimCx() = width * 0.855f
    private fun aimCy() = height * 0.885f
    private fun aimR() = min(width, height) * 0.10f

    private val buttons = HUD_BUTTONS
    private fun visibleButtons(): List<HudBtn> {
        // 5.29 context declutter: LOAD/FLEET/BENCH only where they act
        // (space/approach); combat buttons hidden landed. Unknown/empty
        // context (older cartridges) keeps every button.
        var vis = buttons.filter { it.name !in setOf("wing","fleet","bench") } // 5.30 assistance fleet dormant
        if (panelLines.isNotEmpty()) vis = vis.filter { it.name !in LOAD_BUTTONS }
        when (hudContext) {
            "descent" -> vis = vis.filter { it.name !in LOAD_BUTTONS }
            "landed" -> vis = vis.filter { it.name !in LOAD_BUTTONS &&
                it.name !in setOf("wing","dodge","rollL","rollR","bomb","emp") }
        }
        return vis
    }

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
        // boost / heat / EMP resource meters under shield+hull
        var meterY = 132f
        fun meter(frac: Float, rgb: Int, name: String) {
            if (frac < 0f) return
            btnFill.color = Color.argb(120, 10, 14, 24)
            canvas.drawRect(16f, meterY, 16f + barW, meterY + 10f, btnFill)
            knob.color = rgb
            canvas.drawRect(16f, meterY, 16f + barW * frac.coerceIn(0f, 1f), meterY + 10f, knob)
            label.textAlign = Paint.Align.LEFT; label.textSize = 20f
            label.color = rgb
            canvas.drawText(name, 24f + barW, meterY + 10f, label)
            label.color = Color.WHITE
            meterY += 16f
        }
        meter(hudBoost, Color.rgb(80, 230, 255), "BOOST")
        meter(hudHeat, if (hudHeat > 0.7f) Color.rgb(255, 60, 60) else Color.rgb(255, 110, 170), "HEAT")
        meter(hudEmp, Color.rgb(255, 200, 80), "EMP")
        meter(hudCharge, Color.rgb(255, 213, 79), "CHG")
        meter(hudProgress, Color.rgb(120, 255, 140), hudProgressLabel.ifEmpty { "TASK" })
        knob.color = Color.argb(200, 110, 90, 230)
        btnFill.color = Color.argb(70, 20, 24, 40)
        label.textAlign = Paint.Align.LEFT; label.textSize = 34f
        canvas.drawText(hudScore.toString(), 16f, 78f, label)
        label.textSize = 26f
        // 5.29 fit hudText (was unclipped 26f, ran off right edge)
        var hudLine = hudText
        val hudMax = width - 32f
        if (label.measureText(hudLine) > hudMax) {
            label.textSize = maxOf(15f, 26f * hudMax / label.measureText(hudLine))
            while (hudLine.length > 4 && label.measureText(hudLine + "\u2026") > hudMax)
                hudLine = hudLine.dropLast(1)
            if (hudLine != hudText) hudLine += "\u2026"
        }
        canvas.drawText(hudLine, 16f, meterY + 26f, label)
        label.textAlign = Paint.Align.CENTER
        // objective pill + aim reticle (native-owned HUD)
        if (hudObjective.isNotEmpty()) {
            label.textAlign = Paint.Align.CENTER; label.textSize = 25f
            val maxTw = width * 0.92f - 36f
            val rawTw = label.measureText(hudObjective)
            // Font floor (engine 5.17): unbounded shrink put the longest
            // objectives (~110 chars) near 9.5px at 720w, unreadable.
            // Floor at 15f and ellipsize the tail instead; cartridges
            // put core data first so truncation drops optional tags.
            var objective = hudObjective
            if (rawTw > maxTw) label.textSize = maxOf(15f, 25f * maxTw / rawTw)
            if (label.measureText(objective) > maxTw) {
                while (objective.length > 4 &&
                    label.measureText(objective + "\u2026") > maxTw)
                    objective = objective.dropLast(1)
                objective += "\u2026"
            }
            val tw = label.measureText(objective)
            btnFill.color = Color.argb(150, 8, 12, 22)
            pillTop = maxOf(height*0.155f, meterY + 58f) // 5.29 stack below meters+hudText
            canvas.drawRoundRect(width/2f - tw/2f - 18f, pillTop, width/2f + tw/2f + 18f, pillTop + 44f, 18f, 18f, btnFill)
            label.color = Color.rgb(255, 190, 80)
            canvas.drawText(objective, width/2f, pillTop + 32f, label)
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
            val px0 = (width - pw) / 2f; val py0 = maxOf(height * 0.24f, pillTop + 60f) // 5.29
            btnFill.color = Color.argb(205, 4, 12, 26)
            canvas.drawRoundRect(px0, py0, px0 + pw, py0 + ph, 18f, 18f, btnFill)
            ring.color = Color.argb(200, 255, 190, 80); ring.strokeWidth = 3f
            canvas.drawRoundRect(px0, py0, px0 + pw, py0 + ph, 18f, 18f, ring)
            // Panel text fit (engine 5.18): fixed 30f/26f with no shrink
            // overflowed the 88%-width panel on long market/chapter/map
            // lines (~55-70 chars vs ~40 that fit at 720w), clipping the
            // buy price / chapter tail off-panel. Same contract as the
            // objective pill: shrink to fit, 15f floor, ellipsize tail;
            // cartridges put core data first in each line.
            fun fitText(text: String, baseSize: Float, maxW: Float): String {
                label.textSize = baseSize
                val rawW = label.measureText(text)
                if (rawW > maxW) label.textSize = maxOf(15f, baseSize * maxW / rawW)
                var out = text
                if (label.measureText(out) > maxW) {
                    while (out.length > 4 &&
                        label.measureText(out + "\u2026") > maxW)
                        out = out.dropLast(1)
                    out += "\u2026"
                }
                return out
            }
            label.textAlign = Paint.Align.CENTER
            label.color = Color.rgb(255, 190, 80)
            canvas.drawText(fitText(panelTitle, 30f, pw - 52f), width / 2f, py0 + 42f, label)
            label.textAlign = Paint.Align.LEFT
            label.color = Color.rgb(223, 244, 255)
            lines.forEachIndexed { i, ln ->
                canvas.drawText(fitText(ln, 26f, pw - 52f), px0 + 26f, py0 + 86f + i * 40f, label)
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
        for (b in visibleButtons()) {
            val cx = width * b.fx; val cy = height * b.fy; val r = min(width, height) * b.fr
            canvas.drawCircle(cx, cy, r, btnFill)
            ring.color = if (b.name in pressed) Color.WHITE else b.color
            canvas.drawCircle(cx, cy, r, ring)
            label.textSize = r * if (b.name.length > 3) 0.30f else 0.36f
            val btnLabel = when (b.name) {
                "rollL" -> "<ROLL"; "rollR" -> "ROLL>"; "stress" -> "LOAD"; else -> b.name.uppercase()
            }
            canvas.drawText(btnLabel, cx, cy + label.textSize * 0.35f, label)
        }
        ring.color = Color.argb(160, 80, 200, 255)
    }

    private fun emit() {
        val json = "{\"stickX\":$stickX,\"stickY\":$stickY,\"aimX\":$aimX,\"aimY\":$aimY," +
            "\"fire\":${aimId >= 0 && hypot(aimX, aimY) > 0.28f},\"boost\":${"boost" in pressed}," +
            "\"brake\":${"brake" in pressed},\"bomb\":${"bomb" in pressed}," +
            "\"emp\":${"emp" in pressed},\"cam\":${"cam" in pressed},\"wing\":${"wing" in pressed}," +
            "\"pause\":${"pause" in pressed},\"rollL\":${"rollL" in pressed}," +
            "\"rollR\":${"rollR" in pressed},\"dodge\":${"dodge" in pressed}," +
            "\"stress\":${"stress" in pressed},\"fleet\":${"fleet" in pressed}," +
            "\"bench\":${"bench" in pressed}," +
            "\"panelTap\":$pendingPanelTap,\"panelFrac\":$pendingPanelFrac}"
        pendingPanelTap = 0; pendingPanelFrac = 0f // one emit per tap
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
                // Centre panel (shop/market/map) line tap: report 1-based
                // line + x fraction once; cartridge decides what it means.
                if (panelLines.isNotEmpty()) {
                    val pw = width * 0.88f; val px0 = (width - pw) / 2f
                    val py0 = maxOf(height * 0.24f, pillTop + 60f) // 5.29 sync with draw
                    val lineCount = panelLines.split("\n").size
                    if (x >= px0 && x <= px0 + pw) {
                        val line = panelTapLine(y - py0, lineCount)
                        if (line > 0) {
                            pendingPanelTap = line
                            pendingPanelFrac = ((x - px0) / pw).coerceIn(0f, 1f)
                            handled = true
                        }
                    }
                }
                for (b in visibleButtons()) {
                    val cx = width * b.fx; val cy = height * b.fy
                    val r = min(width, height) * b.fr * 1.7f // 5.29 smaller visual, same touch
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
