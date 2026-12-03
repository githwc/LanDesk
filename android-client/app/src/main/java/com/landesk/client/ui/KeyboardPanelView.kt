package com.landesk.client.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.*
import com.landesk.client.input.HardwareInputMapper
import com.landesk.client.protocol.KeyAction
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 网易 UU 远程风格底部三标签键盘面板 (v3.7 全面重构版):
 *   1) 点击「键盘」默认直接进入【输入法】并自动拉起手机系统输入法（搜狗/Gboard等），顶部栏紧贴系统输入法上方，支持中英文实时直输！
 *   2) 【快捷键】完全对标 UU 远程双排卡片网格（编辑/截图/Caps Lock/复制/粘贴/剪切/全选/撤销/保存/Win/显示桌面/切换窗口/锁定屏幕），支持自定义增删！
 *   3) 【电脑键盘】完全对标 UU 远程双页布局（第1页 1-0/QWERTY/Space/Enter；第2页 符号/F1-F12/PrtScr/ScrLK/Pause/Esc/Tab/Ins/Home/PgUp/Del/End/PgDn/Caps/方向键），
 *      支持在键盘区域直接左右跟手滑动切页 + 点击底部分页条切页 + 组合键模式！
 *   4) 全键位按下高亮反馈 + 缩放回弹动效 + 默认开启触感震动反馈（可在「操作 -> 操控与光标」中自由开关）。
 */
class KeyboardPanelView(
    context: Context,
    private val onSendKey: (action: Byte, modifiers: Int, vk: Int) -> Unit,
    private val onSendText: (String) -> Unit,
    private val onSendShortcut: (String) -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    enum class KbTab { IME, SHORTCUTS, PC_KEYBOARD }

    data class ShortcutEntry(
        val keyTitle: String,
        val label: String,
        val shortcutCmd: String = "", // Built-in named shortcut (e.g. CTRL_C, LOCK_PC)
        val modMask: Int = 0,         // Custom combo modifier mask (1=Ctrl,2=Alt,4=Shift,8=Win)
        val vkCode: Int = 0           // Custom combo VK code
    )

    private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val uiHandler = Handler(Looper.getMainLooper())

    private var currentTab = KbTab.IME
    private var pcKeyPage = 0
    private var comboMode = false
    private var hapticEnabled = true
    private var imeInsetVisible = false
    private var imeWasShownSinceOpen = false

    private var modCtrl = false
    private var modShift = false
    private var modAlt = false
    private var modWin = false

    private val tabCols = mutableMapOf<KbTab, View>()
    private val tabTextViews = mutableMapOf<KbTab, TextView>()
    private lateinit var tabUnderlineIndicator: View
    private lateinit var tabRowContainer: FrameLayout
    private lateinit var centerTabsView: LinearLayout
    private lateinit var closeBtnView: TextView
    private var lastAppliedCloseMarginEndPx: Int = -1

    private lateinit var contentContainer: FrameLayout
    private lateinit var imePanel: LinearLayout
    private lateinit var imeReopenHint: TextView
    private lateinit var directImeInput: DirectImeEditText
    private lateinit var shortcutsPanel: ScrollView
    private lateinit var shortcutsGridContainer: LinearLayout
    private lateinit var pcKbPanel: LinearLayout
    private lateinit var pcPager: HorizontalKeyboardPager
    private lateinit var dotPage0: View
    private lateinit var dotPage1: View

    private lateinit var comboBoxIcon: TextView
    private lateinit var btnCtrl: View
    private lateinit var btnShift: View
    private lateinit var btnAlt: View
    private lateinit var btnWin: View
    private lateinit var winLogoView: WinLogoView

    private val shortcutPrefs = context.getSharedPreferences("landesk_custom_shortcuts_v1", Context.MODE_PRIVATE)
    private val shortcuts = mutableListOf<ShortcutEntry>()

    private val vibrator: Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Exception) {
        null
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#F5171A22"))
        isClickable = true
        isFocusable = true

        loadShortcuts()

        // Top UU Tab Header (44dp height, #1F232C dark header)
        addView(buildTopTabHeader(), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Subtle 1px separator below tab bar
        addView(View(context).apply { setBackgroundColor(Color.parseColor("#2B303D")) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        contentContainer = FrameLayout(context)
        imePanel = buildImePanel()
        shortcutsPanel = buildShortcutsPanel()
        pcKbPanel = buildPcKeyboardPanel()

        contentContainer.addView(imePanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(shortcutsPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentContainer.addView(pcKbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        addView(contentContainer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        switchTab(KbTab.IME, animate = false, showImeIfNeeded = false)
    }

    fun setHapticEnabled(enabled: Boolean) {
        hapticEnabled = enabled
    }

    fun isHapticEnabled(): Boolean = hapticEnabled

    /**
     * Called whenever user taps the right-rail 「键盘」 icon:
     * Opens directly on the 【输入法】 tab and immediately pops the phone's system IME (exact UU Image 4 flow!).
     */
    fun openDefaultImeMode() {
        imeWasShownSinceOpen = false
        switchTab(KbTab.IME, animate = false, showImeIfNeeded = true)
    }

    /**
     * Called by RemoteDesktopActivity's WindowInsetsCompat.Type.ime() listener whenever system IME height changes.
     * Auto-dismisses the entire keyboard panel when the user manually collapses the phone IME on the 「输入法」 tab!
     */
    fun onSystemImeVisibilityChanged(visible: Boolean) {
        val prevVisible = imeInsetVisible
        imeInsetVisible = visible
        if (visible) {
            if (currentTab == KbTab.IME && visibility == VISIBLE) {
                imeWasShownSinceOpen = true
            }
            imeReopenHint.visibility = GONE
        } else {
            if (currentTab == KbTab.IME && visibility == VISIBLE && (imeWasShownSinceOpen || prevVisible)) {
                imeWasShownSinceOpen = false
                directImeInput.flushPendingTextIfAny()
                onClose()
            } else if (currentTab == KbTab.IME) {
                imeReopenHint.visibility = VISIBLE
            }
        }
    }

    fun hideSoftIme() {
        try {
            imeWasShownSinceOpen = false
            directImeInput.flushPendingTextIfAny()
            directImeInput.clearFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(directImeInput.windowToken ?: windowToken, 0)
        } catch (_: Exception) {}
    }

    private fun showSoftImeNow() {
        directImeInput.isFocusable = true
        directImeInput.isFocusableInTouchMode = true
        directImeInput.requestFocus()
        val trigger = {
            try {
                if (currentTab == KbTab.IME && visibility == VISIBLE) {
                    directImeInput.requestFocus()
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(directImeInput, InputMethodManager.SHOW_IMPLICIT)
                }
            } catch (_: Exception) {}
        }
        post(trigger)
        // Secondary post handles cases where window focus transitions right after panel becomes VISIBLE
        postDelayed(trigger, 110)
    }

    private fun triggerKeyHaptic(strong: Boolean = false) {
        if (!hapticEnabled) return
        val vib = vibrator ?: return
        try {
            if (!vib.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val effectId = if (strong) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_CLICK
                vib.vibrate(VibrationEffect.createPredefined(effectId))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(if (strong) 18L else 12L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(if (strong) 18L else 12L)
            }
        } catch (_: Exception) {}
    }

    private fun triggerLightTickHaptic() {
        if (!hapticEnabled) return
        val vib = vibrator ?: return
        try {
            if (!vib.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(8L, 120))
            }
        } catch (_: Exception) {}
    }

    // ==================== TOP TAB HEADER (EXACT UU IMAGES 4/5/6/8) ====================

    private fun buildTopTabHeader(): View {
        tabRowContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#21252E"))
            minimumHeight = context.dp(44)
        }

        val centerTabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        centerTabsView = centerTabs

        val items = listOf(
            KbTab.IME to "输入法",
            KbTab.SHORTCUTS to "快捷键",
            KbTab.PC_KEYBOARD to "电脑键盘"
        )
        for ((tab, title) in items) {
            val tv = TextView(context).apply {
                text = title
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(context.dp(34), context.dp(10), context.dp(34), context.dp(10))
                setOnClickListener {
                    triggerLightTickHaptic()
                    if (tab == KbTab.IME && currentTab == KbTab.IME) {
                        showSoftImeNow()
                    } else {
                        switchTab(tab, animate = true, showImeIfNeeded = (tab == KbTab.IME))
                    }
                }
            }
            tabCols[tab] = tv
            tabTextViews[tab] = tv
            centerTabs.addView(tv, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(44)))
        }
        tabRowContainer.addView(
            centerTabs,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(44), Gravity.CENTER)
        )

        // Smooth sliding blue underline bar aligned with active tab
        tabUnderlineIndicator = View(context).apply {
            background = context.roundedBg(Color.parseColor("#2F7CF6"), 2)
        }
        tabRowContainer.addView(
            tabUnderlineIndicator,
            FrameLayout.LayoutParams(context.dp(50), context.dp(3), Gravity.BOTTOM or Gravity.START)
        )

        // Right Circular White/Silver Close Button (✕)
        closeBtnView = TextView(context).apply {
            text = "✕"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D2028"))
            gravity = Gravity.CENTER
            background = context.roundedBg(Color.parseColor("#DCE0E6"), 14)
            setOnClickListener {
                triggerLightTickHaptic()
                hideSoftIme()
                onClose()
            }
        }
        lastAppliedCloseMarginEndPx = context.dp(14)
        tabRowContainer.addView(
            closeBtnView,
            FrameLayout.LayoutParams(context.dp(26), context.dp(26), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = lastAppliedCloseMarginEndPx
            }
        )

        return tabRowContainer
    }

    fun getTopHeaderHeightPx(): Int = if (::tabRowContainer.isInitialized && tabRowContainer.height > 0) {
        tabRowContainer.height
    } else {
        context.dp(44)
    }

    /**
     * Dynamically shifts the top-right close/collapse button leftward whenever the right Liquid Glass rail
     * (or collapsed edge tab) overlaps the keyboard header strip, preventing any occlusion on phones/tablets!
     */
    fun updateCloseButtonRightClearance(
        rootWidthPx: Int,
        glassVisible: Boolean,
        glassLeftPx: Int,
        glassTopPx: Int,
        glassBottomPx: Int
    ) {
        if (!::closeBtnView.isInitialized || !::tabRowContainer.isInitialized) return
        val headerTop = top
        val headerBottom = headerTop + getTopHeaderHeightPx()
        val baseMarginEnd = context.dp(14)
        val clearance = context.dp(10)
        val targetMarginEnd = computeCloseButtonMarginEndPx(
            baseMarginEndPx = baseMarginEnd,
            headerTopPx = headerTop,
            headerBottomPx = headerBottom,
            rootWidthPx = rootWidthPx,
            panelPaddingRightPx = paddingRight,
            glassVisible = glassVisible,
            glassLeftPx = glassLeftPx,
            glassTopPx = glassTopPx,
            glassBottomPx = glassBottomPx,
            clearancePx = clearance
        )

        if (targetMarginEnd != lastAppliedCloseMarginEndPx) {
            lastAppliedCloseMarginEndPx = targetMarginEnd
            val lp = closeBtnView.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.marginEnd != targetMarginEnd) {
                lp.marginEnd = targetMarginEnd
                closeBtnView.layoutParams = lp
            }
        }

        // Guard narrow viewports: nudge centerTabs slightly left only if closeBtn would otherwise touch "电脑键盘"
        if (::centerTabsView.isInitialized && tabRowContainer.width > 0 && centerTabsView.width > 0) {
            val closeLeftInHeader = tabRowContainer.width - targetMarginEnd - closeBtnView.width.coerceAtLeast(context.dp(26))
            val tabsHalfW = centerTabsView.width / 2f
            val defaultTabsRight = tabRowContainer.width / 2f + tabsHalfW
            val overlap = (defaultTabsRight + context.dp(10) - closeLeftInHeader).coerceAtLeast(0f)
            val maxShiftLeft = (tabRowContainer.width / 2f - tabsHalfW - context.dp(8)).coerceAtLeast(0f)
            val targetShift = -overlap.coerceAtMost(maxShiftLeft)
            if (abs(centerTabsView.translationX - targetShift) > 0.5f) {
                centerTabsView.translationX = targetShift
                updateTabUnderline(currentTab, animate = false)
            }
        }
    }

    private fun updateTabUnderline(tab: KbTab, animate: Boolean) {
        val targetView = tabCols[tab] as? TextView ?: return
        val applyPos = {
            val parentView = targetView.parent as View
            val centerInParent = parentView.left + parentView.translationX + targetView.left + targetView.width / 2f
            val indicatorW = (targetView.paint.measureText(targetView.text.toString()) + context.dp(14)).roundToInt()
                .coerceAtLeast(context.dp(44))
            val lp = tabUnderlineIndicator.layoutParams
            if (lp.width != indicatorW) {
                lp.width = indicatorW
                tabUnderlineIndicator.layoutParams = lp
            }
            val destX = centerInParent - indicatorW / 2f
            if (animate) {
                tabUnderlineIndicator.animate()
                    .translationX(destX)
                    .setDuration(210)
                    .setInterpolator(easeOut)
                    .start()
            } else {
                tabUnderlineIndicator.animate().cancel()
                tabUnderlineIndicator.translationX = destX
            }
        }
        if (targetView.width > 0) applyPos() else targetView.post(applyPos)
    }

    // ==================== TAB 1: DIRECT STREAMING SYSTEM IME (UU IMAGE 4!) ====================

    private fun buildImePanel(): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#181B22"))
        }

        // Live-streaming invisible IME bridge EditText (1px full-width so Sogou/Xiaomi/Gboard voice input treats it as a real input target!)
        directImeInput = DirectImeEditText(
            context = context,
            onCommitText = { committed -> onSendText(committed) },
            onBackspace = { onSendKey(KeyAction.TAP, 0, HardwareInputMapper.VK_BACK) },
            onEnter = { onSendKey(KeyAction.TAP, 0, HardwareInputMapper.VK_RETURN) }
        )
        box.addView(directImeInput, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        // Compact subtle re-open bar shown ONLY if user manually collapsed the phone IME while on 输入法 tab
        imeReopenHint = TextView(context).apply {
            text = "点击此处唤起手机输入法（支持搜狗/语音/中文直输）"
            textSize = 12.5f
            setTextColor(Color.parseColor("#9CA3AF"))
            gravity = Gravity.CENTER
            background = context.roundedBg(Color.parseColor("#252A35"), 8, Color.parseColor("#353C4C"))
            setPadding(context.dp(18), context.dp(9), context.dp(18), context.dp(9))
            setOnClickListener {
                triggerLightTickHaptic()
                showSoftImeNow()
            }
            visibility = GONE
        }
        box.addView(
            imeReopenHint,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
                bottomMargin = context.dp(10)
            }
        )
        return box
    }

    // ==================== TAB 2: UU SHORTCUTS GRID (EXACT IMAGE 8 + CUSTOM EDIT!) ====================

    private fun buildShortcutsPanel(): ScrollView {
        shortcutsGridContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(12))
        }
        rebuildShortcutsGrid()

        return ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(shortcutsGridContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun rebuildShortcutsGrid() {
        shortcutsGridContainer.removeAllViews()
        val cols = 7
        // Slot 0 is the blue "✎ 编辑" action card, followed by all shortcuts
        val totalSlots = 1 + shortcuts.size
        val rowCount = (totalSlots + cols - 1) / cols

        for (r in 0 until rowCount) {
            val rowView = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (c in 0 until cols) {
                val slotIdx = r * cols + c
                val lp = LayoutParams(0, context.dp(60), 1f).apply {
                    setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                }
                if (slotIdx == 0) {
                    // Blue "✎ 编辑" Card (Exact match to UU Image 8!)
                    val editCard = LinearLayout(context).apply {
                        orientation = VERTICAL
                        gravity = Gravity.CENTER
                        background = makeKeyDrawable(Color.TRANSPARENT, Color.TRANSPARENT, 8)
                        addView(TextView(context).apply {
                            text = "✎"
                            textSize = 16f
                            setTextColor(Color.parseColor("#2F7CF6"))
                            gravity = Gravity.CENTER
                        })
                        addView(TextView(context).apply {
                            text = "编辑"
                            textSize = 12.5f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#2F7CF6"))
                            gravity = Gravity.CENTER
                            setPadding(0, context.dp(2), 0, 0)
                        })
                    }
                    attachTactileFeedback(
                        view = editCard,
                        normalBg = Color.TRANSPARENT,
                        pressedBg = Color.parseColor("#26344D"),
                        radiusDp = 8,
                        onTap = { showEditShortcutsDialog() }
                    )
                    rowView.addView(editCard, lp)
                } else {
                    val itemIdx = slotIdx - 1
                    if (itemIdx < shortcuts.size) {
                        val sc = shortcuts[itemIdx]
                        val card = LinearLayout(context).apply {
                            orientation = VERTICAL
                            gravity = Gravity.CENTER
                            setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
                            background = makeKeyDrawable(Color.parseColor("#282C36"), Color.parseColor("#333846"), 8)
                            addView(TextView(context).apply {
                                text = sc.keyTitle
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (sc.keyTitle.length >= 10) 11.5f else 13f)
                                setTextColor(Color.parseColor("#F3F4F6"))
                                setTypeface(null, Typeface.BOLD)
                                gravity = Gravity.CENTER
                                maxLines = 1
                            })
                            addView(TextView(context).apply {
                                text = sc.label
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                                setTextColor(Color.parseColor("#A0A8B8"))
                                gravity = Gravity.CENTER
                                maxLines = 1
                                setPadding(0, context.dp(3), 0, 0)
                            })
                        }
                        attachTactileFeedback(
                            view = card,
                            normalBg = Color.parseColor("#282C36"),
                            pressedBg = Color.parseColor("#2F7CF6"),
                            normalStroke = Color.parseColor("#333846"),
                            radiusDp = 8,
                            onTap = { executeShortcut(sc) }
                        )
                        rowView.addView(card, lp)
                    } else {
                        // Clean empty slot spacer to keep exact 7-column alignment (like UU Image 8 Row 2 Col 7)
                        rowView.addView(View(context), lp)
                    }
                }
            }
            shortcutsGridContainer.addView(rowView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun executeShortcut(sc: ShortcutEntry) {
        if (sc.shortcutCmd.isNotEmpty()) {
            onSendShortcut(sc.shortcutCmd)
        } else if (sc.vkCode > 0) {
            onSendKey(KeyAction.TAP, sc.modMask, sc.vkCode)
        }
    }

    private fun showEditShortcutsDialog() {
        val presetPool = listOf(
            ShortcutEntry("Win+Shift+S", "系统截屏", shortcutCmd = "WIN_SHIFT_S"),
            ShortcutEntry("Alt+Tab", "切换应用", shortcutCmd = "ALT_TAB"),
            ShortcutEntry("Alt+F4", "关闭窗口", shortcutCmd = "ALT_F4"),
            ShortcutEntry("Ctrl+Shift+Esc", "任务管理器", shortcutCmd = "TASK_MGR"),
            ShortcutEntry("Ctrl+W", "关闭标签", shortcutCmd = "CTRL_W"),
            ShortcutEntry("Ctrl+F", "查找", shortcutCmd = "CTRL_F"),
            ShortcutEntry("Ctrl+Y", "重做", shortcutCmd = "CTRL_Y"),
            ShortcutEntry("PrtScr", "截全屏", shortcutCmd = "PRINTSCREEN"),
            ShortcutEntry("F5", "刷新页面", modMask = 0, vkCode = HardwareInputMapper.VK_F5),
            ShortcutEntry("F11", "切换全屏", modMask = 0, vkCode = HardwareInputMapper.VK_F11)
        )

        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val listBox = LinearLayout(context).apply { orientation = VERTICAL }

        fun refreshDialogList() {
            listBox.removeAllViews()
            listBox.addView(TextView(context).apply {
                text = "当前键盘快捷键（支持点击改名或移除）"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#60A5FA"))
                setPadding(0, 0, 0, context.dp(6))
            })
            val currentWrap = LinearLayout(context).apply { orientation = VERTICAL }
            for ((idx, item) in shortcuts.withIndex()) {
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.dp(12), context.dp(8), context.dp(8), context.dp(8))
                    background = context.roundedBg(p.surfaceBg, 11, p.surfaceBorder)
                }
                val textCol = LinearLayout(context).apply { orientation = VERTICAL }
                textCol.addView(TextView(context).apply {
                    text = item.label
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.titleColor)
                })
                textCol.addView(TextView(context).apply {
                    text = item.keyTitle
                    textSize = 11f
                    setTextColor(p.mutedColor)
                })
                row.addView(textCol, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(context).apply {
                    text = "改名"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#60A5FA"))
                    background = context.roundedBg(Color.parseColor("#1E3A5F"), 8)
                    setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
                    setOnClickListener {
                        ModernFlatDialog.showInput(
                            context = context,
                            theme = ModernDialogTheme.DARK,
                            title = "修改快捷键名称",
                            subtitle = item.keyTitle,
                            icon = FlatIcon.EDIT_PEN,
                            initialValue = item.label,
                            positiveLabel = "保存"
                        ) { newLabel ->
                            val clean = newLabel.trim().take(8)
                            if (clean.isNotEmpty()) {
                                shortcuts[idx] = item.copy(label = clean)
                                saveShortcuts()
                                rebuildShortcutsGrid()
                                refreshDialogList()
                            }
                        }
                    }
                }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(6) })
                row.addView(TextView(context).apply {
                    text = "移除"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#FCA5A5"))
                    background = context.roundedBg(Color.parseColor("#3A1A20"), 8)
                    setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
                    setOnClickListener {
                        shortcuts.removeAt(idx)
                        saveShortcuts()
                        rebuildShortcutsGrid()
                        refreshDialogList()
                    }
                })
                currentWrap.addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = context.dp(6)
                })
            }
            listBox.addView(currentWrap)

            val available = presetPool.filter { pr -> shortcuts.none { it.keyTitle == pr.keyTitle } }
            if (available.isNotEmpty()) {
                listBox.addView(TextView(context).apply {
                    text = "常用扩展快捷键（点击添加）"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#34D399"))
                    setPadding(0, context.dp(10), 0, context.dp(6))
                })
                for (preset in available) {
                    val row = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.dp(12), context.dp(9), context.dp(12), context.dp(9))
                        background = context.roundedBg(Color.parseColor("#182842"), 11, Color.parseColor("#2B4878"))
                        setOnClickListener {
                            shortcuts.add(preset)
                            saveShortcuts()
                            rebuildShortcutsGrid()
                            refreshDialogList()
                        }
                    }
                    row.addView(
                        FlatIconView(context, FlatIcon.PLUS, Color.parseColor("#60A5FA"), 1.9f),
                        LayoutParams(context.dp(15), context.dp(15)).apply { marginEnd = context.dp(8) }
                    )
                    row.addView(TextView(context).apply {
                        text = "${preset.label}  ·  ${preset.keyTitle}"
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#93C5FD"))
                    })
                    listBox.addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = context.dp(6)
                    })
                }
            }
        }
        refreshDialogList()

        ModernFlatDialog.showCustom(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = "编辑快捷键面板",
            subtitle = "点击改名可自定义显示名称，点击预设可一键加入",
            icon = FlatIcon.KEYBOARD,
            contentView = listBox,
            neutralLabel = "恢复默认",
            onNeutral = { dlg ->
                shortcuts.clear()
                shortcuts.addAll(defaultUuShortcuts())
                saveShortcuts()
                rebuildShortcutsGrid()
                dlg.dismiss()
            },
            positiveLabel = "完成"
        )
    }

    private fun defaultUuShortcuts(): List<ShortcutEntry> = listOf(
        ShortcutEntry("Ctrl+Shift+S", "截图", shortcutCmd = "CTRL_SHIFT_S"),
        ShortcutEntry("Caps Lock", "大小写锁定", shortcutCmd = "CAPS_LOCK"),
        ShortcutEntry("Ctrl+C", "复制", shortcutCmd = "CTRL_C"),
        ShortcutEntry("Ctrl+V", "粘贴", shortcutCmd = "CTRL_V"),
        ShortcutEntry("Ctrl+X", "剪切", shortcutCmd = "CTRL_X"),
        ShortcutEntry("Ctrl+A", "全选", shortcutCmd = "CTRL_A"),
        ShortcutEntry("Ctrl+Z", "撤销", shortcutCmd = "CTRL_Z"),
        ShortcutEntry("Ctrl+S", "保存", shortcutCmd = "CTRL_S"),
        ShortcutEntry("Win", "开始", shortcutCmd = "WIN_KEY"),
        ShortcutEntry("Win+D", "显示桌面", shortcutCmd = "WIN_D"),
        ShortcutEntry("Win+Tab", "切换窗口", shortcutCmd = "TASK_VIEW"),
        ShortcutEntry("Win+L", "锁定屏幕", shortcutCmd = "LOCK_PC")
    )

    private fun loadShortcuts() {
        shortcuts.clear()
        val raw = shortcutPrefs.getString("items_v1", null)
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    shortcuts.add(
                        ShortcutEntry(
                            keyTitle = o.optString("k"),
                            label = o.optString("l"),
                            shortcutCmd = o.optString("cmd"),
                            modMask = o.optInt("m", 0),
                            vkCode = o.optInt("vk", 0)
                        )
                    )
                }
            } catch (_: Exception) {
                shortcuts.clear()
            }
        }
        if (shortcuts.isEmpty()) {
            shortcuts.addAll(defaultUuShortcuts())
        }
    }

    private fun saveShortcuts() {
        val arr = JSONArray()
        for (sc in shortcuts) {
            arr.put(JSONObject().apply {
                put("k", sc.keyTitle)
                put("l", sc.label)
                put("cmd", sc.shortcutCmd)
                put("m", sc.modMask)
                put("vk", sc.vkCode)
            })
        }
        shortcutPrefs.edit().putString("items_v1", arr.toString()).apply()
    }

    // ==================== TAB 3: SWIPEABLE 2-PAGE PC KEYBOARD (EXACT UU IMAGES 5 & 6!) ====================

    private fun buildPcKeyboardPanel(): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
        }

        // Top Shared Modifier Row: [☐ 组合键模式]  [Ctrl]  [Shift]  [Alt]  [⊞ Win]
        val modRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(2), 0, context.dp(2), context.dp(5))
        }

        val comboTouch = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), context.dp(6), context.dp(10), context.dp(6))
            setOnClickListener {
                comboMode = !comboMode
                if (!comboMode) clearAllModifiers()
                refreshComboCheckboxStyle()
                triggerKeyHaptic()
            }
        }
        comboBoxIcon = TextView(context).apply {
            text = ""
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = makeKeyDrawable(Color.TRANSPARENT, Color.parseColor("#CBD5E1"), 4, strokeWidthDp = 1.5f)
        }
        comboTouch.addView(comboBoxIcon, LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(7) })
        comboTouch.addView(TextView(context).apply {
            text = "组合键模式"
            textSize = 13f
            setTextColor(Color.parseColor("#E5E7EB"))
        })
        modRow.addView(comboTouch, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(36)).apply {
            marginEnd = context.dp(6)
        })

        fun makeModifierTextBtn(label: String, onTap: () -> Unit): TextView {
            val tv = TextView(context).apply {
                text = label
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E5E7EB"))
                gravity = Gravity.CENTER
                background = makeKeyDrawable(Color.parseColor("#2A2E38"), Color.parseColor("#353A48"), 6)
            }
            attachModifierTouch(tv, onTap)
            return tv
        }

        btnCtrl = makeModifierTextBtn("Ctrl") {
            modCtrl = !modCtrl
            refreshModifierStyles()
        }
        btnShift = makeModifierTextBtn("Shift") {
            modShift = !modShift
            refreshModifierStyles()
        }
        btnAlt = makeModifierTextBtn("Alt") {
            modAlt = !modAlt
            refreshModifierStyles()
        }

        // Crisp drawn 4-pane Windows Logo key (exact UU Images 5 & 6!)
        winLogoView = WinLogoView(context)
        btnWin = FrameLayout(context).apply {
            background = makeKeyDrawable(Color.parseColor("#2A2E38"), Color.parseColor("#353A48"), 6)
            addView(winLogoView, FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER))
        }
        attachModifierTouch(btnWin) {
            if (comboMode || modCtrl || modShift || modAlt) {
                modWin = !modWin
                refreshModifierStyles()
            } else {
                onSendKey(KeyAction.TAP, 0, HardwareInputMapper.VK_LWIN)
                flashViewOnce(btnWin, Color.parseColor("#2F7CF6"), Color.parseColor("#2A2E38"), Color.parseColor("#353A48"), 6)
            }
        }

        val modBtns = listOf(btnCtrl, btnShift, btnAlt, btnWin)
        modBtns.forEachIndexed { idx, v ->
            modRow.addView(v, LayoutParams(0, context.dp(36), 1f).apply {
                marginEnd = if (idx < modBtns.lastIndex) context.dp(5) else 0
            })
        }
        box.addView(modRow)

        // ==================== PAGE 0: QWERTY (EXACT UU IMAGE 6!) ====================
        val page0 = LinearLayout(context).apply { orientation = VERTICAL }
        page0.addView(buildKeyRow(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").map { KeySpec(it, it[0].code) }))
        page0.addView(buildKeyRow(listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P").map { KeySpec(it, it[0].code) }))
        page0.addView(buildKeyRow(
            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L").map { KeySpec(it, it[0].code) } +
                listOf(KeySpec("⬅", HardwareInputMapper.VK_BACK, repeatable = true, textSp = 15.5f))
        ))
        page0.addView(buildKeyRow(
            listOf("Z", "X", "C", "V", "B", "N", "M").map { KeySpec(it, it[0].code) } +
                listOf(
                    KeySpec("Space", HardwareInputMapper.VK_SPACE, weight = 1.5f, textSp = 13.5f),
                    KeySpec("Enter", HardwareInputMapper.VK_RETURN, weight = 1.5f, textSp = 13.5f)
                )
        ))

        // ==================== PAGE 1: SYMBOLS / F1-F12 / NAV / ARROWS (EXACT UU IMAGE 5!) ====================
        val page1 = LinearLayout(context).apply { orientation = VERTICAL }
        page1.addView(buildKeyRow(listOf(
            KeySpec("-\n_", HardwareInputMapper.VK_OEM_MINUS, textSp = 11.5f, dualLine = true),
            KeySpec("+\n=", HardwareInputMapper.VK_OEM_PLUS, textSp = 11.5f, dualLine = true),
            KeySpec("{ [", HardwareInputMapper.VK_OEM_4, textSp = 13f),
            KeySpec("} ]", HardwareInputMapper.VK_OEM_6, textSp = 13f),
            KeySpec("| \\", HardwareInputMapper.VK_OEM_5, textSp = 13f),
            KeySpec(": ;", HardwareInputMapper.VK_OEM_1, textSp = 13f),
            KeySpec("\" '", HardwareInputMapper.VK_OEM_7, textSp = 13f),
            KeySpec("< ,", HardwareInputMapper.VK_OEM_COMMA, textSp = 13f),
            KeySpec("> .", HardwareInputMapper.VK_OEM_PERIOD, textSp = 13f),
            KeySpec("? /", HardwareInputMapper.VK_OEM_2, textSp = 13f)
        )))
        page1.addView(buildKeyRow(listOf(
            KeySpec("F1", HardwareInputMapper.VK_F1, textSp = 13f),
            KeySpec("F2", HardwareInputMapper.VK_F2, textSp = 13f),
            KeySpec("F3", HardwareInputMapper.VK_F3, textSp = 13f),
            KeySpec("F4", HardwareInputMapper.VK_F4, textSp = 13f),
            KeySpec("PrtScr", HardwareInputMapper.VK_SNAPSHOT, textSp = 11.5f),
            KeySpec("ScrLK", HardwareInputMapper.VK_SCROLL, textSp = 11.5f),
            KeySpec("Pause", HardwareInputMapper.VK_PAUSE, textSp = 11.5f),
            KeySpec("Esc", HardwareInputMapper.VK_ESCAPE, textSp = 13f),
            KeySpec("Tab", HardwareInputMapper.VK_TAB, textSp = 13f),
            KeySpec("~ `", HardwareInputMapper.VK_OEM_3, textSp = 13f)
        )))
        page1.addView(buildKeyRow(listOf(
            KeySpec("F5", HardwareInputMapper.VK_F5, textSp = 13f),
            KeySpec("F6", HardwareInputMapper.VK_F6, textSp = 13f),
            KeySpec("F7", HardwareInputMapper.VK_F7, textSp = 13f),
            KeySpec("F8", HardwareInputMapper.VK_F8, textSp = 13f),
            KeySpec("Ins", HardwareInputMapper.VK_INSERT, textSp = 13f),
            KeySpec("Home", HardwareInputMapper.VK_HOME, textSp = 12f),
            KeySpec("PgUp", HardwareInputMapper.VK_PRIOR, textSp = 12f),
            KeySpec("Caps", HardwareInputMapper.VK_CAPITAL, textSp = 12.5f),
            KeySpec("▲", HardwareInputMapper.VK_UP, repeatable = true, textSp = 13.5f),
            KeySpec("", 0) // Empty 10th slot matching UU Image 5!
        )))
        page1.addView(buildKeyRow(listOf(
            KeySpec("F9", HardwareInputMapper.VK_F9, textSp = 13f),
            KeySpec("F10", HardwareInputMapper.VK_F10, textSp = 13f),
            KeySpec("F11", HardwareInputMapper.VK_F11, textSp = 13f),
            KeySpec("F12", HardwareInputMapper.VK_F12, textSp = 13f),
            KeySpec("Del", HardwareInputMapper.VK_DELETE, repeatable = true, textSp = 13f),
            KeySpec("End", HardwareInputMapper.VK_END, textSp = 12.5f),
            KeySpec("PgDn", HardwareInputMapper.VK_NEXT, textSp = 12f),
            KeySpec("◄", HardwareInputMapper.VK_LEFT, repeatable = true, textSp = 13.5f),
            KeySpec("▼", HardwareInputMapper.VK_DOWN, repeatable = true, textSp = 13.5f),
            KeySpec("►", HardwareInputMapper.VK_RIGHT, repeatable = true, textSp = 13.5f)
        )))

        // Smooth Horizontal Touch-Swipe 2-Page Keyboard Pager!
        pcPager = HorizontalKeyboardPager(context, page0, page1) { newPage ->
            if (pcKeyPage != newPage) {
                pcKeyPage = newPage
                triggerLightTickHaptic()
                updatePageDots(animate = true)
            }
        }
        box.addView(pcPager, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Bottom 2-Pill Page Indicator (exact UU Images 5 & 6 — swipe OR tap to switch!)
        val pageBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(context.dp(24), context.dp(6), context.dp(24), context.dp(2))
            setOnClickListener {
                val next = 1 - pcKeyPage
                pcPager.snapToPage(next, animated = true)
            }
        }
        dotPage0 = View(context).apply { background = context.roundedBg(Color.WHITE, 3) }
        dotPage1 = View(context).apply { background = context.roundedBg(Color.parseColor("#6B7280"), 3) }
        pageBar.addView(dotPage0, LayoutParams(context.dp(18), context.dp(3.5f).coerceAtLeast(3)).apply { marginEnd = context.dp(6) })
        pageBar.addView(dotPage1, LayoutParams(context.dp(18), context.dp(3.5f).coerceAtLeast(3)))
        box.addView(pageBar, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        return box
    }

    private data class KeySpec(
        val label: String,
        val vk: Int,
        val weight: Float = 1f,
        val repeatable: Boolean = false,
        val textSp: Float = 14.5f,
        val dualLine: Boolean = false
    )

    private fun buildKeyRow(keys: List<KeySpec>): LinearLayout {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        val keyH = context.dp(39)
        for (spec in keys) {
            val lp = LayoutParams(0, keyH, spec.weight).apply {
                setMargins(context.dp(2.2f), context.dp(2.2f), context.dp(2.2f), context.dp(2.2f))
            }
            if (spec.vk == 0) {
                row.addView(View(context), lp)
            } else {
                row.addView(makeKeyCap(spec), lp)
            }
        }
        return row
    }

    private fun makeKeyCap(spec: KeySpec): TextView {
        val normalBg = Color.parseColor("#2A2E38")
        val normalStroke = Color.parseColor("#353A48")
        val pressedBg = Color.parseColor("#2F7CF6")
        val tv = TextView(context).apply {
            text = spec.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.textSp)
            setTextColor(Color.parseColor("#F3F4F6"))
            gravity = Gravity.CENTER
            if (spec.dualLine) {
                setLineSpacing(0f, 0.78f)
                includeFontPadding = false
            }
            background = makeKeyDrawable(normalBg, normalStroke, 6)
        }
        attachTactileFeedback(
            view = tv,
            normalBg = normalBg,
            pressedBg = pressedBg,
            normalStroke = normalStroke,
            radiusDp = 6,
            repeatable = spec.repeatable,
            onTap = { firePcKey(spec.vk) }
        )
        return tv
    }

    private fun firePcKey(vk: Int) {
        val mods = currentModifierMask()
        onSendKey(KeyAction.TAP, mods, vk)
        if (!comboMode && mods != 0) {
            clearAllModifiers()
        }
    }

    /**
     * Attaches 0ms tactile key-press visual highlight + scale bounce + default-ON haptic feedback
     * (and optional hold-to-repeat for Backspace/Del/Arrow keys).
     * Cleanly cancels on ACTION_CANCEL when HorizontalKeyboardPager intercepts a horizontal swipe!
     */
    private fun attachTactileFeedback(
        view: View,
        normalBg: Int,
        pressedBg: Int,
        normalStroke: Int = Color.TRANSPARENT,
        radiusDp: Int = 6,
        repeatable: Boolean = false,
        onTap: () -> Unit
    ) {
        var pressed = false
        var repeated = false
        val repeatRunnable = object : Runnable {
            override fun run() {
                if (!pressed) return
                repeated = true
                triggerLightTickHaptic()
                onTap()
                uiHandler.postDelayed(this, 72L)
            }
        }

        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressed = true
                    repeated = false
                    v.background = makeKeyDrawable(pressedBg, Color.parseColor("#60A5FA"), radiusDp)
                    v.animate().cancel()
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(55).setInterpolator(DecelerateInterpolator()).start()
                    if (repeatable) {
                        uiHandler.postDelayed(repeatRunnable, 380L)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    uiHandler.removeCallbacks(repeatRunnable)
                    if (pressed) {
                        pressed = false
                        val inside = ev.x >= -context.dp(8) && ev.x <= v.width + context.dp(8) &&
                            ev.y >= -context.dp(8) && ev.y <= v.height + context.dp(8)
                        if (inside && !repeated) {
                            triggerKeyHaptic()
                            onTap()
                        }
                        v.animate().scaleX(1f).scaleY(1f).setDuration(130).setInterpolator(easeOut).start()
                        flashViewOnce(v, pressedBg, normalBg, normalStroke, radiusDp)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(repeatRunnable)
                    pressed = false
                    repeated = false
                    v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    v.background = makeKeyDrawable(normalBg, normalStroke, radiusDp)
                    false
                }
                else -> false
            }
        }
    }

    private fun attachModifierTouch(view: View, onTap: () -> Unit) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(55).start()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(130).setInterpolator(easeOut).start()
                    val inside = ev.x >= -context.dp(8) && ev.x <= v.width + context.dp(8) &&
                        ev.y >= -context.dp(8) && ev.y <= v.height + context.dp(8)
                    if (inside) {
                        triggerKeyHaptic()
                        onTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    false
                }
                else -> false
            }
        }
    }

    private fun flashViewOnce(view: View, fromColor: Int, toColor: Int, toStroke: Int, radiusDp: Int) {
        val anim = ValueAnimator.ofArgb(fromColor, toColor).apply {
            duration = 145
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val cur = va.animatedValue as Int
                view.background = makeKeyDrawable(cur, toStroke, radiusDp)
            }
        }
        anim.start()
    }

    private fun makeKeyDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int, strokeWidthDp: Float = 1f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(radiusDp.toFloat()).toFloat()
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(context.dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun currentModifierMask(): Int {
        var m = 0
        if (modCtrl) m = m or 0x01
        if (modAlt) m = m or 0x02
        if (modShift) m = m or 0x04
        if (modWin) m = m or 0x08
        return m
    }

    private fun clearAllModifiers() {
        modCtrl = false
        modShift = false
        modAlt = false
        modWin = false
        refreshModifierStyles()
    }

    private fun refreshComboCheckboxStyle() {
        if (comboMode) {
            comboBoxIcon.text = "✓"
            comboBoxIcon.background = makeKeyDrawable(Color.parseColor("#2F7CF6"), Color.parseColor("#60A5FA"), 4)
        } else {
            comboBoxIcon.text = ""
            comboBoxIcon.background = makeKeyDrawable(Color.TRANSPARENT, Color.parseColor("#CBD5E1"), 4, strokeWidthDp = 1.5f)
        }
    }

    private fun refreshModifierStyles() {
        fun styleText(v: View, active: Boolean) {
            v.background = makeKeyDrawable(
                if (active) Color.parseColor("#2F7CF6") else Color.parseColor("#2A2E38"),
                if (active) Color.parseColor("#60A5FA") else Color.parseColor("#353A48"),
                6
            )
            if (v is TextView) {
                v.setTextColor(if (active) Color.WHITE else Color.parseColor("#E5E7EB"))
            }
        }
        styleText(btnCtrl, modCtrl)
        styleText(btnShift, modShift)
        styleText(btnAlt, modAlt)
        styleText(btnWin, modWin)
        winLogoView.setColor(if (modWin) Color.WHITE else Color.parseColor("#E5E7EB"))
    }

    private fun updatePageDots(animate: Boolean) {
        val activeColor = Color.WHITE
        val inactiveColor = Color.parseColor("#6B7280")
        dotPage0.background = context.roundedBg(if (pcKeyPage == 0) activeColor else inactiveColor, 3)
        dotPage1.background = context.roundedBg(if (pcKeyPage == 1) activeColor else inactiveColor, 3)
        if (animate) {
            val activeDot = if (pcKeyPage == 0) dotPage0 else dotPage1
            activeDot.scaleX = 0.7f
            activeDot.animate().scaleX(1f).setDuration(180).setInterpolator(easeOut).start()
        }
    }

    private fun switchTab(tab: KbTab, animate: Boolean, showImeIfNeeded: Boolean) {
        val prevTab = currentTab
        currentTab = tab

        for ((t, tv) in tabTextViews) {
            val active = t == tab
            tv.setTextColor(if (active) Color.parseColor("#2F7CF6") else Color.parseColor("#D5DAE3"))
        }
        updateTabUnderline(tab, animate = animate)

        val targetView: View = when (tab) {
            KbTab.IME -> imePanel
            KbTab.SHORTCUTS -> shortcutsPanel
            KbTab.PC_KEYBOARD -> pcKbPanel
        }

        val panels = listOf(imePanel, shortcutsPanel, pcKbPanel)
        for (p in panels) {
            p.animate().cancel()
            if (p !== targetView) {
                p.visibility = GONE
                p.alpha = 1f
                p.translationX = 0f
            }
        }

        targetView.visibility = VISIBLE
        if (tab == KbTab.IME) {
            imeReopenHint.visibility = if (imeInsetVisible || showImeIfNeeded) GONE else VISIBLE
        }

        if (animate && prevTab != tab) {
            val dir = if (tab.ordinal > prevTab.ordinal) 1f else -1f
            targetView.alpha = 0f
            targetView.translationX = dir * context.dp(24).toFloat()
            targetView.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(190)
                .setInterpolator(easeOut)
                .start()
        } else {
            targetView.alpha = 1f
            targetView.translationX = 0f
        }

        if (tab == KbTab.IME) {
            imeWasShownSinceOpen = false
            if (showImeIfNeeded) showSoftImeNow()
        } else {
            imeWasShownSinceOpen = false
            hideSoftIme()
        }
    }

    private fun Context.dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    companion object {
        /**
         * Pure unit-testable overlap clearance calculator for the keyboard top-bar close button.
         * Shifts the button leftward ONLY when the visible right Liquid Glass view overlaps the header band!
         */
        fun computeCloseButtonMarginEndPx(
            baseMarginEndPx: Int,
            headerTopPx: Int,
            headerBottomPx: Int,
            rootWidthPx: Int,
            panelPaddingRightPx: Int,
            glassVisible: Boolean,
            glassLeftPx: Int,
            glassTopPx: Int,
            glassBottomPx: Int,
            clearancePx: Int
        ): Int {
            if (!glassVisible || rootWidthPx <= 0 || headerBottomPx <= headerTopPx) return baseMarginEndPx
            val verticalOverlap = glassBottomPx > headerTopPx && glassTopPx < headerBottomPx
            if (!verticalOverlap) return baseMarginEndPx
            val glassOccupiedFromRight = (rootWidthPx - glassLeftPx).coerceAtLeast(0)
            return (glassOccupiedFromRight - panelPaddingRightPx + clearancePx).coerceAtLeast(baseMarginEndPx)
        }
    }

    // ==================== CUSTOM DRAWN 4-PANE WINDOWS LOGO VIEW ====================

    private class WinLogoView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E5E7EB")
            style = Paint.Style.FILL
        }
        private val rect = RectF()

        fun setColor(c: Int) {
            paint.color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val gap = w * 0.10f
            val pw = (w - gap) * 0.5f
            val ph = (h - gap) * 0.5f
            val r = w * 0.06f
            rect.set(0f, 0f, pw, ph); canvas.drawRoundRect(rect, r, r, paint)
            rect.set(pw + gap, 0f, w, ph); canvas.drawRoundRect(rect, r, r, paint)
            rect.set(0f, ph + gap, pw, h); canvas.drawRoundRect(rect, r, r, paint)
            rect.set(pw + gap, ph + gap, w, h); canvas.drawRoundRect(rect, r, r, paint)
        }
    }

    // ==================== SMOOTH 1:1 HORIZONTAL SWIPE 2-PAGE KEYBOARD PAGER ====================

    private class HorizontalKeyboardPager(
        context: Context,
        private val page0: View,
        private val page1: View,
        private val onPageSelected: (Int) -> Unit
    ) : ViewGroup(context) {

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var currentPage = 0
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var isDragging = false
        private var velocityTracker: VelocityTracker? = null
        private var snapAnim: ObjectAnimator? = null
        private val snapInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

        init {
            addView(page0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(page1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val childWSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            page0.measure(childWSpec, childHSpec)
            page1.measure(childWSpec, childHSpec)
            val maxH = maxOf(page0.measuredHeight, page1.measuredHeight)
            setMeasuredDimension(w, maxH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            page0.layout(0, 0, w, h)
            page1.layout(w, 0, w * 2, h)
            if (changed && !isDragging && snapAnim?.isRunning != true) {
                scrollTo(currentPage * w, 0)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnim?.cancel()
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    isDragging = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        isDragging = true
                        lastX = ev.x
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
            return isDragging
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
            velocityTracker?.addMovement(ev)

            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = lastX - ev.x
                    lastX = ev.x
                    val pageW = width.coerceAtLeast(1)
                    var targetScroll = scrollX + dx
                    // Soft rubber-band resistance at left/right boundaries
                    if (targetScroll < 0f) targetScroll *= 0.35f
                    if (targetScroll > pageW) targetScroll = pageW + (targetScroll - pageW) * 0.35f
                    scrollTo(targetScroll.roundToInt(), 0)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null
                    isDragging = false

                    val pageW = width.coerceAtLeast(1)
                    val targetPage = when {
                        vx < -380f -> 1
                        vx > 380f -> 0
                        scrollX > (pageW * if (currentPage == 0) 0.28f else 0.72f) -> 1
                        else -> 0
                    }
                    snapToPage(targetPage, animated = true)
                }
            }
            return true
        }

        fun snapToPage(page: Int, animated: Boolean) {
            val clamped = page.coerceIn(0, 1)
            val targetX = clamped * width.coerceAtLeast(0)
            snapAnim?.cancel()
            currentPage = clamped
            if (animated && width > 0) {
                snapAnim = ObjectAnimator.ofInt(this, "scrollX", scrollX, targetX).apply {
                    duration = 230
                    interpolator = snapInterpolator
                    start()
                }
            } else {
                scrollTo(targetX, 0)
            }
            onPageSelected(clamped)
        }
    }

    // ==================== LIVE-STREAMING DIRECT IME EDITTEXT (PINYIN + VOICE + HANDWRITING) ====================

    private class DirectImeEditText(
        context: Context,
        private val onCommitText: (String) -> Unit,
        private val onBackspace: () -> Unit,
        private val onEnter: () -> Unit
    ) : EditText(context) {

        private var internalClearing = false

        init {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            highlightColor = Color.TRANSPARENT
            isCursorVisible = false
            setPadding(0, 0, 0, 0)
            // Standard multi-line text input (NO TYPE_TEXT_FLAG_NO_SUGGESTIONS so Sogou/Xiaomi/Gboard Voice Input works natively!)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
            alpha = 0.01f

            // Safety-net TextWatcher for voice engines (Sogou/Baidu/Xiaomi/iFlytek) that write finalized text directly into Editable!
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (internalClearing || s.isNullOrEmpty()) return
                    // Only flush once the IME has finalized text (no active Pinyin/voice composing span)
                    if (BaseInputConnection.getComposingSpanStart(s) < 0) {
                        val finalized = s.toString()
                        clearBufferInternally(s)
                        dispatchCommitted(finalized)
                    }
                }
            })
        }

        fun flushPendingTextIfAny() {
            val ed = editableText ?: return
            if (ed.isNotEmpty()) {
                val pending = ed.toString()
                clearBufferInternally(ed)
                dispatchCommitted(pending)
            }
        }

        private fun clearBufferInternally(ed: Editable?) {
            if (ed == null || ed.isEmpty()) return
            internalClearing = true
            try {
                BaseInputConnection.removeComposingSpans(ed)
                ed.clear()
            } finally {
                internalClearing = false
            }
        }

        private fun dispatchCommitted(str: String) {
            if (str.isEmpty()) return
            if (str == "\n") {
                onEnter()
            } else {
                onCommitText(str)
            }
        }

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_ACTION_NONE
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(base, true) {
                private fun hasActiveComposing(): Boolean {
                    val ed = editableText ?: return false
                    return BaseInputConnection.getComposingSpanStart(ed) >= 0
                }

                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val str = text?.toString() ?: ""
                    internalClearing = true
                    try {
                        // Replace any composing span with empty string so Sogou/Gboard cleanly clears its candidate strip
                        super.commitText("", 1)
                        val ed = editableText
                        if (ed != null && ed.isNotEmpty()) {
                            BaseInputConnection.removeComposingSpans(ed)
                            ed.clear()
                        }
                    } finally {
                        internalClearing = false
                    }
                    dispatchCommitted(str)
                    return true
                }

                override fun finishComposingText(): Boolean {
                    // CRITICAL FOR SOGOU / BAIDU / XIAOMI / IFLYTEK VOICE INPUT:
                    // Voice recognition streams partial speech via setComposingText() and finalizes via finishComposingText()!
                    val ed = editableText
                    val pending = ed?.toString() ?: ""
                    internalClearing = true
                    val res = try {
                        val r = super.finishComposingText()
                        if (ed != null && ed.isNotEmpty()) {
                            BaseInputConnection.removeComposingSpans(ed)
                            ed.clear()
                        }
                        r
                    } finally {
                        internalClearing = false
                    }
                    if (pending.isNotEmpty()) {
                        dispatchCommitted(pending)
                    }
                    return res
                }

                override fun commitCompletion(text: CompletionInfo?): Boolean {
                    val str = text?.text?.toString() ?: ""
                    if (str.isNotEmpty()) {
                        clearBufferInternally(editableText)
                        dispatchCommitted(str)
                        return true
                    }
                    return super.commitCompletion(text)
                }

                override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean {
                    val str = correctionInfo?.newText?.toString() ?: ""
                    if (str.isNotEmpty()) {
                        clearBufferInternally(editableText)
                        dispatchCommitted(str)
                        return true
                    }
                    return super.commitCorrection(correctionInfo)
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    if (hasActiveComposing()) return super.deleteSurroundingText(beforeLength, afterLength)
                    if (beforeLength > 0 && afterLength == 0) {
                        val count = beforeLength.coerceIn(1, 8)
                        repeat(count) { onBackspace() }
                        return true
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }

                override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                    if (hasActiveComposing()) return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    if (beforeLength > 0 && afterLength == 0) {
                        val count = beforeLength.coerceIn(1, 8)
                        repeat(count) { onBackspace() }
                        return true
                    }
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                }

                override fun sendKeyEvent(event: KeyEvent?): Boolean {
                    if (event != null && event.action == KeyEvent.ACTION_DOWN) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_DEL -> {
                                if (hasActiveComposing()) return super.sendKeyEvent(event)
                                onBackspace()
                                return true
                            }
                            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                flushPendingTextIfAny()
                                onEnter()
                                return true
                            }
                        }
                    }
                    return super.sendKeyEvent(event)
                }

                override fun performEditorAction(editorAction: Int): Boolean {
                    flushPendingTextIfAny()
                    onEnter()
                    return true
                }
            }
        }
    }
}
