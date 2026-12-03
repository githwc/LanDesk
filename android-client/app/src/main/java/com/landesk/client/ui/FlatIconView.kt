package com.landesk.client.ui

import android.content.Context
import android.graphics.*
import android.view.View

/**
 * Pure thin-stroke monochrome flat vector icon catalog (UU Remote / Apple SF Symbols aesthetic).
 * Replaces all skeuomorphic emojis across remote control rails, drawer cards, and home navigation.
 */
enum class FlatIcon {
    // Remote Right Liquid Glass Rail (5 crisp flat icons)
    OPERATIONS,
    KEYBOARD,
    SHOW_DESKTOP,
    ALL_WINDOWS,
    COLLAPSE_RIGHT,
    EXPAND_LEFT,
    TABLET_MENU_PILL,

    // Left Custom Shortcut Liquid Glass Rail
    WIN_KEY,
    COPY,
    PASTE,
    SHORTCUT_BOLT,
    CUSTOMIZE_EDIT,
    PLUS,

    // Operation Drawer Top Tiles & Rows
    EXIT_REMOTE,
    ROTATE_SCREEN,
    SOUND_ON,
    SOUND_OFF,
    VIEW_ONLY,
    CURSOR_TARGET,
    MOUSE,
    DISPLAY,
    PERIPHERALS,
    MORE_GRID,
    SHIELD_PRIVACY,
    GAMEPAD,

    // Home / Tablet Dock & Detail Actions
    HOME_DEVICES,
    HOME_FAVORITE,
    HOME_MINE,
    FILE_TRANSFER,
    QUALITY_SLIDERS,
    FILTER_GRID,
    REFRESH_ARROW,

    // v6.0.0 Full Unified 2D Flat Icon Catalog (zero skeuomorphic emojis!)
    LOCK,
    UNLOCK,
    KEY_CREDENTIAL,
    POWER,
    SLEEP_MOON,
    RESTART_SPIN,
    WIFI_SIGNAL,
    GLOBE_NET,
    SPEED_GAUGE,
    CLIPBOARD,
    STAR_FILLED,
    TRASH_BIN,
    EDIT_PEN,
    SEARCH_LENS,
    INFO_CIRCLE,
    CHECK_CIRCLE,
    CLOSE_X,
    ARROW_BACK,
    CHEVRON_RIGHT,
    CROSSHAIR_AIM,
    KEYMAP_BUTTONS,
    FOLDER_OPEN,
    UPLOAD_ARROW,
    DOWNLOAD_ARROW,
    CAMERA_SNAP,
    SETTINGS_GEAR,
    HELP_CIRCLE,
    LINK_CHAIN,
    DESKTOP_PC,
    PHONE_DEVICE,
    CLOUD_RELAY
}

/**
 * Resolution-independent anti-aliased flat vector icon View drawn in a normalized 24x24 viewport.
 */
class FlatIconView(
    context: Context,
    var icon: FlatIcon,
    tintColor: Int = Color.WHITE,
    strokeWidthDp: Float = 1.75f
) : View(context) {

    private var iconTint: Int = tintColor
    private val strokePx = strokeWidthDp * context.resources.displayMetrics.density

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = tintColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = tintColor
    }

    private val path = Path()
    private val rect = RectF()

    fun setTint(color: Int) {
        if (iconTint != color) {
            iconTint = color
            strokePaint.color = color
            fillPaint.color = color
            invalidate()
        }
    }

    fun setIconType(newIcon: FlatIcon) {
        if (icon != newIcon) {
            icon = newIcon
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width - paddingLeft - paddingRight
        val h = height - paddingTop - paddingBottom
        if (w <= 0 || h <= 0) return

        val size = minOf(w, h).toFloat()
        val scale = size / 24f
        val ox = paddingLeft + (w - size) / 2f
        val oy = paddingTop + (h - size) / 2f

        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(scale, scale)
        // Keep stroke uniform in normalized 24x24 space
        strokePaint.strokeWidth = (strokePx / scale).coerceIn(1.35f, 2.35f)
        strokePaint.color = iconTint
        fillPaint.color = iconTint
        path.reset()

        when (icon) {
            FlatIcon.OPERATIONS -> {
                // UU-style clean 4-pill control center icon (2x2 crisp rounded squares / sliders)
                rect.set(3.5f, 3.5f, 10.5f, 10.5f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                rect.set(13.5f, 3.5f, 20.5f, 10.5f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                rect.set(3.5f, 13.5f, 10.5f, 20.5f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                canvas.drawCircle(17f, 17f, 3.4f, strokePaint)
            }

            FlatIcon.KEYBOARD -> {
                rect.set(2.5f, 5.5f, 21.5f, 18.5f)
                canvas.drawRoundRect(rect, 2.8f, 2.8f, strokePaint)
                // Clean flat key dots + spacebar
                for (kx in floatArrayOf(6.2f, 9.8f, 13.4f, 17.0f)) {
                    canvas.drawCircle(kx, 9.5f, 0.9f, fillPaint)
                }
                for (kx in floatArrayOf(6.8f, 10.4f, 14.0f, 17.6f)) {
                    canvas.drawCircle(kx, 12.6f, 0.9f, fillPaint)
                }
                canvas.drawLine(8f, 15.6f, 16f, 15.6f, strokePaint)
            }

            FlatIcon.SHOW_DESKTOP -> {
                // Crisp monitor outline + minimal stand
                rect.set(2.8f, 4f, 21.2f, 16.2f)
                canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
                canvas.drawLine(8.5f, 20f, 15.5f, 20f, strokePaint)
                canvas.drawLine(12f, 16.2f, 12f, 20f, strokePaint)
                // Bottom desktop bar accent
                canvas.drawLine(6.2f, 13.2f, 17.8f, 13.2f, strokePaint)
            }

            FlatIcon.ALL_WINDOWS -> {
                // Stacked multi-window view (UU Task View icon)
                rect.set(3f, 7f, 16.5f, 19.5f)
                canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                path.moveTo(7.5f, 7f)
                path.lineTo(7.5f, 5.2f)
                path.quadTo(7.5f, 3.5f, 9.5f, 3.5f)
                path.lineTo(19f, 3.5f)
                path.quadTo(21f, 3.5f, 21f, 5.5f)
                path.lineTo(21f, 14.5f)
                path.quadTo(21f, 16.5f, 19f, 16.5f)
                path.lineTo(16.5f, 16.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.COLLAPSE_RIGHT -> {
                path.moveTo(9.5f, 6.5f)
                path.lineTo(15.2f, 12f)
                path.lineTo(9.5f, 17.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.EXPAND_LEFT -> {
                path.moveTo(14.5f, 6.5f)
                path.lineTo(8.8f, 12f)
                path.lineTo(14.5f, 17.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.TABLET_MENU_PILL -> {
                // Clean UU-style top-right circular control glyph (3 crisp rounded bars / sliders)
                canvas.drawLine(5.5f, 8f, 18.5f, 8f, strokePaint)
                canvas.drawLine(5.5f, 12f, 18.5f, 12f, strokePaint)
                canvas.drawLine(5.5f, 16f, 18.5f, 16f, strokePaint)
                canvas.drawCircle(9.5f, 8f, 1.5f, fillPaint)
                canvas.drawCircle(15f, 12f, 1.5f, fillPaint)
                canvas.drawCircle(10.5f, 16f, 1.5f, fillPaint)
            }

            FlatIcon.WIN_KEY -> {
                // Crisp 4-pane Windows logo
                rect.set(3.8f, 3.8f, 10.6f, 10.6f); canvas.drawRoundRect(rect, 1.4f, 1.4f, strokePaint)
                rect.set(13.4f, 3.8f, 20.2f, 10.6f); canvas.drawRoundRect(rect, 1.4f, 1.4f, strokePaint)
                rect.set(3.8f, 13.4f, 10.6f, 20.2f); canvas.drawRoundRect(rect, 1.4f, 1.4f, strokePaint)
                rect.set(13.4f, 13.4f, 20.2f, 20.2f); canvas.drawRoundRect(rect, 1.4f, 1.4f, strokePaint)
            }

            FlatIcon.COPY -> {
                rect.set(8.5f, 8.5f, 19.5f, 19.5f); canvas.drawRoundRect(rect, 2.2f, 2.2f, strokePaint)
                path.moveTo(15.5f, 8.5f)
                path.lineTo(15.5f, 6.2f)
                path.quadTo(15.5f, 4.5f, 13.8f, 4.5f)
                path.lineTo(6.2f, 4.5f)
                path.quadTo(4.5f, 4.5f, 4.5f, 6.2f)
                path.lineTo(4.5f, 13.8f)
                path.quadTo(4.5f, 15.5f, 6.2f, 15.5f)
                path.lineTo(8.5f, 15.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.PASTE -> {
                rect.set(5f, 5.5f, 19f, 20.5f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                rect.set(9f, 3.2f, 15f, 7f); canvas.drawRoundRect(rect, 1.5f, 1.5f, strokePaint)
                canvas.drawLine(8.8f, 11.8f, 15.2f, 11.8f, strokePaint)
                canvas.drawLine(8.8f, 15.4f, 13.4f, 15.4f, strokePaint)
            }

            FlatIcon.SHORTCUT_BOLT -> {
                path.moveTo(13.5f, 3f)
                path.lineTo(5.8f, 13.2f)
                path.lineTo(11.6f, 13.2f)
                path.lineTo(10.5f, 21f)
                path.lineTo(18.2f, 10.8f)
                path.lineTo(12.4f, 10.8f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.CUSTOMIZE_EDIT -> {
                // Clean minimalist sliders/edit icon
                canvas.drawLine(4.5f, 8.5f, 19.5f, 8.5f, strokePaint)
                canvas.drawLine(4.5f, 15.5f, 19.5f, 15.5f, strokePaint)
                canvas.drawCircle(9.5f, 8.5f, 2.2f, fillPaint)
                canvas.drawCircle(15f, 15.5f, 2.2f, fillPaint)
            }

            FlatIcon.PLUS -> {
                canvas.drawLine(12f, 5.5f, 12f, 18.5f, strokePaint)
                canvas.drawLine(5.5f, 12f, 18.5f, 12f, strokePaint)
            }

            FlatIcon.EXIT_REMOTE -> {
                path.moveTo(13.5f, 4.5f); path.lineTo(6.5f, 4.5f)
                path.quadTo(4.5f, 4.5f, 4.5f, 6.5f); path.lineTo(4.5f, 17.5f)
                path.quadTo(4.5f, 19.5f, 6.5f, 19.5f); path.lineTo(13.5f, 19.5f)
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(10.5f, 12f, 20f, 12f, strokePaint)
                path.reset()
                path.moveTo(16.5f, 8.5f); path.lineTo(20f, 12f); path.lineTo(16.5f, 15.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.ROTATE_SCREEN -> {
                rect.set(5f, 5f, 19f, 19f)
                canvas.drawArc(rect, -60f, 275f, false, strokePaint)
                path.moveTo(17.5f, 4.5f); path.lineTo(18.5f, 9f); path.lineTo(14f, 8.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.SOUND_ON -> {
                path.moveTo(4f, 9.2f); path.lineTo(8.2f, 9.2f); path.lineTo(13.2f, 5f)
                path.lineTo(13.2f, 19f); path.lineTo(8.2f, 14.8f); path.lineTo(4f, 14.8f); path.close()
                canvas.drawPath(path, strokePaint)
                rect.set(13.5f, 8.5f, 18.2f, 15.5f)
                canvas.drawArc(rect, -48f, 96f, false, strokePaint)
                rect.set(14.5f, 6f, 21f, 18f)
                canvas.drawArc(rect, -52f, 104f, false, strokePaint)
            }

            FlatIcon.SOUND_OFF -> {
                path.moveTo(4f, 9.2f); path.lineTo(8.2f, 9.2f); path.lineTo(13.2f, 5f)
                path.lineTo(13.2f, 19f); path.lineTo(8.2f, 14.8f); path.lineTo(4f, 14.8f); path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(16.2f, 9.5f, 20.8f, 14.5f, strokePaint)
                canvas.drawLine(20.8f, 9.5f, 16.2f, 14.5f, strokePaint)
            }

            FlatIcon.VIEW_ONLY -> {
                path.moveTo(2.5f, 12f)
                path.quadTo(12f, 4.2f, 21.5f, 12f)
                path.quadTo(12f, 19.8f, 2.5f, 12f)
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(12f, 12f, 3f, strokePaint)
            }

            FlatIcon.CURSOR_TARGET -> {
                path.moveTo(5.5f, 3.8f); path.lineTo(18.2f, 12.2f); path.lineTo(12.2f, 13.5f)
                path.lineTo(15.2f, 19.5f); path.lineTo(12.5f, 20.6f); path.lineTo(9.5f, 14.8f)
                path.lineTo(5.5f, 18.5f); path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.MOUSE -> {
                rect.set(6.5f, 3.5f, 17.5f, 20.5f)
                canvas.drawRoundRect(rect, 5.5f, 5.5f, strokePaint)
                canvas.drawLine(12f, 7f, 12f, 10.6f, strokePaint)
            }

            FlatIcon.DISPLAY -> {
                rect.set(3f, 4.2f, 21f, 16.4f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                canvas.drawLine(8.5f, 20f, 15.5f, 20f, strokePaint)
                canvas.drawLine(12f, 16.4f, 12f, 20f, strokePaint)
            }

            FlatIcon.PERIPHERALS -> {
                // Clean USB / peripheral hub icon (matches UU Screenshot 4)
                canvas.drawLine(12f, 3.8f, 12f, 18f, strokePaint)
                path.moveTo(9.5f, 6.4f); path.lineTo(12f, 3.8f); path.lineTo(14.5f, 6.4f)
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(12f, 13.2f, 7.2f, 10.2f, strokePaint)
                canvas.drawCircle(6.4f, 9.5f, 1.5f, strokePaint)
                canvas.drawLine(12f, 14.6f, 16.8f, 11.4f, strokePaint)
                rect.set(16.2f, 9.2f, 19.2f, 12.2f); canvas.drawRect(rect, strokePaint)
                canvas.drawCircle(12f, 19.4f, 1.8f, fillPaint)
            }

            FlatIcon.MORE_GRID -> {
                canvas.drawCircle(7.5f, 7.5f, 2.8f, strokePaint)
                canvas.drawCircle(16.5f, 7.5f, 2.8f, strokePaint)
                canvas.drawCircle(7.5f, 16.5f, 2.8f, strokePaint)
                canvas.drawCircle(16.5f, 16.5f, 2.8f, strokePaint)
            }

            FlatIcon.SHIELD_PRIVACY -> {
                path.moveTo(12f, 3f); path.lineTo(19.5f, 6f); path.lineTo(19.5f, 11.8f)
                path.quadTo(19.5f, 17.5f, 12f, 21f)
                path.quadTo(4.5f, 17.5f, 4.5f, 11.8f)
                path.lineTo(4.5f, 6f); path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.GAMEPAD -> {
                rect.set(3f, 7f, 21f, 17.5f); canvas.drawRoundRect(rect, 5.2f, 5.2f, strokePaint)
                canvas.drawLine(7.5f, 12.2f, 11f, 12.2f, strokePaint)
                canvas.drawLine(9.25f, 10.5f, 9.25f, 14f, strokePaint)
                canvas.drawCircle(15.2f, 11.2f, 1f, fillPaint)
                canvas.drawCircle(17.5f, 13.2f, 1f, fillPaint)
            }

            FlatIcon.HOME_DEVICES -> {
                rect.set(2.5f, 4.5f, 16f, 14.5f); canvas.drawRoundRect(rect, 2f, 2f, strokePaint)
                canvas.drawLine(6.5f, 17.5f, 12f, 17.5f, strokePaint)
                canvas.drawLine(9.25f, 14.5f, 9.25f, 17.5f, strokePaint)
                rect.set(15.5f, 9.5f, 21.5f, 19.5f); canvas.drawRoundRect(rect, 1.8f, 1.8f, strokePaint)
            }

            FlatIcon.HOME_FAVORITE -> {
                path.moveTo(12f, 3.6f)
                path.lineTo(14.6f, 8.9f); path.lineTo(20.4f, 9.7f)
                path.lineTo(16.2f, 13.8f); path.lineTo(17.2f, 19.6f)
                path.lineTo(12f, 16.8f); path.lineTo(6.8f, 19.6f)
                path.lineTo(7.8f, 13.8f); path.lineTo(3.6f, 9.7f)
                path.lineTo(9.4f, 8.9f); path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.HOME_MINE -> {
                canvas.drawCircle(12f, 8.2f, 3.8f, strokePaint)
                path.moveTo(4.8f, 19.8f)
                path.quadTo(4.8f, 14.6f, 12f, 14.6f)
                path.quadTo(19.2f, 14.6f, 19.2f, 19.8f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.FILE_TRANSFER -> {
                path.moveTo(3.5f, 6.5f); path.quadTo(3.5f, 5f, 5f, 5f)
                path.lineTo(9.5f, 5f); path.lineTo(11.4f, 7.2f); path.lineTo(19f, 7.2f)
                path.quadTo(20.5f, 7.2f, 20.5f, 8.7f); path.lineTo(20.5f, 17.8f)
                path.quadTo(20.5f, 19.3f, 19f, 19.3f); path.lineTo(5f, 19.3f)
                path.quadTo(3.5f, 19.3f, 3.5f, 17.8f); path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(9f, 13.2f, 15f, 13.2f, strokePaint)
                path.reset()
                path.moveTo(12.8f, 11f); path.lineTo(15.2f, 13.2f); path.lineTo(12.8f, 15.4f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.QUALITY_SLIDERS -> {
                canvas.drawLine(4f, 7f, 20f, 7f, strokePaint)
                canvas.drawLine(4f, 12f, 20f, 12f, strokePaint)
                canvas.drawLine(4f, 17f, 20f, 17f, strokePaint)
                canvas.drawCircle(8.5f, 7f, 2f, fillPaint)
                canvas.drawCircle(15.5f, 12f, 2f, fillPaint)
                canvas.drawCircle(10.5f, 17f, 2f, fillPaint)
            }

            FlatIcon.FILTER_GRID -> {
                rect.set(4f, 4f, 10.5f, 10.5f); canvas.drawRoundRect(rect, 2f, 2f, strokePaint)
                rect.set(13.5f, 4f, 20f, 10.5f); canvas.drawRoundRect(rect, 2f, 2f, strokePaint)
                rect.set(4f, 13.5f, 10.5f, 20f); canvas.drawRoundRect(rect, 2f, 2f, strokePaint)
                rect.set(13.5f, 13.5f, 20f, 20f); canvas.drawRoundRect(rect, 2f, 2f, strokePaint)
            }

            FlatIcon.REFRESH_ARROW -> {
                rect.set(5f, 5f, 19f, 19f)
                canvas.drawArc(rect, -45f, 285f, false, strokePaint)
                path.moveTo(18f, 4.8f); path.lineTo(19f, 9.2f); path.lineTo(14.5f, 8.8f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.LOCK -> {
                rect.set(5f, 10.5f, 19f, 20.5f); canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
                path.moveTo(8f, 10.5f); path.lineTo(8f, 7.5f)
                rect.set(8f, 3.5f, 16f, 11.5f); path.arcTo(rect, 180f, 180f, false)
                path.lineTo(16f, 10.5f)
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(12f, 15.2f, 1.3f, fillPaint)
            }

            FlatIcon.UNLOCK -> {
                rect.set(5f, 10.5f, 19f, 20.5f); canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
                path.moveTo(8f, 10.5f); path.lineTo(8f, 7.5f)
                rect.set(8f, 3.5f, 16f, 11.5f); path.arcTo(rect, 180f, 145f, false)
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(12f, 15.2f, 1.3f, fillPaint)
            }

            FlatIcon.KEY_CREDENTIAL -> {
                canvas.drawCircle(8.5f, 12f, 4.2f, strokePaint)
                canvas.drawLine(12.7f, 12f, 20.8f, 12f, strokePaint)
                canvas.drawLine(17.5f, 12f, 17.5f, 15.2f, strokePaint)
                canvas.drawLine(20.2f, 12f, 20.2f, 14.5f, strokePaint)
            }

            FlatIcon.POWER -> {
                canvas.drawLine(12f, 3.5f, 12f, 11.5f, strokePaint)
                rect.set(5f, 5.5f, 19f, 19.5f)
                canvas.drawArc(rect, -52f, 284f, false, strokePaint)
            }

            FlatIcon.SLEEP_MOON -> {
                path.moveTo(19.2f, 14.5f)
                path.cubicTo(17.2f, 19f, 11.5f, 21f, 7.2f, 18.2f)
                path.cubicTo(3.5f, 15.8f, 3f, 10f, 6.2f, 6.4f)
                path.cubicTo(8f, 4.4f, 10.6f, 3.6f, 13f, 4.1f)
                path.cubicTo(9.8f, 6.8f, 10.2f, 12.2f, 13.8f, 14.2f)
                path.cubicTo(15.6f, 15.2f, 17.6f, 15.1f, 19.2f, 14.5f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.RESTART_SPIN -> {
                rect.set(4.8f, 4.8f, 19.2f, 19.2f)
                canvas.drawArc(rect, -35f, 255f, false, strokePaint)
                path.moveTo(18.5f, 4.5f); path.lineTo(19.5f, 9.2f); path.lineTo(14.8f, 8.8f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.WIFI_SIGNAL -> {
                rect.set(3.2f, 5.2f, 20.8f, 22.8f); canvas.drawArc(rect, -135f, 90f, false, strokePaint)
                rect.set(6.4f, 8.8f, 17.6f, 20f); canvas.drawArc(rect, -135f, 90f, false, strokePaint)
                rect.set(9.4f, 12.2f, 14.6f, 17.4f); canvas.drawArc(rect, -135f, 90f, false, strokePaint)
                canvas.drawCircle(12f, 18.2f, 1.4f, fillPaint)
            }

            FlatIcon.GLOBE_NET -> {
                canvas.drawCircle(12f, 12f, 8.5f, strokePaint)
                canvas.drawLine(3.8f, 12f, 20.2f, 12f, strokePaint)
                rect.set(8.2f, 3.6f, 15.8f, 20.4f); canvas.drawOval(rect, strokePaint)
            }

            FlatIcon.SPEED_GAUGE -> {
                rect.set(3.5f, 5f, 20.5f, 22f)
                canvas.drawArc(rect, -195f, 210f, false, strokePaint)
                canvas.drawLine(12f, 14.5f, 16.5f, 9.5f, strokePaint)
                canvas.drawCircle(12f, 14.5f, 1.6f, fillPaint)
            }

            FlatIcon.CLIPBOARD -> {
                rect.set(5f, 5f, 19f, 20.5f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                rect.set(8.8f, 3f, 15.2f, 6.8f); canvas.drawRoundRect(rect, 1.4f, 1.4f, strokePaint)
                canvas.drawLine(8.5f, 11.2f, 15.5f, 11.2f, strokePaint)
                canvas.drawLine(8.5f, 15.2f, 13.8f, 15.2f, strokePaint)
            }

            FlatIcon.STAR_FILLED -> {
                path.moveTo(12f, 3.6f)
                path.lineTo(14.6f, 8.9f); path.lineTo(20.4f, 9.7f)
                path.lineTo(16.2f, 13.8f); path.lineTo(17.2f, 19.6f)
                path.lineTo(12f, 16.8f); path.lineTo(6.8f, 19.6f)
                path.lineTo(7.8f, 13.8f); path.lineTo(3.6f, 9.7f)
                path.lineTo(9.4f, 8.9f); path.close()
                canvas.drawPath(path, fillPaint)
            }

            FlatIcon.TRASH_BIN -> {
                canvas.drawLine(4.5f, 6.5f, 19.5f, 6.5f, strokePaint)
                rect.set(9f, 3.5f, 15f, 6.5f); canvas.drawRoundRect(rect, 1.2f, 1.2f, strokePaint)
                path.moveTo(6.2f, 6.5f); path.lineTo(7.2f, 19f)
                path.quadTo(7.4f, 20.5f, 9f, 20.5f); path.lineTo(15f, 20.5f)
                path.quadTo(16.6f, 20.5f, 16.8f, 19f); path.lineTo(17.8f, 6.5f)
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(10.2f, 10.5f, 10.2f, 16.8f, strokePaint)
                canvas.drawLine(13.8f, 10.5f, 13.8f, 16.8f, strokePaint)
            }

            FlatIcon.EDIT_PEN -> {
                path.moveTo(4.5f, 19.5f); path.lineTo(5.6f, 14.8f); path.lineTo(15.6f, 4.8f)
                path.quadTo(16.8f, 3.6f, 18f, 4.8f); path.lineTo(19.2f, 6f)
                path.quadTo(20.4f, 7.2f, 19.2f, 8.4f); path.lineTo(9.2f, 18.4f); path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.SEARCH_LENS -> {
                canvas.drawCircle(10.8f, 10.8f, 6.2f, strokePaint)
                canvas.drawLine(15.5f, 15.5f, 20.2f, 20.2f, strokePaint)
            }

            FlatIcon.INFO_CIRCLE -> {
                canvas.drawCircle(12f, 12f, 8.5f, strokePaint)
                canvas.drawCircle(12f, 8.2f, 1.1f, fillPaint)
                canvas.drawLine(12f, 11.2f, 12f, 16.6f, strokePaint)
            }

            FlatIcon.CHECK_CIRCLE -> {
                canvas.drawCircle(12f, 12f, 8.5f, strokePaint)
                path.moveTo(8.2f, 12.2f); path.lineTo(10.8f, 14.8f); path.lineTo(16.2f, 9.2f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.CLOSE_X -> {
                canvas.drawLine(6.2f, 6.2f, 17.8f, 17.8f, strokePaint)
                canvas.drawLine(17.8f, 6.2f, 6.2f, 17.8f, strokePaint)
            }

            FlatIcon.ARROW_BACK -> {
                canvas.drawLine(18.5f, 12f, 5.8f, 12f, strokePaint)
                path.moveTo(11f, 6.8f); path.lineTo(5.5f, 12f); path.lineTo(11f, 17.2f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.CHEVRON_RIGHT -> {
                path.moveTo(9.2f, 6.5f); path.lineTo(14.8f, 12f); path.lineTo(9.2f, 17.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.CROSSHAIR_AIM -> {
                canvas.drawCircle(12f, 12f, 6.8f, strokePaint)
                canvas.drawCircle(12f, 12f, 1.5f, fillPaint)
                canvas.drawLine(12f, 2.8f, 12f, 6.5f, strokePaint)
                canvas.drawLine(12f, 17.5f, 12f, 21.2f, strokePaint)
                canvas.drawLine(2.8f, 12f, 6.5f, 12f, strokePaint)
                canvas.drawLine(17.5f, 12f, 21.2f, 12f, strokePaint)
            }

            FlatIcon.KEYMAP_BUTTONS -> {
                // Clean 2D touch button mapping glyph (virtual stick + A/B action circles)
                canvas.drawCircle(8f, 13.5f, 4.5f, strokePaint)
                canvas.drawCircle(8f, 13.5f, 1.5f, fillPaint)
                canvas.drawCircle(17.2f, 8.2f, 2.6f, strokePaint)
                canvas.drawCircle(17.8f, 16.2f, 2.6f, strokePaint)
            }

            FlatIcon.FOLDER_OPEN -> {
                path.moveTo(3.2f, 7f); path.quadTo(3.2f, 5.2f, 5f, 5.2f)
                path.lineTo(9.5f, 5.2f); path.lineTo(11.3f, 7.5f); path.lineTo(19f, 7.5f)
                path.quadTo(20.8f, 7.5f, 20.8f, 9.2f); path.lineTo(20.8f, 17.4f)
                path.quadTo(20.8f, 19.2f, 19f, 19.2f); path.lineTo(5f, 19.2f)
                path.quadTo(3.2f, 19.2f, 3.2f, 17.4f); path.close()
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.UPLOAD_ARROW -> {
                canvas.drawLine(12f, 16f, 12f, 5f, strokePaint)
                path.moveTo(7.5f, 9.2f); path.lineTo(12f, 4.8f); path.lineTo(16.5f, 9.2f)
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(4.5f, 16.5f); path.lineTo(4.5f, 18.5f); path.quadTo(4.5f, 20f, 6f, 20f)
                path.lineTo(18f, 20f); path.quadTo(19.5f, 20f, 19.5f, 18.5f); path.lineTo(19.5f, 16.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.DOWNLOAD_ARROW -> {
                canvas.drawLine(12f, 4.8f, 12f, 15.5f, strokePaint)
                path.moveTo(7.5f, 11.2f); path.lineTo(12f, 15.8f); path.lineTo(16.5f, 11.2f)
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(4.5f, 16.5f); path.lineTo(4.5f, 18.5f); path.quadTo(4.5f, 20f, 6f, 20f)
                path.lineTo(18f, 20f); path.quadTo(19.5f, 20f, 19.5f, 18.5f); path.lineTo(19.5f, 16.5f)
                canvas.drawPath(path, strokePaint)
            }

            FlatIcon.CAMERA_SNAP -> {
                rect.set(3.2f, 6.8f, 20.8f, 19f); canvas.drawRoundRect(rect, 2.8f, 2.8f, strokePaint)
                path.moveTo(8.2f, 6.8f); path.lineTo(9.6f, 4.4f); path.lineTo(14.4f, 4.4f); path.lineTo(15.8f, 6.8f)
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(12f, 12.9f, 3.2f, strokePaint)
            }

            FlatIcon.SETTINGS_GEAR -> {
                canvas.drawCircle(12f, 12f, 3.5f, strokePaint)
                canvas.drawCircle(12f, 12f, 7.6f, strokePaint)
                canvas.drawLine(12f, 2.6f, 12f, 4.4f, strokePaint)
                canvas.drawLine(12f, 19.6f, 12f, 21.4f, strokePaint)
                canvas.drawLine(2.6f, 12f, 4.4f, 12f, strokePaint)
                canvas.drawLine(19.6f, 12f, 21.4f, 12f, strokePaint)
            }

            FlatIcon.HELP_CIRCLE -> {
                canvas.drawCircle(12f, 12f, 8.5f, strokePaint)
                path.moveTo(9.4f, 9.4f)
                path.cubicTo(9.4f, 7.4f, 14.6f, 7.4f, 14.6f, 9.8f)
                path.cubicTo(14.6f, 11.4f, 12f, 11.8f, 12f, 13.6f)
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(12f, 16.5f, 1.1f, fillPaint)
            }

            FlatIcon.LINK_CHAIN -> {
                rect.set(3.5f, 8.5f, 12.2f, 15.5f); canvas.drawRoundRect(rect, 3.5f, 3.5f, strokePaint)
                rect.set(11.8f, 8.5f, 20.5f, 15.5f); canvas.drawRoundRect(rect, 3.5f, 3.5f, strokePaint)
            }

            FlatIcon.DESKTOP_PC -> {
                rect.set(2.8f, 4f, 21.2f, 16.2f); canvas.drawRoundRect(rect, 2.4f, 2.4f, strokePaint)
                canvas.drawLine(8.2f, 19.8f, 15.8f, 19.8f, strokePaint)
                canvas.drawLine(12f, 16.2f, 12f, 19.8f, strokePaint)
            }

            FlatIcon.PHONE_DEVICE -> {
                rect.set(6.5f, 2.8f, 17.5f, 21.2f); canvas.drawRoundRect(rect, 2.8f, 2.8f, strokePaint)
                canvas.drawLine(10.2f, 18.2f, 13.8f, 18.2f, strokePaint)
            }

            FlatIcon.CLOUD_RELAY -> {
                path.moveTo(7.2f, 17.8f)
                path.lineTo(17.2f, 17.8f)
                path.cubicTo(20f, 17.8f, 20.8f, 14.2f, 18.2f, 12.8f)
                path.cubicTo(18.5f, 8.8f, 14.4f, 6.2f, 11f, 7.8f)
                path.cubicTo(8.4f, 7.6f, 6.8f, 9.6f, 6.8f, 11.8f)
                path.cubicTo(4f, 12.4f, 4.2f, 17.8f, 7.2f, 17.8f)
                canvas.drawPath(path, strokePaint)
            }
        }

        canvas.restore()
    }
}
