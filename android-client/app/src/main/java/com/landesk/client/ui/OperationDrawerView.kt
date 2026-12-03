package com.landesk.client.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.*
import android.widget.LinearLayout.HORIZONTAL
import android.widget.LinearLayout.VERTICAL
import com.landesk.client.input.ExternalKeyboardPrefs
import com.landesk.client.input.ExternalKeyboardProcessor
import com.landesk.client.input.GamepadController
import com.landesk.client.input.TouchKeymapProfile
import com.landesk.client.protocol.DisplayInfo
import com.landesk.client.protocol.HostCapabilities
import com.landesk.client.stream.ClientDeviceCapabilities
import com.landesk.client.stream.ConnectionStatus
import com.landesk.client.stream.DeviceCapabilityProbe
import com.landesk.client.stream.EffectiveCapabilityTiers
import com.landesk.client.stream.StreamStats
import kotlin.math.roundToInt

enum class ControlInputMode(val label: String) {
    DIRECT_TOUCH("屏幕触控"),
    TRACKPAD("相对触控板"),
    VIRTUAL_MOUSE("虚拟鼠标")
}

enum class DisplayScaleMode(val label: String) {
    FIT_SCREEN("适应屏幕"),
    ORIGINAL_1_1("原始比例")
}

interface DrawerCallbacks {
    fun onExitRemote()
    fun onToggleOrientation()
    fun onToggleAudio(enabled: Boolean)
    fun onToggleViewOnly(viewOnly: Boolean)
    fun onSelectInputMode(mode: ControlInputMode)
    fun onUpdateTrackpadSettings(sensitivity: Float, precisionAcceleration: Boolean, naturalScrollDir: Boolean)
    fun onUpdateVirtualCursor(style: VirtualCursorStyle, sizeScale: Float)
    fun onToggleMouseButtons(show: Boolean)
    fun onToggleHud(show: Boolean)
    fun onToggleAutoHideRail(enabled: Boolean)
    fun onToggleAutoHideRailOnZoom(enabled: Boolean)
    fun onSelectRailAutoHideSeconds(seconds: Int)
    fun onToggleHidePcCursorInVirtualMouse(enabled: Boolean)
    fun onToggleLiftScreenForKeyboard(enabled: Boolean)
    fun onToggleKeyboardHaptic(enabled: Boolean)
    fun onToggleForceRelay(enabled: Boolean)
    fun onSelectScaleMode(mode: DisplayScaleMode)
    fun onResetZoom()
    fun onSelectFps(fps: Int)
    fun onSelectBitrateKbps(bitrateKbps: Int, isCustomTab: Boolean)
    fun onSelectCodec(codec: String)
    fun onSelectMaxWidth(maxWidth: Int)
    fun onSelectMonitor(displayId: Int)
    fun onToggleColor444(enabled: Boolean)
    fun onToggleHdr(enabled: Boolean)
    fun onEnableTabletExtendedScreen()
    fun onToggleClipboardSync(enabled: Boolean)
    fun onSendClipboard()
    fun onOpenFileTransfer()
    fun onTogglePointerLock(enabled: Boolean)
    fun onUpdateGamepadSettings(
        leftDeadzone: Float,
        rightDeadzone: Float,
        rightStickMouseLook: Boolean,
        swapAB: Boolean,
        swapXY: Boolean,
        customRemap: Map<Int, Int>
    )
    fun onLockPc()
    fun onUnlockPc()
    fun onTogglePrivacyScreen(enabled: Boolean)
    fun onToggleMuteHostAudio(enabled: Boolean)
    fun onToggleMatchClientResolution(enabled: Boolean)
    fun onToggleVirtualGamepad(enabled: Boolean)
    fun onVirtualGamepadAlphaChanged(alpha: Float)
    fun onRemotePowerAction(action: String)
    fun onUpdateExternalKeyboardPrefs(prefs: ExternalKeyboardPrefs)
    fun onOpenAccessibilitySettings()
    fun onUpdateStreamPriority(priority: String, fpsFloor: Int)
    fun onUpdateGameMouseSettings(mode: String, sensitivity: Float)
    fun onToggleTouchKeymap(enabled: Boolean)
    fun onSelectTouchKeymapProfile(profileId: String)
    fun onTouchKeymapAlphaChanged(alpha: Float)
    fun onEnterTouchKeymapEditMode()
    fun onCreateTouchKeymapProfile(name: String)
    fun onRenameTouchKeymapProfile(profileId: String, newName: String)
    fun onDeleteTouchKeymapProfile(profileId: String)
    fun onResetTouchKeymapProfile(profileId: String)
    fun onUpdateAutoUnlockSettings(enabled: Boolean, password: String?, triggerNow: Boolean)
    fun onOpenPerfLog()
    fun onCloseDrawer()
}

/**
 * 网易 UU 远程风格右侧滑出式多级抽屉 (v3.3 全面视觉重构版):
 * - 操作主页: 顶部快捷砖块 / 3种触控模式 / 操控与光标快捷入口 / 显示・外设・更多分组导航
 * - < 显示: 硬件可用档位 / 30~144帧 / 预设&1~500M自定义码率 / 编解码 / 多屏管理 / 独立内嵌分辨率页 / 4:4:4 & HDR & 副屏
 * - < 分辨率: 替代旧弹窗的原生暗色卡片选择页（4K/2K/1080P/900P/720P/540P）
 * - < 操控与光标: 4种虚拟鼠标样式(电脑原样实时同步/Windows/macOS/圆点) / 大小滑块 / 灵敏度 / 精确移动 / 全手势指南
 * - < 外设: 手柄・键盘・鼠标连接状态 / FPS 指针锁定 / 进入手柄高级设置
 * - < 更多: 文件传输 / 网络状态(含实时延迟) / 安全中转连接 / 剪贴板同步 / 自动隐藏工具栏 / 监控悬浮窗 / 锁屏
 * - < 网络状态: 严格两列对齐的实时诊断面板（帧延时・帧率・带宽・丢包・IP・编解码・采集方式）
 */
class OperationDrawerView(
    context: Context,
    private val cb: DrawerCallbacks
) : FrameLayout(context) {

    private val blueActive = Color.parseColor("#3B82F6")
    private val drawerBg = Color.parseColor("#F5131823")
    private val cardBg = Color.parseColor("#1E2534")
    private val cardBorder = Color.parseColor("#2B354A")
    private val cardBgDark = Color.parseColor("#141925")
    private val dividerColor = Color.parseColor("#2A3347")
    private val txtWhite = Color.parseColor("#F8FAFC")
    private val txtSub = Color.parseColor("#94A3B8")
    private val accentGreen = Color.parseColor("#22C55E")
    private val accentCyan = Color.parseColor("#38BDF8")

    private lateinit var pageMain: ScrollView
    private lateinit var pageDisplay: ScrollView
    private lateinit var pageResolution: ScrollView
    private lateinit var pageControl: ScrollView
    private lateinit var pageKeymap: ScrollView
    private lateinit var pagePeripherals: ScrollView
    private lateinit var pageExternalKeyboard: ScrollView
    private lateinit var pageGamepad: ScrollView
    private lateinit var pageMore: ScrollView
    private lateinit var pageNetworkStats: ScrollView
    private val allPages = mutableListOf<View>()

    // Page Main icon views for live state tinting
    private lateinit var tileAudioIcon: FlatIconView
    private lateinit var tileViewOnlyIcon: FlatIconView

    // Page External Keyboard controls (UU Screenshots 5 & 6!)
    private lateinit var txtExtKbDeviceName: TextView
    private lateinit var segExtKbFull: LinearLayout
    private lateinit var segExtKbRemap: LinearLayout
    private lateinit var boxExtKbFull: LinearLayout
    private lateinit var boxExtKbRemap: LinearLayout
    private lateinit var txtAccessibilityStatus: TextView
    private lateinit var swFullKeyboardCtrl: Switch
    private lateinit var swRemapRCtrlWin: Switch
    private lateinit var swRemapAltCapsTab: Switch
    private lateinit var swRemapRAltEsc: Switch
    private var extKbTabIsRemap = false
    private var extKbPrefs = ExternalKeyboardPrefs()

    private var isSyncingUi = false

    // Page Main controls
    private lateinit var txtBannerStatus: TextView
    private lateinit var tileAudio: LinearLayout
    private lateinit var tileViewOnly: LinearLayout
    private val modeSegments = mutableMapOf<ControlInputMode, LinearLayout>()
    private lateinit var txtControlRowSub: TextView
    private lateinit var swMouseButtons: Switch
    private lateinit var txtDisplayRowSub: TextView
    private lateinit var txtKeymapRowSub: TextView
    private lateinit var txtPeripheralsRowSub: TextView
    private lateinit var txtMoreRowSub: TextView

    // Page Display controls
    private lateinit var txtHardwareTiersCard: TextView
    private val fpsSegments = mutableMapOf<Int, LinearLayout>()
    private lateinit var segPriorityQuality: LinearLayout
    private lateinit var segPriorityFps: LinearLayout
    private lateinit var boxFpsFloorRow: LinearLayout
    private val fpsFloorPills = mutableMapOf<Int, TextView>()
    private lateinit var txtPriorityHint: TextView
    private lateinit var tabPresetQuality: LinearLayout
    private lateinit var tabCustomBitrate: LinearLayout
    private lateinit var presetRow: LinearLayout
    private val presetPills = mutableMapOf<Int, TextView>()
    private lateinit var customBitrateBox: LinearLayout
    private lateinit var seekBitrate: SeekBar
    private lateinit var txtBitrateValue: TextView
    private lateinit var txtTrafficEst: TextView
    private lateinit var segHevc: LinearLayout
    private lateinit var segH264: LinearLayout
    private lateinit var segJpeg: LinearLayout
    private lateinit var swColor444: Switch
    private lateinit var swHdr: Switch
    private lateinit var txtHdrSub: TextView
    private lateinit var txtTabletExtSub: TextView
    private lateinit var segFit: LinearLayout
    private lateinit var segOriginal: LinearLayout
    private lateinit var swMatchClientRes: Switch
    private lateinit var monitorsList: LinearLayout
    private lateinit var txtResPickerValue: TextView

    // Page Resolution inline cards
    private lateinit var resolutionCardsBox: LinearLayout

    // Page Control & Cursor settings
    private val cursorStyleCards = mutableMapOf<VirtualCursorStyle, LinearLayout>()
    private lateinit var seekCursorSize: SeekBar
    private lateinit var txtCursorSizeVal: TextView
    private lateinit var seekTrackpadSens: SeekBar
    private lateinit var txtTrackpadSensVal: TextView
    private lateinit var swTrackpadAccel: Switch
    private lateinit var swNaturalScroll: Switch
    private lateinit var swHidePcCursorInVirtualMouse: Switch
    private lateinit var swLiftScreenForKeyboard: Switch
    private lateinit var swKeyboardHaptic: Switch
    // v6.0.0 Game Mouse Auto-Adaptation controls
    private val gameMouseSegments = mutableMapOf<String, LinearLayout>()
    private lateinit var seekGameMouseSens: SeekBar
    private lateinit var txtGameMouseSensVal: TextView
    private lateinit var txtGameMouseLiveState: TextView

    // v6.0.0 Page Touch Keymap controls
    private lateinit var swTouchKeymap: Switch
    private lateinit var seekKeymapAlpha: SeekBar
    private lateinit var txtKeymapAlphaVal: TextView
    private lateinit var keymapProfilesContainer: LinearLayout

    // Page Peripherals
    private lateinit var txtPeriGamepadCount: TextView
    private lateinit var txtPeriKeyboardCount: TextView
    private lateinit var txtPeriMouseCount: TextView
    private lateinit var swPeriVirtualGamepad: Switch
    private lateinit var swPeriPointerLock: Switch

    // Page Gamepad
    private lateinit var txtGamepadHardwareStatus: TextView
    private lateinit var swVirtualGamepad: Switch
    private lateinit var seekVirtualGamepadAlpha: SeekBar
    private lateinit var txtVirtualGamepadAlphaVal: TextView
    private lateinit var swPointerLock: Switch
    private lateinit var swRightStickLook: Switch
    private lateinit var swSwapAB: Switch
    private lateinit var swSwapXY: Switch
    private lateinit var seekLeftDz: SeekBar
    private lateinit var seekRightDz: SeekBar
    private lateinit var txtLeftDzVal: TextView
    private lateinit var txtRightDzVal: TextView
    private lateinit var txtCustomRemapSummary: TextView

    // Page More
    private lateinit var txtMoreNetLatency: TextView
    private lateinit var swPrivacyScreen: Switch
    private lateinit var swMuteHostAudio: Switch
    private lateinit var txtMuteHostAudioSub: TextView
    private lateinit var swForceRelay: Switch
    private lateinit var swClipboardSync: Switch
    private lateinit var swAutoHideRail: Switch
    private lateinit var swAutoHideRailOnZoom: Switch
    private val railHideSecPills = mutableMapOf<Int, TextView>()
    private lateinit var swShowHud: Switch
    private lateinit var txtAutoUnlockSummary: TextView

    // Page Network Stats (strictly aligned UU table)
    private lateinit var txtNetHeaderLatency: TextView
    private val netStatValueViews = mutableMapOf<String, TextView>()

    // Mirrored state
    private var audioOn = true
    private var viewOnlyOn = false
    private var inputMode = ControlInputMode.TRACKPAD
    private var trackpadSens = 0.65f
    private var trackpadAccel = true
    private var naturalScroll = false
    private var cursorStyle = VirtualCursorStyle.FOLLOW_PC
    private var cursorSize = 1.0f
    private var fps = 60
    private var bitrateMbps = 20
    private var isCustomBitrateTab = true
    private var activeCodec = "hevc"
    private var color444On = false
    private var hdrOn = false
    private var clipboardSyncOn = true
    private var autoHideRailOn = false
    private var autoHideRailOnZoomOn = true
    private var railAutoHideSec = 3
    private var hidePcCursorInVirtualMouseOn = true
    private var liftScreenForKeyboardOn = true
    private var keyboardHapticOn = true
    private var forceRelayOn = false
    private var scaleMode = DisplayScaleMode.FIT_SCREEN
    private var maxWidth = 1920
    private var displays: List<DisplayInfo> = emptyList()
    private var activeDisplayId = 0

    // Hardware capabilities
    private var hostCaps: HostCapabilities? = null
    private var clientCaps: ClientDeviceCapabilities = DeviceCapabilityProbe.probeClient(context)
    private var effectiveTiers: EffectiveCapabilityTiers = DeviceCapabilityProbe.computeEffectiveTiers(null, clientCaps)

    // Gamepad & FPS & v5.0 state
    private var privacyScreenOn = false
    private var muteHostAudioOn = false
    private var matchClientResOn = false
    private var virtualGamepadOn = false
    private var virtualGamepadAlpha = 0.65f
    private var pointerLockOn = false
    private var leftDeadzone = 0.12f
    private var rightDeadzone = 0.12f
    private var rightStickMouseLook = false
    private var swapAB = false
    private var swapXY = false
    private var customRemap: MutableMap<Int, Int> = mutableMapOf()

    // v6.0.0 mirrored state
    private var streamPriority: String = "quality" // "quality" | "fps"
    private var fpsPriorityFloor: Int = 60
    private var gameMouseMode: String = "AUTO" // "AUTO" | "RELATIVE" | "CURSOR"
    private var gameMouseSens: Float = 1.0f
    private var gameRelativeActiveFromPc: Boolean = false
    private var touchKeymapOn: Boolean = false
    private var touchKeymapAlpha: Float = 0.72f
    private var activeKeymapProfileId: String = "fps_default"
    private var keymapProfiles: List<TouchKeymapProfile> = emptyList()
    private var autoUnlockEnabled: Boolean = false
    private var hasAutoUnlockPassword: Boolean = false

    init {
        isClickable = true
        background = context.roundedBg(drawerBg, 18, cardBorder)
        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(12))

        pageMain = buildMainPage()
        pageDisplay = buildDisplayPage()
        pageResolution = buildResolutionPage()
        pageControl = buildControlSettingsPage()
        pageKeymap = buildKeymapPage()
        pagePeripherals = buildPeripheralsPage()
        pageExternalKeyboard = buildExternalKeyboardPage()
        pageGamepad = buildGamepadPage()
        pageMore = buildMorePage()
        pageNetworkStats = buildNetworkStatsPage()

        allPages.addAll(listOf(pageMain, pageDisplay, pageResolution, pageControl, pageKeymap, pagePeripherals, pageExternalKeyboard, pageGamepad, pageMore, pageNetworkStats))
        for (p in allPages) {
            p.visibility = if (p === pageMain) VISIBLE else GONE
            addView(p, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        refreshAllHighlights()
    }

    private val pageEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var currentPage: View? = null

    fun showMainPage() = showPage(pageMain, animate = false)

    private fun pageDepth(v: View): Int = when {
        v === pageMain -> 0
        v === pageDisplay || v === pageControl || v === pageKeymap || v === pagePeripherals || v === pageMore -> 1
        else -> 2
    }

    private fun showPage(target: View, animate: Boolean = true) {
        val prev = currentPage
        currentPage = target

        if (target === pagePeripherals || target === pageGamepad || target === pageExternalKeyboard) {
            refreshPeripheralsAndGamepadStatus()
        }
        if (target === pageResolution) {
            rebuildResolutionCards()
        }

        if (!animate || prev == null || prev === target) {
            for (p in allPages) {
                p.animate().cancel()
                p.alpha = 1f
                p.translationX = 0f
                p.scaleX = 1f
                p.scaleY = 1f
                p.visibility = if (p === target) VISIBLE else GONE
            }
            return
        }

        val forward = pageDepth(target) >= pageDepth(prev)
        val slideDist = context.dp(40).toFloat()

        // Cleanly hide any other non-participating pages
        for (p in allPages) {
            if (p !== prev && p !== target) {
                p.animate().cancel()
                p.visibility = GONE
                p.alpha = 1f
                p.translationX = 0f
                p.scaleX = 1f
                p.scaleY = 1f
            }
        }

        // Animate outgoing page out smoothly
        prev.animate().cancel()
        prev.animate()
            .translationX(if (forward) -slideDist * 0.72f else slideDist * 0.85f)
            .alpha(0f)
            .setDuration(165)
            .setInterpolator(pageEase)
            .withEndAction {
                if (currentPage !== prev) {
                    prev.visibility = GONE
                    prev.translationX = 0f
                    prev.alpha = 1f
                }
            }
            .start()

        // Animate incoming page in smoothly with subtle scale + directional slide
        target.animate().cancel()
        target.visibility = VISIBLE
        target.alpha = 0f
        target.translationX = if (forward) slideDist else -slideDist * 0.75f
        target.scaleX = 0.985f
        target.scaleY = 0.985f
        if (target is ScrollView) target.scrollTo(0, 0)
        target.animate()
            .translationX(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(235)
            .setInterpolator(pageEase)
            .start()
    }

    fun syncState(
        audio: Boolean,
        viewOnly: Boolean,
        mode: ControlInputMode,
        tpSens: Float,
        tpAccel: Boolean,
        natScroll: Boolean,
        vCursorStyle: VirtualCursorStyle,
        vCursorSize: Float,
        showMouseBtns: Boolean,
        showHud: Boolean,
        autoHideRail: Boolean,
        autoHideRailOnZoom: Boolean = true,
        railAutoHideSeconds: Int = 3,
        hidePcCursorInVirtualMouse: Boolean = true,
        liftScreenForKeyboard: Boolean = true,
        keyboardHaptic: Boolean,
        forceRelay: Boolean,
        curFps: Int,
        curBitrateKbps: Int,
        customBitrateTab: Boolean,
        codecName: String,
        color444: Boolean,
        hdr: Boolean,
        clipboardSync: Boolean,
        scale: DisplayScaleMode,
        curMaxW: Int,
        displayList: List<DisplayInfo>,
        activeDispId: Int,
        caps: HostCapabilities?,
        localCaps: ClientDeviceCapabilities,
        pointerLock: Boolean,
        lDz: Float,
        rDz: Float,
        rStickLook: Boolean,
        sAB: Boolean,
        sXY: Boolean,
        remap: Map<Int, Int>,
        privacyScreen: Boolean = false,
        muteHostAudio: Boolean = false,
        matchClientRes: Boolean = false,
        virtualGamepad: Boolean = false,
        vGamepadAlpha: Float = 0.65f,
        externalKbPrefs: ExternalKeyboardPrefs = ExternalKeyboardPrefs(),
        streamPriorityMode: String = "quality",
        fpsFloor: Int = 60,
        gameMouseModeVal: String = "AUTO",
        gameMouseSensVal: Float = 1.0f,
        pcGameRelativeActive: Boolean = false,
        touchKeymapEnabled: Boolean = false,
        touchKeymapAlphaVal: Float = 0.72f,
        activeKeymapId: String = "fps_default",
        allKeymapProfiles: List<TouchKeymapProfile> = emptyList(),
        autoUnlockOn: Boolean = false,
        hasAutoUnlockPwd: Boolean = false
    ) {
        isSyncingUi = true
        try {
            audioOn = audio
            viewOnlyOn = viewOnly
            inputMode = mode
            trackpadSens = tpSens.coerceIn(0.10f, 2.00f)
            trackpadAccel = tpAccel
            naturalScroll = natScroll
            cursorStyle = vCursorStyle
            cursorSize = vCursorSize.coerceIn(0.6f, 2.2f)
            fps = curFps
            bitrateMbps = (curBitrateKbps / 1000).coerceIn(1, 500)
            isCustomBitrateTab = customBitrateTab
            activeCodec = codecName.lowercase()
            color444On = color444
            hdrOn = hdr
            clipboardSyncOn = clipboardSync
            autoHideRailOn = autoHideRail
            autoHideRailOnZoomOn = autoHideRailOnZoom
            railAutoHideSec = railAutoHideSeconds.coerceIn(2, 15)
            hidePcCursorInVirtualMouseOn = hidePcCursorInVirtualMouse
            liftScreenForKeyboardOn = liftScreenForKeyboard
            keyboardHapticOn = keyboardHaptic
            forceRelayOn = forceRelay
            scaleMode = scale
            maxWidth = curMaxW
            displays = displayList
            activeDisplayId = activeDispId
            hostCaps = caps
            clientCaps = localCaps
            effectiveTiers = DeviceCapabilityProbe.computeEffectiveTiers(caps, localCaps)

            pointerLockOn = pointerLock
            privacyScreenOn = privacyScreen
            muteHostAudioOn = muteHostAudio
            matchClientResOn = matchClientRes
            virtualGamepadOn = virtualGamepad
            virtualGamepadAlpha = vGamepadAlpha.coerceIn(0.25f, 0.95f)
            extKbPrefs = externalKbPrefs
            swFullKeyboardCtrl.isChecked = extKbPrefs.fullKeyboardControlEnabled
            swRemapRCtrlWin.isChecked = extKbPrefs.remapRightCtrlToWin
            swRemapAltCapsTab.isChecked = extKbPrefs.remapAltCapsToAltTab
            swRemapRAltEsc.isChecked = extKbPrefs.remapRightAltToEsc
            leftDeadzone = lDz
            rightDeadzone = rDz
            rightStickMouseLook = rStickLook
            swapAB = sAB
            swapXY = sXY
            customRemap = remap.toMutableMap()

            swMouseButtons.isChecked = showMouseBtns
            swShowHud.isChecked = showHud
            swAutoHideRail.isChecked = autoHideRailOn
            swAutoHideRailOnZoom.isChecked = autoHideRailOnZoomOn
            swHidePcCursorInVirtualMouse.isChecked = hidePcCursorInVirtualMouseOn
            swLiftScreenForKeyboard.isChecked = liftScreenForKeyboardOn
            swForceRelay.isChecked = forceRelayOn
            swPrivacyScreen.isChecked = privacyScreenOn
            swMuteHostAudio.isChecked = muteHostAudioOn
            txtMuteHostAudioSub.text = if (hostCaps?.hasVirtualAudioDevice == true) {
                "检测到虚拟声卡：电脑扬声器静音，手机照常收听清晰游戏音！"
            } else {
                "静音电脑本地扬声器（断开远控后自动恢复原状）"
            }
            swMatchClientRes.isChecked = matchClientResOn
            swColor444.isChecked = color444On
            swHdr.isChecked = hdrOn
            swClipboardSync.isChecked = clipboardSyncOn
            swVirtualGamepad.isChecked = virtualGamepadOn
            swPeriVirtualGamepad.isChecked = virtualGamepadOn
            seekVirtualGamepadAlpha.progress = ((virtualGamepadAlpha - 0.25f) * 100f).roundToInt().coerceIn(0, 70)
            txtVirtualGamepadAlphaVal.text = "${(virtualGamepadAlpha * 100f).roundToInt()}%"
            swPointerLock.isChecked = pointerLockOn
            swPeriPointerLock.isChecked = pointerLockOn
            swTrackpadAccel.isChecked = trackpadAccel
            swNaturalScroll.isChecked = naturalScroll
            swKeyboardHaptic.isChecked = keyboardHapticOn
            swRightStickLook.isChecked = rightStickMouseLook
            swSwapAB.isChecked = swapAB
            swSwapXY.isChecked = swapXY

            seekCursorSize.progress = ((cursorSize - 0.6f) * 100f).roundToInt().coerceIn(0, 160)
            txtCursorSizeVal.text = "${(cursorSize * 100f).roundToInt()}%"
            seekTrackpadSens.progress = ((trackpadSens - 0.10f) / 0.05f).roundToInt().coerceIn(0, 38)
            txtTrackpadSensVal.text = "${"%.2f".format(trackpadSens)}x"

            seekLeftDz.progress = (leftDeadzone * 100f).roundToInt().coerceIn(0, 35)
            seekRightDz.progress = (rightDeadzone * 100f).roundToInt().coerceIn(0, 35)
            txtLeftDzVal.text = "${(leftDeadzone * 100f).roundToInt()}%"
            txtRightDzVal.text = "${(rightDeadzone * 100f).roundToInt()}%"

            seekBitrate.progress = mbpsToSeekProgress(bitrateMbps)
            streamPriority = if (streamPriorityMode.equals("fps", ignoreCase = true)) "fps" else "quality"
            fpsPriorityFloor = fpsFloor.coerceIn(24, fps.coerceAtLeast(30))
            gameMouseMode = gameMouseModeVal.uppercase().let { if (it in setOf("AUTO", "RELATIVE", "CURSOR")) it else "AUTO" }
            gameMouseSens = gameMouseSensVal.coerceIn(0.30f, 3.00f)
            gameRelativeActiveFromPc = pcGameRelativeActive
            seekGameMouseSens.progress = ((gameMouseSens - 0.30f) / 0.05f).roundToInt().coerceIn(0, 54)
            txtGameMouseSensVal.text = "${"%.2f".format(gameMouseSens)}x"

            touchKeymapOn = touchKeymapEnabled
            touchKeymapAlpha = touchKeymapAlphaVal.coerceIn(0.25f, 0.95f)
            activeKeymapProfileId = activeKeymapId
            keymapProfiles = allKeymapProfiles
            swTouchKeymap.isChecked = touchKeymapOn
            seekKeymapAlpha.progress = ((touchKeymapAlpha - 0.25f) * 100f).roundToInt().coerceIn(0, 70)
            txtKeymapAlphaVal.text = "${(touchKeymapAlpha * 100f).roundToInt()}%"

            autoUnlockEnabled = autoUnlockOn
            hasAutoUnlockPassword = hasAutoUnlockPwd
            txtAutoUnlockSummary.text = when {
                autoUnlockEnabled && hasAutoUnlockPassword -> "已开启自动解锁"
                hasAutoUnlockPassword -> "已存密码 (未启用)"
                else -> "未配置"
            }

            updateBitrateLabels()
            updateHardwareCapabilityCards()
            updateResLabel()
            rebuildMonitorsList()
            rebuildResolutionCards()
            rebuildKeymapProfilesList()
            refreshPeripheralsAndGamepadStatus()
            updateCustomRemapSummary()
            refreshAllHighlights()
        } finally {
            isSyncingUi = false
        }
    }

    fun updateSessionBanner(status: ConnectionStatus, detail: String, stats: StreamStats?) {
        txtBannerStatus.text = if (stats != null) {
            "${status.label} · ${stats.connectionModeLabel} · ${stats.latencyMs}ms"
        } else {
            "${status.label} · $detail"
        }

        if (stats != null) {
            txtMoreRowSub.text = "${stats.latencyMs} ms"
            txtMoreNetLatency.text = "${stats.latencyMs} ms"
            txtNetHeaderLatency.text = "网络延时：${stats.latencyMs} ms"

            val h = stats.durationSec / 3600
            val m = (stats.durationSec % 3600) / 60
            val s = stats.durationSec % 60
            val durStr = "%02d:%02d:%02d".format(h, m, s)
            val codecPretty = when (stats.codecLabel.uppercase()) {
                "HEVC" -> "H265 (HEVC)"
                "H.264" -> "H264 (AVC)"
                else -> stats.codecLabel
            }

            netStatValueViews["frameMs"]?.text = "${stats.frameIntervalMs} ms"
            netStatValueViews["fps"]?.text = "${stats.fps.roundToInt()} fps"
            netStatValueViews["bitrate"]?.text = "${"%.1f".format(stats.bitrateMbps)} Mbps"
            netStatValueViews["loss"]?.text = "${"%.1f".format(stats.lossPercent)}%"
            netStatValueViews["duration"]?.text = durStr
            netStatValueViews["channel"]?.text = "${stats.connectionModeLabel} (${stats.networkLabel})"
            netStatValueViews["diag"]?.text = when {
                !stats.isRelayed -> "直连/穿透已建立 (零中转)"
                stats.fallbackReason.isNotBlank() -> stats.fallbackReason
                else -> "保底云端中转"
            }
            netStatValueViews["remoteIp"]?.text = stats.remoteIp.ifBlank { "-" }
            netStatValueViews["localIp"]?.text = stats.localIp.ifBlank { "-" }
            netStatValueViews["version"]?.text = "6.1.0"
            netStatValueViews["os"]?.text = "Android"
            netStatValueViews["hwCodec"]?.text = if (stats.codecLabel.equals("JPEG", true)) "软件兼容" else "硬编/硬解"
            netStatValueViews["codecMode"]?.text = codecPretty
            netStatValueViews["capture"]?.text = "DXGI 零拷贝"
        }
    }

    // ==================== PAGE 1: MAIN OPERATION DRAWER ====================

    private fun buildMainPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val bannerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(10))
        }
        bannerRow.addView(
            FlatIconView(context, FlatIcon.SHIELD_PRIVACY, Color.parseColor("#38BDF8"), 1.85f),
            LinearLayout.LayoutParams(context.dp(15), context.dp(15)).apply { marginEnd = context.dp(6) }
        )
        txtBannerStatus = TextView(context).apply {
            text = "会话已安全连接"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#93C5FD"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bannerRow.addView(txtBannerStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(bannerRow)

        // Top 4 Square Quick Action Tiles (crisp flat vector icons matching UU Screenshot 4!)
        val tileRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        tileRow.addView(buildFlatQuickTile(FlatIcon.EXIT_REMOTE, "退出远控") { cb.onExitRemote() }.first,
            LinearLayout.LayoutParams(0, context.dp(66), 1f).apply { marginEnd = context.dp(6) })
        tileRow.addView(buildFlatQuickTile(FlatIcon.ROTATE_SCREEN, "旋转屏幕") { cb.onToggleOrientation() }.first,
            LinearLayout.LayoutParams(0, context.dp(66), 1f).apply { marginEnd = context.dp(6) })
        val (aTile, aIcon) = buildFlatQuickTile(FlatIcon.SOUND_ON, "声音") {
            audioOn = !audioOn
            refreshAllHighlights()
            cb.onToggleAudio(audioOn)
        }
        tileAudio = aTile
        tileAudioIcon = aIcon
        tileRow.addView(tileAudio, LinearLayout.LayoutParams(0, context.dp(66), 1f).apply { marginEnd = context.dp(6) })
        val (vTile, vIcon) = buildFlatQuickTile(FlatIcon.VIEW_ONLY, "仅观看") {
            viewOnlyOn = !viewOnlyOn
            refreshAllHighlights()
            cb.onToggleViewOnly(viewOnlyOn)
        }
        tileViewOnly = vTile
        tileViewOnlyIcon = vIcon
        tileRow.addView(tileViewOnly, LinearLayout.LayoutParams(0, context.dp(66), 1f))
        col.addView(tileRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(14)
        })

        // Control Mode section
        col.addView(sectionLabel("操控方式"))
        val modeBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBg, 12)
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
        }
        for (mode in ControlInputMode.entries) {
            val seg = buildSegmentPill(mode.label) {
                inputMode = mode
                refreshAllHighlights()
                cb.onSelectInputMode(mode)
            }
            modeSegments[mode] = seg
            modeBar.addView(seg, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        }
        col.addView(modeBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })

        // Grouped Control Quick Card: Cursor/Trackpad/Gesture Settings + Show Mouse Buttons
        val ctrlCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
        }
        val (ctrlRow, ctrlSubTv) = buildFlatCompactNavRow(FlatIcon.CURSOR_TARGET, "光标与灵敏度", "电脑原样 · 100%") {
            showPage(pageControl)
        }
        txtControlRowSub = ctrlSubTv
        ctrlCard.addView(ctrlRow)
        ctrlCard.addView(hairlineDivider())
        val (mbRow, mbSw) = buildFlatInlineSwitchRow(FlatIcon.MOUSE, "显示鼠标左右键与滚轮") { checked ->
            if (!isSyncingUi) cb.onToggleMouseButtons(checked)
        }
        swMouseButtons = mbSw
        ctrlCard.addView(mbRow)
        col.addView(ctrlCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })

        // Primary Flat 2D Navigation Card: 显示 / 按键映射 / 外设 / 更多
        val navCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
        }
        val (dispRow, dispSub) = buildFlatCompactNavRow(FlatIcon.DISPLAY, "显示与画质", "1080P · 60帧") { showPage(pageDisplay) }
        txtDisplayRowSub = dispSub
        navCard.addView(dispRow)
        navCard.addView(hairlineDivider())

        val (kmRow, kmSub) = buildFlatCompactNavRow(FlatIcon.KEYMAP_BUTTONS, "按键映射", "未开启") { showPage(pageKeymap) }
        txtKeymapRowSub = kmSub
        navCard.addView(kmRow)
        navCard.addView(hairlineDivider())

        val (periRow, periSub) = buildFlatCompactNavRow(FlatIcon.PERIPHERALS, "外设与手柄", "手柄・键鼠") { showPage(pagePeripherals) }
        txtPeripheralsRowSub = periSub
        navCard.addView(periRow)
        navCard.addView(hairlineDivider())

        val (moreRow, moreSub) = buildFlatCompactNavRow(FlatIcon.MORE_GRID, "更多功能", "网络・解锁") { showPage(pageMore) }
        txtMoreRowSub = moreSub
        navCard.addView(moreRow)

        col.addView(navCard)
        return scroll
    }

    // ==================== PAGE 2: DISPLAY SUB-PAGE (< 显示) ====================

    private fun buildDisplayPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("显示") { showPage(pageMain) })

        txtHardwareTiersCard = TextView(context).apply {
            text = "正在探测双端硬件可用档位..."
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            background = context.roundedBg(cardBgDark, 10, Color.parseColor("#3B82F6"))
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        }
        col.addView(txtHardwareTiersCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 1. FPS selector
        col.addView(sectionLabel("目标帧率与动态流畅策略"))
        val fpsBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBg, 12, cardBorder)
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
        }
        for (f in listOf(30, 60, 90, 120, 144)) {
            val seg = buildSegmentPill("${f}帧") {
                fps = f
                if (fpsPriorityFloor > f) fpsPriorityFloor = f
                refreshAllHighlights()
                cb.onSelectFps(f)
                cb.onUpdateStreamPriority(streamPriority, fpsPriorityFloor)
            }
            fpsSegments[f] = seg
            fpsBar.addView(seg, LinearLayout.LayoutParams(0, context.dp(42), 1f))
        }
        col.addView(fpsBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })

        // 1b. v6.0.0 Quality Priority vs FPS Priority Card (with adjustable target FPS floor!)
        val prioCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(11))
        }
        val prioHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(8))
        }
        prioHeader.addView(
            FlatIconView(context, FlatIcon.SPEED_GAUGE, accentCyan, 1.8f),
            LinearLayout.LayoutParams(context.dp(17), context.dp(17)).apply { marginEnd = context.dp(7) }
        )
        prioHeader.addView(TextView(context).apply {
            text = "弱网/5G 传输策略"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
        })
        prioCard.addView(prioHeader)

        val prioBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 10)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        segPriorityQuality = buildSegmentPill("画质优先") {
            streamPriority = "quality"
            refreshAllHighlights()
            cb.onUpdateStreamPriority(streamPriority, fpsPriorityFloor)
        }
        segPriorityFps = buildSegmentPill("帧率优先") {
            streamPriority = "fps"
            if (fpsPriorityFloor > fps) fpsPriorityFloor = fps.coerceAtMost(60)
            refreshAllHighlights()
            cb.onUpdateStreamPriority(streamPriority, fpsPriorityFloor)
        }
        prioBar.addView(segPriorityQuality, LinearLayout.LayoutParams(0, context.dp(36), 1f))
        prioBar.addView(segPriorityFps, LinearLayout.LayoutParams(0, context.dp(36), 1f))
        prioCard.addView(prioBar)

        // Adjustable Target FPS Floor selector (visible when 帧率优先 is active)
        boxFpsFloorRow = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, context.dp(10), 0, 0)
        }
        boxFpsFloorRow.addView(TextView(context).apply {
            text = "优先保底目标帧率（带宽不足时先降码率，再自动降分辨率稳帧）"
            textSize = 11f
            setTextColor(txtSub)
            setPadding(0, 0, 0, context.dp(6))
        })
        val floorPillsRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val floorChoices = listOf(30, 45, 60, 90, 120)
        for ((idx, fl) in floorChoices.withIndex()) {
            val pill = TextView(context).apply {
                text = "${fl}fps"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(7), 0, context.dp(7))
                setOnClickListener {
                    fpsPriorityFloor = fl
                    if (fps < fl) {
                        fps = fl
                        cb.onSelectFps(fl)
                    }
                    refreshAllHighlights()
                    cb.onUpdateStreamPriority(streamPriority, fpsPriorityFloor)
                }
            }
            fpsFloorPills[fl] = pill
            floorPillsRow.addView(pill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < floorChoices.lastIndex) marginEnd = context.dp(5)
            })
        }
        boxFpsFloorRow.addView(floorPillsRow)
        prioCard.addView(boxFpsFloorRow)

        txtPriorityHint = TextView(context).apply {
            text = "画质优先：保持所选分辨率锐度，仅在严重拥塞时温和降码率"
            textSize = 11f
            setTextColor(txtSub)
            setPadding(context.dp(2), context.dp(7), context.dp(2), 0)
        }
        prioCard.addView(txtPriorityHint)
        col.addView(prioCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 2. Preset Quality / Custom Bitrate (up to 500 Mbps) + Codec
        val brCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
        }
        val brTabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 10)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        tabPresetQuality = buildSegmentPill("预设画质") {
            isCustomBitrateTab = false
            refreshAllHighlights()
            cb.onSelectBitrateKbps(bitrateMbps * 1000, false)
        }
        tabCustomBitrate = buildSegmentPill("自定义码率") {
            isCustomBitrateTab = true
            refreshAllHighlights()
            cb.onSelectBitrateKbps(bitrateMbps * 1000, true)
        }
        brTabs.addView(tabPresetQuality, LinearLayout.LayoutParams(0, context.dp(36), 1f))
        brTabs.addView(tabCustomBitrate, LinearLayout.LayoutParams(0, context.dp(36), 1f))
        brCard.addView(brTabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        presetRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for ((lbl, mbps) in listOf("流畅\n4M" to 4, "高清\n20M" to 20, "超清\n60M" to 60, "4K\n180M" to 180, "极限\n500M" to 500)) {
            val b = TextView(context).apply {
                text = lbl
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(txtWhite)
                gravity = Gravity.CENTER
                background = context.roundedBg(cardBgDark, 9)
                setPadding(context.dp(2), context.dp(8), context.dp(2), context.dp(8))
                setOnClickListener {
                    bitrateMbps = mbps
                    seekBitrate.progress = mbpsToSeekProgress(mbps)
                    updateBitrateLabels()
                    refreshAllHighlights()
                    cb.onSelectBitrateKbps(mbps * 1000, false)
                }
            }
            presetPills[mbps] = b
            presetRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(context.dp(2), 0, context.dp(2), 0)
            })
        }
        brCard.addView(presetRow)

        customBitrateBox = LinearLayout(context).apply { orientation = VERTICAL }
        seekBitrate = SeekBar(context).apply {
            max = 63
            progress = mbpsToSeekProgress(bitrateMbps)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        bitrateMbps = seekProgressToMbps(p)
                        updateBitrateLabels()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    bitrateMbps = seekProgressToMbps(progress)
                    updateBitrateLabels()
                    refreshAllHighlights()
                    cb.onSelectBitrateKbps(bitrateMbps * 1000, true)
                }
            })
        }
        customBitrateBox.addView(seekBitrate, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val brLabels = LinearLayout(context).apply { orientation = HORIZONTAL; setPadding(context.dp(4), context.dp(2), context.dp(4), 0) }
        brLabels.addView(TextView(context).apply { text = "省流 1M"; textSize = 11f; setTextColor(txtSub) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtBitrateValue = TextView(context).apply {
            text = "20 Mbps"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentCyan)
        }
        brLabels.addView(txtBitrateValue)
        brLabels.addView(TextView(context).apply { text = "  500M"; textSize = 11f; setTextColor(txtSub) })
        customBitrateBox.addView(brLabels)
        brCard.addView(customBitrateBox)

        txtTrafficEst = TextView(context).apply {
            text = "直连模式最高支持 500 Mbps 原画传输"
            textSize = 11f
            setTextColor(txtSub)
            setPadding(context.dp(4), context.dp(6), 0, 0)
        }
        brCard.addView(txtTrafficEst)

        val codecRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 9)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        segHevc = buildSegmentPill("H.265 极速") {
            activeCodec = "hevc"; color444On = false
            isSyncingUi = true; try { swColor444.isChecked = false } finally { isSyncingUi = false }
            refreshAllHighlights(); cb.onSelectCodec("hevc")
        }
        segH264 = buildSegmentPill("H.264 通用") {
            activeCodec = "h264"; color444On = false
            isSyncingUi = true; try { swColor444.isChecked = false } finally { isSyncingUi = false }
            refreshAllHighlights(); cb.onSelectCodec("h264")
        }
        segJpeg = buildSegmentPill("JPEG 兼容") {
            activeCodec = "jpeg"; refreshAllHighlights(); cb.onSelectCodec("jpeg")
        }
        codecRow.addView(segHevc, LinearLayout.LayoutParams(0, context.dp(34), 1f))
        codecRow.addView(segH264, LinearLayout.LayoutParams(0, context.dp(34), 1f))
        codecRow.addView(segJpeg, LinearLayout.LayoutParams(0, context.dp(34), 1f))
        brCard.addView(codecRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })
        col.addView(brCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 3. Multi-Monitor & Resolution (opens sleek in-drawer pageResolution!)
        col.addView(sectionLabel("多显示屏与分辨率"))
        val monCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        monitorsList = LinearLayout(context).apply { orientation = VERTICAL }
        monCard.addView(monitorsList)

        monCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val resRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(4), 0, context.dp(4))
            setOnClickListener { showPage(pageResolution) }
        }
        resRow.addView(TextView(context).apply { text = "分辨率"; textSize = 13.5f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtResPickerValue = TextView(context).apply {
            text = "1920 × 1080  ›"
            textSize = 12.5f
            setTextColor(accentCyan)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        resRow.addView(txtResPickerValue)
        monCard.addView(resRow)

        val scaleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 9)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        segFit = buildSegmentPill("适应屏幕") { scaleMode = DisplayScaleMode.FIT_SCREEN; refreshAllHighlights(); cb.onSelectScaleMode(DisplayScaleMode.FIT_SCREEN) }
        segOriginal = buildSegmentPill("原始比例") { scaleMode = DisplayScaleMode.ORIGINAL_1_1; refreshAllHighlights(); cb.onSelectScaleMode(DisplayScaleMode.ORIGINAL_1_1) }
        val btnReset = TextView(context).apply {
            text = "缩放复位"
            textSize = 11.5f
            setTextColor(accentCyan)
            gravity = Gravity.CENTER
            setOnClickListener { cb.onResetZoom() }
        }
        scaleRow.addView(segFit, LinearLayout.LayoutParams(0, context.dp(34), 1f))
        scaleRow.addView(segOriginal, LinearLayout.LayoutParams(0, context.dp(34), 1f))
        scaleRow.addView(btnReset, LinearLayout.LayoutParams(0, context.dp(34), 0.85f))
        monCard.addView(scaleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })
        col.addView(monCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 3b. Auto-Match Phone Screen Resolution (with guaranteed restore on disconnect!)
        val (matchResCard, matchResSw) = buildFlatToggleCard(
            FlatIcon.PHONE_DEVICE,
            "匹配手机屏幕分辨率",
            "自动将电脑切至最贴合手机比例的清晰分辨率（断开自动恢复原画）"
        ) { checked ->
            if (!isSyncingUi) {
                matchClientResOn = checked
                cb.onToggleMatchClientResolution(checked)
            }
        }
        swMatchClientRes = matchResSw
        col.addView(matchResCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 4. Color / HDR / Extended Display
        col.addView(sectionLabel("色彩、HDR 与无线副屏"))
        val (c444Card, c444Sw) = buildFlatToggleCard(FlatIcon.QUALITY_SLIDERS, "4:4:4 精准色彩", "无色度抽样，代码与文字细节更锐利") { checked ->
            if (!isSyncingUi) {
                color444On = checked
                activeCodec = if (checked) "jpeg" else if (clientCaps.decoderSupportsHevc) "hevc" else "h264"
                refreshAllHighlights()
                cb.onToggleColor444(checked)
            }
        }
        swColor444 = c444Sw
        col.addView(c444Card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(7) })

        val (hdrCard, hdrSw, hdrSubView) = buildFlatToggleCardWithSub(FlatIcon.DISPLAY, "HDR10 高动态范围", "需双端屏幕同时支持 HDR") { checked ->
            if (!isSyncingUi) { hdrOn = checked; cb.onToggleHdr(checked) }
        }
        swHdr = hdrSw; txtHdrSub = hdrSubView
        col.addView(hdrCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(7) })

        val (tabExtRow, tabExtSub) = buildFlatCompactNavRow(FlatIcon.ALL_WINDOWS, "无线扩展副屏", "将本机作为电脑扩展显示器") {
            cb.onEnableTabletExtendedScreen()
        }
        tabExtRow.background = context.roundedBg(cardBg, 14, cardBorder)
        txtTabletExtSub = tabExtSub
        col.addView(tabExtRow)

        return scroll
    }

    // ==================== PAGE 3: SLEEK IN-DRAWER RESOLUTION PICKER (< 分辨率) ====================

    private fun buildResolutionPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("选择分辨率") { showPage(pageDisplay) })
        col.addView(sectionLabel("切换后自动为该电脑永久记住"))

        resolutionCardsBox = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(resolutionCardsBox)
        rebuildResolutionCards()
        return scroll
    }

    private fun rebuildResolutionCards() {
        resolutionCardsBox.removeAllViews()
        val activeDisp = displays.firstOrNull { it.id == activeDisplayId }
        val nativeLabel = if (activeDisp != null) "${activeDisp.width} × ${activeDisp.height}" else "3840 × 2160"
        val tag4k = if (effectiveTiers.supports4K) "4K 原画 · 双端硬件支持" else "跟随被控端最高分辨率"

        val tiers = listOf(
            Triple(3840, "跟随被控端 ($nativeLabel)", tag4k),
            Triple(2560, "2560 × 1440 (2K QHD)", "推荐 · 手机满帧 120/144fps 极佳平衡"),
            Triple(1920, "1920 × 1080 (1080P 全高清)", "满帧 120/144fps · 超低延迟"),
            Triple(1600, "1600 × 900 (900P)", "适中画质 · 更低带宽占用"),
            Triple(1280, "1280 × 720 (720P 流畅)", "推荐移动网络或弱网环境"),
            Triple(960, "960 × 540 (540P 省流)", "极致省流 · 极速响应")
        )

        for ((w, title, sub) in tiers) {
            val selected = maxWidth == w
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBg(
                    if (selected) Color.parseColor("#253659") else cardBg,
                    13,
                    if (selected) blueActive else Color.TRANSPARENT
                )
                setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                setOnClickListener {
                    maxWidth = w
                    updateResLabel()
                    rebuildResolutionCards()
                    refreshAllHighlights()
                    cb.onSelectMaxWidth(w)
                    showPage(pageDisplay)
                }
            }
            val textCol = LinearLayout(context).apply { orientation = VERTICAL }
            textCol.addView(TextView(context).apply {
                text = title
                textSize = 13.5f
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) Color.WHITE else txtWhite)
            })
            textCol.addView(TextView(context).apply {
                text = sub
                textSize = 11f
                setTextColor(if (selected) Color.parseColor("#93C5FD") else txtSub)
                setPadding(0, context.dp(2), 0, 0)
            })
            card.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(TextView(context).apply {
                text = if (selected) "✓" else ""
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accentCyan)
            })
            resolutionCardsBox.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            })
        }
    }

    // ==================== PAGE 4: CONTROL, TRACKPAD & VIRTUAL CURSOR (< 操控与光标) ====================

    private fun buildControlSettingsPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("操控与光标") { showPage(pageMain) })

        // 0. v6.0.0 Smart Fullscreen/Borderless 3D Game Mouse Adaptation Card
        col.addView(sectionLabel("全屏游戏鼠标智能适配（视野 ↔ 仓库光标）"))
        val gmCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
            setPadding(context.dp(12), context.dp(11), context.dp(12), context.dp(11))
        }
        val gmHead = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(8))
        }
        gmHead.addView(
            FlatIconView(context, FlatIcon.CROSSHAIR_AIM, accentCyan, 1.8f),
            LinearLayout.LayoutParams(context.dp(17), context.dp(17)).apply { marginEnd = context.dp(7) }
        )
        gmHead.addView(TextView(context).apply {
            text = "游戏鼠标模式"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtGameMouseLiveState = TextView(context).apply {
            text = "光标状态"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentGreen)
        }
        gmHead.addView(txtGameMouseLiveState)
        gmCard.addView(gmHead)

        val gmBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 10)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        for ((key, lbl) in listOf("AUTO" to "智能自动", "RELATIVE" to "强制视野", "CURSOR" to "强制光标")) {
            val seg = buildSegmentPill(lbl) {
                gameMouseMode = key
                refreshAllHighlights()
                cb.onUpdateGameMouseSettings(gameMouseMode, gameMouseSens)
            }
            gameMouseSegments[key] = seg
            gmBar.addView(seg, LinearLayout.LayoutParams(0, context.dp(36), 1f))
        }
        gmCard.addView(gmBar)

        gmCard.addView(TextView(context).apply {
            text = "智能自动：进入 3D 游戏战场自动切为滑动转视野，打开仓库/背包弹出鼠标时自动恢复点选（画面顶部也可一键切换）"
            textSize = 11f
            setTextColor(txtSub)
            setLineSpacing(context.dp(2).toFloat(), 1f)
            setPadding(context.dp(2), context.dp(8), context.dp(2), context.dp(8))
        })

        val gmSensRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        gmSensRow.addView(TextView(context).apply { text = "3D 视野转动灵敏度"; textSize = 12.5f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtGameMouseSensVal = TextView(context).apply {
            text = "1.00x"; textSize = 12.5f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan)
        }
        gmSensRow.addView(txtGameMouseSensVal)
        gmCard.addView(gmSensRow)

        seekGameMouseSens = SeekBar(context).apply {
            max = 54 // 0.30x .. 3.00x (0.05x step)
            progress = 14
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        gameMouseSens = (0.30f + p * 0.05f).coerceIn(0.30f, 3.00f)
                        txtGameMouseSensVal.text = "${"%.2f".format(gameMouseSens)}x"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    cb.onUpdateGameMouseSettings(gameMouseMode, gameMouseSens)
                }
            })
        }
        gmCard.addView(seekGameMouseSens)
        col.addView(gmCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 1. Virtual Mouse Style 2x2 Grid (Flat 2D vector icons, zero emojis!)
        col.addView(sectionLabel("虚拟鼠标样式（支持同步电脑自定义光标）"))
        val gridWrap = LinearLayout(context).apply { orientation = VERTICAL }
        val styleItems = listOf(
            Triple(VirtualCursorStyle.FOLLOW_PC, FlatIcon.DESKTOP_PC to "电脑原样", "实时同步本机自定义/动态光标"),
            Triple(VirtualCursorStyle.WINDOWS, FlatIcon.CURSOR_TARGET to "Windows", "经典白色箭头黑边"),
            Triple(VirtualCursorStyle.MAC, FlatIcon.MOUSE to "macOS", "极简黑色箭头白边"),
            Triple(VirtualCursorStyle.DOT, FlatIcon.CROSSHAIR_AIM to "极简圆点", "半透明圆环精准中心点")
        )
        for (rowIdx in 0..1) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (colIdx in 0..1) {
                val (style, iconTitle, desc) = styleItems[rowIdx * 2 + colIdx]
                val card = LinearLayout(context).apply {
                    orientation = VERTICAL
                    background = context.roundedBg(cardBg, 13, cardBorder)
                    setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                    setOnClickListener {
                        cursorStyle = style
                        refreshAllHighlights()
                        cb.onUpdateVirtualCursor(cursorStyle, cursorSize)
                    }
                }
                val titleRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                titleRow.addView(
                    FlatIconView(context, iconTitle.first, accentCyan, 1.75f),
                    LinearLayout.LayoutParams(context.dp(15), context.dp(15)).apply { marginEnd = context.dp(6) }
                )
                titleRow.addView(TextView(context).apply {
                    text = iconTitle.second
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(txtWhite)
                })
                card.addView(titleRow)
                card.addView(TextView(context).apply {
                    text = desc
                    textSize = 10.5f
                    setTextColor(txtSub)
                    setPadding(0, context.dp(4), 0, 0)
                })
                cursorStyleCards[style] = card
                row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (colIdx == 0) marginEnd = context.dp(7)
                })
            }
            gridWrap.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(7)
            })
        }
        col.addView(gridWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(4)
        })

        // 2. Virtual Mouse Size Slider
        val sizeCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        val sizeRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        sizeRow.addView(TextView(context).apply { text = "虚拟鼠标大小"; textSize = 13f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtCursorSizeVal = TextView(context).apply { text = "100%"; textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan) }
        sizeRow.addView(txtCursorSizeVal)
        sizeCard.addView(sizeRow)

        seekCursorSize = SeekBar(context).apply {
            max = 160 // 60%..220%
            progress = 40
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        cursorSize = (0.6f + p / 100f).coerceIn(0.6f, 2.2f)
                        txtCursorSizeVal.text = "${(cursorSize * 100f).roundToInt()}%"
                        cb.onUpdateVirtualCursor(cursorStyle, cursorSize)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    refreshAllHighlights()
                    cb.onUpdateVirtualCursor(cursorStyle, cursorSize)
                }
            })
        }
        sizeCard.addView(seekCursorSize)
        col.addView(sizeCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 3. Trackpad & Pointer Sensitivity + Precision Acceleration
        col.addView(sectionLabel("相对触控板 / 虚拟鼠标手感"))
        val sensCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        val sRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        sRow.addView(TextView(context).apply { text = "指针移动灵敏度 (0.10x ~ 2.00x)"; textSize = 13f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtTrackpadSensVal = TextView(context).apply { text = "0.65x"; textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan) }
        sRow.addView(txtTrackpadSensVal)
        sensCard.addView(sRow)

        seekTrackpadSens = SeekBar(context).apply {
            max = 38 // 0.10x .. 2.00x (0.05x precision step!)
            progress = 11
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        trackpadSens = (0.10f + p * 0.05f).coerceIn(0.10f, 2.00f)
                        txtTrackpadSensVal.text = "${"%.2f".format(trackpadSens)}x"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    refreshAllHighlights()
                    cb.onUpdateTrackpadSettings(trackpadSens, trackpadAccel, naturalScroll)
                }
            })
        }
        sensCard.addView(seekTrackpadSens)
        sensCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val accelRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val accelCol = LinearLayout(context).apply { orientation = VERTICAL }
        accelCol.addView(TextView(context).apply { text = "精确移动（非线性微调加速）"; textSize = 13f; setTextColor(txtWhite) })
        accelCol.addView(TextView(context).apply {
            text = "按物理滑速分段：轻移降速防漂移，快甩自动跨屏"
            textSize = 11f
            setTextColor(txtSub)
        })
        swTrackpadAccel = Switch(context).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    trackpadAccel = checked
                    refreshAllHighlights()
                    cb.onUpdateTrackpadSettings(trackpadSens, trackpadAccel, naturalScroll)
                }
            }
        }
        accelRow.addView(accelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        accelRow.addView(swTrackpadAccel)
        sensCard.addView(accelRow)

        sensCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val natRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val natCol = LinearLayout(context).apply { orientation = VERTICAL }
        natCol.addView(TextView(context).apply { text = "自然滚动方向（反向滚轮）"; textSize = 13f; setTextColor(txtWhite) })
        natCol.addView(TextView(context).apply {
            text = "关闭：双指下滑=滚轮向下；开启：内容跟随手指移动"
            textSize = 11f
            setTextColor(txtSub)
        })
        swNaturalScroll = Switch(context).apply {
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    naturalScroll = checked
                    cb.onUpdateTrackpadSettings(trackpadSens, trackpadAccel, naturalScroll)
                }
            }
        }
        natRow.addView(natCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        natRow.addView(swNaturalScroll)
        sensCard.addView(natRow)

        sensCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val hapRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hapCol = LinearLayout(context).apply { orientation = VERTICAL }
        hapCol.addView(TextView(context).apply { text = "按键震动反馈（电脑键盘 / 快捷键）"; textSize = 13f; setTextColor(txtWhite) })
        hapCol.addView(TextView(context).apply {
            text = "默认开启：点击电脑键盘与快捷键时触发清晰触感震动"
            textSize = 11f
            setTextColor(txtSub)
        })
        swKeyboardHaptic = Switch(context).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    keyboardHapticOn = checked
                    cb.onToggleKeyboardHaptic(checked)
                }
            }
        }
        hapRow.addView(hapCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hapRow.addView(swKeyboardHaptic)
        sensCard.addView(hapRow)

        sensCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val hideCurRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hideCurCol = LinearLayout(context).apply { orientation = VERTICAL }
        hideCurCol.addView(TextView(context).apply { text = "虚拟鼠标隐藏电脑原指针"; textSize = 13f; setTextColor(txtWhite) })
        hideCurCol.addView(TextView(context).apply {
            text = "仅在手机端绘制 0ms 虚拟光标，彻底消除双指针拖尾重影"
            textSize = 11f
            setTextColor(txtSub)
        })
        swHidePcCursorInVirtualMouse = Switch(context).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    hidePcCursorInVirtualMouseOn = checked
                    cb.onToggleHidePcCursorInVirtualMouse(checked)
                }
            }
        }
        hideCurRow.addView(hideCurCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hideCurRow.addView(swHidePcCursorInVirtualMouse)
        sensCard.addView(hideCurRow)

        sensCard.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) })

        val liftKbRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val liftKbCol = LinearLayout(context).apply { orientation = VERTICAL }
        liftKbCol.addView(TextView(context).apply { text = "弹键盘时自动顶起画面"; textSize = 13f; setTextColor(txtWhite) })
        liftKbCol.addView(TextView(context).apply {
            text = "画面底部紧贴键盘上方，且支持上半屏虚鼠上下拖动推屏"
            textSize = 11f
            setTextColor(txtSub)
        })
        swLiftScreenForKeyboard = Switch(context).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    liftScreenForKeyboardOn = checked
                    cb.onToggleLiftScreenForKeyboard(checked)
                }
            }
        }
        liftKbRow.addView(liftKbCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        liftKbRow.addView(swLiftScreenForKeyboard)
        sensCard.addView(liftKbRow)

        col.addView(sensCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // 4. Aligned Multi-Touch Gesture Guide Card
        col.addView(sectionLabel("触屏与多指手势指南"))
        val guideCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        val gestures = listOf(
            "单指轻点 / 双击" to "鼠标左键单击 / 双击",
            "单指长按" to "触屏：右键 ｜ 触控/虚鼠：按住拖拽",
            "双指轻点" to "鼠标右键点击",
            "双指上下/左右滑" to "高精度无极平滑滚动（跟手变速 + 惯性滑行，支持横向）",
            "虚拟鼠标推边" to "放大画面后滑至屏幕边缘自动平移视口",
            "双指捏合 / 张开" to "1x ~ 5x 无级缩放画面（缩放时可同步微调位置）",
            "三指轻点" to "快速弹出 / 隐藏键盘",
            "三指上滑 / 下滑" to "多任务视图 / 显示桌面",
            "三指左滑 / 右滑" to "快速切换窗口 (Alt+Tab)"
        )
        for ((idx, pair) in gestures.withIndex()) {
            val gRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(5), 0, context.dp(5))
            }
            gRow.addView(TextView(context).apply {
                text = pair.first
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accentCyan)
            }, LinearLayout.LayoutParams(context.dp(106), ViewGroup.LayoutParams.WRAP_CONTENT))
            gRow.addView(TextView(context).apply {
                text = pair.second
                textSize = 11.5f
                setTextColor(txtWhite)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            guideCard.addView(gRow)
            if (idx < gestures.lastIndex) {
                guideCard.addView(View(context).apply { setBackgroundColor(Color.parseColor("#424755")) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
            }
        }
        col.addView(guideCard)
        return scroll
    }

    // ==================== PAGE 4B: ON-SCREEN TOUCH KEY MAPPING (< 按键映射) ====================

    private fun buildKeymapPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("按键映射") { showPage(pageMain) })

        // Master Toggle + Visual Drag Editor CTA
        val topCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        }
        val swRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        swRow.addView(
            makeIconBadge(FlatIcon.KEYMAP_BUTTONS, accentCyan),
            LinearLayout.LayoutParams(context.dp(30), context.dp(30)).apply { marginEnd = context.dp(10) }
        )
        val swCol = LinearLayout(context).apply { orientation = VERTICAL }
        swCol.addView(TextView(context).apply { text = "开启屏幕触控按键映射"; textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(txtWhite) })
        swCol.addView(TextView(context).apply { text = "WASD 摇杆 + 开火/开镜压枪 + 自定义 PC 键盘浮窗"; textSize = 11f; setTextColor(txtSub) })
        swTouchKeymap = Switch(context).apply {
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    touchKeymapOn = checked
                    refreshAllHighlights()
                    cb.onToggleTouchKeymap(checked)
                }
            }
        }
        swRow.addView(swCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
        swRow.addView(swTouchKeymap)
        topCard.addView(swRow)

        val btnEditLayout = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = context.roundedBg(blueActive, 11)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            attachSpringPress(this)
            setOnClickListener { cb.onEnterTouchKeymapEditMode() }
            addView(FlatIconView(context, FlatIcon.EDIT_PEN, Color.WHITE, 1.85f), LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply { marginEnd = context.dp(7) })
            addView(TextView(context).apply {
                text = "可视化拖拽编辑按键位置与名称"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
        }
        topCard.addView(btnEditLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        })

        // Transparency slider
        val alphaRow = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(12), 0, 0)
        }
        alphaRow.addView(TextView(context).apply { text = "悬浮按键透明度"; textSize = 12f; setTextColor(txtSub) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtKeymapAlphaVal = TextView(context).apply { text = "72%"; textSize = 12f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan) }
        alphaRow.addView(txtKeymapAlphaVal)
        topCard.addView(alphaRow)

        seekKeymapAlpha = SeekBar(context).apply {
            max = 70 // 25%..95%
            progress = 47
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        touchKeymapAlpha = (0.25f + p / 100f).coerceIn(0.25f, 0.95f)
                        txtKeymapAlphaVal.text = "${(touchKeymapAlpha * 100f).roundToInt()}%"
                        cb.onTouchKeymapAlphaChanged(touchKeymapAlpha)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    cb.onTouchKeymapAlphaChanged(touchKeymapAlpha)
                }
            })
        }
        topCard.addView(seekKeymapAlpha)
        col.addView(topCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })

        // Profile list header + New Profile CTA
        val profHead = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), 0, context.dp(2), context.dp(6))
        }
        profHead.addView(TextView(context).apply { text = "映射方案（点击切换，可自定义多套）"; textSize = 11.5f; setTextColor(txtSub) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        profHead.addView(TextView(context).apply {
            text = "+ 新建方案"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentCyan)
            setPadding(context.dp(8), context.dp(3), context.dp(4), context.dp(3))
            setOnClickListener {
                ModernFlatDialog.showInput(
                    context = context,
                    theme = ModernDialogTheme.DARK,
                    title = "新建按键映射方案",
                    subtitle = "创建后可自由拖拽与添加任意 PC 按键",
                    icon = FlatIcon.KEYMAP_BUTTONS,
                    hint = "例如：三角洲行动 / 赛博朋克",
                    positiveLabel = "创建"
                ) { name ->
                    val clean = name.trim()
                    if (clean.isNotEmpty()) cb.onCreateTouchKeymapProfile(clean)
                }
            }
        })
        col.addView(profHead)

        keymapProfilesContainer = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(keymapProfilesContainer)
        return scroll
    }

    private fun rebuildKeymapProfilesList() {
        keymapProfilesContainer.removeAllViews()
        for (prof in keymapProfiles) {
            val active = prof.id == activeKeymapProfileId
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBg(
                    if (active) Color.parseColor("#1D3358") else cardBg,
                    13,
                    if (active) blueActive else cardBorder
                )
                setPadding(context.dp(13), context.dp(11), context.dp(10), context.dp(11))
                attachSpringPress(this)
                setOnClickListener {
                    activeKeymapProfileId = prof.id
                    rebuildKeymapProfilesList()
                    refreshAllHighlights()
                    cb.onSelectTouchKeymapProfile(prof.id)
                }
            }
            card.addView(
                makeIconBadge(FlatIcon.KEYMAP_BUTTONS, if (active) Color.WHITE else accentCyan),
                LinearLayout.LayoutParams(context.dp(28), context.dp(28)).apply { marginEnd = context.dp(10) }
            )
            val infoCol = LinearLayout(context).apply { orientation = VERTICAL }
            infoCol.addView(TextView(context).apply {
                text = prof.name
                textSize = 13.5f
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.WHITE)
            })
            infoCol.addView(TextView(context).apply {
                text = "${prof.controls.size} 个映射按键${if (active) " · 当前使用中" else ""}"
                textSize = 11f
                setTextColor(if (active) Color.parseColor("#93C5FD") else txtSub)
            })
            card.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val moreBtn = FrameLayout(context).apply {
                background = context.roundedBg(cardBgDark, 9, cardBorder)
                addView(
                    FlatIconView(context, FlatIcon.EDIT_PEN, txtSub, 1.75f),
                    FrameLayout.LayoutParams(context.dp(14), context.dp(14), Gravity.CENTER)
                )
                setOnClickListener { showKeymapProfileActions(prof) }
            }
            card.addView(moreBtn, LinearLayout.LayoutParams(context.dp(30), context.dp(30)).apply { marginStart = context.dp(8) })
            keymapProfilesContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            })
        }
    }

    private fun showKeymapProfileActions(prof: TouchKeymapProfile) {
        val opts = mutableListOf(
            ModernActionOption(FlatIcon.EDIT_PEN, "重命名方案", "修改方案显示名称") {
                ModernFlatDialog.showInput(
                    context = context,
                    theme = ModernDialogTheme.DARK,
                    title = "重命名映射方案",
                    icon = FlatIcon.EDIT_PEN,
                    initialValue = prof.name,
                    positiveLabel = "保存"
                ) { newName ->
                    val clean = newName.trim()
                    if (clean.isNotEmpty()) cb.onRenameTouchKeymapProfile(prof.id, clean)
                }
            },
            ModernActionOption(FlatIcon.REFRESH_ARROW, "恢复默认按键布局", "重置为该方案的推荐按键位置") {
                cb.onResetTouchKeymapProfile(prof.id)
            }
        )
        if (keymapProfiles.size > 1) {
            opts.add(
                ModernActionOption(FlatIcon.TRASH_BIN, "删除此方案", "删除后不可恢复", isDanger = true) {
                    cb.onDeleteTouchKeymapProfile(prof.id)
                }
            )
        }
        ModernFlatDialog.showActionSheet(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = prof.name,
            subtitle = "共 ${prof.controls.size} 个屏幕映射按键",
            icon = FlatIcon.KEYMAP_BUTTONS,
            options = opts
        )
    }

    // ==================== PAGE 5: PERIPHERALS SUB-PAGE (< 外设) ====================

    private fun buildPeripheralsPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("外设") { showPage(pageMain) })

        val groupCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14)
        }

        val (gpRow, gpCountTv) = buildFlatCompactNavRow(FlatIcon.GAMEPAD, "手柄", "无") { showPage(pageGamepad) }
        txtPeriGamepadCount = gpCountTv
        groupCard.addView(gpRow)
        groupCard.addView(hairlineDivider())

        val (kbRow, kbCountTv) = buildFlatCompactNavRow(FlatIcon.KEYBOARD, "外接键盘", "无障碍 / 按键替代") {
            showPage(pageExternalKeyboard)
        }
        txtPeriKeyboardCount = kbCountTv
        groupCard.addView(kbRow)
        groupCard.addView(hairlineDivider())

        val (msRow, msCountTv) = buildFlatCompactNavRow(FlatIcon.MOUSE, "鼠标", "无") {
            Toast.makeText(context, "支持蓝牙/USB 实体鼠标直通，玩 FPS 游戏可开启下方指针锁定", Toast.LENGTH_SHORT).show()
        }
        txtPeriMouseCount = msCountTv
        groupCard.addView(msRow)

        col.addView(groupCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // Virtual On-Screen Xbox 360 Gamepad card (turn phone into handheld!)
        val (vgpCard, vgpSw) = buildFlatToggleCard(FlatIcon.GAMEPAD, "屏幕虚拟 Xbox 手柄", "开启悬浮双摇杆与 ABXY 按键，无实体手柄也能畅玩 PC 大作") { checked ->
            if (!isSyncingUi) {
                virtualGamepadOn = checked
                isSyncingUi = true; try { swVirtualGamepad.isChecked = checked } finally { isSyncingUi = false }
                cb.onToggleVirtualGamepad(checked)
            }
        }
        swPeriVirtualGamepad = vgpSw
        col.addView(vgpCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(9)
        })

        // FPS Pointer Lock card
        val (plCard, plSw) = buildFlatToggleCard(FlatIcon.CROSSHAIR_AIM, "实体鼠标 FPS 指针锁定", "连接蓝牙/USB 实体鼠标时锁定指针用于 3D/FPS 360° 视角转向") { checked ->
            if (!isSyncingUi) {
                pointerLockOn = checked
                swPointerLock.isChecked = checked
                cb.onTogglePointerLock(checked)
            }
        }
        swPeriPointerLock = plSw
        col.addView(plCard)

        return scroll
    }

    // ==================== PAGE 5B: EXTERNAL KEYBOARD SUB-PAGE (< 键盘 — UU Screenshots 5 & 6!) ====================

    private fun buildExternalKeyboardPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("键盘") { showPage(pagePeripherals) })

        // Connected Hardware Keyboard Banner Card (e.g., Xiaomi Keyboard)
        val kbBanner = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(13), context.dp(14), context.dp(13))
        }
        kbBanner.addView(
            FlatIconView(context, FlatIcon.KEYBOARD, Color.parseColor("#E2E8F0"), 1.7f),
            LinearLayout.LayoutParams(context.dp(24), context.dp(24)).apply { marginEnd = context.dp(12) }
        )
        txtExtKbDeviceName = TextView(context).apply {
            text = "未检测到外接实体键盘"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        kbBanner.addView(txtExtKbDeviceName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(kbBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(14)
        })

        col.addView(sectionLabel("处理安卓系统占用按键问题"))

        // Unified Segmented Container: 「全键盘控制 | 按键替代」
        val mainCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
        }

        val tabBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(cardBgDark, 12)
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        segExtKbFull = buildSegmentPill("全键盘控制") {
            extKbTabIsRemap = false
            refreshAllHighlights()
        }
        segExtKbRemap = buildSegmentPill("按键替代") {
            extKbTabIsRemap = true
            refreshAllHighlights()
        }
        tabBar.addView(segExtKbFull, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        tabBar.addView(segExtKbRemap, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        mainCard.addView(tabBar)

        // --- Panel A: 全键盘控制 (Accessibility Service Full Key Interception) ---
        boxExtKbFull = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(14))
        }
        val accRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(4), 0, context.dp(10))
            setOnClickListener { cb.onOpenAccessibilitySettings() }
            attachSpringPress(this)
        }
        accRow.addView(TextView(context).apply {
            text = "无障碍设置"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtAccessibilityStatus = TextView(context).apply {
            text = "未开启"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtSub)
        }
        accRow.addView(txtAccessibilityStatus)
        boxExtKbFull.addView(accRow)

        boxExtKbFull.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { bottomMargin = context.dp(10) })

        boxExtKbFull.addView(TextView(context).apply {
            text = "若平板/手机系统占用了 Win、Alt+Tab、Win+D 等热键，请前往系统无障碍开启「LanDesk 远程键盘外设」权限，即可启用全键盘控制直通电脑。"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setLineSpacing(context.dp(3).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // Jump-to-Accessibility CTA Button
        val btnOpenAcc = TextView(context).apply {
            text = "前往系统无障碍设置开启权限  ›"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = context.roundedBg(blueActive, 10)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            attachSpringPress(this)
            setOnClickListener { cb.onOpenAccessibilitySettings() }
        }
        boxExtKbFull.addView(btnOpenAcc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(12)
        })

        // Master switch for Accessibility interception
        val fullSwRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fullSwRow.addView(TextView(context).apply {
            text = "启用全键盘系统热键拦截"
            textSize = 13f
            setTextColor(txtWhite)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swFullKeyboardCtrl = Switch(context).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    extKbPrefs = extKbPrefs.copy(fullKeyboardControlEnabled = checked)
                    cb.onUpdateExternalKeyboardPrefs(extKbPrefs)
                }
            }
        }
        fullSwRow.addView(swFullKeyboardCtrl)
        boxExtKbFull.addView(fullSwRow)

        boxExtKbFull.addView(TextView(context).apply {
            text = "* 隐私声明：此权限仅在远程桌面画面内拦截外接键盘按键，绝不读取屏幕内容或抓取任何信息。"
            textSize = 11f
            setTextColor(txtSub)
            setLineSpacing(context.dp(2).toFloat(), 1f)
            setPadding(0, context.dp(8), 0, 0)
        })
        mainCard.addView(boxExtKbFull)

        // --- Panel B: 按键替代 (Zero-Permission Key Substitutions — UU Screenshot 6!) ---
        boxExtKbRemap = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(10))
        }

        fun addRemapRow(label: String, initial: Boolean, onToggle: (Boolean) -> Unit): Switch {
            val r = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(10), 0, context.dp(10))
            }
            r.addView(TextView(context).apply {
                text = label
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(txtWhite)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(context).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, checked ->
                    if (!isSyncingUi) onToggle(checked)
                }
            }
            r.addView(sw)
            boxExtKbRemap.addView(r)
            return sw
        }

        swRemapRCtrlWin = addRemapRow("「右 Ctrl」=「Win」", true) { checked ->
            extKbPrefs = extKbPrefs.copy(remapRightCtrlToWin = checked)
            cb.onUpdateExternalKeyboardPrefs(extKbPrefs)
        }
        boxExtKbRemap.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        swRemapAltCapsTab = addRemapRow("「Alt + Caps」=「Alt + Tab」", true) { checked ->
            extKbPrefs = extKbPrefs.copy(remapAltCapsToAltTab = checked)
            cb.onUpdateExternalKeyboardPrefs(extKbPrefs)
        }
        boxExtKbRemap.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        swRemapRAltEsc = addRemapRow("「右 Alt」=「Esc」", false) { checked ->
            extKbPrefs = extKbPrefs.copy(remapRightAltToEsc = checked)
            cb.onUpdateExternalKeyboardPrefs(extKbPrefs)
        }
        mainCard.addView(boxExtKbRemap)

        col.addView(mainCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        col.addView(TextView(context).apply {
            text = "支持蓝牙、磁吸（如小米平板键盘）及有线 USB 键盘直通电脑；未开无障碍时，按键替代同样立即生效。"
            textSize = 11.5f
            setTextColor(txtSub)
            setLineSpacing(context.dp(3).toFloat(), 1f)
            setPadding(context.dp(4), 0, context.dp(4), 0)
        })

        return scroll
    }

    // ==================== PAGE 6: GAMEPAD SUB-PAGE (< 手柄设置) ====================

    private fun buildGamepadPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("手柄设置") { showPage(pagePeripherals) })

        txtGamepadHardwareStatus = TextView(context).apply {
            text = "正在检测实体手柄..."
            textSize = 11.5f
            setTextColor(txtWhite)
            background = context.roundedBg(cardBgDark, 10, Color.parseColor("#3B82F6"))
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        col.addView(txtGamepadHardwareStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // Built-in Virtual Xbox 360 Gamepad Overlay + Transparency Slider
        val vgpBox = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        val vgpTop = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val vgpCol = LinearLayout(context).apply { orientation = VERTICAL }
        vgpCol.addView(TextView(context).apply { text = "屏幕虚拟 Xbox 手柄"; textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(txtWhite) })
        vgpCol.addView(TextView(context).apply { text = "悬浮半透明双摇杆 + ABXY + 扳机，直通 ViGEmBus"; textSize = 11f; setTextColor(txtSub) })
        swVirtualGamepad = Switch(context).apply {
            setOnCheckedChangeListener { _, checked ->
                if (!isSyncingUi) {
                    virtualGamepadOn = checked
                    isSyncingUi = true; try { swPeriVirtualGamepad.isChecked = checked } finally { isSyncingUi = false }
                    cb.onToggleVirtualGamepad(checked)
                }
            }
        }
        vgpTop.addView(vgpCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        vgpTop.addView(swVirtualGamepad)
        vgpBox.addView(vgpTop)

        val alphaRow = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(8), 0, 0)
        }
        alphaRow.addView(TextView(context).apply { text = "虚拟手柄透明度"; textSize = 12f; setTextColor(txtSub) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        txtVirtualGamepadAlphaVal = TextView(context).apply { text = "65%"; textSize = 12f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan) }
        alphaRow.addView(txtVirtualGamepadAlphaVal)
        vgpBox.addView(alphaRow)

        seekVirtualGamepadAlpha = SeekBar(context).apply {
            max = 70 // 25% .. 95%
            progress = 40
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        virtualGamepadAlpha = (0.25f + p / 100f).coerceIn(0.25f, 0.95f)
                        txtVirtualGamepadAlphaVal.text = "${(virtualGamepadAlpha * 100f).roundToInt()}%"
                        cb.onVirtualGamepadAlphaChanged(virtualGamepadAlpha)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    cb.onVirtualGamepadAlphaChanged(virtualGamepadAlpha)
                }
            })
        }
        vgpBox.addView(seekVirtualGamepadAlpha)
        col.addView(vgpBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        val (plCard, plSw) = buildFlatToggleCard(FlatIcon.CROSSHAIR_AIM, "相对视角与指针锁定", "3D/FPS 游戏无限视角转向") { checked ->
            if (!isSyncingUi) {
                pointerLockOn = checked
                swPeriPointerLock.isChecked = checked
                cb.onTogglePointerLock(checked)
            }
        }
        swPointerLock = plSw
        col.addView(plCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(7) })

        val (rsCard, rsSw) = buildFlatToggleCard(FlatIcon.GAMEPAD, "右摇杆模拟鼠标视角", "用实体手柄右摇杆控制桌面指针或游戏视角") { checked ->
            if (!isSyncingUi) { rightStickMouseLook = checked; emitGamepadSettings() }
        }
        swRightStickLook = rsSw
        col.addView(rsCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(10) })

        col.addView(sectionLabel("摇杆死区调节"))
        val dzCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        }
        val (lRow, lVal, lSeek) = buildDeadzoneRow("左摇杆死区", (leftDeadzone * 100).roundToInt()) { pct ->
            leftDeadzone = pct / 100f; emitGamepadSettings()
        }
        txtLeftDzVal = lVal; seekLeftDz = lSeek
        dzCard.addView(lRow)

        val (rRow, rVal, rSeek) = buildDeadzoneRow("右摇杆死区", (rightDeadzone * 100).roundToInt()) { pct ->
            rightDeadzone = pct / 100f; emitGamepadSettings()
        }
        txtRightDzVal = rVal; seekRightDz = rSeek
        dzCard.addView(rRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) })
        col.addView(dzCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(10) })

        col.addView(sectionLabel("键位重映射（按电脑记忆）"))
        val (abCard, abSw) = buildFlatToggleCard(FlatIcon.REFRESH_ARROW, "A / B 键互换 (Switch 布局)", "将任天堂手柄确认/取消映射为 Xbox 习惯") { checked ->
            if (!isSyncingUi) { swapAB = checked; emitGamepadSettings() }
        }
        swSwapAB = abSw
        col.addView(abCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(7) })

        val (xyCard, xySw) = buildFlatToggleCard(FlatIcon.REFRESH_ARROW, "X / Y 键互换", "适配不同品牌手柄按键布局") { checked ->
            if (!isSyncingUi) { swapXY = checked; emitGamepadSettings() }
        }
        swSwapXY = xySw
        col.addView(xyCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(7) })

        val (remapRow, remapSub) = buildFlatCompactNavRow(FlatIcon.SETTINGS_GEAR, "自定义单键重映射", "默认原厂映射") { showButtonRemapDialog() }
        remapRow.background = context.roundedBg(cardBg, 14, cardBorder)
        txtCustomRemapSummary = remapSub
        col.addView(remapRow)
        return scroll
    }

    // ==================== PAGE 7: MORE SUB-PAGE (< 更多 — UU Image 2!) ====================

    private fun buildMorePage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("更多功能") { showPage(pageMain) })

        // 1. 文件传输、网络状态 & 性能诊断日志 grouped flat card
        val topNavCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
        }
        topNavCard.addView(buildFlatCompactNavRow(FlatIcon.FILE_TRANSFER, "文件传输", "双向续传") { cb.onOpenFileTransfer() }.first)
        topNavCard.addView(hairlineDivider())
        val (netRow, netLatTv) = buildFlatCompactNavRow(FlatIcon.GLOBE_NET, "网络状态", "-- ms") { showPage(pageNetworkStats) }
        txtMoreNetLatency = netLatTv
        topNavCard.addView(netRow)
        topNavCard.addView(hairlineDivider())
        topNavCard.addView(buildFlatCompactNavRow(FlatIcon.SPEED_GAUGE, "性能诊断日志", "实时录制・导出") { cb.onOpenPerfLog() }.first)
        col.addView(topNavCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        // 2. Privacy Screen, Host Audio Mute & Relay Fallback
        val (privCard, privSw) = buildFlatToggleCard(
            FlatIcon.SHIELD_PRIVACY,
            "隐私防窥屏（电脑黑屏防偷看）",
            "电脑显示器隐藏为黑屏保护隐私，手机画面与操作零影响（断开自动恢复）"
        ) { checked ->
            if (!isSyncingUi) {
                privacyScreenOn = checked
                cb.onTogglePrivacyScreen(checked)
            }
        }
        swPrivacyScreen = privSw
        col.addView(privCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        val (muteHostCard, muteHostSw, muteHostSubTv) = buildFlatToggleCardWithSub(
            FlatIcon.SOUND_OFF,
            "被控端静音运行",
            "静音电脑本地扬声器（若装有虚拟声卡则手机仍可清晰听声）"
        ) { checked ->
            if (!isSyncingUi) {
                muteHostAudioOn = checked
                cb.onToggleMuteHostAudio(checked)
            }
        }
        swMuteHostAudio = muteHostSw
        txtMuteHostAudioSub = muteHostSubTv
        col.addView(muteHostCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        val (relayCard, relaySw) = buildFlatToggleCard(FlatIcon.CLOUD_RELAY, "使用安全中转连接", "直连卡顿或跨网异常时可切换，仅本次远控生效") { checked ->
            if (!isSyncingUi) {
                forceRelayOn = checked
                cb.onToggleForceRelay(checked)
            }
        }
        swForceRelay = relaySw
        col.addView(relayCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        // 3. Clipboard Sync grouped card
        val clipCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
        }
        val (cRow, cSw) = buildFlatInlineSwitchRow(FlatIcon.CLIPBOARD, "双向剪贴板同步") { checked ->
            if (!isSyncingUi) {
                clipboardSyncOn = checked
                cb.onToggleClipboardSync(checked)
            }
        }
        swClipboardSync = cSw
        clipCard.addView(cRow)
        clipCard.addView(hairlineDivider())
        clipCard.addView(buildFlatCompactNavRow(FlatIcon.UPLOAD_ARROW, "立即发送手机剪贴板", "") { cb.onSendClipboard() }.first)
        col.addView(clipCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        // 4. Liquid Glass Rail Auto-Hide, Custom Countdown & HUD grouped card
        val uiCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
        }
        val (ahRow, ahSw) = buildFlatInlineSwitchRow(FlatIcon.VIEW_ONLY, "自动收起液态玻璃悬浮栏") { checked ->
            if (!isSyncingUi) {
                autoHideRailOn = checked
                cb.onToggleAutoHideRail(checked)
            }
        }
        swAutoHideRail = ahSw
        uiCard.addView(ahRow)
        uiCard.addView(hairlineDivider())

        val (ahZoomRow, ahZoomSw) = buildFlatInlineSwitchRow(FlatIcon.SEARCH_LENS, "放大画面自动隐匿悬浮栏") { checked ->
            if (!isSyncingUi) {
                autoHideRailOnZoomOn = checked
                cb.onToggleAutoHideRailOnZoom(checked)
            }
        }
        swAutoHideRailOnZoom = ahZoomSw
        uiCard.addView(ahZoomRow)
        uiCard.addView(hairlineDivider())

        // Custom auto-collapse countdown selector (2s / 3s / 5s / 8s / 15s)
        val timerCol = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(14), context.dp(9), context.dp(14), context.dp(10))
        }
        timerCol.addView(TextView(context).apply {
            text = "悬浮栏自动收起倒计时"
            textSize = 12f
            setTextColor(txtSub)
            setPadding(0, 0, 0, context.dp(7))
        })
        val timerRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val secOptions = listOf(2, 3, 5, 8, 15)
        for ((idx, sec) in secOptions.withIndex()) {
            val pill = TextView(context).apply {
                text = "${sec}秒"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(6), 0, context.dp(6))
                setOnClickListener {
                    railAutoHideSec = sec
                    refreshAllHighlights()
                    cb.onSelectRailAutoHideSeconds(sec)
                }
            }
            railHideSecPills[sec] = pill
            timerRow.addView(pill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < secOptions.lastIndex) marginEnd = context.dp(5)
            })
        }
        timerCol.addView(timerRow)
        uiCard.addView(timerCol)
        uiCard.addView(hairlineDivider())

        val (hudRow, hudSw) = buildFlatInlineSwitchRow(FlatIcon.SPEED_GAUGE, "左上角悬浮性能监控") { checked ->
            if (!isSyncingUi) cb.onToggleHud(checked)
        }
        swShowHud = hudSw
        uiCard.addView(hudRow)
        col.addView(uiCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(9) })

        // 5. Boot Auto-Unlock, Lock Screen & Remote Power Management grouped card
        val lockCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
        }
        val (autoUnlRow, autoUnlSub) = buildFlatCompactNavRow(FlatIcon.KEY_CREDENTIAL, "开机/锁屏自动输密解锁", "未配置") {
            showAutoUnlockConfigDialog()
        }
        txtAutoUnlockSummary = autoUnlSub
        lockCard.addView(autoUnlRow)
        lockCard.addView(hairlineDivider())
        lockCard.addView(buildFlatCompactNavRow(FlatIcon.UNLOCK, "立即唤醒 / 解锁锁屏", "输密或唤醒") { cb.onUnlockPc() }.first)
        lockCard.addView(hairlineDivider())
        lockCard.addView(buildFlatCompactNavRow(FlatIcon.LOCK, "锁定电脑屏幕 (Win+L)", "") { cb.onLockPc() }.first)
        lockCard.addView(hairlineDivider())
        lockCard.addView(buildFlatCompactNavRow(FlatIcon.POWER, "远程电源管理", "休眠・重启・关机") { showPowerMenuDialog() }.first)
        col.addView(lockCard)

        return scroll
    }

    private fun showAutoUnlockConfigDialog() {
        val box = LinearLayout(context).apply { orientation = VERTICAL }
        val swRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBg(cardBg, 12, cardBorder)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        val swCol = LinearLayout(context).apply { orientation = VERTICAL }
        swCol.addView(TextView(context).apply { text = "连入锁屏时自动输入密码进入桌面"; textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(txtWhite) })
        swCol.addView(TextView(context).apply { text = "支持开机/重启后 Windows Hello PIN 或登录密码，同时同步加密存入电脑"; textSize = 11f; setTextColor(txtSub) })
        val swEnable = Switch(context).apply { isChecked = autoUnlockEnabled }
        swRow.addView(swCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
        swRow.addView(swEnable)
        box.addView(swRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(10) })

        val inputPwd = ModernFlatDialog.makeStyledInput(
            context = context,
            theme = ModernDialogTheme.DARK,
            hintText = if (hasAutoUnlockPassword) "已保存密码（留空则保持不变，或输入新密码更新）" else "请输入电脑 Windows 锁屏 PIN 或登录密码",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        box.addView(inputPwd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        ModernFlatDialog.showCustom(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = "开机/锁屏自动输入密码",
            subtitle = "仅用于本人连接此电脑时在锁屏界面自动解锁",
            icon = FlatIcon.KEY_CREDENTIAL,
            contentView = box,
            positiveLabel = "保存并生效",
            onPositive = { dlg ->
                val rawPwd = inputPwd.text.toString()
                val enableNow = swEnable.isChecked || rawPwd.isNotEmpty()
                autoUnlockEnabled = enableNow
                if (rawPwd.isNotEmpty()) hasAutoUnlockPassword = true
                cb.onUpdateAutoUnlockSettings(enableNow, rawPwd.ifEmpty { null }, triggerNow = true)
                dlg.dismiss()
            },
            neutralLabel = if (hasAutoUnlockPassword) "清除密码" else null,
            onNeutral = if (hasAutoUnlockPassword) { dlg ->
                autoUnlockEnabled = false
                hasAutoUnlockPassword = false
                cb.onUpdateAutoUnlockSettings(false, "", triggerNow = false)
                dlg.dismiss()
            } else null,
            negativeLabel = "取消"
        )
    }

    private fun showPowerMenuDialog() {
        ModernFlatDialog.showActionSheet(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = "远程电源管理",
            subtitle = "控制被控电脑的显示唤醒与电源状态",
            icon = FlatIcon.POWER,
            options = listOf(
                ModernActionOption(FlatIcon.DISPLAY, "唤醒电脑显示器", "防止息屏或黑屏状态", accentColor = accentCyan) {
                    cb.onRemotePowerAction("WAKE_DISPLAY")
                },
                ModernActionOption(FlatIcon.LOCK, "立即锁定电脑屏幕", "执行 Win + L 安全锁屏") {
                    cb.onLockPc()
                },
                ModernActionOption(FlatIcon.SLEEP_MOON, "电脑进入睡眠 (Sleep)", "睡眠后可在局域网内通过 WOL 远程开机") {
                    confirmPowerAction("确认让电脑进入睡眠？", "电脑休眠后可于局域网内使用「远程开机 (WOL)」唤醒。", "SLEEP_PC", danger = false)
                },
                ModernActionOption(FlatIcon.RESTART_SPIN, "远程重启电脑", "3 秒后重启，系统服务将在锁屏前自动重新上线") {
                    confirmPowerAction("确认远程重启电脑？", "电脑将在 3 秒后重启，开启自动解锁后再次连入即可自动进入桌面。", "RESTART_PC", danger = false)
                },
                ModernActionOption(FlatIcon.POWER, "远程关闭电脑", "3 秒后关机，请先确认已保存文档", isDanger = true) {
                    confirmPowerAction("确认远程关闭电脑？", "电脑将在 3 秒后关机，未保存文档可能丢失。", "SHUTDOWN_PC", danger = true)
                }
            )
        )
    }

    private fun confirmPowerAction(title: String, msg: String, actionName: String, danger: Boolean = true) {
        ModernFlatDialog.showConfirm(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = title,
            message = msg,
            icon = FlatIcon.POWER,
            positiveLabel = "确认执行",
            negativeLabel = "取消",
            danger = danger
        ) {
            cb.onRemotePowerAction(actionName)
        }
    }

    // ==================== PAGE 8: NETWORK STATUS (< 网络状态 — UU Image 3!) ====================

    private fun buildNetworkStatsPage(): ScrollView {
        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(buildSubPageHeader("网络状态") { showPage(pageMore) })

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(cardBg, 15)
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        }

        // Top green flat 2D signal header
        val headRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(12))
        }
        headRow.addView(
            makeIconBadge(FlatIcon.WIFI_SIGNAL, accentGreen),
            LinearLayout.LayoutParams(context.dp(28), context.dp(28)).apply { marginEnd = context.dp(9) }
        )
        txtNetHeaderLatency = TextView(context).apply {
            text = "网络延时：-- ms"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
        }
        headRow.addView(txtNetHeaderLatency)
        card.addView(headRow)

        val rows = listOf(
            "frameMs" to "帧延时：",
            "fps" to "帧率：",
            "bitrate" to "带宽占用：",
            "loss" to "丢包率：",
            "duration" to "连接时间：",
            "channel" to "加密通道：",
            "diag" to "链路诊断：",
            "remoteIp" to "被控端IP：",
            "localIp" to "控制端IP：",
            "version" to "客户端版本：",
            "os" to "客户端系统：",
            "hwCodec" to "编解码器：",
            "codecMode" to "编码模式：",
            "capture" to "采集方式："
        )
        for ((key, label) in rows) {
            val r = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(5), 0, context.dp(5))
            }
            r.addView(TextView(context).apply {
                text = label
                textSize = 12.5f
                setTextColor(txtSub)
            }, LinearLayout.LayoutParams(context.dp(92), ViewGroup.LayoutParams.WRAP_CONTENT))
            val valTv = TextView(context).apply {
                text = "--"
                textSize = 12.5f
                setTextColor(txtWhite)
                maxLines = if (key == "diag") 3 else 1
                ellipsize = TextUtils.TruncateAt.END
            }
            netStatValueViews[key] = valTv
            r.addView(valTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(r)
        }

        col.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // Quick flat button to view / copy / export diagnostic performance log directly from Network Status page
        val btnPerfLog = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = context.roundedBg(Color.parseColor("#1D3557"), 12, Color.parseColor("#3B82F6"))
            setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
            setOnClickListener { cb.onOpenPerfLog() }
            addView(
                FlatIconView(context, FlatIcon.SPEED_GAUGE, Color.parseColor("#93C5FD"), 1.85f),
                LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply { marginEnd = context.dp(7) }
            )
            addView(TextView(context).apply {
                text = "查看 / 导出性能诊断日志 (.txt)"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#DBEAFE"))
            })
        }
        col.addView(btnPerfLog)
        return scroll
    }

    // ==================== HELPERS & LIVE UPDATES ====================

    private fun refreshPeripheralsAndGamepadStatus() {
        val pads = GamepadController.listConnectedGamepads()
        var kbCount = 0
        var mouseCount = 0
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (GamepadController.isRealExternalMouse(dev)) mouseCount++
                if (GamepadController.isRealExternalKeyboard(dev)) kbCount++
            }
        } catch (_: Exception) {}

        val kbNames = ExternalKeyboardProcessor.detectExternalKeyboardNames()
        val accEnabled = ExternalKeyboardProcessor.isAccessibilityServiceEnabled(context)

        txtPeriGamepadCount.text = if (pads.isEmpty()) "无" else "${pads.size}个"
        txtPeriKeyboardCount.text = when {
            kbNames.isNotEmpty() -> kbNames.first()
            kbCount > 0 -> "${kbCount}个"
            accEnabled -> "无障碍已开启"
            else -> "未开启无障碍"
        }
        txtPeriMouseCount.text = if (mouseCount == 0) "无" else "${mouseCount}个"

        txtExtKbDeviceName.text = if (kbNames.isNotEmpty()) {
            kbNames.joinToString(" / ")
        } else {
            "未检测到实体键盘（支持蓝牙/磁吸/USB）"
        }
        txtAccessibilityStatus.text = if (accEnabled) "已开启 ✓" else "未开启"
        txtAccessibilityStatus.setTextColor(if (accEnabled) accentGreen else txtSub)

        val total = pads.size + kbCount + mouseCount
        txtPeripheralsRowSub.text = if (total > 0) "已连 ${total} 个外设" else "手柄・键鼠"

        val hasVigem = hostCaps?.hasVirtualGamepadDriver == true
        txtGamepadHardwareStatus.text = buildString {
            append(if (pads.isNotEmpty()) "已连接实体手柄: ${pads.joinToString("、")}\n" else "未检测到实体手柄（连接蓝牙/USB 手柄后自动直通）\n")
            append(if (hasVigem) "电脑端驱动：ViGEmBus 虚拟 Xbox 360 手柄已就绪 ✓" else "电脑端驱动：未安装 ViGEmBus，自动回退为键鼠映射")
        }
    }

    private fun emitGamepadSettings() {
        updateCustomRemapSummary()
        cb.onUpdateGamepadSettings(leftDeadzone, rightDeadzone, rightStickMouseLook, swapAB, swapXY, customRemap.toMap())
    }

    private fun updateCustomRemapSummary() {
        val active = customRemap.filter { it.key != it.value }
        txtCustomRemapSummary.text = if (active.isEmpty()) {
            "默认原厂映射（点击自定义单键）"
        } else {
            active.entries.joinToString(" · ") { "${GamepadController.buttonName(it.key)}→${GamepadController.buttonName(it.value)}" }
        }
    }

    private fun showButtonRemapDialog() {
        val list = LinearLayout(context).apply { orientation = VERTICAL }
        var dlgRef: android.app.Dialog? = null
        for (srcBit in 0 until 15) {
            val mapped = customRemap[srcBit] ?: srcBit
            val changed = mapped != srcBit
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBg(if (changed) Color.parseColor("#1D3358") else cardBg, 11, if (changed) blueActive else cardBorder)
                setPadding(context.dp(12), context.dp(9), context.dp(12), context.dp(9))
                setOnClickListener {
                    dlgRef?.dismiss()
                    showTargetGamepadButtonPicker(srcBit)
                }
            }
            row.addView(TextView(context).apply {
                text = GamepadController.buttonName(srcBit)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(txtWhite)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(context).apply {
                text = "→  ${GamepadController.buttonName(mapped)}"
                textSize = 12.5f
                setTypeface(null, if (changed) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (changed) accentCyan else txtSub)
            })
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(6)
            })
        }
        dlgRef = ModernFlatDialog.showCustom(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = "手柄单键自定义重映射",
            subtitle = "点击任意手柄按键即可修改映射目标",
            icon = FlatIcon.GAMEPAD,
            contentView = list,
            neutralLabel = "恢复默认",
            onNeutral = { dlg ->
                customRemap.clear(); swapAB = false; swapXY = false
                isSyncingUi = true; swSwapAB.isChecked = false; swSwapXY.isChecked = false; isSyncingUi = false
                emitGamepadSettings()
                dlg.dismiss()
            },
            positiveLabel = "完成"
        )
    }

    private fun showTargetGamepadButtonPicker(srcBit: Int) {
        val opts = (0 until 15).map { dstBit ->
            ModernActionOption(
                icon = FlatIcon.GAMEPAD,
                title = GamepadController.buttonName(dstBit),
                subtitle = if (dstBit == srcBit) "恢复原按键" else "按下 ${GamepadController.buttonName(srcBit)} 时触发 ${GamepadController.buttonName(dstBit)}"
            ) {
                if (dstBit == srcBit) customRemap.remove(srcBit) else customRemap[srcBit] = dstBit
                emitGamepadSettings()
                showButtonRemapDialog()
            }
        }
        ModernFlatDialog.showActionSheet(
            context = context,
            theme = ModernDialogTheme.DARK,
            title = "将「${GamepadController.buttonName(srcBit)}」映射到",
            icon = FlatIcon.GAMEPAD,
            options = opts
        )
    }

    private fun updateHardwareCapabilityCards() {
        val hc = hostCaps
        val gpu = hc?.gpuName?.ifBlank { "独立显卡" } ?: "探测中"
        val tierStr = effectiveTiers.availableFpsTiers.joinToString("/")
        val flags = mutableListOf<String>()
        if (effectiveTiers.supports4K) flags.add("4K✓")
        if (effectiveTiers.supportsHdr) flags.add("HDR✓")
        flags.add("4:4:4")
        if (hc?.hasVirtualGamepadDriver == true) flags.add("Xbox手柄✓")
        txtHardwareTiersCard.text = "$gpu · 可用 $tierStr fps · ${flags.joinToString(" · ")}"

        for ((f, seg) in fpsSegments) {
            @Suppress("UNCHECKED_CAST")
            val pair = seg.tag as? Pair<TextView, View>
            val supported = effectiveTiers.availableFpsTiers.contains(f)
            pair?.first?.text = if (f >= 120 && !supported) "${f}帧*" else "${f}帧"
        }

        txtHdrSub.text = when {
            effectiveTiers.supportsHdr -> "双端均支持 HDR10，可直接开启"
            hc?.supportsHdr == false -> "请先在电脑 Windows 显示设置中开启 HDR"
            else -> "需双端屏幕同时支持 HDR"
        }
        txtTabletExtSub.text = if (hc?.hasVirtualDisplayDriver == true) {
            "已检测到虚拟屏驱动，点击一键扩展"
        } else {
            "一键切换 Windows 扩展屏幕模式"
        }
    }

    private fun buildDeadzoneRow(label: String, initialPct: Int, onChange: (Int) -> Unit): Triple<LinearLayout, TextView, SeekBar> {
        val box = LinearLayout(context).apply { orientation = VERTICAL }
        val head = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(context).apply { text = label; textSize = 12.5f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valTv = TextView(context).apply { text = "${initialPct}%"; textSize = 12.5f; setTypeface(null, Typeface.BOLD); setTextColor(accentCyan) }
        head.addView(valTv)
        box.addView(head)

        val sb = SeekBar(context).apply {
            max = 35
            progress = initialPct.coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    valTv.text = "${progress}%"
                    if (fromUser && !isSyncingUi) onChange(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        box.addView(sb)
        return Triple(box, valTv, sb)
    }

    private fun attachSpringPress(view: View) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(75).setInterpolator(pageEase).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(165).setInterpolator(pageEase).start()
                }
            }
            false // Preserve normal OnClickListener behavior!
        }
    }

    private fun buildFlatQuickTile(icon: FlatIcon, label: String, onClick: () -> Unit): Pair<LinearLayout, FlatIconView> {
        val iconView = FlatIconView(context, icon, Color.WHITE, 1.75f)
        val tile = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(4), context.dp(9), context.dp(4), context.dp(8))
            setOnClickListener { onClick() }
            attachSpringPress(this)
            addView(iconView, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
            addView(TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(txtWhite)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, context.dp(5), 0, 0)
            })
        }
        return tile to iconView
    }

    private fun buildFlatInlineSwitchRow(icon: FlatIcon, title: String, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(11), context.dp(12), context.dp(11))
        }
        row.addView(FlatIconView(context, icon, Color.parseColor("#CBD5E1"), 1.65f),
            LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(11) })
        row.addView(TextView(context).apply { text = title; textSize = 13.5f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(context).apply {
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw)
        return row to sw
    }

    private fun buildFlatCompactNavRow(icon: FlatIcon, title: String, rightSummary: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            setOnClickListener { onClick() }
            attachSpringPress(this)
        }
        row.addView(FlatIconView(context, icon, Color.parseColor("#CBD5E1"), 1.65f),
            LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(11) })
        row.addView(TextView(context).apply {
            text = title
            textSize = 13.5f
            setTextColor(txtWhite)
            maxLines = 1
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val rightTv = TextView(context).apply {
            text = rightSummary
            textSize = 11.5f
            setTextColor(txtSub)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(rightTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(6) })
        row.addView(TextView(context).apply { text = "›"; textSize = 18f; setTextColor(txtSub) })
        return row to rightTv
    }

    private fun buildQuickTile(icon: String, label: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = context.roundedBg(cardBg, 13)
            setPadding(context.dp(4), context.dp(8), context.dp(4), context.dp(8))
            setOnClickListener { onClick() }
            attachSpringPress(this)
            addView(TextView(context).apply { text = icon; textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            addView(TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(txtWhite)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, context.dp(4), 0, 0)
            })
        }
    }

    private fun makeIconBadge(icon: FlatIcon, tint: Int): FrameLayout = FrameLayout(context).apply {
        val softBg = Color.argb(38, Color.red(tint), Color.green(tint), Color.blue(tint))
        background = context.roundedBg(softBg, 9)
        addView(FlatIconView(context, icon, tint, 1.8f), FrameLayout.LayoutParams(context.dp(16), context.dp(16), Gravity.CENTER))
    }

    private fun buildSubPageHeader(title: String, onBack: () -> Unit): FrameLayout {
        val bar = FrameLayout(context).apply {
            setPadding(0, context.dp(2), 0, context.dp(12))
        }
        val btnBack = FrameLayout(context).apply {
            background = context.roundedBg(cardBg, 10, cardBorder)
            addView(
                FlatIconView(context, FlatIcon.ARROW_BACK, txtWhite, 1.9f),
                FrameLayout.LayoutParams(context.dp(16), context.dp(16), Gravity.CENTER)
            )
            attachSpringPress(this)
            setOnClickListener { onBack() }
        }
        bar.addView(btnBack, LayoutParams(context.dp(32), context.dp(32), Gravity.START or Gravity.CENTER_VERTICAL))
        bar.addView(TextView(context).apply {
            text = title
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        return bar
    }

    private fun sectionLabel(textStr: String): TextView = TextView(context).apply {
        text = textStr
        textSize = 11.5f
        setTextColor(txtSub)
        setPadding(context.dp(4), context.dp(2), 0, context.dp(6))
    }

    private fun hairlineDivider(): View = View(context).apply {
        setBackgroundColor(dividerColor)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            marginStart = context.dp(14)
            marginEnd = context.dp(14)
        }
    }

    private fun buildSegmentPill(label: String, onClick: () -> Unit): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
            attachSpringPress(this)
        }
        val tv = TextView(context).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtWhite)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        val bar = View(context).apply {
            background = context.roundedBg(Color.WHITE, 2)
            visibility = INVISIBLE
        }
        box.addView(tv)
        box.addView(bar, LinearLayout.LayoutParams(context.dp(16), context.dp(2)).apply { topMargin = context.dp(3) })
        box.tag = tv to bar
        return box
    }

    private fun styleSegment(seg: LinearLayout, active: Boolean) {
        seg.background = if (active) context.roundedBg(blueActive, 9) else null
        @Suppress("UNCHECKED_CAST")
        val pair = seg.tag as? Pair<TextView, View>
        pair?.first?.setTextColor(if (active) Color.WHITE else Color.parseColor("#D1D5DB"))
        pair?.second?.visibility = if (active) VISIBLE else INVISIBLE
    }

    private fun buildFlatToggleCard(icon: FlatIcon, title: String, subtitle: String, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val (row, sw, _) = buildFlatToggleCardWithSub(icon, title, subtitle, onChange)
        return row to sw
    }

    private fun buildFlatToggleCardWithSub(icon: FlatIcon, title: String, subtitle: String, onChange: (Boolean) -> Unit): Triple<LinearLayout, Switch, TextView> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBg(cardBg, 14, cardBorder)
            setPadding(context.dp(13), context.dp(11), context.dp(12), context.dp(11))
        }
        row.addView(
            makeIconBadge(icon, accentCyan),
            LinearLayout.LayoutParams(context.dp(30), context.dp(30)).apply { marginEnd = context.dp(10) }
        )
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(TextView(context).apply { text = title; textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(txtWhite) })
        val subTv = TextView(context).apply {
            text = subtitle
            textSize = 11f
            setTextColor(txtSub)
            visibility = if (subtitle.isEmpty()) GONE else VISIBLE
            setPadding(0, context.dp(2), 0, 0)
        }
        col.addView(subTv)
        val sw = Switch(context).apply {
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
        row.addView(sw)
        return Triple(row, sw, subTv)
    }

    private fun buildToggleCard(title: String, subtitle: String, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> =
        buildFlatToggleCard(FlatIcon.SETTINGS_GEAR, title, subtitle, onChange)

    private fun buildToggleCardWithSub(title: String, subtitle: String, onChange: (Boolean) -> Unit): Triple<LinearLayout, Switch, TextView> =
        buildFlatToggleCardWithSub(FlatIcon.SETTINGS_GEAR, title, subtitle, onChange)

    private fun buildInlineSwitchRow(icon: String, title: String, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(11), context.dp(12), context.dp(11))
        }
        row.addView(TextView(context).apply { text = icon; textSize = 15.5f; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(context.dp(24), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(10) })
        row.addView(TextView(context).apply { text = title; textSize = 13.5f; setTextColor(txtWhite) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(context).apply {
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw)
        return row to sw
    }

    private fun buildCompactNavRow(icon: String, title: String, rightSummary: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            setOnClickListener { onClick() }
            attachSpringPress(this)
        }
        row.addView(TextView(context).apply { text = icon; textSize = 15.5f; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(context.dp(24), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(10) })
        row.addView(TextView(context).apply {
            text = title
            textSize = 13.5f
            setTextColor(txtWhite)
            maxLines = 1
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val rightTv = TextView(context).apply {
            text = rightSummary
            textSize = 11.5f
            setTextColor(txtSub)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(rightTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(6) })
        row.addView(TextView(context).apply { text = "›"; textSize = 18f; setTextColor(txtSub) })
        return row to rightTv
    }

    private fun buildValueChevronRow(icon: String, title: String, valueStr: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        return buildCompactNavRow(icon, title, valueStr, onClick)
    }

    private fun seekProgressToMbps(p: Int): Int {
        return when {
            p <= 29 -> p + 1
            p <= 43 -> 30 + (p - 29) * 5
            else -> (100 + (p - 43) * 20).coerceAtMost(500)
        }
    }

    private fun mbpsToSeekProgress(mbps: Int): Int {
        val m = mbps.coerceIn(1, 500)
        return when {
            m <= 30 -> m - 1
            m <= 100 -> 29 + (m - 30 + 4) / 5
            else -> (43 + (m - 100 + 19) / 20).coerceAtMost(63)
        }
    }

    private fun updateBitrateLabels() {
        txtBitrateValue.text = "${bitrateMbps} Mbps"
        txtTrafficEst.text = "智能动态码率：静止桌面约 0.5~2 Mbps，高动态画面自动拉升至 ${bitrateMbps} Mbps"
    }

    private fun updateResLabel() {
        val activeDisp = displays.firstOrNull { it.id == activeDisplayId }
        val resShort = when (maxWidth) {
            3840 -> "4K"
            2560 -> "2K"
            1920 -> "1080P"
            1600 -> "900P"
            1280 -> "720P"
            else -> "540P"
        }
        txtResPickerValue.text = when (maxWidth) {
            3840 -> if (activeDisp != null) "跟随被控端 (${activeDisp.width}×${activeDisp.height})  ›" else "4K 原画  ›"
            2560 -> "2560 × 1440 (2K)  ›"
            1920 -> "1920 × 1080 (高清)  ›"
            1600 -> "1600 × 900  ›"
            1280 -> "1280 × 720 (流畅)  ›"
            else -> "960 × 540 (省流)  ›"
        }
        txtDisplayRowSub.text = if (streamPriority == "fps") {
            "$resShort · 稳${fpsPriorityFloor}帧 · 帧率优先"
        } else {
            "$resShort · ${fps}帧 · ${bitrateMbps}M"
        }
    }

    private fun rebuildMonitorsList() {
        monitorsList.removeAllViews()
        val list = if (displays.isNotEmpty()) displays else listOf(DisplayInfo(0, "显示屏 1 (主屏)", 0, 0, 1920, 1080, true))
        for (d in list) {
            val selected = d.id == activeDisplayId
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(5), 0, context.dp(5))
                setOnClickListener {
                    activeDisplayId = d.id
                    rebuildMonitorsList()
                    updateResLabel()
                    cb.onSelectMonitor(d.id)
                }
            }
            row.addView(TextView(context).apply {
                text = if (selected) "◉" else "○"
                textSize = 15.5f
                setTextColor(if (selected) blueActive else txtSub)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(8) })
            row.addView(TextView(context).apply {
                text = "${d.name} (${d.width}×${d.height})"
                textSize = 13f
                setTextColor(if (selected) Color.WHITE else txtSub)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            monitorsList.addView(row)
        }
    }

    private fun refreshAllHighlights() {
        tileAudio.background = context.roundedBg(if (audioOn) blueActive else cardBg, 13)
        tileAudioIcon.setIconType(if (audioOn) FlatIcon.SOUND_ON else FlatIcon.SOUND_OFF)
        tileViewOnly.background = context.roundedBg(if (viewOnlyOn) blueActive else cardBg, 13)
        styleSegment(segExtKbFull, !extKbTabIsRemap)
        styleSegment(segExtKbRemap, extKbTabIsRemap)
        boxExtKbFull.visibility = if (extKbTabIsRemap) GONE else VISIBLE
        boxExtKbRemap.visibility = if (extKbTabIsRemap) VISIBLE else GONE
        for ((m, seg) in modeSegments) styleSegment(seg, m == inputMode)
        for ((f, seg) in fpsSegments) styleSegment(seg, f == fps)
        val isFpsPrio = streamPriority == "fps"
        styleSegment(segPriorityQuality, !isFpsPrio)
        styleSegment(segPriorityFps, isFpsPrio)
        boxFpsFloorRow.visibility = if (isFpsPrio) VISIBLE else GONE
        for ((fl, pill) in fpsFloorPills) {
            val active = fpsPriorityFloor == fl
            pill.background = context.roundedBg(if (active) blueActive else cardBgDark, 8, if (active) blueActive else cardBorder)
            pill.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
        }
        txtPriorityHint.text = if (isFpsPrio) {
            "帧率优先已开启：5G/弱网带宽不足时优先自动降码率与分辨率，死守 ≥ ${fpsPriorityFloor}fps 流畅不卡"
        } else {
            "画质优先：保持所选分辨率原画锐度，仅在严重拥塞时温和调节码率"
        }
        for ((gmKey, seg) in gameMouseSegments) styleSegment(seg, gmKey == gameMouseMode)
        txtGameMouseLiveState.text = when {
            gameMouseMode == "RELATIVE" -> "视野模式 (手动)"
            gameMouseMode == "CURSOR" -> "光标模式 (手动)"
            gameRelativeActiveFromPc -> "自动 · 3D 视野中"
            else -> "自动 · 光标点选"
        }
        txtGameMouseLiveState.setTextColor(
            if (gameMouseMode == "RELATIVE" || (gameMouseMode == "AUTO" && gameRelativeActiveFromPc)) accentCyan else accentGreen
        )
        val activeKmName = keymapProfiles.firstOrNull { it.id == activeKeymapProfileId }?.name ?: "默认方案"
        txtKeymapRowSub.text = if (touchKeymapOn) "已开启 · $activeKmName" else "未开启"

        styleSegment(tabPresetQuality, !isCustomBitrateTab)
        styleSegment(tabCustomBitrate, isCustomBitrateTab)
        presetRow.visibility = if (isCustomBitrateTab) GONE else VISIBLE
        customBitrateBox.visibility = if (isCustomBitrateTab) VISIBLE else GONE
        for ((mbps, pill) in presetPills) {
            val active = bitrateMbps == mbps
            pill.background = context.roundedBg(if (active) blueActive else cardBgDark, 9)
            pill.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
        }
        for ((sec, pill) in railHideSecPills) {
            val active = railAutoHideSec == sec
            pill.background = context.roundedBg(if (active) blueActive else cardBgDark, 8)
            pill.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
        }
        styleSegment(segHevc, activeCodec == "hevc")
        styleSegment(segH264, activeCodec == "h264")
        styleSegment(segJpeg, activeCodec == "jpeg")
        styleSegment(segFit, scaleMode == DisplayScaleMode.FIT_SCREEN)
        styleSegment(segOriginal, scaleMode == DisplayScaleMode.ORIGINAL_1_1)

        for ((st, card) in cursorStyleCards) {
            val active = st == cursorStyle
            card.background = context.roundedBg(
                if (active) Color.parseColor("#253659") else cardBg,
                12,
                if (active) blueActive else Color.TRANSPARENT
            )
        }

        txtControlRowSub.text = when (inputMode) {
            ControlInputMode.VIRTUAL_MOUSE -> "${cursorStyle.label} · ${(cursorSize * 100).roundToInt()}%"
            ControlInputMode.TRACKPAD -> "灵敏度 ${"%.2f".format(trackpadSens)}x · ${if (trackpadAccel) "精确移动" else "线性"}"
            ControlInputMode.DIRECT_TOUCH -> "多指手势指南"
        }
        updateResLabel()
    }
}
