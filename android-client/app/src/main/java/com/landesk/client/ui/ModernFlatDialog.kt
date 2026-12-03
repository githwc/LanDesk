package com.landesk.client.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

enum class ModernDialogTheme { LIGHT, DARK }

data class ModernActionOption(
    val icon: FlatIcon,
    val title: String,
    val subtitle: String = "",
    val accentColor: Int? = null,
    val isDanger: Boolean = false,
    val onClick: () -> Unit
)

/**
 * Unified LanDesk v6.0.0 Modern Flat 2D Dialog & Sheet System.
 * Replaces ALL legacy stock Android AlertDialog.Builder dialogs across HomeActivity,
 * RemoteDesktopActivity, OperationDrawerView, KeyboardPanelView, and FileTransferDialog!
 * - Zero stock Android grey/Material2 dialog chrome
 * - Crisp 2D vector FlatIconView badges (zero skeuomorphic emojis!)
 * - Supports cohesive LIGHT (Home/Device Detail) & DARK (Remote Control) flat themes
 * - Subtle spring entrance animation & responsive phone/tablet landscape width cap
 */
object ModernFlatDialog {

    data class Palette(
        val cardBg: Int,
        val cardBorder: Int,
        val surfaceBg: Int,
        val surfaceBorder: Int,
        val titleColor: Int,
        val bodyColor: Int,
        val mutedColor: Int,
        val accent: Int,
        val accentSoftBg: Int,
        val danger: Int,
        val dangerSoftBg: Int,
        val neutralBtnBg: Int,
        val neutralBtnText: Int,
        val inputBg: Int,
        val inputBorder: Int,
        val inputHint: Int
    )

    fun palette(theme: ModernDialogTheme): Palette = when (theme) {
        ModernDialogTheme.LIGHT -> Palette(
            cardBg = Color.parseColor("#FFFFFF"),
            cardBorder = Color.parseColor("#E2E8F0"),
            surfaceBg = Color.parseColor("#F5F7FA"),
            surfaceBorder = Color.parseColor("#E5E9F0"),
            titleColor = Color.parseColor("#0F172A"),
            bodyColor = Color.parseColor("#334155"),
            mutedColor = Color.parseColor("#64748B"),
            accent = Color.parseColor("#2563EB"),
            accentSoftBg = Color.parseColor("#EFF6FF"),
            danger = Color.parseColor("#DC2626"),
            dangerSoftBg = Color.parseColor("#FEF2F2"),
            neutralBtnBg = Color.parseColor("#F1F5F9"),
            neutralBtnText = Color.parseColor("#334155"),
            inputBg = Color.parseColor("#F8FAFC"),
            inputBorder = Color.parseColor("#CBD5E1"),
            inputHint = Color.parseColor("#94A3B8")
        )
        ModernDialogTheme.DARK -> Palette(
            cardBg = Color.parseColor("#131824"),
            cardBorder = Color.parseColor("#263046"),
            surfaceBg = Color.parseColor("#1B2232"),
            surfaceBorder = Color.parseColor("#2B354D"),
            titleColor = Color.parseColor("#F8FAFC"),
            bodyColor = Color.parseColor("#CBD5E1"),
            mutedColor = Color.parseColor("#94A3B8"),
            accent = Color.parseColor("#3B82F6"),
            accentSoftBg = Color.parseColor("#1E3A5F"),
            danger = Color.parseColor("#EF4444"),
            dangerSoftBg = Color.parseColor("#3A1A20"),
            neutralBtnBg = Color.parseColor("#1F2739"),
            neutralBtnText = Color.parseColor("#CBD5E1"),
            inputBg = Color.parseColor("#0E131D"),
            inputBorder = Color.parseColor("#334155"),
            inputHint = Color.parseColor("#64748B")
        )
    }

    fun makeStyledInput(
        context: Context,
        theme: ModernDialogTheme,
        hintText: String = "",
        initialText: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true
    ): EditText {
        val p = palette(theme)
        return EditText(context).apply {
            hint = hintText
            setText(initialText)
            setSelection(initialText.length)
            this.inputType = inputType
            isSingleLine = singleLine
            textSize = 14f
            setTextColor(p.titleColor)
            setHintTextColor(p.inputHint)
            background = context.roundedBg(p.inputBg, 12, p.inputBorder, 1)
            setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
        }
    }

    fun makeFlatButton(
        context: Context,
        label: String,
        bgColor: Int,
        textColor: Int,
        borderColor: Int? = null,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        background = context.roundedBg(bgColor, 12, borderColor, 1)
        setPadding(context.dp(16), context.dp(11), context.dp(16), context.dp(11))
        setOnClickListener { onClick() }
    }

    fun showCustom(
        context: Context,
        theme: ModernDialogTheme,
        title: String,
        subtitle: String? = null,
        icon: FlatIcon? = null,
        iconAccentColor: Int? = null,
        contentView: View? = null,
        positiveLabel: String? = null,
        positiveDanger: Boolean = false,
        onPositive: ((Dialog) -> Unit)? = null,
        negativeLabel: String? = null,
        onNegative: ((Dialog) -> Unit)? = null,
        neutralLabel: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        cancelable: Boolean = true,
        maxWidthDp: Int = 440,
        onDismiss: (() -> Unit)? = null
    ): Dialog {
        val p = palette(theme)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBg(p.cardBg, 22, p.cardBorder, 1)
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(18))
            elevation = context.dp(16).toFloat()
        }

        // Header with optional 2D flat icon badge + title + close X
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (icon != null) {
            val tint = iconAccentColor ?: if (positiveDanger) p.danger else p.accent
            val softBg = if (positiveDanger) p.dangerSoftBg else Color.argb(
                if (theme == ModernDialogTheme.LIGHT) 26 else 44,
                Color.red(tint), Color.green(tint), Color.blue(tint)
            )
            val badge = FrameLayout(context).apply {
                background = context.roundedBg(softBg, 11)
                val iv = FlatIconView(context, icon, tint, 1.85f)
                addView(iv, FrameLayout.LayoutParams(context.dp(19), context.dp(19), Gravity.CENTER))
            }
            header.addView(badge, LinearLayout.LayoutParams(context.dp(36), context.dp(36)).apply {
                rightMargin = context.dp(12)
            })
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.titleColor)
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(p.mutedColor)
                setPadding(0, context.dp(2), 0, 0)
            })
        }
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (cancelable) {
            val closeBtn = FrameLayout(context).apply {
                background = context.roundedBg(p.neutralBtnBg, 14)
                addView(
                    FlatIconView(context, FlatIcon.CLOSE_X, p.mutedColor, 1.85f),
                    FrameLayout.LayoutParams(context.dp(14), context.dp(14), Gravity.CENTER)
                )
                setOnClickListener { dialog.dismiss() }
            }
            header.addView(closeBtn, LinearLayout.LayoutParams(context.dp(28), context.dp(28)).apply {
                leftMargin = context.dp(8)
            })
        }
        card.addView(header)

        if (contentView != null) {
            val scroll = ScrollView(context).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = true
                addView(contentView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = context.dp(14)
            })
        }

        // Bottom flat button row
        if (positiveLabel != null || negativeLabel != null || neutralLabel != null) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (neutralLabel != null) {
                btnRow.addView(
                    makeFlatButton(context, neutralLabel, p.neutralBtnBg, p.mutedColor, p.surfaceBorder) {
                        if (onNeutral != null) onNeutral(dialog) else dialog.dismiss()
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = context.dp(8)
                    }
                )
            }
            btnRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            if (negativeLabel != null) {
                btnRow.addView(
                    makeFlatButton(context, negativeLabel, p.neutralBtnBg, p.neutralBtnText, p.surfaceBorder) {
                        if (onNegative != null) onNegative(dialog) else dialog.dismiss()
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = if (positiveLabel != null) context.dp(8) else 0
                    }
                )
            }
            if (positiveLabel != null) {
                val bg = if (positiveDanger) p.danger else p.accent
                btnRow.addView(
                    makeFlatButton(context, positiveLabel, bg, Color.WHITE) {
                        if (onPositive != null) onPositive(dialog) else dialog.dismiss()
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
            card.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(16)
            })
        }

        val wrapper = FrameLayout(context).apply {
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        dialog.setContentView(wrapper)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = context.resources.displayMetrics
            val maxW = minOf((dm.widthPixels * 0.92f).toInt(), context.dp(maxWidthDp))
            val maxH = (dm.heightPixels * 0.88f).toInt()
            setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(if (theme == ModernDialogTheme.LIGHT) 0.38f else 0.56f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            // Enforce max height on short landscape phones
            card.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                if (bottom - top > maxH) {
                    val lp = card.layoutParams
                    lp.height = maxH
                    card.layoutParams = lp
                }
            }
        }

        if (onDismiss != null) {
            dialog.setOnDismissListener { onDismiss() }
        }

        dialog.show()

        // Smooth young micro-spring entrance
        card.scaleX = 0.93f
        card.scaleY = 0.93f
        card.alpha = 0f
        card.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(190)
            .setInterpolator(OvershootInterpolator(0.85f))
            .start()

        return dialog
    }

    fun showConfirm(
        context: Context,
        theme: ModernDialogTheme,
        title: String,
        message: String,
        icon: FlatIcon = FlatIcon.INFO_CIRCLE,
        positiveLabel: String = "确定",
        negativeLabel: String = "取消",
        danger: Boolean = false,
        onConfirm: () -> Unit
    ): Dialog {
        val p = palette(theme)
        val body = TextView(context).apply {
            text = message
            textSize = 13.5f
            setTextColor(p.bodyColor)
            setLineSpacing(context.dp(4).toFloat(), 1f)
        }
        return showCustom(
            context = context,
            theme = theme,
            title = title,
            icon = icon,
            contentView = body,
            positiveLabel = positiveLabel,
            positiveDanger = danger,
            onPositive = { dlg -> dlg.dismiss(); onConfirm() },
            negativeLabel = negativeLabel
        )
    }

    fun showInfo(
        context: Context,
        theme: ModernDialogTheme,
        title: String,
        message: String,
        subtitle: String? = null,
        icon: FlatIcon = FlatIcon.INFO_CIRCLE,
        monospace: Boolean = false,
        positiveLabel: String = "知道了",
        neutralLabel: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null
    ): Dialog {
        val p = palette(theme)
        val body = TextView(context).apply {
            text = message
            textSize = if (monospace) 12.2f else 13.3f
            if (monospace) typeface = Typeface.MONOSPACE
            setTextColor(p.bodyColor)
            setLineSpacing(context.dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
            background = context.roundedBg(p.surfaceBg, 13, p.surfaceBorder, 1)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        }
        return showCustom(
            context = context,
            theme = theme,
            title = title,
            subtitle = subtitle,
            icon = icon,
            contentView = body,
            positiveLabel = positiveLabel,
            neutralLabel = neutralLabel,
            onNeutral = onNeutral
        )
    }

    fun showActionSheet(
        context: Context,
        theme: ModernDialogTheme,
        title: String,
        subtitle: String? = null,
        icon: FlatIcon = FlatIcon.MORE_GRID,
        options: List<ModernActionOption>,
        onDismiss: (() -> Unit)? = null
    ): Dialog {
        val p = palette(theme)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: Dialog? = null

        options.forEachIndexed { idx, opt ->
            val tint = opt.accentColor ?: if (opt.isDanger) p.danger else p.accent
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBg(
                    if (opt.isDanger) p.dangerSoftBg else p.surfaceBg,
                    14,
                    if (opt.isDanger) Color.argb(60, Color.red(p.danger), Color.green(p.danger), Color.blue(p.danger)) else p.surfaceBorder,
                    1
                )
                setPadding(context.dp(13), context.dp(12), context.dp(13), context.dp(12))
                setOnClickListener {
                    dlgRef?.dismiss()
                    opt.onClick()
                }
            }
            val iconBox = FrameLayout(context).apply {
                val boxBg = Color.argb(
                    if (theme == ModernDialogTheme.LIGHT) 24 else 40,
                    Color.red(tint), Color.green(tint), Color.blue(tint)
                )
                background = context.roundedBg(boxBg, 10)
                addView(
                    FlatIconView(context, opt.icon, tint, 1.8f),
                    FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER)
                )
            }
            row.addView(iconBox, LinearLayout.LayoutParams(context.dp(34), context.dp(34)).apply {
                rightMargin = context.dp(12)
            })
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = opt.title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (opt.isDanger) p.danger else p.titleColor)
            })
            if (opt.subtitle.isNotBlank()) {
                col.addView(TextView(context).apply {
                    text = opt.subtitle
                    textSize = 11.5f
                    setTextColor(p.mutedColor)
                    setPadding(0, context.dp(2), 0, 0)
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(
                FlatIconView(context, FlatIcon.CHEVRON_RIGHT, p.mutedColor, 1.7f),
                LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply { leftMargin = context.dp(8) }
            )
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < options.lastIndex) bottomMargin = context.dp(8)
            })
        }

        dlgRef = showCustom(
            context = context,
            theme = theme,
            title = title,
            subtitle = subtitle,
            icon = icon,
            contentView = list,
            negativeLabel = "取消",
            onDismiss = onDismiss
        )
        return dlgRef
    }

    fun showInput(
        context: Context,
        theme: ModernDialogTheme,
        title: String,
        subtitle: String? = null,
        icon: FlatIcon = FlatIcon.EDIT_PEN,
        hint: String = "",
        initialValue: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        positiveLabel: String = "保存",
        negativeLabel: String = "取消",
        neutralLabel: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        onConfirm: (String) -> Unit
    ): Dialog {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val input = makeStyledInput(context, theme, hint, initialValue, inputType)
        box.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return showCustom(
            context = context,
            theme = theme,
            title = title,
            subtitle = subtitle,
            icon = icon,
            contentView = box,
            positiveLabel = positiveLabel,
            onPositive = { dlg ->
                val v = input.text.toString()
                dlg.dismiss()
                onConfirm(v)
            },
            negativeLabel = negativeLabel,
            neutralLabel = neutralLabel,
            onNeutral = onNeutral
        )
    }
}
