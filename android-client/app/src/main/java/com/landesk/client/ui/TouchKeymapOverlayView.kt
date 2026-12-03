package com.landesk.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import com.landesk.client.input.HardwareInputMapper
import com.landesk.client.input.TouchKeymapControl
import com.landesk.client.input.TouchKeymapControlType
import com.landesk.client.input.TouchKeymapProfile
import com.landesk.client.protocol.KeyAction
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Multi-touch Flat 2D On-Screen Key Mapping Overlay (按键映射):
 * - Supports WASD virtual joystick (with optional outer-rim Shift auto-sprint),
 *   PC keyboard key/combo buttons, and Left/Right/Middle Mouse buttons (with hold-and-drag recoil/camera look!)
 * - Passes through untouched background regions directly to touchLayer for 3D camera rotation or normal desktop taps
 * - Built-in visual Drag-to-Edit mode: drag controls anywhere on screen, tap any control to rename/rebind/resize/delete
 */
class TouchKeymapOverlayView(
    context: Context,
    private val onSendKey: (action: Byte, modifiers: Int, vk: Int) -> Unit,
    private val onSendMouseButton: (buttonCode: Byte, down: Boolean) -> Unit,
    private val onSendRelativeLook: (dx: Int, dy: Int) -> Unit,
    private val onProfileEdited: (TouchKeymapProfile) -> Unit,
    private val onEditControlTapped: (TouchKeymapControl) -> Unit
) : View(context) {

    private var profile: TouchKeymapProfile = TouchKeymapProfile("fps_default", "FPS 射击预设", emptyList())
    private val controls = mutableListOf<TouchKeymapControl>()

    var overlayAlpha: Float = 0.72f
        set(value) {
            field = value.coerceIn(0.20f, 0.96f)
            invalidate()
        }

    var lookSensitivity: Float = 1.0f

    /**
     * When true (3D game battlefield active), fingers touching empty areas outside mapped buttons
     * smoothly drive 360° relative camera look — even simultaneously while another thumb holds WASD!
     */
    var handleFreeCameraLook: Boolean = false

    var editMode: Boolean = false
        set(value) {
            if (field != value) {
                releaseAll()
                field = value
                invalidate()
            }
        }

    // Active runtime pointer tracking
    private val pointerToControlId = mutableMapOf<Int, String>()
    private val pointerLastPos = mutableMapOf<Int, Pair<Float, Float>>()
    private var freeLookPointerId: Int = -1
    private var freeLookLastX: Float = 0f
    private var freeLookLastY: Float = 0f
    private var freeLookRemX: Float = 0f
    private var freeLookRemY: Float = 0f
    private val activeControlIds = mutableSetOf<String>()
    private val heldVks = mutableSetOf<Int>()
    private val heldMouseButtons = mutableSetOf<Int>()

    // WASD Stick visual state
    private var stickId: String? = null
    private var stickDxNorm: Float = 0f
    private var stickDyNorm: Float = 0f
    private var stickW = false
    private var stickS = false
    private var stickA = false
    private var stickD = false
    private var stickShift = false

    // Edit-mode drag state
    private var editDragPointerId = -1
    private var editDragControlIdx = -1
    private var editDragStartX = 0f
    private var editDragStartY = 0f
    private var editMoved = false

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }

    fun setProfile(newProfile: TouchKeymapProfile) {
        releaseAll()
        profile = newProfile
        controls.clear()
        controls.addAll(newProfile.controls)
        invalidate()
    }

    fun getCurrentProfile(): TouchKeymapProfile = profile.copy(controls = controls.toList())

    fun addControl(ctrl: TouchKeymapControl) {
        controls.add(ctrl)
        notifyEdited()
        invalidate()
    }

    fun updateControl(updated: TouchKeymapControl) {
        val idx = controls.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            controls[idx] = updated
            notifyEdited()
            invalidate()
        }
    }

    fun removeControl(controlId: String) {
        controls.removeAll { it.id == controlId }
        notifyEdited()
        invalidate()
    }

    private fun notifyEdited() {
        profile = profile.copy(controls = controls.toList())
        onProfileEdited(profile)
    }

    fun releaseAll() {
        pointerToControlId.clear()
        pointerLastPos.clear()
        freeLookPointerId = -1
        freeLookRemX = 0f
        freeLookRemY = 0f
        activeControlIds.clear()
        for (vk in heldVks.toList()) {
            onSendKey(KeyAction.UP, 0, vk)
        }
        heldVks.clear()
        for (mb in heldMouseButtons.toList()) {
            onSendMouseButton(mb.toByte(), false)
        }
        heldMouseButtons.clear()
        stickId = null
        stickDxNorm = 0f
        stickDyNorm = 0f
        stickW = false; stickS = false; stickA = false; stickD = false; stickShift = false
        invalidate()
    }

    private fun setVkState(vk: Int, down: Boolean, mods: Int = 0) {
        if (vk == 0) return
        if (down) {
            if (heldVks.add(vk)) onSendKey(KeyAction.DOWN, mods, vk)
        } else {
            if (heldVks.remove(vk)) onSendKey(KeyAction.UP, mods, vk)
        }
    }

    private fun controlCenter(c: TouchKeymapControl): Pair<Float, Float> =
        (c.xNorm * width) to (c.yNorm * height)

    private fun controlRadiusPx(c: TouchKeymapControl): Float =
        (c.sizeDp * density) * 0.5f

    private fun hitTestControlIndex(x: Float, y: Float): Int {
        // Check smaller buttons first so buttons overlapping joystick edge stay reachable
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        controls.forEachIndexed { idx, c ->
            val (cx, cy) = controlCenter(c)
            val r = controlRadiusPx(c) * if (editMode) 1.15f else 1.08f
            val d = hypot(x - cx, y - cy)
            if (d <= r && d < bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        return bestIdx
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return false
        if (editMode) return handleEditTouch(event)
        return handlePlayTouch(event)
    }

    private fun handleEditTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)
        val x = event.getX(idx)
        val y = event.getY(idx)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTestControlIndex(x, y)
                if (hit >= 0) {
                    editDragPointerId = pid
                    editDragControlIdx = hit
                    editDragStartX = x
                    editDragStartY = y
                    editMoved = false
                    invalidate()
                    return true
                }
                return true // absorb background touches in edit mode so user doesn't misclick desktop
            }
            MotionEvent.ACTION_MOVE -> {
                if (editDragControlIdx in controls.indices) {
                    val pIdx = event.findPointerIndex(editDragPointerId)
                    if (pIdx >= 0) {
                        val mx = event.getX(pIdx)
                        val my = event.getY(pIdx)
                        if (hypot(mx - editDragStartX, my - editDragStartY) > 6f * density) {
                            editMoved = true
                        }
                        if (editMoved) {
                            val c = controls[editDragControlIdx]
                            controls[editDragControlIdx] = c.copy(
                                xNorm = (mx / width).coerceIn(0.04f, 0.96f),
                                yNorm = (my / height).coerceIn(0.08f, 0.94f)
                            )
                            invalidate()
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pid == editDragPointerId && editDragControlIdx in controls.indices) {
                    val ctrl = controls[editDragControlIdx]
                    if (editMoved) {
                        notifyEdited()
                    } else if (action == MotionEvent.ACTION_UP) {
                        onEditControlTapped(ctrl)
                    }
                }
                editDragPointerId = -1
                editDragControlIdx = -1
                editMoved = false
                invalidate()
                return true
            }
        }
        return true
    }

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val aIdx = event.actionIndex
        val pid = event.getPointerId(aIdx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(aIdx)
                val y = event.getY(aIdx)
                val hit = hitTestControlIndex(x, y)
                if (hit < 0) {
                    // Simultaneous multi-touch 3D camera look:
                    // Claim empty-area touch if 3D look mode is active OR another thumb is already holding a control!
                    if ((handleFreeCameraLook || pointerToControlId.isNotEmpty()) && freeLookPointerId == -1) {
                        freeLookPointerId = pid
                        freeLookLastX = x
                        freeLookLastY = y
                        freeLookRemX = 0f
                        freeLookRemY = 0f
                        return true
                    }
                    // Not on any mapped control -> pass through to touchLayer below!
                    return pointerToControlId.isNotEmpty() || freeLookPointerId != -1
                }
                val ctrl = controls[hit]
                pointerToControlId[pid] = ctrl.id
                pointerLastPos[pid] = x to y
                activeControlIds.add(ctrl.id)
                when (ctrl.type) {
                    TouchKeymapControlType.WASD_STICK -> {
                        stickId = ctrl.id
                        updateWasdStick(ctrl, x, y)
                    }
                    TouchKeymapControlType.KEY_BUTTON -> {
                        setVkState(ctrl.vk, down = true, mods = ctrl.modifiers)
                    }
                    TouchKeymapControlType.MOUSE_BUTTON -> {
                        if (heldMouseButtons.add(ctrl.mouseButton)) {
                            onSendMouseButton(ctrl.mouseButton.toByte(), true)
                        }
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (pointerToControlId.isEmpty() && freeLookPointerId == -1) return false
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    if (id == freeLookPointerId) {
                        val mx = event.getX(i)
                        val my = event.getY(i)
                        val gain = (2.6f / density) * lookSensitivity
                        freeLookRemX += (mx - freeLookLastX) * gain
                        freeLookRemY += (my - freeLookLastY) * gain
                        freeLookLastX = mx
                        freeLookLastY = my
                        val dx = freeLookRemX.toInt().coerceIn(-500, 500)
                        val dy = freeLookRemY.toInt().coerceIn(-500, 500)
                        freeLookRemX -= dx
                        freeLookRemY -= dy
                        if (dx != 0 || dy != 0) onSendRelativeLook(dx, dy)
                        continue
                    }
                    val cid = pointerToControlId[id] ?: continue
                    val ctrl = controls.firstOrNull { it.id == cid } ?: continue
                    val mx = event.getX(i)
                    val my = event.getY(i)
                    val prev = pointerLastPos[id]
                    pointerLastPos[id] = mx to my

                    when (ctrl.type) {
                        TouchKeymapControlType.WASD_STICK -> updateWasdStick(ctrl, mx, my)
                        TouchKeymapControlType.MOUSE_BUTTON -> {
                            // Dragging while holding Fire/Aim smoothly rotates 3D FPS camera for recoil control!
                            if (prev != null) {
                                val rawDx = (mx - prev.first) / density * 2.2f * lookSensitivity
                                val rawDy = (my - prev.second) / density * 2.2f * lookSensitivity
                                val dx = rawDx.roundToInt()
                                val dy = rawDy.roundToInt()
                                if (dx != 0 || dy != 0) onSendRelativeLook(dx, dy)
                            }
                        }
                        TouchKeymapControlType.KEY_BUTTON -> Unit
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (action == MotionEvent.ACTION_CANCEL) {
                    releaseAll()
                    return false
                }
                if (pid == freeLookPointerId) {
                    freeLookPointerId = -1
                    freeLookRemX = 0f
                    freeLookRemY = 0f
                    return true
                }
                val cid = pointerToControlId.remove(pid)
                pointerLastPos.remove(pid)
                if (cid != null) {
                    val stillHeldByOther = pointerToControlId.values.any { it == cid }
                    if (!stillHeldByOther) {
                        activeControlIds.remove(cid)
                        val ctrl = controls.firstOrNull { it.id == cid }
                        if (ctrl != null) {
                            when (ctrl.type) {
                                TouchKeymapControlType.WASD_STICK -> resetWasdStick()
                                TouchKeymapControlType.KEY_BUTTON -> setVkState(ctrl.vk, down = false, mods = ctrl.modifiers)
                                TouchKeymapControlType.MOUSE_BUTTON -> {
                                    if (heldMouseButtons.remove(ctrl.mouseButton)) {
                                        onSendMouseButton(ctrl.mouseButton.toByte(), false)
                                    }
                                }
                            }
                        }
                    }
                    invalidate()
                    return true
                }
                return pointerToControlId.isNotEmpty() || freeLookPointerId != -1
            }
        }
        return pointerToControlId.isNotEmpty() || freeLookPointerId != -1
    }

    private fun updateWasdStick(ctrl: TouchKeymapControl, x: Float, y: Float) {
        val (cx, cy) = controlCenter(ctrl)
        val maxR = controlRadiusPx(ctrl) * 0.72f
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)
        val clampedDist = minOf(dist, maxR)
        val nx = if (dist > 1f) (dx / dist) * (clampedDist / maxR) else 0f
        val ny = if (dist > 1f) (dy / dist) * (clampedDist / maxR) else 0f
        stickDxNorm = nx
        stickDyNorm = ny

        val dead = 0.24f
        val wantW = ny < -dead
        val wantS = ny > dead
        val wantA = nx < -dead
        val wantD = nx > dead
        val wantSprint = ctrl.outerSprint && (dist / maxR) >= 1.05f && wantW

        if (wantW != stickW) { stickW = wantW; setVkState(0x57, wantW) } // W
        if (wantS != stickS) { stickS = wantS; setVkState(0x53, wantS) } // S
        if (wantA != stickA) { stickA = wantA; setVkState(0x41, wantA) } // A
        if (wantD != stickD) { stickD = wantD; setVkState(0x44, wantD) } // D
        if (wantSprint != stickShift) { stickShift = wantSprint; setVkState(HardwareInputMapper.VK_LSHIFT, wantSprint) }
    }

    private fun resetWasdStick() {
        stickId = null
        stickDxNorm = 0f
        stickDyNorm = 0f
        if (stickW) { stickW = false; setVkState(0x57, false) }
        if (stickS) { stickS = false; setVkState(0x53, false) }
        if (stickA) { stickA = false; setVkState(0x41, false) }
        if (stickD) { stickD = false; setVkState(0x44, false) }
        if (stickShift) { stickShift = false; setVkState(HardwareInputMapper.VK_LSHIFT, false) }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return

        val baseAlpha = (overlayAlpha * 255f).roundToInt().coerceIn(45, 245)

        // Subtle grid guide in edit mode
        if (editMode) {
            fillPaint.color = Color.argb(46, 15, 23, 42)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
            strokePaint.color = Color.argb(55, 96, 165, 250)
            strokePaint.strokeWidth = 1f * density
            val step = 48f * density
            var gx = step
            while (gx < width) { canvas.drawLine(gx, 0f, gx, height.toFloat(), strokePaint); gx += step }
            var gy = step
            while (gy < height) { canvas.drawLine(0f, gy, width.toFloat(), gy, strokePaint); gy += step }
        }

        controls.forEachIndexed { idx, ctrl ->
            val (cx, cy) = controlCenter(ctrl)
            val r = controlRadiusPx(ctrl)
            val isPressed = activeControlIds.contains(ctrl.id)
            val isSelectedEdit = editMode && idx == editDragControlIdx

            when (ctrl.type) {
                TouchKeymapControlType.WASD_STICK -> drawWasdStick(canvas, cx, cy, r, ctrl, isPressed, isSelectedEdit, baseAlpha)
                TouchKeymapControlType.MOUSE_BUTTON -> drawActionButton(canvas, cx, cy, r, ctrl, isPressed, isSelectedEdit, baseAlpha, isMouse = true)
                TouchKeymapControlType.KEY_BUTTON -> drawActionButton(canvas, cx, cy, r, ctrl, isPressed, isSelectedEdit, baseAlpha, isMouse = false)
            }
        }
    }

    private fun drawWasdStick(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        ctrl: TouchKeymapControl,
        pressed: Boolean,
        selectedEdit: Boolean,
        baseAlpha: Int
    ) {
        // Outer translucent flat disc
        fillPaint.color = Color.argb((baseAlpha * 0.42f).roundToInt(), 15, 23, 42)
        canvas.drawCircle(cx, cy, r, fillPaint)

        // Outer crisp 2D ring
        strokePaint.strokeWidth = (if (pressed || selectedEdit) 2.2f else 1.5f) * density
        strokePaint.color = when {
            selectedEdit -> Color.argb(245, 96, 165, 250)
            stickShift -> Color.argb(baseAlpha, 52, 211, 153)
            pressed -> Color.argb(baseAlpha, 59, 130, 246)
            else -> Color.argb((baseAlpha * 0.85f).roundToInt(), 226, 232, 240)
        }
        canvas.drawCircle(cx, cy, r, strokePaint)

        // W A S D crisp compass labels
        subTextPaint.textSize = 11f * density
        subTextPaint.color = Color.argb((baseAlpha * 0.82f).roundToInt(), 226, 232, 240)
        val pad = r * 0.68f
        val dyOff = subTextPaint.textSize * 0.36f
        canvas.drawText("W", cx, cy - pad + dyOff, subTextPaint)
        canvas.drawText("S", cx, cy + pad + dyOff, subTextPaint)
        canvas.drawText("A", cx - pad, cy + dyOff, subTextPaint)
        canvas.drawText("D", cx + pad, cy + dyOff, subTextPaint)

        // Inner moving thumb puck
        val knobR = r * 0.34f
        val kx = cx + stickDxNorm * r * 0.56f
        val ky = cy + stickDyNorm * r * 0.56f
        fillPaint.color = if (pressed) Color.argb(baseAlpha, 59, 130, 246) else Color.argb((baseAlpha * 0.72f).roundToInt(), 248, 250, 252)
        canvas.drawCircle(kx, ky, knobR, fillPaint)
        strokePaint.strokeWidth = 1.5f * density
        strokePaint.color = Color.argb(baseAlpha, 255, 255, 255)
        canvas.drawCircle(kx, ky, knobR, strokePaint)

        if (editMode) {
            textPaint.textSize = 10f * density
            textPaint.color = Color.parseColor("#93C5FD")
            canvas.drawText(if (ctrl.outerSprint) "WASD·冲刺" else "WASD", cx, cy + r + 14f * density, textPaint)
        }
    }

    private fun drawActionButton(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        ctrl: TouchKeymapControl,
        pressed: Boolean,
        selectedEdit: Boolean,
        baseAlpha: Int,
        isMouse: Boolean
    ) {
        val accentR = if (isMouse && ctrl.mouseButton == 1) 239 else if (isMouse) 245 else 59
        val accentG = if (isMouse && ctrl.mouseButton == 1) 68 else if (isMouse) 158 else 130
        val accentB = if (isMouse && ctrl.mouseButton == 1) 68 else if (isMouse) 11 else 246

        fillPaint.color = if (pressed) {
            Color.argb((baseAlpha * 0.90f).roundToInt(), accentR, accentG, accentB)
        } else {
            Color.argb((baseAlpha * 0.56f).roundToInt(), 15, 23, 42)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        strokePaint.strokeWidth = (if (pressed || selectedEdit) 2.2f else 1.5f) * density
        strokePaint.color = when {
            selectedEdit -> Color.argb(250, 96, 165, 250)
            pressed -> Color.argb(255, 255, 255, 255)
            isMouse -> Color.argb((baseAlpha * 0.92f).roundToInt(), accentR, accentG, accentB)
            else -> Color.argb((baseAlpha * 0.85f).roundToInt(), 226, 232, 240)
        }
        canvas.drawCircle(cx, cy, r, strokePaint)

        val label = ctrl.label.ifBlank { "?" }
        textPaint.textSize = (if (label.length >= 4) 10.5f else 12.5f) * density
        textPaint.color = Color.argb(minOf(255, baseAlpha + 40), 255, 255, 255)
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(label, cx, baseline, textPaint)
    }
}
