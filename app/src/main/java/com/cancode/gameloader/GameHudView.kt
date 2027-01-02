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
 * Native HUD + touch overlay (engine 5.34, generic cartridge host).
 * The engine knows NO game: meters, buttons, banner, reticle and stick
 * labels are all declared by the cartridge (hud_layout / hud_state).
 * Context is an opaque cartridge string; each declared button carries
 * its own show/hide context sets, so visibility rules live in the zip.
 * Legacy cartridges that send only pre-5.34 hud_state fields get a
 * synthesized declaration from the compat shim in MainActivity.
 */
// Panel line hit-test: lines start 48px below panel top, 40px each
// (mirrors onDraw). Returns 1-based line, or 0 outside the line area.
internal fun panelTapLine(offsetY: Float, lineCount: Int): Int {
    if (lineCount <= 0 || offsetY < 48f) return 0
    val line = ((offsetY - 48f) / 40f).toInt() + 1
    return if (line in 1..lineCount) line else 0
}

internal data class HudMeter(
    val label: String, val value: Float, val color: Int,
    val warnColor: Int = 0, val warnAbove: Float = 2f, val big: Boolean = false
)
internal data class HudBtn(
    val id: String, val label: String, val fx: Float, val fy: Float,
    val fr: Float, val color: Int,
    val show: Set<String> = emptySet(), val hide: Set<String> = emptySet(),
    val hideOnPanel: Boolean = false
)
// Generic visibility: opaque context string, cartridge-declared sets.
internal fun hudBtnVisible(b: HudBtn, context: String, panelOpen: Boolean): Boolean =
    (b.show.isEmpty() || context in b.show) && context !in b.hide &&
        !(panelOpen && b.hideOnPanel)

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
                meters = emptyList(); buttons = emptyList()
                headline = ""; hudText = ""; banner = ""
                retX = -1f; retY = -1f; retLabel = ""
                panelTitle = ""; panelLines = ""; hudContext = ""
            }
        }
    @Volatile var headline: String = ""
    @Volatile var meters: List<HudMeter> = emptyList()
    @Volatile var buttons: List<HudBtn> = emptyList()
    @Volatile var hudText: String = ""
    @Volatile var banner: String = ""
    @Volatile var bannerColor: Int = Color.rgb(255, 190, 80)
    @Volatile var retX: Float = -1f
    @Volatile var retY: Float = -1f
    @Volatile var retScale: Float = 1f
    @Volatile var retLabel: String = ""
    @Volatile var retColor: Int = Color.rgb(60, 220, 255)
    @Volatile var panelTitle: String = ""
    @Volatile var panelLines: String = ""
    @Volatile var hudContext: String = "" // opaque cartridge context
    @Volatile var stickLabel: String = ""
    @Volatile var aimLabel: String = ""
    @Volatile var aimSubLabel: String = ""
    @Volatile var aimFireThreshold: Float = 0.28f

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

    private fun visibleButtons(): List<HudBtn> =
        buttons.filter { hudBtnVisible(it, hudContext, panelLines.isNotEmpty()) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active) return
        // cartridge-declared meters (big = tall bar, else slim + label)
        val barW = width * 0.34f
        var meterY = 92f
        for (m in meters) {
            val hgt = if (m.big) 14f else 10f
            val col = if (m.warnColor != 0 && m.value > m.warnAbove) m.warnColor else m.color
            btnFill.color = Color.argb(120, 10, 14, 24)
            canvas.drawRect(16f, meterY, 16f + barW, meterY + hgt, btnFill)
            knob.color = col
            canvas.drawRect(16f, meterY, 16f + barW * m.value.coerceIn(0f, 1f), meterY + hgt, knob)
            if (m.label.isNotEmpty()) {
                label.textAlign = Paint.Align.LEFT; label.textSize = 20f
                label.color = col
                canvas.drawText(m.label, 24f + barW, meterY + hgt, label)
                label.color = Color.WHITE
            }
            meterY += hgt + (if (m.big) 6f else 6f)
        }
        if (meters.isEmpty()) meterY = 132f
        knob.color = Color.argb(200, 110, 90, 230)
        btnFill.color = Color.argb(70, 20, 24, 40)
        label.textAlign = Paint.Align.LEFT; label.textSize = 34f
        if (headline.isNotEmpty()) canvas.drawText(headline, 16f, 78f, label)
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
        // banner pill + aim reticle (native-owned HUD)
        if (banner.isNotEmpty()) {
            label.textAlign = Paint.Align.CENTER; label.textSize = 25f
            val maxTw = width * 0.92f - 36f
            val rawTw = label.measureText(banner)
            // Font floor (engine 5.17): unbounded shrink put the longest
            // banners (~110 chars) near 9.5px at 720w, unreadable.
            // Floor at 15f and ellipsize the tail instead; cartridges
            // put core data first so truncation drops optional tags.
            var bannerText = banner
            if (rawTw > maxTw) label.textSize = maxOf(15f, 25f * maxTw / rawTw)
            if (label.measureText(bannerText) > maxTw) {
                while (bannerText.length > 4 &&
                    label.measureText(bannerText + "\u2026") > maxTw)
                    bannerText = bannerText.dropLast(1)
                bannerText += "\u2026"
            }
            val tw = label.measureText(bannerText)
            btnFill.color = Color.argb(150, 8, 12, 22)
            pillTop = maxOf(height*0.155f, meterY + 58f) // 5.29 stack below meters+hudText
            canvas.drawRoundRect(width/2f - tw/2f - 18f, pillTop, width/2f + tw/2f + 18f, pillTop + 44f, 18f, 18f, btnFill)
            label.color = bannerColor
            canvas.drawText(bannerText, width/2f, pillTop + 32f, label)
            label.color = Color.WHITE
        }
        if (retX >= 0f && retY >= 0f) {
            val rx = retX * width; val ry = retY * height; val rr = min(width, height) * 0.045f * retScale.coerceIn(0.4f, 1.5f) // 5.33 distance-scaled
            ring.color = retColor
            ring.strokeWidth = 4f
            canvas.drawCircle(rx, ry, rr, ring)
            canvas.drawLine(rx - rr*1.7f, ry, rx - rr*0.5f, ry, ring)
            canvas.drawLine(rx + rr*0.5f, ry, rx + rr*1.7f, ry, ring)
            canvas.drawLine(rx, ry - rr*1.7f, rx, ry - rr*0.5f, ring)
            canvas.drawLine(rx, ry + rr*0.5f, rx, ry + rr*1.7f, ring)
            label.textAlign = Paint.Align.CENTER; label.textSize = 24f
            label.color = ring.color
            if (retLabel.isNotEmpty()) canvas.drawText(retLabel, rx, ry + rr + 30f * retScale.coerceIn(0.4f, 1.5f), label)
            label.color = Color.WHITE; ring.strokeWidth = 3f
        }
        // centre panel: native-owned, cartridge text,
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
            // banner pill: shrink to fit, 15f floor, ellipsize tail;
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
        // left stick
        canvas.drawCircle(stickCx(), stickCy(), stickR(), ring)
        canvas.drawCircle(stickCx() + stickX * stickR() * 0.55f,
            stickCy() + stickY * stickR() * 0.55f, stickR() * 0.42f, knob)
        // right stick
        canvas.drawCircle(aimCx(), aimCy(), aimR(), ring)
        canvas.drawCircle(aimCx() + aimX * aimR() * 0.5f,
            aimCy() + aimY * aimR() * 0.5f, aimR() * 0.45f, knob)
        label.textSize = aimR() * 0.34f
        if (aimLabel.isNotEmpty()) canvas.drawText(aimLabel, aimCx(), aimCy() + label.textSize * 0.35f, label)
        if (aimSubLabel.isNotEmpty()) canvas.drawText(aimSubLabel, aimCx(), aimCy() + aimR() * 0.85f, label)
        if (stickLabel.isNotEmpty()) { label.textSize = stickR() * 0.26f
            canvas.drawText(stickLabel, stickCx(), stickCy() + stickR() * 0.85f, label) }
        for (b in visibleButtons()) {
            val cx = width * b.fx; val cy = height * b.fy; val r = min(width, height) * b.fr
            canvas.drawCircle(cx, cy, r, btnFill)
            ring.color = if (b.id in pressed) Color.WHITE else b.color
            canvas.drawCircle(cx, cy, r, ring)
            label.textSize = r * if (b.label.length > 3) 0.30f else 0.36f
            canvas.drawText(b.label, cx, cy + label.textSize * 0.35f, label)
        }
        ring.color = Color.argb(160, 80, 200, 255)
    }

    private fun emit() {
        // Generic input JSON: sticks + declared button ids (top-level for
        // cartridge convenience and under "buttons"). Ids are sanitized
        // [A-Za-z0-9_] at declaration time in MainActivity.
        val sb = StringBuilder()
        sb.append("{\"stickX\":").append(stickX).append(",\"stickY\":").append(stickY)
        sb.append(",\"aimX\":").append(aimX).append(",\"aimY\":").append(aimY)
        sb.append(",\"fire\":").append(aimId >= 0 && hypot(aimX, aimY) > aimFireThreshold)
        for (b in buttons) sb.append(",\"").append(b.id).append("\":").append(b.id in pressed)
        sb.append(",\"buttons\":{")
        buttons.forEachIndexed { i, b ->
            if (i > 0) sb.append(",")
            sb.append("\"").append(b.id).append("\":").append(b.id in pressed)
        }
        sb.append("},\"panelTap\":").append(pendingPanelTap)
        sb.append(",\"panelFrac\":").append(pendingPanelFrac).append("}")
        pendingPanelTap = 0; pendingPanelFrac = 0f // one emit per tap
        onInput?.invoke(sb.toString())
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
                // Centre panel line tap: report 1-based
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
                        pressed.add(b.id); btnIds[id] = b.id; handled = true; break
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
