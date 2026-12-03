package com.landesk.client.ui

import android.content.Context
import android.graphics.*
import android.view.View

enum class VirtualCursorStyle(val key: String, val label: String) {
    FOLLOW_PC("FOLLOW_PC", "电脑原样"),
    WINDOWS("WINDOWS", "Windows"),
    MAC("MAC", "macOS"),
    DOT("DOT", "极简圆点");

    companion object {
        fun fromKey(k: String?): VirtualCursorStyle =
            entries.firstOrNull { it.key.equals(k, ignoreCase = true) } ?: FOLLOW_PC
    }
}

/**
 * Renders the zero-latency on-screen virtual mouse pointer supporting:
 * - FOLLOW_PC: Exact live Windows cursor bitmap synced in real time (supports custom anime/color/.ani/I-beam cursors!)
 * - WINDOWS: Crisp native white arrow with black outline & drop shadow
 * - MAC: Sleek black macOS pointer with crisp white border & drop shadow
 * - DOT: Translucent precision dot with glowing ring
 * Supports custom size scaling (0.6x .. 2.2x) and visual drag state feedback!
 */
class VirtualCursorOverlayView(context: Context) : View(context) {
    private var cursorX = -1f
    private var cursorY = -1f
    private var dragging = false

    private var cursorStyle: VirtualCursorStyle = VirtualCursorStyle.FOLLOW_PC
    private var sizeScale: Float = 1.0f

    // Live synced PC cursor state
    private var pcBitmap: Bitmap? = null
    private var pcHotX: Int = 0
    private var pcHotY: Int = 0
    private var pcVisible: Boolean = true

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val winFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val winStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1120")
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val macFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B0F19")
        style = Paint.Style.FILL
    }
    private val macStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#45000000")
        style = Paint.Style.FILL
    }
    private val dotOuterFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4438BDF8")
        style = Paint.Style.FILL
    }
    private val dotOuterDragFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6610B981")
        style = Paint.Style.FILL
    }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
    }
    private val dotCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL
    }
    private val dragRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA10B981")
        style = Paint.Style.STROKE
    }

    fun setStyleAndSize(style: VirtualCursorStyle, scale: Float) {
        cursorStyle = style
        sizeScale = scale.coerceIn(0.6f, 2.2f)
        invalidate()
    }

    fun updatePcCursorBitmap(bmp: Bitmap?, hotX: Int, hotY: Int, visible: Boolean) {
        // Never call old.recycle() here: during 10fps animated .ani cursor sync,
        // Android HWUI RenderThread may still reference the previous DisplayList bitmap!
        pcBitmap = bmp
        pcHotX = hotX
        pcHotY = hotY
        pcVisible = visible
        if (cursorStyle == VirtualCursorStyle.FOLLOW_PC) {
            invalidate()
        }
    }

    fun updateCursor(x: Float, y: Float, isDragging: Boolean = false) {
        cursorX = x
        cursorY = y
        dragging = isDragging
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cursorX < 0f || cursorY < 0f) return

        val dp1 = context.dp(1).toFloat()
        val s = dp1 * sizeScale

        if (dragging) {
            dragRingPaint.strokeWidth = 2.2f * dp1
            canvas.drawCircle(cursorX, cursorY, 13f * s, dragRingPaint)
        }

        when (cursorStyle) {
            VirtualCursorStyle.FOLLOW_PC -> {
                val bmp = pcBitmap
                if (bmp != null && !bmp.isRecycled && pcVisible) {
                    // Normalize base visual size to ~28dp * sizeScale (preserving exact aspect ratio & hotspot!)
                    val baseTargetPx = 28f * dp1 * sizeScale
                    val maxDim = maxOf(bmp.width, bmp.height).coerceAtLeast(16).toFloat()
                    // Keep large custom anime cursors (e.g. 48-64px) proportionally slightly larger & crisp
                    val customFactor = (maxDim / 32f).coerceIn(0.85f, 1.55f)
                    val scale = (baseTargetPx * customFactor) / maxDim
                    val dstW = bmp.width * scale
                    val dstH = bmp.height * scale
                    val left = cursorX - pcHotX * scale
                    val top = cursorY - pcHotY * scale
                    val dstRect = RectF(left, top, left + dstW, top + dstH)
                    canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
                } else {
                    drawWindowsArrow(canvas, s, dp1)
                }
            }

            VirtualCursorStyle.WINDOWS -> drawWindowsArrow(canvas, s, dp1)

            VirtualCursorStyle.MAC -> drawMacArrow(canvas, s, dp1)

            VirtualCursorStyle.DOT -> {
                val r = 10.5f * s
                canvas.drawCircle(cursorX, cursorY, r, if (dragging) dotOuterDragFill else dotOuterFill)
                dotRingPaint.strokeWidth = (2.0f * dp1 * sizeScale.coerceIn(0.8f, 1.5f))
                canvas.drawCircle(cursorX, cursorY, r, dotRingPaint)
                dotCenterPaint.color = if (dragging) Color.parseColor("#34D399") else Color.WHITE
                canvas.drawCircle(cursorX, cursorY, 2.8f * s, dotCenterPaint)
            }
        }
    }

    private fun buildArrowPath(ox: Float, oy: Float, s: Float, macProportion: Boolean): Path {
        return Path().apply {
            moveTo(ox, oy)
            if (macProportion) {
                // Classic Apple macOS sleek compact pointer silhouette
                lineTo(ox, oy + 20.5f * s)
                lineTo(ox + 5.2f * s, oy + 15.8f * s)
                lineTo(ox + 8.8f * s, oy + 23.0f * s)
                lineTo(ox + 11.8f * s, oy + 21.6f * s)
                lineTo(ox + 8.2f * s, oy + 14.5f * s)
                lineTo(ox + 14.5f * s, oy + 14.5f * s)
            } else {
                // Crisp Windows 11 classic pointer silhouette
                lineTo(ox, oy + 22.5f * s)
                lineTo(ox + 6.0f * s, oy + 17.2f * s)
                lineTo(ox + 10.4f * s, oy + 25.0f * s)
                lineTo(ox + 13.4f * s, oy + 23.5f * s)
                lineTo(ox + 9.0f * s, oy + 15.6f * s)
                lineTo(ox + 16.0f * s, oy + 15.6f * s)
            }
            close()
        }
    }

    private fun drawWindowsArrow(canvas: Canvas, s: Float, dp1: Float) {
        val shadow = buildArrowPath(cursorX + 1.5f * dp1, cursorY + 2.0f * dp1, s, macProportion = false)
        canvas.drawPath(shadow, shadowPaint)
        val p = buildArrowPath(cursorX, cursorY, s, macProportion = false)
        winStrokePaint.strokeWidth = 2.0f * dp1 * sizeScale.coerceIn(0.8f, 1.5f)
        canvas.drawPath(p, winFillPaint)
        canvas.drawPath(p, winStrokePaint)
    }

    private fun drawMacArrow(canvas: Canvas, s: Float, dp1: Float) {
        val shadow = buildArrowPath(cursorX + 1.5f * dp1, cursorY + 2.0f * dp1, s, macProportion = true)
        canvas.drawPath(shadow, shadowPaint)
        val p = buildArrowPath(cursorX, cursorY, s, macProportion = true)
        macStrokePaint.strokeWidth = 2.2f * dp1 * sizeScale.coerceIn(0.8f, 1.5f)
        canvas.drawPath(p, macStrokePaint)
        canvas.drawPath(p, macFillPaint)
    }
}
