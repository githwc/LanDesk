package com.landesk.client.ui

import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.landesk.client.input.GamepadController
import com.landesk.client.protocol.PacketCodec
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Translucent Handheld Xbox 360 Virtual Gamepad Overlay (屏幕虚拟手柄 — 手机变掌机):
 * - Full multi-touch simultaneous support (L-Stick + R-Stick + D-Pad + A/B/X/Y + LB/LT/RB/RT + Back/Guide/Start)
 * - Outputs exact 16-byte INPUT_GAMEPAD packets mapped straight to PC ViGEmBus real Xbox 360 Controller
 * - Touches outside control regions pass straight through to the underlying remote desktop!
 * - Adjustable transparency (0.25f .. 0.95f) + crisp press glow + tactile haptic feedback
 * - Guaranteed releaseAll() on hide / pause so no stick or button ever stays stuck!
 */
class VirtualGamepadOverlayView(
    context: Context,
    private val onSendGamepadPayload: (ByteArray) -> Unit
) : View(context) {

    private data class ButtonZone(
        val id: String,
        val label: String,
        val bitIndex: Int,      // -1 for analog trigger LT/RT
        val isLeftTrigger: Boolean = false,
        val isRightTrigger: Boolean = false,
        val accentColor: Int = Color.parseColor("#38BDF8"),
        var cx: Float = 0f,
        var cy: Float = 0f,
        var radius: Float = 0f,
        var isPill: Boolean = false,
        var halfW: Float = 0f,
        var halfH: Float = 0f
    )

    var overlayAlpha: Float = 0.65f
        set(value) {
            field = value.coerceIn(0.25f, 0.95f)
            invalidate()
        }

    private val zones = mutableListOf<ButtonZone>()

    // Dual analog joystick geometry & live state
    private var lStickCx = 0f; private var lStickCy = 0f; private var stickRadius = 0f; private var knobRadius = 0f
    private var rStickCx = 0f; private var rStickCy = 0f
    private var lStickPointerId = MotionEvent.INVALID_POINTER_ID
    private var rStickPointerId = MotionEvent.INVALID_POINTER_ID
    private var lNormX = 0f; private var lNormY = 0f
    private var rNormX = 0f; private var rNormY = 0f

    // Multi-touch pointer -> active button zone mapping
    private val pointerToZone = mutableMapOf<Int, ButtonZone>()
    private val pressedZoneIds = mutableSetOf<String>()

    private var lastMask = 0
    private var lastL2 = 0
    private var lastR2 = 0
    private var lastLx: Short = 0
    private var lastLy: Short = 0
    private var lastRx: Short = 0
    private var lastRy: Short = 0

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    init {
        isClickable = false
        isFocusable = false
        buildZones()
    }

    private fun buildZones() {
        zones.clear()
        // Face Buttons (Xbox colored layout)
        zones.add(ButtonZone("A", "A", GamepadController.BIT_A, accentColor = Color.parseColor("#22C55E")))
        zones.add(ButtonZone("B", "B", GamepadController.BIT_B, accentColor = Color.parseColor("#EF4444")))
        zones.add(ButtonZone("X", "X", GamepadController.BIT_X, accentColor = Color.parseColor("#3B82F6")))
        zones.add(ButtonZone("Y", "Y", GamepadController.BIT_Y, accentColor = Color.parseColor("#F59E0B")))

        // D-Pad 4 directions
        zones.add(ButtonZone("DU", "▲", GamepadController.BIT_DPAD_UP))
        zones.add(ButtonZone("DD", "▼", GamepadController.BIT_DPAD_DOWN))
        zones.add(ButtonZone("DL", "◀", GamepadController.BIT_DPAD_LEFT))
        zones.add(ButtonZone("DR", "▶", GamepadController.BIT_DPAD_RIGHT))

        // Shoulder & Analog Trigger Pills
        zones.add(ButtonZone("LT", "LT", -1, isLeftTrigger = true, isPill = true, accentColor = Color.parseColor("#38BDF8")))
        zones.add(ButtonZone("LB", "LB", GamepadController.BIT_LB, isPill = true, accentColor = Color.parseColor("#60A5FA")))
        zones.add(ButtonZone("RT", "RT", -1, isRightTrigger = true, isPill = true, accentColor = Color.parseColor("#38BDF8")))
        zones.add(ButtonZone("RB", "RB", GamepadController.BIT_RB, isPill = true, accentColor = Color.parseColor("#60A5FA")))

        // Center Menu Pills
        zones.add(ButtonZone("BACK", "VIEW", GamepadController.BIT_BACK, isPill = true, accentColor = Color.parseColor("#94A3B8")))
        zones.add(ButtonZone("GUIDE", "XBOX", GamepadController.BIT_GUIDE, isPill = true, accentColor = Color.parseColor("#22C55E")))
        zones.add(ButtonZone("START", "MENU", GamepadController.BIT_START, isPill = true, accentColor = Color.parseColor("#94A3B8")))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val d = resources.displayMetrics.density
        val minDim = minOf(w, h).toFloat()
        val rightRailSafe = 74f * d
        val leftSafe = 18f * d
        val bottomSafe = 22f * d
        val topSafe = 18f * d

        stickRadius = (minDim * 0.145f).coerceIn(44f * d, 68f * d)
        knobRadius = stickRadius * 0.44f

        // Bottom-left: L-Stick; Upper-left: D-Pad
        lStickCx = leftSafe + stickRadius + 14f * d
        lStickCy = h - bottomSafe - stickRadius - 8f * d

        val dpadCx = lStickCx + stickRadius * 1.15f
        val dpadCy = (lStickCy - stickRadius * 1.55f).coerceAtLeast(topSafe + 72f * d)
        val dpadR = (minDim * 0.056f).coerceIn(19f * d, 27f * d)
        val dpadSpread = dpadR * 1.65f

        // Right side: A/B/X/Y diamond + R-Stick slightly inward/below
        val faceR = (minDim * 0.068f).coerceIn(22f * d, 31f * d)
        val faceSpread = faceR * 1.72f
        val faceCx = w - rightRailSafe - faceSpread - faceR - 8f * d
        val faceCy = h - bottomSafe - stickRadius * 1.45f

        rStickCx = (faceCx - faceSpread - stickRadius * 0.85f).coerceAtLeast(w * 0.54f)
        rStickCy = h - bottomSafe - stickRadius - 6f * d

        val pillW = (34f * d).coerceAtMost(w * 0.065f)
        val pillH = 17f * d

        fun setCircle(id: String, cx: Float, cy: Float, r: Float) {
            zones.firstOrNull { it.id == id }?.apply { this.cx = cx; this.cy = cy; this.radius = r }
        }
        fun setPill(id: String, cx: Float, cy: Float, hw: Float, hh: Float) {
            zones.firstOrNull { it.id == id }?.apply { this.cx = cx; this.cy = cy; this.halfW = hw; this.halfH = hh }
        }

        // Face diamond
        setCircle("A", faceCx, faceCy + faceSpread, faceR)
        setCircle("B", faceCx + faceSpread, faceCy, faceR)
        setCircle("X", faceCx - faceSpread, faceCy, faceR)
        setCircle("Y", faceCx, faceCy - faceSpread, faceR)

        // D-Pad
        setCircle("DU", dpadCx, dpadCy - dpadSpread, dpadR)
        setCircle("DD", dpadCx, dpadCy + dpadSpread, dpadR)
        setCircle("DL", dpadCx - dpadSpread, dpadCy, dpadR)
        setCircle("DR", dpadCx + dpadSpread, dpadCy, dpadR)

        // Shoulders
        setPill("LT", leftSafe + pillW + 10f * d, topSafe + pillH + 6f * d, pillW, pillH)
        setPill("LB", leftSafe + pillW * 3.35f + 12f * d, topSafe + pillH + 6f * d, pillW, pillH)
        setPill("RT", w - rightRailSafe - pillW - 10f * d, topSafe + pillH + 6f * d, pillW, pillH)
        setPill("RB", w - rightRailSafe - pillW * 3.35f - 12f * d, topSafe + pillH + 6f * d, pillW, pillH)

        // Center Back / Xbox / Start pills at bottom center
        val midX = (w - rightRailSafe) * 0.50f
        val menuY = h - bottomSafe - 16f * d
        val menuHw = 25f * d
        val menuHh = 13f * d
        setPill("BACK", midX - menuHw * 2.5f, menuY, menuHw, menuHh)
        setPill("GUIDE", midX, menuY, menuHw, menuHh)
        setPill("START", midX + menuHw * 2.5f, menuY, menuHw, menuHh)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return
        val d = resources.displayMetrics.density
        val baseA = (overlayAlpha * 255f).roundToInt().coerceIn(50, 245)

        // Draw L-Stick & R-Stick
        drawJoystick(canvas, lStickCx, lStickCy, lNormX, lNormY, lStickPointerId != MotionEvent.INVALID_POINTER_ID, "L", baseA, d)
        drawJoystick(canvas, rStickCx, rStickCy, rNormX, rNormY, rStickPointerId != MotionEvent.INVALID_POINTER_ID, "R", baseA, d)

        // Draw all button & trigger zones
        for (z in zones) {
            val active = pressedZoneIds.contains(z.id)
            if (z.isPill) {
                val rect = RectF(z.cx - z.halfW, z.cy - z.halfH, z.cx + z.halfW, z.cy + z.halfH)
                fillPaint.color = if (active) withAlpha(z.accentColor, (baseA * 0.88f).roundToInt())
                else Color.argb((baseA * 0.45f).roundToInt(), 18, 22, 32)
                canvas.drawRoundRect(rect, z.halfH, z.halfH, fillPaint)

                strokePaint.strokeWidth = 1.5f * d
                strokePaint.color = if (active) Color.argb(baseA, 255, 255, 255)
                else withAlpha(z.accentColor, (baseA * 0.75f).roundToInt())
                canvas.drawRoundRect(rect, z.halfH, z.halfH, strokePaint)

                textPaint.textSize = 11.5f * d
                textPaint.color = Color.argb((baseA + 30).coerceAtMost(255), 255, 255, 255)
                val fm = textPaint.fontMetrics
                canvas.drawText(z.label, z.cx, z.cy - (fm.ascent + fm.descent) / 2f, textPaint)
            } else {
                fillPaint.color = if (active) withAlpha(z.accentColor, (baseA * 0.90f).roundToInt())
                else Color.argb((baseA * 0.48f).roundToInt(), 18, 22, 32)
                canvas.drawCircle(z.cx, z.cy, z.radius, fillPaint)

                strokePaint.strokeWidth = (if (active) 2.2f else 1.5f) * d
                strokePaint.color = if (active) Color.argb(255, 255, 255, 255)
                else withAlpha(z.accentColor, (baseA * 0.85f).roundToInt())
                canvas.drawCircle(z.cx, z.cy, z.radius, strokePaint)

                textPaint.textSize = (if (z.id.startsWith("D")) 12f else 14.5f) * d
                textPaint.color = if (active) Color.WHITE else withAlpha(z.accentColor, (baseA + 40).coerceAtMost(255))
                val fm = textPaint.fontMetrics
                canvas.drawText(z.label, z.cx, z.cy - (fm.ascent + fm.descent) / 2f, textPaint)
            }
        }
    }

    private fun drawJoystick(
        canvas: Canvas, cx: Float, cy: Float, nx: Float, ny: Float,
        active: Boolean, tag: String, baseA: Int, d: Float
    ) {
        // Outer translucent ring
        fillPaint.color = Color.argb((baseA * 0.36f).roundToInt(), 16, 20, 30)
        canvas.drawCircle(cx, cy, stickRadius, fillPaint)

        strokePaint.strokeWidth = 1.6f * d
        strokePaint.color = if (active) Color.argb(baseA, 56, 189, 248)
        else Color.argb((baseA * 0.65f).roundToInt(), 148, 163, 184)
        canvas.drawCircle(cx, cy, stickRadius, strokePaint)

        // Inner thumb knob
        val maxTravel = stickRadius - knobRadius * 0.65f
        val kx = cx + nx * maxTravel
        val ky = cy + ny * maxTravel
        fillPaint.color = if (active) Color.argb((baseA * 0.92f).roundToInt(), 47, 124, 246)
        else Color.argb((baseA * 0.72f).roundToInt(), 58, 66, 84)
        canvas.drawCircle(kx, ky, knobRadius, fillPaint)

        strokePaint.strokeWidth = 1.5f * d
        strokePaint.color = Color.argb(baseA, 226, 232, 240)
        canvas.drawCircle(kx, ky, knobRadius, strokePaint)

        textPaint.textSize = 12f * d
        textPaint.color = Color.argb((baseA + 30).coerceAtMost(255), 255, 255, 255)
        val fm = textPaint.fontMetrics
        canvas.drawText(tag, kx, ky - (fm.ascent + fm.descent) / 2f, textPaint)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != VISIBLE) return false
        val action = ev.actionMasked
        val idx = ev.actionIndex
        val pid = ev.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                if (claimPointer(pid, x, y)) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    emitStateIfChanged(force = false)
                    invalidate()
                    return true
                }
                // Let untouched areas pass right through to desktop touch/trackpad!
                return pointerToZone.isNotEmpty() ||
                    lStickPointerId != MotionEvent.INVALID_POINTER_ID ||
                    rStickPointerId != MotionEvent.INVALID_POINTER_ID
            }

            MotionEvent.ACTION_MOVE -> {
                var handled = false
                for (i in 0 until ev.pointerCount) {
                    val p = ev.getPointerId(i)
                    val x = ev.getX(i)
                    val y = ev.getY(i)
                    if (p == lStickPointerId) {
                        updateStick(isLeft = true, x, y)
                        handled = true
                    } else if (p == rStickPointerId) {
                        updateStick(isLeft = false, x, y)
                        handled = true
                    } else if (pointerToZone.containsKey(p)) {
                        // Allow smooth D-pad / ABXY thumb slide between adjacent buttons!
                        val newZone = hitTestButton(x, y)
                        if (newZone != null && newZone !== pointerToZone[p]) {
                            pointerToZone[p] = newZone
                            rebuildPressedSet()
                        }
                        handled = true
                    }
                }
                if (handled) {
                    emitStateIfChanged(force = false)
                    invalidate()
                    return true
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val released = releasePointer(pid)
                if (released) {
                    emitStateIfChanged(force = false)
                    invalidate()
                    return true
                }
                return false
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAll()
                return true
            }
        }
        return false
    }

    private fun claimPointer(pid: Int, x: Float, y: Float): Boolean {
        val stickHitR = stickRadius * 1.18f
        if (lStickPointerId == MotionEvent.INVALID_POINTER_ID && hypot(x - lStickCx, y - lStickCy) <= stickHitR) {
            lStickPointerId = pid
            updateStick(isLeft = true, x, y)
            return true
        }
        if (rStickPointerId == MotionEvent.INVALID_POINTER_ID && hypot(x - rStickCx, y - rStickCy) <= stickHitR) {
            rStickPointerId = pid
            updateStick(isLeft = false, x, y)
            return true
        }
        val zone = hitTestButton(x, y)
        if (zone != null) {
            pointerToZone[pid] = zone
            rebuildPressedSet()
            return true
        }
        return false
    }

    private fun releasePointer(pid: Int): Boolean {
        var changed = false
        if (pid == lStickPointerId) {
            lStickPointerId = MotionEvent.INVALID_POINTER_ID
            lNormX = 0f; lNormY = 0f
            changed = true
        }
        if (pid == rStickPointerId) {
            rStickPointerId = MotionEvent.INVALID_POINTER_ID
            rNormX = 0f; rNormY = 0f
            changed = true
        }
        if (pointerToZone.remove(pid) != null) {
            rebuildPressedSet()
            changed = true
        }
        return changed
    }

    private fun updateStick(isLeft: Boolean, x: Float, y: Float) {
        val cx = if (isLeft) lStickCx else rStickCx
        val cy = if (isLeft) lStickCy else rStickCy
        val maxTravel = (stickRadius - knobRadius * 0.55f).coerceAtLeast(1f)
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)
        val clampedDist = minOf(dist, maxTravel)
        val angle = atan2(dy, dx)
        val nx = if (dist > 0.5f) (cos(angle) * clampedDist / maxTravel) else 0f
        val ny = if (dist > 0.5f) (sin(angle) * clampedDist / maxTravel) else 0f
        if (isLeft) {
            lNormX = nx.coerceIn(-1f, 1f)
            lNormY = ny.coerceIn(-1f, 1f)
        } else {
            rNormX = nx.coerceIn(-1f, 1f)
            rNormY = ny.coerceIn(-1f, 1f)
        }
    }

    private fun hitTestButton(x: Float, y: Float): ButtonZone? {
        for (z in zones) {
            if (z.isPill) {
                val pad = 8f * resources.displayMetrics.density
                if (abs(x - z.cx) <= z.halfW + pad && abs(y - z.cy) <= z.halfH + pad) return z
            } else {
                if (hypot(x - z.cx, y - z.cy) <= z.radius * 1.22f) return z
            }
        }
        return null
    }

    private fun rebuildPressedSet() {
        pressedZoneIds.clear()
        for (z in pointerToZone.values) pressedZoneIds.add(z.id)
    }

    fun releaseAll() {
        val hadAny = lStickPointerId != MotionEvent.INVALID_POINTER_ID ||
            rStickPointerId != MotionEvent.INVALID_POINTER_ID ||
            pointerToZone.isNotEmpty() || lastMask != 0 || lastL2 != 0 || lastR2 != 0
        lStickPointerId = MotionEvent.INVALID_POINTER_ID
        rStickPointerId = MotionEvent.INVALID_POINTER_ID
        lNormX = 0f; lNormY = 0f
        rNormX = 0f; rNormY = 0f
        pointerToZone.clear()
        pressedZoneIds.clear()
        if (hadAny) {
            emitStateIfChanged(force = true)
            invalidate()
        }
    }

    private fun emitStateIfChanged(force: Boolean) {
        var mask = 0
        var l2 = 0
        var r2 = 0
        for (z in pointerToZone.values) {
            if (z.isLeftTrigger) l2 = 255
            else if (z.isRightTrigger) r2 = 255
            else if (z.bitIndex in 0..15) mask = mask or (1 shl z.bitIndex)
        }

        // Xbox 360 Y axis: UP is +32767, DOWN is -32767 (screen Y is inverted!)
        val lx = (lNormX * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        val ly = (-lNormY * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        val rx = (rNormX * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        val ry = (-rNormY * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()

        if (!force && mask == lastMask && l2 == lastL2 && r2 == lastR2 &&
            lx == lastLx && ly == lastLy && rx == lastRx && ry == lastRy
        ) {
            return
        }

        lastMask = mask
        lastL2 = l2
        lastR2 = r2
        lastLx = lx
        lastLy = ly
        lastRx = rx
        lastRy = ry

        onSendGamepadPayload(PacketCodec.buildGamepadPayload(mask, l2, r2, lx, ly, rx, ry, flags = 0))
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
