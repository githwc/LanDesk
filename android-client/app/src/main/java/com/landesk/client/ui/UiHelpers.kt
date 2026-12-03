package com.landesk.client.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue

object UiColors {
    // Matching Midnight Indigo + Electric Cyan + Mint flat palette with PC App
    val BG_PRIMARY = Color.parseColor("#0D101B")
    val BG_CARD = Color.parseColor("#181D2F")
    val BG_CARD_ALT = Color.parseColor("#1F263D")
    val BORDER = Color.parseColor("#2A3352")
    val TEXT_PRIMARY = Color.parseColor("#F8FAFC")
    val TEXT_SECONDARY = Color.parseColor("#94A3B8")
    val ACCENT_BLUE = Color.parseColor("#38BDF8")
    val ACCENT_INDIGO = Color.parseColor("#6366F1")
    val ACCENT_BLUE_BTN = Color.parseColor("#6366F1")
    val ACCENT_GREEN = Color.parseColor("#10B981")
    val ACCENT_GREEN_BG = Color.parseColor("#064E3B")
    val ACCENT_AMBER = Color.parseColor("#F59E0B")
    val ACCENT_AMBER_BG = Color.parseColor("#422006")
    val ACCENT_RED = Color.parseColor("#E11D48")
    val OVERLAY_DARK = Color.parseColor("#CC111626")
}

fun Context.dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

fun Context.roundedBg(
    fillColor: Int,
    radiusDp: Int = 14,
    strokeColor: Int? = null,
    strokeWidthDp: Int = 1
): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), strokeColor)
        }
    }
}

fun Context.gradientPillBg(
    startColor: Int = Color.parseColor("#6366F1"),
    endColor: Int = Color.parseColor("#06B6D4"),
    radiusDp: Int = 12
): GradientDrawable {
    return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(startColor, endColor)).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
    }
}
