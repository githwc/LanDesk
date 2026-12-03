package com.landesk.client.ui

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.landesk.client.discovery.HostProfile
import com.landesk.client.discovery.LanDiscoveryScanner
import com.landesk.client.discovery.PerHostProfileStore
import com.landesk.client.discovery.SavedHost
import com.landesk.client.discovery.SavedHostStore
import com.landesk.client.discovery.WallpaperCacheStore
import com.landesk.client.input.CustomShortcutItem
import com.landesk.client.input.CustomShortcutStore
import com.landesk.client.input.ExternalKeyboardPrefs
import com.landesk.client.input.ExternalKeyboardPrefsStore
import com.landesk.client.input.ExternalKeyboardProcessor
import com.landesk.client.input.GamepadController
import com.landesk.client.input.HardwareInputMapper
import com.landesk.client.input.KeyboardInterceptBridge
import com.landesk.client.input.TouchKeymapControl
import com.landesk.client.input.TouchKeymapControlType
import com.landesk.client.input.TouchKeymapProfile
import com.landesk.client.input.TouchKeymapStore
import com.landesk.client.input.TwoFingerGestureClassifier
import com.landesk.client.input.TwoFingerIntent
import com.landesk.client.protocol.*
import com.landesk.client.stream.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class RemoteDesktopActivity : ComponentActivity(), SessionListener, SurfaceHolder.Callback, DrawerCallbacks {

    private lateinit var hostIp: String
    private var hostPort: Int = ProtocolConstants.DEFAULT_TCP_PORT
    private var hostName: String = "Windows PC"
    private var deviceId: String = ""
    private var lastEnteredPin: String = ""
    private var sessionType: String = "personal"
    private var assistCode: String = ""
    private var connectionType: String = "lan"
    private var useRelayRendezvous: Boolean = false
    private var startInViewOnly: Boolean = false
    private var openFileTransferOnConnect: Boolean = false
    private var openedInitialFileTransfer: Boolean = false

    private lateinit var savedStore: SavedHostStore
    private lateinit var profileStore: PerHostProfileStore
    private lateinit var routeCacheStore: NetworkRouteCacheStore
    private lateinit var customShortcutStore: CustomShortcutStore
    private lateinit var touchKeymapStore: TouchKeymapStore
    private var lastCutoutLeftPx: Int = 0
    private var lastCutoutRightPx: Int = 0
    private var lastCutoutLeftBottomPx: Int = 0
    private var railsVisibleBeforeKeyboard: Boolean = true
    private lateinit var externalKbStore: ExternalKeyboardPrefsStore
    private lateinit var externalKbProcessor: ExternalKeyboardProcessor
    private lateinit var overlayPolicy: RemoteOverlayPolicy
    private var isTabletDevice: Boolean = false
    private var customShortcuts: MutableList<CustomShortcutItem> = mutableListOf()
    private var customShortcutDialogShowing: Boolean = false
    private lateinit var clientCapabilities: ClientDeviceCapabilities
    private var hostCapabilities: HostCapabilities? = null

    private lateinit var videoDecoder: VideoDecoderEngine
    private lateinit var audioPlayer: AudioPlayerEngine
    private lateinit var gamepadController: GamepadController
    private lateinit var fileTransferManager: FileTransferManager
    private var fileTransferDialog: FileTransferDialog? = null
    private var session: RemoteSessionClient? = null

    // Pending batch upload dialog parameters
    private var pendingUploadPolicy: String = "resume"
    private var pendingUploadRemoteDir: String = ""

    private val pickFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
            fileTransferManager.enqueueUploads(uris, pendingUploadPolicy, pendingUploadRemoteDir)
            Toast.makeText(this, "已加入 ${uris.size} 个文件到发送队列", Toast.LENGTH_SHORT).show()
        }
    }

    // Core visual views (SurfaceView uses direct Android Hardware Overlay for minimum latency!)
    private lateinit var rootFrame: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var jpegImageView: ImageView
    private lateinit var touchLayer: View
    private lateinit var virtualCursorView: VirtualCursorOverlayView
    private lateinit var virtualGamepadView: VirtualGamepadOverlayView
    private lateinit var touchKeymapOverlay: TouchKeymapOverlayView
    private lateinit var keymapEditBar: LinearLayout
    private lateinit var btnGameModeToggle: LinearLayout
    private lateinit var iconGameModeToggle: FlatIconView
    private lateinit var txtGameModeToggle: TextView
    private lateinit var txtLeftHud: TextView
    private lateinit var txtHostNoticeBanner: TextView
    private lateinit var txtZoomPill: TextView
    private lateinit var mouseButtonPad: LinearLayout
    private lateinit var rightQuickRail: LiquidGlassCapsuleView
    private lateinit var leftShortcutRail: LiquidGlassCapsuleView
    private lateinit var rightCollapseTab: LiquidGlassCapsuleView
    private lateinit var leftCollapseTab: LiquidGlassCapsuleView
    private var liveBackdropSampler: RemoteLiveBackdropSampler? = null
    private val activeRailSprings = mutableListOf<SpringAnimation>()
    private lateinit var drawerScrim: View
    private lateinit var operationDrawer: OperationDrawerView
    private lateinit var keyboardPanel: KeyboardPanelView
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var txtLoadingTitle: TextView
    private lateinit var txtLoadingSub: TextView

    // Session & display state (restored & persisted per PC!)
    private var displays: List<DisplayInfo> = emptyList()
    private var activeDisplayId: Int = 0
    private var videoWidth: Int = 1920
    private var videoHeight: Int = 1080
    private var currentCodec: String = "hevc" // "hevc" | "h264" | "jpeg"
    private var color444Enabled: Boolean = false
    private var hdrEnabled: Boolean = false
    private var currentMaxWidth: Int = 1920
    private var currentFps: Int = 60
    private var currentBitrateKbps: Int = 20000
    private var useCustomBitrateTab: Boolean = true
    private var audioEnabled: Boolean = true
    private var viewOnlyMode: Boolean = false
    private var hostForcedViewOnly: Boolean = false
    private var clipboardGranted: Boolean = true
    private var clipboardSyncEnabled: Boolean = true
    private var lastSyncedClipboardText: String = ""
    private var inputMode: ControlInputMode = ControlInputMode.TRACKPAD
    private var trackpadSensitivity: Float = 0.65f
    private var trackpadAcceleration: Boolean = true
    private var naturalScroll: Boolean = false
    private var virtualCursorStyle: VirtualCursorStyle = VirtualCursorStyle.FOLLOW_PC
    private var virtualCursorSize: Float = 1.0f
    private var displayScaleMode: DisplayScaleMode = DisplayScaleMode.FIT_SCREEN
    private var showMouseButtons: Boolean = false
    private var showLeftHud: Boolean = true
    private var autoHideRail: Boolean = false
    private var autoHideRailExplicitlySet: Boolean = false
    private var autoHideRailOnZoom: Boolean = true
    private var railAutoHideSeconds: Int = 3
    private var hidePcCursorInVirtualMouse: Boolean = true
    private var liftScreenForKeyboard: Boolean = true
    private var keyboardHapticEnabled: Boolean = true
    private var forceCloudRelaySession: Boolean = false
    private var pointerLockEnabled: Boolean = false
    private var privacyScreenEnabled: Boolean = false
    private var muteHostAudio: Boolean = false
    private var matchClientResolution: Boolean = false
    private var virtualGamepadEnabled: Boolean = false
    private var virtualGamepadAlpha: Float = 0.65f
    // v6.0.0: Quality vs FPS priority + Game mouse auto-switch + Touch keymap + Auto unlock
    private var streamPriority: String = "quality"
    private var fpsPriorityFloor: Int = 60
    private var gameMouseMode: String = "AUTO" // "AUTO" | "RELATIVE" | "CURSOR"
    private var gameMouseSensitivity: Float = 1.0f
    private var pcReportedRelativeMouse: Boolean = false
    private var touchKeymapEnabled: Boolean = false
    private var touchKeymapProfileId: String = "fps_default"
    private var touchKeymapAlpha: Float = 0.72f
    private var autoUnlockEnabled: Boolean = false
    private var autoUnlockPassword: String = ""
    private val uiEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var railVisible: Boolean = true
    private var drawerVisible: Boolean = false
    private var keyboardVisible: Boolean = false
    private var isLandscape: Boolean = true
    private var hevcFailedOnce: Boolean = false
    private var h264FailedOnce: Boolean = false
    private var profileLoadedFlag: Boolean = false
    private var currentStatus: ConnectionStatus = ConnectionStatus.CONNECTING
    private var lastStats: StreamStats? = null

    // SurfaceView base layout cache (avoid resizing Surface during pinch-zoom!)
    private var lastBaseSurfaceW: Int = -1
    private var lastBaseSurfaceH: Int = -1

    // Zoom, Pan & Keyboard-Lift transform state
    private var zoomScale: Float = 1.0f
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var rectLeft: Float = 0f
    private var rectTop: Float = 0f
    private var totalScale: Float = 1f
    private var currentImeBottomPx: Int = 0
    private var keyboardLiftOffsetY: Float = 0f
    private var keyboardManualPanY: Float = 0f
    private var keyboardLiftAnimator: ValueAnimator? = null

    // Virtual mouse normalized cursor state [0..1]
    private var vMouseNormX: Float = 0.5f
    private var vMouseNormY: Float = 0.5f

    // Touch, 2-finger & 3-finger gesture + pointer acceleration state
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activePointerCount = 0
    private var maxPointersInGesture = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastTapUpTime = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f
    private var lastMoveTimeMs = 0L
    private var smoothedSpeedPxPerMs = 0f
    private var trackpadRemX = 0f
    private var trackpadRemY = 0f
    private var hasMovedSignificantly = false
    private var isDraggingMouseLeft = false
    private var twoFingerStartTime = 0L
    private var twoFingerStartDist = 0f
    private var twoFingerStartMidX = 0f
    private var twoFingerStartMidY = 0f
    private val twoFingerClassifier = TwoFingerGestureClassifier()
    private var twoFingerMode = TwoFingerIntent.UNDECIDED
    private var prevPinchDist = 0f
    private var pinchAnchorZoom = 1.0f
    private var pinchAnchorDist = 0f
    private var prevMidX = 0f
    private var prevMidY = 0f
    private var hideZoomPillRunnable: Runnable? = null
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var lastScrollEventTimeMs = 0L
    private var smoothedScrollSpeedDpPerMs = 0f
    private var scrollVelDpPerMsX = 0f
    private var scrollVelDpPerMsY = 0f
    private var scrollMomentumRunnable: Runnable? = null
    private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    private var threeFingerStartTime = 0L
    private var threeFingerStartMidX = 0f
    private var threeFingerStartMidY = 0f
    private var threeFingerHandled = false
    private var longPressRunnable: Runnable? = null
    private var hideNoticeRunnable: Runnable? = null
    private var autoHideRailRunnable: Runnable? = null

    // Physical Bluetooth mouse button state & Accessibility keyboard interceptor
    private var lastBtMouseButtons = 0
    private val accessibilityKeyHandler: (KeyEvent) -> Boolean = { ev -> handleAccessibilityKeyEvent(ev) }

    // Off-UI-thread animated .ani cursor PNG decoder + 24-frame LRU cache (0ms main-thread decode!)
    private val cursorDecodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "LanDesk-CursorDecode").apply { isDaemon = true }
    }
    private val cursorBitmapCache = object : LinkedHashMap<Long, android.graphics.Bitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, android.graphics.Bitmap>?): Boolean = size > 24
    }
    @Volatile private var latestCursorSeq: Long = 0L

    // Android -> PC automatic clipboard listener (respects per-session toggle)
    private var clipboardManager: ClipboardManager? = null
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!clipboardSyncEnabled || !clipboardGranted) return@OnPrimaryClipChangedListener
        try {
            val txt = clipboardManager?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!txt.isNullOrEmpty() && txt != lastSyncedClipboardText && txt.length <= 65536) {
                lastSyncedClipboardText = txt
                session?.sendClipboard(txt)
            }
        } catch (_: Exception) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        savedStore = SavedHostStore(this)
        profileStore = PerHostProfileStore(this)
        routeCacheStore = NetworkRouteCacheStore(this)
        isTabletDevice = resources.configuration.smallestScreenWidthDp >= 600
        overlayPolicy = RemoteOverlayPolicy(isTabletDevice)
        customShortcutStore = CustomShortcutStore(this)
        customShortcuts = customShortcutStore.load().toMutableList()
        touchKeymapStore = TouchKeymapStore(this)
        externalKbStore = ExternalKeyboardPrefsStore(this)
        externalKbProcessor = ExternalKeyboardProcessor(externalKbStore.load())
        clientCapabilities = DeviceCapabilityProbe.probeClient(this)

        hostIp = intent.getStringExtra("host_ip") ?: run { finish(); return }
        hostPort = intent.getIntExtra("host_port", ProtocolConstants.DEFAULT_TCP_PORT)
        hostName = intent.getStringExtra("host_name") ?: "Windows PC"
        deviceId = intent.getStringExtra("device_id") ?: ""
        lastEnteredPin = intent.getStringExtra("saved_pin") ?: ""
        sessionType = intent.getStringExtra("session_type") ?: "personal"
        assistCode = intent.getStringExtra("assist_code") ?: ""
        connectionType = intent.getStringExtra("connection_type") ?: "lan"
        useRelayRendezvous = intent.getBooleanExtra("use_relay_rendezvous", false)
        startInViewOnly = intent.getBooleanExtra("start_view_only", false)
        openFileTransferOnConnect = intent.getBooleanExtra("open_file_transfer", false)
        if (startInViewOnly) viewOnlyMode = true

        gamepadController = GamepadController { payload ->
            if (!viewOnlyMode) session?.sendGamepad(payload)
        }
        fileTransferManager = FileTransferManager(this) { type, payload, blocking ->
            session?.sendFilePacket(type, payload, blocking) ?: false
        }

        // Restore per-PC saved quality, resolution, touch mode, virtual cursor & gamepad layout BEFORE starting stream!
        applyLoadedProfile(profileStore.load(deviceId, hostIp, hostName))
        profileLoadedFlag = true

        setContentView(buildUi())
        enableImmersiveFullscreen()
        applyPreferredHighRefreshRate(currentFps)

        mouseButtonPad.visibility = if (showMouseButtons) View.VISIBLE else View.GONE
        txtLeftHud.visibility = if (showLeftHud) View.VISIBLE else View.GONE
        virtualGamepadView.overlayAlpha = virtualGamepadAlpha
        virtualGamepadView.visibility = if (virtualGamepadEnabled) View.VISIBLE else View.GONE
        applyTouchKeymapStateToOverlay()
        keyboardPanel.setHapticEnabled(keyboardHapticEnabled)
        virtualCursorView.setStyleAndSize(virtualCursorStyle, virtualCursorSize)
        updateVirtualCursorVisual()
        updateGameModeTogglePill()
        syncDrawerState()
        applyOverlayDecision(overlayPolicy.onInitialSessionReady(autoHideRail))

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try { clipboardManager?.addPrimaryClipChangedListener(clipboardListener) } catch (_: Exception) {}

        audioPlayer = AudioPlayerEngine().apply { start() }
        videoDecoder = VideoDecoderEngine(
            onResolutionChanged = { w, h, isHwVideo ->
                runOnUiThread {
                    videoWidth = w
                    videoHeight = h
                    surfaceView.visibility = if (isHwVideo) View.VISIBLE else View.INVISIBLE
                    jpegImageView.visibility = if (isHwVideo) View.GONE else View.VISIBLE
                    loadingOverlay.visibility = View.GONE
                    applyViewportTransform()
                }
            },
            onJpegBitmapReady = { bmp ->
                runOnUiThread {
                    if (surfaceView.visibility == View.VISIBLE) {
                        surfaceView.visibility = View.INVISIBLE
                        jpegImageView.visibility = View.VISIBLE
                    }
                    jpegImageView.setImageBitmap(bmp)
                    loadingOverlay.visibility = View.GONE
                    applyViewportTransform()
                }
            },
            onHardwareCodecFailed = { failedCodec, err ->
                runOnUiThread {
                    if (failedCodec == ProtocolConstants.VIDEO_CODEC_HEVC && !hevcFailedOnce) {
                        hevcFailedOnce = true
                        currentCodec = "h264"
                        Toast.makeText(this, "H.265 解码回退至 H.264 硬件模式 ($err)", Toast.LENGTH_SHORT).show()
                        session?.updateStreamConfig(codec = "h264")
                    } else if (!h264FailedOnce) {
                        h264FailedOnce = true
                        currentCodec = "jpeg"
                        Toast.makeText(this, "硬件解码回退至 JPEG 兼容模式 ($err)", Toast.LENGTH_SHORT).show()
                        session?.updateStreamConfig(codec = "jpeg")
                    }
                }
            },
            onRequestKeyframe = {
                session?.requestKeyframe()
            },
            onCodecConfigured = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        applyPreferredHighRefreshRate(currentFps)
                    }
                }
            }
        ).apply {
            setTargetFps(currentFps)
            start()
        }

        StreamPerfLogger.startNewSession(
            context = applicationContext,
            hostLabel = "$hostName ($hostIp:$hostPort id=$deviceId)",
            requestedSummary = "maxW=$currentMaxWidth fps=$currentFps br=${currentBitrateKbps}k codec=$currentCodec " +
                "prio=$streamPriority floor=$fpsPriorityFloor 444=$color444Enabled hdr=$hdrEnabled audio=$audioEnabled " +
                "forceRelay=$forceCloudRelaySession useRendezvous=$useRelayRendezvous",
            displaySummary = buildDisplayModesSummary()
        )
        startSession()
    }

    private fun resolvePreferredCodec(savedCodec: String, color444: Boolean): String {
        if (color444) return "jpeg"
        return when (savedCodec.lowercase()) {
            "hevc", "h265" -> if (clientCapabilities.decoderSupportsHevc) "hevc" else "h264"
            "h264" -> "h264"
            "jpeg" -> "jpeg"
            else -> if (clientCapabilities.decoderSupportsHevc) "hevc" else "h264"
        }
    }

    private fun applyLoadedProfile(p: HostProfile) {
        currentMaxWidth = p.maxWidth
        currentFps = p.fps
        currentBitrateKbps = p.bitrateKbps
        activeDisplayId = p.activeDisplayId
        audioEnabled = p.audioEnabled
        useCustomBitrateTab = p.useCustomBitrateTab
        color444Enabled = p.colorMode.equals("444", ignoreCase = true)
        currentCodec = resolvePreferredCodec(p.codec, color444Enabled)
        hdrEnabled = p.hdrEnabled
        clipboardSyncEnabled = p.clipboardSyncEnabled
        inputMode = ControlInputMode.entries.firstOrNull { it.name == p.inputModeName } ?: ControlInputMode.TRACKPAD
        trackpadSensitivity = p.trackpadSensitivity.coerceIn(0.10f, 2.00f)
        trackpadAcceleration = p.trackpadAcceleration
        naturalScroll = p.naturalScroll
        virtualCursorStyle = VirtualCursorStyle.fromKey(p.virtualCursorStyle)
        virtualCursorSize = p.virtualCursorSize.coerceIn(0.6f, 2.2f)
        displayScaleMode = DisplayScaleMode.entries.firstOrNull { it.name == p.scaleModeName } ?: DisplayScaleMode.FIT_SCREEN
        showMouseButtons = p.showMouseButtons
        showLeftHud = p.showLeftHud
        autoHideRailExplicitlySet = p.autoHideRailExplicitlySet
        autoHideRail = if (p.autoHideRailExplicitlySet) p.autoHideRail else isTabletDevice
        autoHideRailOnZoom = p.autoHideRailOnZoom
        railAutoHideSeconds = p.railAutoHideSeconds.coerceIn(2, 15)
        hidePcCursorInVirtualMouse = p.hidePcCursorInVirtualMouse
        liftScreenForKeyboard = p.liftScreenForKeyboard
        keyboardHapticEnabled = p.keyboardHapticEnabled
        syncOverlayPolicyConfig()
        pointerLockEnabled = p.pointerLockEnabled
        privacyScreenEnabled = p.privacyScreenEnabled
        muteHostAudio = p.muteHostAudio
        matchClientResolution = p.matchClientResolution
        virtualGamepadEnabled = p.virtualGamepadEnabled
        virtualGamepadAlpha = p.virtualGamepadAlpha.coerceIn(0.25f, 0.95f)
        streamPriority = if (p.streamPriority.equals("fps", ignoreCase = true)) "fps" else "quality"
        fpsPriorityFloor = p.fpsPriorityFloor.coerceIn(24, 144)
        gameMouseMode = when (p.gameMouseMode.uppercase()) {
            "RELATIVE", "CURSOR", "AUTO" -> p.gameMouseMode.uppercase()
            else -> "AUTO"
        }
        gameMouseSensitivity = p.gameMouseSensitivity.coerceIn(0.30f, 3.00f)
        touchKeymapEnabled = p.touchKeymapEnabled
        touchKeymapProfileId = p.touchKeymapProfileId.ifBlank { "fps_default" }
        touchKeymapAlpha = p.touchKeymapAlpha.coerceIn(0.20f, 0.95f)
        autoUnlockEnabled = p.autoUnlockEnabled
        autoUnlockPassword = p.autoUnlockPassword
        // Seamless one-time migration from pre-v6.0.0 unlock vault so existing saved passwords auto-unlock immediately
        if (autoUnlockPassword.isBlank()) {
            val legacyPrefs = getSharedPreferences("landesk_unlock_vault", Context.MODE_PRIVATE)
            val legacyPwd = legacyPrefs.getString("winpin_${deviceId.ifBlank { hostIp }}", "") ?: ""
            if (legacyPwd.isNotBlank()) {
                autoUnlockPassword = legacyPwd
                autoUnlockEnabled = true
            }
        }

        gamepadController.leftDeadzone = p.leftDeadzone
        gamepadController.rightDeadzone = p.rightDeadzone
        gamepadController.rightStickMouseLook = p.rightStickMouseLook
        gamepadController.swapAB = p.swapAB
        gamepadController.swapXY = p.swapXY
        gamepadController.customRemap = p.buttonRemap
    }

    private fun persistCurrentHostProfile() {
        if (!profileLoadedFlag) return
        profileStore.save(
            deviceId = deviceId,
            ip = hostIp,
            hostName = hostName,
            profile = HostProfile(
                maxWidth = currentMaxWidth,
                fps = currentFps,
                bitrateKbps = currentBitrateKbps,
                codec = currentCodec,
                activeDisplayId = activeDisplayId,
                audioEnabled = audioEnabled,
                useCustomBitrateTab = useCustomBitrateTab,
                scaleModeName = displayScaleMode.name,
                colorMode = if (color444Enabled) "444" else "420",
                hdrEnabled = hdrEnabled,
                clipboardSyncEnabled = clipboardSyncEnabled,
                inputModeName = inputMode.name,
                trackpadSensitivity = trackpadSensitivity,
                trackpadAcceleration = trackpadAcceleration,
                naturalScroll = naturalScroll,
                virtualCursorStyle = virtualCursorStyle.key,
                virtualCursorSize = virtualCursorSize,
                showMouseButtons = showMouseButtons,
                showLeftHud = showLeftHud,
                autoHideRail = autoHideRail,
                autoHideRailExplicitlySet = autoHideRailExplicitlySet,
                autoHideRailOnZoom = autoHideRailOnZoom,
                railAutoHideSeconds = railAutoHideSeconds,
                hidePcCursorInVirtualMouse = hidePcCursorInVirtualMouse,
                liftScreenForKeyboard = liftScreenForKeyboard,
                keyboardHapticEnabled = keyboardHapticEnabled,
                pointerLockEnabled = pointerLockEnabled,
                leftDeadzone = gamepadController.leftDeadzone,
                rightDeadzone = gamepadController.rightDeadzone,
                rightStickMouseLook = gamepadController.rightStickMouseLook,
                swapAB = gamepadController.swapAB,
                swapXY = gamepadController.swapXY,
                buttonRemap = gamepadController.customRemap,
                privacyScreenEnabled = privacyScreenEnabled,
                muteHostAudio = muteHostAudio,
                matchClientResolution = matchClientResolution,
                virtualGamepadEnabled = virtualGamepadEnabled,
                virtualGamepadAlpha = virtualGamepadAlpha,
                streamPriority = streamPriority,
                fpsPriorityFloor = fpsPriorityFloor,
                gameMouseMode = gameMouseMode,
                gameMouseSensitivity = gameMouseSensitivity,
                touchKeymapEnabled = touchKeymapEnabled,
                touchKeymapProfileId = touchKeymapProfileId,
                touchKeymapAlpha = touchKeymapAlpha,
                autoUnlockEnabled = autoUnlockEnabled,
                autoUnlockPassword = autoUnlockPassword
            )
        )
    }

    private fun startSession() {
        val wifiPair = LanDiscoveryScanner.getWifiNetworkAndIp(this)
        val hasLocalWifi = wifiPair.second != null
        val localIp = wifiPair.second ?: ""
        val connLabel = if (useRelayRendezvous || forceCloudRelaySession || !hasLocalWifi) "智能连接" else "极速直连"
        val netLabel = if (hasLocalWifi) "Wi-Fi" else "移动网络"
        val relayPrefs = savedStore.loadRelayPrefs()

        session = RemoteSessionClient(
            host = hostIp,
            port = hostPort,
            initialPin = lastEnteredPin.ifBlank { null },
            sessionType = sessionType,
            assistCode = assistCode.ifBlank { null },
            targetDeviceId = deviceId.ifBlank { null },
            targetHostName = hostName.ifBlank { null },
            localClientIp = localIp,
            connectionModeLabel = connLabel,
            networkLabel = netLabel,
            preferredCodec = currentCodec,
            maxWidth = currentMaxWidth,
            targetFps = currentFps,
            bitrateKbps = currentBitrateKbps,
            audioEnabled = audioEnabled,
            listener = this,
            lanSocketFactory = wifiPair.first?.socketFactory,
            hasLocalWifi = hasLocalWifi,
            useRelayRendezvous = useRelayRendezvous,
            forceCloudRelayOnly = forceCloudRelaySession,
            relayHost = relayPrefs.serverHost,
            relayPort = relayPrefs.serverPort,
            relayToken = relayPrefs.accessToken,
            networkResolver = {
                val live = LanDiscoveryScanner.getWifiNetworkAndIp(this)
                live.first?.socketFactory to live.second
            },
            physicalRouteResolver = {
                val pInfo = LanDiscoveryScanner.getPhysicalInternetInfo(this)
                val pNet = pInfo.network
                LivePhysicalRouteContext(
                    tcpSocketFactory = pNet?.socketFactory,
                    udpSocketBinder = if (pNet != null) { sock ->
                        try { pNet.bindSocket(sock) } catch (_: Exception) {}
                    } else null,
                    activeGlobalIpv6s = pInfo.globalIpv6s,
                    vpnActive = pInfo.vpnActive,
                    networkFingerprint = pInfo.networkFingerprint
                )
            },
            renderedFramesConsumer = { videoDecoder.consumeRenderedFrameCount() },
            initialHideRemoteCursorProvider = { shouldHideRemoteCursorNow() },
            routeCacheStore = routeCacheStore,
            initialStreamPriority = streamPriority,
            initialFpsPriorityFloor = fpsPriorityFloor,
            autoUnlockPasswordProvider = {
                if (autoUnlockEnabled && autoUnlockPassword.isNotBlank()) autoUnlockPassword else null
            }
        ).also { it.connect() }
    }

    private fun isEffectiveGameRelativeLookActive(): Boolean =
        pointerLockEnabled || gameMouseMode == "RELATIVE" || (gameMouseMode == "AUTO" && pcReportedRelativeMouse)

    private fun shouldHideRemoteCursorNow(): Boolean =
        inputMode == ControlInputMode.VIRTUAL_MOUSE && hidePcCursorInVirtualMouse && !isEffectiveGameRelativeLookActive()

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun currentPanelRefreshRateHz(): Float {
        return try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else {
                @Suppress("DEPRECATION") windowManager.defaultDisplay
            }
            disp?.mode?.refreshRate ?: 60f
        } catch (_: Exception) {
            60f
        }
    }

    private fun buildDisplayModesSummary(): String {
        val dm = resources.displayMetrics
        return try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else {
                @Suppress("DEPRECATION") windowManager.defaultDisplay
            }
            if (disp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val cur = disp.mode
                val allModes = disp.supportedModes.joinToString(",") {
                    "${it.modeId}:${it.physicalWidth}x${it.physicalHeight}@${"%.1f".format(it.refreshRate)}Hz"
                }
                "dm=${dm.widthPixels}x${dm.heightPixels}@${"%.2f".format(dm.density)}x curMode=${cur.modeId}(${cur.physicalWidth}x${cur.physicalHeight}@${"%.1f".format(cur.refreshRate)}Hz) modes=[$allModes]"
            } else {
                "dm=${dm.widthPixels}x${dm.heightPixels}@${"%.2f".format(dm.density)}x"
            }
        } catch (e: Exception) {
            "dm=${dm.widthPixels}x${dm.heightPixels} err=${e.message}"
        }
    }

    /**
     * Unlocks true 90/120/144Hz panel refresh rate on Xiaomi HyperOS, Android 15/16/17 ARR, OnePlus, Samsung & Pixel:
     * 1. Keeps curMode when it already satisfies targetFps (avoids needlessly flipping dual-120Hz HyperOS modes)
     * 2. Sets Android 15+ (API 35+) View.requestedFrameRate on BOTH rootFrame & surfaceView so ARR NEVER halves
     *    SurfaceFlinger VSync to 60Hz when fingers leave the screen!
     * 3. Applies BOTH Surface.setFrameRate AND SurfaceControl.Transaction.setFrameRate (and re-applies after MediaCodec.start!).
     */
    private fun applyPreferredHighRefreshRate(targetFps: Int) {
        val wantHz = targetFps.coerceIn(60, 144).toFloat()
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else {
                @Suppress("DEPRECATION") windowManager.defaultDisplay
            }
            if (disp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val curMode = disp.mode
                val sameResModes = disp.supportedModes.filter {
                    it.physicalWidth == curMode.physicalWidth && it.physicalHeight == curMode.physicalHeight
                }.ifEmpty { disp.supportedModes.toList() }
                // Pick the lowest refresh rate >= targetFps; if curMode already matches that exact target refresh rate, keep curMode!
                val bestHz = sameResModes
                    .filter { it.refreshRate >= wantHz - 2f }
                    .minOfOrNull { it.refreshRate }
                    ?: sameResModes.maxOfOrNull { it.refreshRate }
                val chosen = if (bestHz != null && kotlin.math.abs(curMode.refreshRate - bestHz) <= 1.5f) {
                    curMode
                } else {
                    sameResModes.firstOrNull { bestHz != null && kotlin.math.abs(it.refreshRate - bestHz) <= 1.5f }
                        ?: sameResModes.maxByOrNull { it.refreshRate }
                }
                if (chosen != null) {
                    val lp = window.attributes
                    if (lp.preferredDisplayModeId != chosen.modeId || lp.preferredRefreshRate != chosen.refreshRate) {
                        lp.preferredDisplayModeId = chosen.modeId
                        lp.preferredRefreshRate = chosen.refreshRate
                        window.attributes = lp
                        StreamPerfLogger.logEvent(
                            "DISP_HZ",
                            "reqFps=$targetFps setMode=${chosen.modeId}(${chosen.physicalWidth}x${chosen.physicalHeight}@${"%.1f".format(chosen.refreshRate)}Hz) prevCur=${curMode.modeId}@${"%.1f".format(curMode.refreshRate)}Hz"
                        )
                    }
                }
            }
        } catch (_: Exception) {}

        // Android 15/16/17 (API 35+) Adaptive Refresh Rate (ARR) vote:
        // Explicitly pin rootFrame + surfaceView to wantHz so HyperOS / AOSP ARR NEVER halves VSync to 60Hz on touch-idle!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try { window.frameRateBoostOnTouchEnabled = true } catch (_: Exception) {}
            try { if (::rootFrame.isInitialized) rootFrame.requestedFrameRate = wantHz } catch (_: Exception) {}
            try { if (::surfaceView.isInitialized) surfaceView.requestedFrameRate = wantHz } catch (_: Exception) {}
        }

        try {
            if (::surfaceView.isInitialized && surfaceView.holder.surface?.isValid == true) {
                applySurfaceFrameRate(surfaceView.holder.surface, targetFps)
            }
        } catch (_: Exception) {}
    }

    private fun applySurfaceFrameRate(surface: Surface?, targetFps: Int) {
        if (surface == null || !surface.isValid) return
        val hz = targetFps.coerceIn(30, 144).toFloat()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ::surfaceView.isInitialized) {
            try {
                val sc = surfaceView.surfaceControl
                if (sc != null && sc.isValid) {
                    val tx = SurfaceControl.Transaction()
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            tx.setFrameRate(sc, hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS)
                        } else {
                            tx.setFrameRate(sc, hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                        }
                        tx.apply()
                    } finally {
                        tx.close()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveFullscreen()
            applyPreferredHighRefreshRate(currentFps)
            updatePointerCaptureState()
        }
    }

    override fun onResume() {
        super.onResume()
        acquireWifiLowLatencyLock()
        KeyboardInterceptBridge.registerActiveSession(accessibilityKeyHandler)
        liveBackdropSampler?.start()
        if (::operationDrawer.isInitialized) {
            syncDrawerState()
        }
        // Immediately verify link health & pull fresh keyframe after returning from another app!
        session?.sendPingNow()
        session?.requestKeyframe()
    }

    override fun onPause() {
        super.onPause()
        liveBackdropSampler?.stop()
        KeyboardInterceptBridge.unregisterActiveSession(accessibilityKeyHandler)
        if (::externalKbProcessor.isInitialized) externalKbProcessor.reset()
        releaseWifiLowLatencyLock()
        cancelScrollMomentum()
        persistCurrentHostProfile()
        if (isDraggingMouseLeft) {
            sendMouseAtActivePointer(MouseAction.BUTTON_UP, MouseButton.LEFT)
            isDraggingMouseLeft = false
            updateVirtualCursorVisual()
        }
        // Sticky-key guard: release all held PC keys/mouse & virtual/physical gamepad state on background!
        session?.sendShortcut("RELEASE_ALL_INPUT")
        if (::virtualGamepadView.isInitialized) virtualGamepadView.releaseAll()
        if (::touchKeymapOverlay.isInitialized) touchKeymapOverlay.releaseAll()
        gamepadController.releaseAll()
    }

    private fun acquireWifiLowLatencyLock() {
        try {
            if (wifiLowLatencyLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLowLatencyLock = wm.createWifiLock(mode, "LanDesk:LowLatency").apply {
                        setReferenceCounted(false)
                    }
                }
            }
            if (wifiLowLatencyLock?.isHeld == false) {
                wifiLowLatencyLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWifiLowLatencyLock() {
        try {
            if (wifiLowLatencyLock?.isHeld == true) {
                wifiLowLatencyLock?.release()
            }
        } catch (_: Exception) {}
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rootFrame.post { applyViewportTransform() }
    }

    // ==================== BUILD ULTRA-LOW-LATENCY SURFACEVIEW + UU LAYOUT ====================

    private fun buildUi(): View {
        rootFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // 1. Direct HWC Hardware Overlay SurfaceView (16-33ms lower latency than TextureView!)
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@RemoteDesktopActivity)
        }
        rootFrame.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ))

        // 2. Fallback / 4:4:4 JPEG ImageView
        jpegImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.MATRIX
            visibility = View.GONE
        }
        rootFrame.addView(jpegImageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 3. Fullscreen Touch, Bluetooth Mouse & FPS Pointer Capture Layer
        touchLayer = View(this).apply {
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnTouchListener { _, ev -> handleDesktopTouch(ev) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setOnCapturedPointerListener { _, ev -> handleCapturedPointerEvent(ev) }
            }
        }
        rootFrame.addView(touchLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 4. Virtual Mouse Cursor Overlay (visible in VIRTUAL_MOUSE mode)
        virtualCursorView = VirtualCursorOverlayView(this).apply { visibility = View.GONE }
        rootFrame.addView(virtualCursorView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 4b. Built-in Translucent Virtual Xbox 360 Gamepad Overlay (multi-touch handheld mode!)
        virtualGamepadView = VirtualGamepadOverlayView(this) { payload ->
            if (!viewOnlyMode) session?.sendGamepad(payload)
        }.apply { visibility = View.GONE }
        rootFrame.addView(virtualGamepadView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 4c. v6.0.0 Custom On-Screen Touch Key Mapping Overlay (按键映射 + 可视化拖拽编辑!)
        touchKeymapOverlay = TouchKeymapOverlayView(
            context = this,
            onSendKey = { action, mods, vk ->
                if (!viewOnlyMode) session?.sendKey(action, mods, vk)
            },
            onSendMouseButton = { btn, down ->
                if (!viewOnlyMode) {
                    val act = if (down) MouseAction.BUTTON_DOWN else MouseAction.BUTTON_UP
                    session?.sendMouse(act, btn)
                }
            },
            onSendRelativeLook = { dx, dy ->
                if (!viewOnlyMode) {
                    session?.sendMouse(MouseAction.MOVE_RELATIVE, relDx = dx.toShort(), relDy = dy.toShort())
                }
            },
            onProfileEdited = { updated ->
                touchKeymapStore.upsertProfile(updated)
                if (drawerVisible) syncDrawerState()
            },
            onEditControlTapped = { ctrl ->
                showEditKeymapControlDialog(ctrl)
            }
        ).apply { visibility = View.GONE }
        rootFrame.addView(touchKeymapOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 5. Left-Edge Transparent Monospace Telemetry HUD
        txtLeftHud = TextView(this).apply {
            text = "00:00:00\n极速直连\n连接中..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E6F1F5F9"))
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        rootFrame.addView(txtLeftHud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = dp(10)
            leftMargin = dp(8)
        })

        // 5b. Floating Amber UIPI / Host Notice Banner (tap to dismiss)
        txtHostNoticeBanner = TextView(this).apply {
            text = ""
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FEF3C7"))
            background = roundedBg(Color.parseColor("#E892400E"), 12, Color.parseColor("#F59E0B"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        rootFrame.addView(txtHostNoticeBanner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(12)
            leftMargin = dp(76)
            rightMargin = dp(76)
        })

        // 5c. Floating Frosted Zoom / Feedback Pill (clean flat 2D, zero emoji)
        txtZoomPill = TextView(this).apply {
            text = "1.0x"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#D8131824"), 18, Color.parseColor("#663B82F6"))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            gravity = Gravity.CENTER
            visibility = View.GONE
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        rootFrame.addView(txtZoomPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(48)
        })

        // 5d. v6.0.0 Smart 3D Game Mouse 1-Tap Switch Pill (视野 ↔ 光标 · 长按恢复智能自动)
        iconGameModeToggle = FlatIconView(this, FlatIcon.CROSSHAIR_AIM, Color.parseColor("#38BDF8"), 1.85f)
        txtGameModeToggle = TextView(this).apply {
            text = "3D 视野 · 点切光标"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        btnGameModeToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#D8131824"), 18, Color.parseColor("#6638BDF8"), 1)
            setPadding(dp(12), dp(6), dp(13), dp(6))
            visibility = View.GONE
            addView(iconGameModeToggle, LinearLayout.LayoutParams(dp(15), dp(15)).apply { rightMargin = dp(6) })
            addView(txtGameModeToggle)
            setOnClickListener {
                if (keyboardHapticEnabled) vibrateTiny()
                val nowRel = isEffectiveGameRelativeLookActive()
                gameMouseMode = if (nowRel) "CURSOR" else "RELATIVE"
                onGameMouseModeApplied(
                    toastMsg = if (gameMouseMode == "RELATIVE") "已一键切换：3D 视野模式（滑动转视角）" else "已一键切换：光标模式（可在仓库/背包点选）"
                )
            }
            setOnLongClickListener {
                if (keyboardHapticEnabled) vibrateTiny()
                gameMouseMode = "AUTO"
                onGameMouseModeApplied(toastMsg = "已恢复智能自动适配（进战场转视野 / 开背包用光标）")
                true
            }
        }
        rootFrame.addView(btnGameModeToggle, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
        })

        // 5e. v6.0.0 Touch Keymap Visual Edit Mode Floating Toolbar
        keymapEditBar = buildKeymapEditToolbar().apply { visibility = View.GONE }
        rootFrame.addView(keymapEditBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
        })

        // 6. Optional On-Screen Mouse Buttons Pad (offset right of Left Liquid Glass Shortcut Capsule!)
        mouseButtonPad = buildMouseButtonsPad().apply { visibility = View.GONE }
        rootFrame.addView(mouseButtonPad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            bottomMargin = dp(18)
            leftMargin = dp(74)
        })

        // 7. Scrim behind Right Drawer
        drawerScrim = View(this).apply {
            setBackgroundColor(Color.parseColor("#44000000"))
            visibility = View.GONE
            setOnClickListener { setDrawerVisible(false) }
        }
        rootFrame.addView(drawerScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 8a. Left-Bottom EXACT Lower-Half (50% height) kubai087/glasswork Liquid Glass Shortcut Panel!
        val railWidthPx = dp(if (isTabletDevice) 60 else 56)
        leftShortcutRail = buildLeftShortcutGlassRail()
        rootFrame.addView(leftShortcutRail, FrameLayout.LayoutParams(railWidthPx, dp(240)).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            leftMargin = dp(10)
            bottomMargin = dp(12)
        })

        // 8b. Right FULL-HEIGHT (100%) kubai087/glasswork Liquid Glass Control Panel!
        rightQuickRail = buildRightQuickRail()
        rootFrame.addView(rightQuickRail, FrameLayout.LayoutParams(railWidthPx, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            gravity = Gravity.END
            topMargin = dp(12)
            bottomMargin = dp(12)
            rightMargin = dp(10)
        })

        // 8c. Adaptive Liquid Glass Droplet Collapse Handles:
        // - Tablet (Xiaomi Pad 6 Max 16:10): 46dp circular Glasswork droplet aligned PIXEL-EXACTLY to the top-center
        //   of the right full-height rail so collapse retracts straight UP into the top-right corner droplet!
        // - Phone (20:9): sleek vertical Glasswork edge droplets on right-center & left-bottom edges!
        if (isTabletDevice) {
            rightCollapseTab = LiquidGlassCapsuleView(
                this,
                cornerRadiusDp = 23f,
                fillHeight = true,
                depthRatio = GlisseOpticsPreset.DROPLET_DEPTH_RATIO,
                bendStrength = GlisseOpticsPreset.DROPLET_BEND,
                dispersion = GlisseOpticsPreset.DROPLET_DISPERSION,
                zoomFactor = GlisseOpticsPreset.DROPLET_ZOOM,
                rimShineOverride = 0.72f
            ).apply {
                visibility = View.GONE
                contentContainer.gravity = Gravity.CENTER
                contentContainer.setPadding(dp(11), dp(11), dp(11), dp(11))
                contentContainer.addView(
                    FlatIconView(this@RemoteDesktopActivity, FlatIcon.TABLET_MENU_PILL, Color.WHITE, 1.85f),
                    LinearLayout.LayoutParams(dp(22), dp(22))
                )
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.86f)
                setOnClickListener { onUserToggleGlassRails(true) }
            }
            rootFrame.addView(rightCollapseTab, FrameLayout.LayoutParams(dp(46), dp(46)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(12)
                rightMargin = dp(17) // Exact center alignment with 60dp rail at rightMargin=10dp!
            })

            leftCollapseTab = LiquidGlassCapsuleView(this, cornerRadiusDp = 12f, fillHeight = true).apply { visibility = View.GONE }
            rootFrame.addView(leftCollapseTab, FrameLayout.LayoutParams(dp(1), dp(1)))
        } else {
            rightCollapseTab = LiquidGlassCapsuleView(
                this,
                cornerRadiusDp = 15f,
                fillHeight = true,
                depthRatio = GlisseOpticsPreset.DROPLET_DEPTH_RATIO,
                bendStrength = GlisseOpticsPreset.DROPLET_BEND,
                dispersion = GlisseOpticsPreset.DROPLET_DISPERSION,
                zoomFactor = GlisseOpticsPreset.DROPLET_ZOOM,
                rimShineOverride = 0.68f
            ).apply {
                visibility = View.GONE
                contentContainer.gravity = Gravity.CENTER
                contentContainer.setPadding(dp(4), dp(14), dp(4), dp(14))
                contentContainer.addView(
                    FlatIconView(this@RemoteDesktopActivity, FlatIcon.EXPAND_LEFT, Color.WHITE, 1.9f),
                    LinearLayout.LayoutParams(dp(16), dp(20))
                )
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.86f)
                setOnClickListener { onUserToggleGlassRails(true) }
            }
            rootFrame.addView(rightCollapseTab, FrameLayout.LayoutParams(dp(28), dp(56)).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = dp(6)
            })

            leftCollapseTab = LiquidGlassCapsuleView(
                this,
                cornerRadiusDp = 15f,
                fillHeight = true,
                depthRatio = GlisseOpticsPreset.DROPLET_DEPTH_RATIO,
                bendStrength = GlisseOpticsPreset.DROPLET_BEND,
                dispersion = GlisseOpticsPreset.DROPLET_DISPERSION,
                zoomFactor = GlisseOpticsPreset.DROPLET_ZOOM,
                rimShineOverride = 0.68f
            ).apply {
                visibility = View.GONE
                contentContainer.gravity = Gravity.CENTER
                contentContainer.setPadding(dp(4), dp(12), dp(4), dp(12))
                contentContainer.addView(
                    FlatIconView(this@RemoteDesktopActivity, FlatIcon.COLLAPSE_RIGHT, Color.WHITE, 1.9f),
                    LinearLayout.LayoutParams(dp(16), dp(18))
                )
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.86f)
                setOnClickListener { onUserToggleGlassRails(true) }
            }
            rootFrame.addView(leftCollapseTab, FrameLayout.LayoutParams(dp(26), dp(50)).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                leftMargin = dp(6)
                bottomMargin = dp(24)
            })
        }

        // Continuous uninterrupted Choreographer-paced Liquid Glass sampler (NEVER pauses during touch!)
        // Paired with direct zero-copy MediaCodec -> SurfaceView Hardware Overlay for full 4K@120fps!
        liveBackdropSampler = RemoteLiveBackdropSampler(
            surfaceView = surfaceView,
            jpegImageView = jpegImageView,
            videoRectProvider = {
                RectF(rectLeft, rectTop, rectLeft + videoWidth * totalScale, rectTop + videoHeight * totalScale)
            },
            isAnyGlassVisible = {
                rightQuickRail.visibility == View.VISIBLE ||
                    leftShortcutRail.visibility == View.VISIBLE ||
                    rightCollapseTab.visibility == View.VISIBLE ||
                    leftCollapseTab.visibility == View.VISIBLE
            },
            onBackdropUpdated = { snap ->
                rightQuickRail.updateLiveBackdrop(snap)
                leftShortcutRail.updateLiveBackdrop(snap)
                rightCollapseTab.updateLiveBackdrop(snap)
                leftCollapseTab.updateLiveBackdrop(snap)
            },
            panelHzProvider = { currentPanelRefreshRateHz() },
            isVideoFrameReady = { loadingOverlay.visibility != View.VISIBLE && videoWidth > 0 && videoHeight > 0 }
        ).also { it.start() }

        // 9. Right Slide-Out UU Operation/Display/Gamepad/Keyboard Drawer
        operationDrawer = OperationDrawerView(this, this).apply { visibility = View.GONE }
        rootFrame.addView(operationDrawer, FrameLayout.LayoutParams(dp(320), ViewGroup.LayoutParams.MATCH_PARENT).apply {
            gravity = Gravity.END
            rightMargin = dp(76)
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // 10. Bottom UU 3-Tab Keyboard Panel
        keyboardPanel = KeyboardPanelView(
            context = this,
            onSendKey = { action, mods, vk -> if (!viewOnlyMode) session?.sendKey(action, mods, vk) },
            onSendText = { txt -> if (!viewOnlyMode) session?.sendUnicodeText(txt) },
            onSendShortcut = { sc -> if (!viewOnlyMode) session?.sendShortcut(sc) },
            onClose = { setKeyboardVisible(false) }
        ).apply { visibility = View.GONE }
        rootFrame.addView(keyboardPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
        })
        keyboardPanel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (keyboardVisible && (bottom - top) != (oldBottom - oldTop)) {
                updateKeyboardViewportLift(animate = true, resetManualPan = false)
            }
        }

        // 11. Connecting / Waiting-Approval / Reconnecting Overlay
        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E80D101B"))
        }
        loadingOverlay.addView(ProgressBar(this).apply { isIndeterminate = true })
        txtLoadingTitle = TextView(this).apply {
            text = "正在连接 $hostName..."
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(14), dp(20), dp(4))
            gravity = Gravity.CENTER
        }
        txtLoadingSub = TextView(this).apply {
            text = "$hostIp:$hostPort"
            textSize = 12.5f
            setTextColor(UiColors.TEXT_SECONDARY)
            setPadding(dp(24), dp(2), dp(24), dp(16))
            gravity = Gravity.CENTER
        }
        loadingOverlay.addView(txtLoadingTitle)
        loadingOverlay.addView(txtLoadingSub)
        loadingOverlay.addView(Button(this).apply {
            text = "取消返回"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            background = roundedBg(UiColors.BG_CARD_ALT, 10, UiColors.BORDER)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(120), dp(40)))
        rootFrame.addView(loadingOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        rootFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyAsymmetricGlassRailHeights()
            applyViewportTransform()
        }

        // Pixel-flush IME docking + landscape camera cutout horizontal safe-area:
        // Keeps the 「输入法 | 快捷键 | 电脑键盘 | ✕」 bar sitting directly atop Sogou/Gboard IME
        // and prevents punch-hole/rounded screen corners from clipping edge keys!
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val imeChanged = imeBottom != currentImeBottomPx
            currentImeBottomPx = imeBottom
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            lastCutoutLeftPx = cutout.left
            lastCutoutRightPx = cutout.right
            val dc = insets.displayCutout
            var leftHoleBottom = 0
            if (dc != null) {
                val leftThird = (rootFrame.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) / 3
                for (r in dc.boundingRects) {
                    if (r.left < leftThird && r.height() > 0) {
                        leftHoleBottom = maxOf(leftHoleBottom, r.bottom)
                    }
                }
            }
            lastCutoutLeftBottomPx = leftHoleBottom

            val lp = keyboardPanel.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.bottomMargin != imeBottom) {
                lp.bottomMargin = imeBottom
                keyboardPanel.layoutParams = lp
            }
            if (keyboardPanel.paddingLeft != cutout.left || keyboardPanel.paddingRight != cutout.right) {
                keyboardPanel.setPadding(cutout.left, 0, cutout.right, 0)
            }
            // Symmetric left & right Liquid Glass alignment (2-shortcut left pill mirrors right rail & kisses outside camera hole!)
            applyAsymmetricGlassRailHeights()

            keyboardPanel.onSystemImeVisibilityChanged(imeBottom > dp(40))
            if (imeChanged && keyboardVisible) {
                updateKeyboardViewportLift(animate = true, resetManualPan = false)
            }
            insets
        }

        return rootFrame
    }

    /**
     * Enforces mirror-symmetric centered Liquid Glass rail alignment on Phone & Tablet:
     * - Both Left (1~2 shortcuts) and Right rails share the EXACT same width (56dp phone / 60dp tablet),
     *   EXACT same centered side margin inside the pillarbox, and EXACT same 12dp bottom margin!
     * - Left 1~2 shortcuts top edge sits cleanly just outside the bottom of the camera punch-hole.
     * - Left 3~4 shortcuts keeps full lower-50% height with camera horizontal clearance.
     */
    private fun applyAsymmetricGlassRailHeights() {
        val w = rootFrame.width
        val h = rootFrame.height
        if (h < dp(180)) return
        val railW = dp(if (isTabletDevice) 60 else 56)
        val symmetricSide = LiquidGlassCapsuleView.computeSymmetricSideMarginPx(
            rootWidthPx = w,
            rootHeightPx = h,
            railWidthPx = railW,
            isTablet = isTabletDevice,
            density = resources.displayMetrics.density
        )
        val spec = LiquidGlassCapsuleView.computeLeftShortcutLayout(
            rootHeightPx = h,
            shortcutCount = customShortcuts.size,
            isTablet = isTabletDevice,
            density = resources.displayMetrics.density,
            cutoutLeftInsetPx = lastCutoutLeftPx,
            cutoutLeftRectBottomPx = lastCutoutLeftBottomPx,
            symmetricEdgeMarginPx = symmetricSide
        )
        val leftLp = leftShortcutRail.layoutParams as? FrameLayout.LayoutParams
        if (leftLp != null && (
                leftLp.width != spec.widthPx ||
                    leftLp.height != spec.heightPx ||
                    leftLp.leftMargin != spec.leftMarginPx ||
                    leftLp.bottomMargin != spec.bottomMarginPx
                )
        ) {
            leftLp.width = spec.widthPx
            leftLp.height = spec.heightPx
            leftLp.leftMargin = spec.leftMarginPx
            leftLp.bottomMargin = spec.bottomMarginPx
            leftShortcutRail.layoutParams = leftLp
            leftShortcutRail.invalidateGlassOptics()
        }

        val rightLp = rightQuickRail.layoutParams as? FrameLayout.LayoutParams
        val safeRight = maxOf(symmetricSide, dp(10) + lastCutoutRightPx / 2)
        if (rightLp != null && (rightLp.width != railW || rightLp.rightMargin != safeRight)) {
            rightLp.width = railW
            rightLp.rightMargin = safeRight
            rightQuickRail.layoutParams = rightLp
            rightQuickRail.invalidateGlassOptics()
        }
        if (isTabletDevice) {
            val tabLp = rightCollapseTab.layoutParams as? FrameLayout.LayoutParams
            val alignedDropRight = safeRight + dp(7)
            if (tabLp != null && tabLp.rightMargin != alignedDropRight) {
                tabLp.rightMargin = alignedDropRight
                rightCollapseTab.layoutParams = tabLp
            }
        }
    }

    private fun buildRightQuickRail(): LiquidGlassCapsuleView {
        val capsule = LiquidGlassCapsuleView(
            this,
            cornerRadiusDp = 28f,
            fillHeight = true,
            depthRatio = GlisseOpticsPreset.RAIL_DEPTH_RATIO,
            bendStrength = GlisseOpticsPreset.RAIL_BEND,
            dispersion = GlisseOpticsPreset.RAIL_DISPERSION,
            zoomFactor = GlisseOpticsPreset.RAIL_ZOOM
        ).apply {
            isClickable = true
        }
        val col = capsule.contentContainer
        col.setPadding(dp(4), dp(14), dp(4), dp(14))

        fun railBtn(icon: FlatIcon, label: String, secondary: Boolean = false, onClick: () -> Unit) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(6), dp(2), dp(6))
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.85f)
                setOnClickListener {
                    if (keyboardHapticEnabled) vibrateTiny()
                    onClick()
                    notifyGlassRailTouched()
                }
                addView(
                    FlatIconView(this@RemoteDesktopActivity, icon, capsule.currentPrimaryInk(), 1.75f),
                    LinearLayout.LayoutParams(dp(22), dp(22))
                )
                addView(TextView(this@RemoteDesktopActivity).apply {
                    text = label
                    textSize = 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(capsule.currentPrimaryInk())
                    if (secondary) tag = "secondaryInk"
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding(0, dp(4), 0, 0)
                })
            }
            col.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        // File Transfer intentionally lives on Home/Detail page -> Right full-height Glasswork panel stays clean & airy!
        railBtn(FlatIcon.OPERATIONS, "操作") {
            setKeyboardVisible(false)
            setDrawerVisible(!drawerVisible)
        }
        railBtn(FlatIcon.KEYBOARD, "键盘") {
            setDrawerVisible(false)
            setKeyboardVisible(!keyboardVisible)
        }
        railBtn(FlatIcon.SHOW_DESKTOP, "显示桌面") {
            if (!viewOnlyMode) session?.sendShortcut("WIN_D")
        }
        railBtn(FlatIcon.ALL_WINDOWS, "所有窗口") {
            if (!viewOnlyMode) session?.sendShortcut("TASK_VIEW")
        }

        // Delicate frosted hairline separator before Collapse
        col.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#30FFFFFF"))
        }, LinearLayout.LayoutParams(dp(26), 1).apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })

        railBtn(FlatIcon.COLLAPSE_RIGHT, "收起", secondary = true) {
            setDrawerVisible(false)
            onUserToggleGlassRails(false)
        }

        return capsule
    }

    /**
     * Left-Bottom EXACT Lower-Half (50% height) kubai087/glasswork Liquid Glass Panel
     * hosting customizable one-tap PC shortcuts (Win, Copy, Paste, or any custom modifier+key combo!).
     */
    private fun buildLeftShortcutGlassRail(): LiquidGlassCapsuleView {
        val capsule = LiquidGlassCapsuleView(
            this,
            cornerRadiusDp = 26f,
            fillHeight = true,
            depthRatio = GlisseOpticsPreset.RAIL_DEPTH_RATIO,
            bendStrength = GlisseOpticsPreset.RAIL_BEND,
            dispersion = GlisseOpticsPreset.RAIL_DISPERSION,
            zoomFactor = GlisseOpticsPreset.RAIL_ZOOM
        ).apply {
            isClickable = true
        }
        populateLeftShortcutRail(capsule)
        return capsule
    }

    private fun resolveShortcutFlatIcon(iconKey: String): FlatIcon = when (iconKey) {
        "win" -> FlatIcon.WIN_KEY
        "copy" -> FlatIcon.COPY
        "paste" -> FlatIcon.PASTE
        "lock" -> FlatIcon.LOCK
        "camera" -> FlatIcon.CAMERA_SNAP
        "window" -> FlatIcon.ALL_WINDOWS
        "keyboard" -> FlatIcon.KEYBOARD
        "shield" -> FlatIcon.SHIELD_PRIVACY
        "game" -> FlatIcon.GAMEPAD
        else -> FlatIcon.SHORTCUT_BOLT
    }

    private fun populateLeftShortcutRail(capsule: LiquidGlassCapsuleView) {
        val col = capsule.contentContainer
        col.removeAllViews()
        val isCompact = customShortcuts.size <= 2
        col.setPadding(
            dp(4),
            dp(if (isCompact) 10 else 12),
            dp(4),
            dp(if (isCompact) 8 else 10)
        )
        val inkColor = capsule.currentPrimaryInk()

        for (item in customShortcuts) {
            val iconType = resolveShortcutFlatIcon(item.iconKey)
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(4), dp(2), dp(4))
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.85f)
                setOnClickListener {
                    executeCustomShortcut(item)
                    notifyGlassRailTouched()
                }
                setOnLongClickListener {
                    showCustomShortcutEditorDialog()
                    true
                }
                addView(
                    FlatIconView(this@RemoteDesktopActivity, iconType, inkColor, 1.75f),
                    LinearLayout.LayoutParams(dp(19), dp(19))
                )
                addView(TextView(this@RemoteDesktopActivity).apply {
                    text = item.label
                    textSize = 9.0f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(inkColor)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
            }
            col.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        col.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#30FFFFFF"))
        }, LinearLayout.LayoutParams(dp(24), 1).apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })

        // Compact bottom customize trigger
        val editBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(3), dp(2), dp(3))
            LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.86f)
            setOnClickListener { showCustomShortcutEditorDialog() }
            addView(
                FlatIconView(this@RemoteDesktopActivity, FlatIcon.CUSTOMIZE_EDIT, Color.parseColor("#60A5FA"), 1.75f).apply {
                    tag = "preserveTint"
                },
                LinearLayout.LayoutParams(dp(15), dp(15))
            )
            addView(TextView(this@RemoteDesktopActivity).apply {
                text = "自定义"
                textSize = 8.4f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#60A5FA"))
                tag = "preserveTint"
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(2), 0, 0)
            })
        }
        col.addView(editBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, if (isCompact) 0.78f else 0.85f))
    }

    private fun executeCustomShortcut(item: CustomShortcutItem) {
        if (viewOnlyMode) {
            Toast.makeText(this, "当前为仅观看模式，无法发送快捷键", Toast.LENGTH_SHORT).show()
            return
        }
        if (keyboardHapticEnabled) vibrateTiny()
        when {
            item.shortcutName == "LOCK_PC" -> session?.sendShortcut("LOCK_PC")
            item.vk != 0 -> session?.sendKey(KeyAction.TAP, item.modifiers, item.vk)
            item.shortcutName.isNotBlank() -> session?.sendShortcut(item.shortcutName)
        }
        showFloatingFeedbackPill("${item.label} · ${item.describeCombo()}")
    }

    /**
     * v6.0.0 Redesigned Modern Flat 2D Left Shortcut Settings Page:
     * - Clean dark flat cards with 2D FlatIconView badges (zero stock AlertDialog, zero emojis!)
     * - One-tap 「改名」 + 2D icon customization for EVERY pinned shortcut
     * - Instant reorder, preset grid, and custom modifier+key combo creator
     */
    private fun showCustomShortcutEditorDialog() {
        customShortcutDialogShowing = true
        cancelAutoHideRailTimer()

        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val working = customShortcuts.toMutableList()
        val pinnedContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val presetsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun rebuildEditorUi() {
            pinnedContainer.removeAllViews()
            pinnedContainer.addView(TextView(this).apply {
                text = "当前已固定 (${working.size}/${CustomShortcutStore.MAX_PINNED_ITEMS}) · 点击「改名」可自定义名称与图标"
                textSize = 11.8f
                setTextColor(p.mutedColor)
                setPadding(0, 0, 0, dp(8))
            })

            if (working.isEmpty()) {
                pinnedContainer.addView(TextView(this).apply {
                    text = "请从下方常用预设或自定义组合键中选择至少 1 个快捷键"
                    textSize = 12.2f
                    setTextColor(Color.parseColor("#F59E0B"))
                    background = roundedBg(Color.parseColor("#2A2213"), 11, Color.parseColor("#4D3B19"))
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                })
            } else {
                working.forEachIndexed { idx, item ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = roundedBg(p.surfaceBg, 13, p.surfaceBorder)
                        setPadding(dp(10), dp(9), dp(8), dp(9))
                    }
                    val badge = FrameLayout(this).apply {
                        background = roundedBg(p.accentSoftBg, 9)
                        addView(
                            FlatIconView(this@RemoteDesktopActivity, resolveShortcutFlatIcon(item.iconKey), Color.parseColor("#60A5FA"), 1.8f),
                            FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                        )
                    }
                    row.addView(badge, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(10) })

                    val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    infoCol.addView(TextView(this).apply {
                        text = item.label
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.titleColor)
                        maxLines = 1
                    })
                    infoCol.addView(TextView(this).apply {
                        text = item.describeCombo()
                        textSize = 11f
                        setTextColor(p.mutedColor)
                        maxLines = 1
                    })
                    row.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    // Rename & icon edit pill
                    row.addView(TextView(this).apply {
                        text = "改名"
                        textSize = 11.2f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#93C5FD"))
                        background = roundedBg(p.accentSoftBg, 8)
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        setOnClickListener {
                            showRenameShortcutDialog(item) { renamed ->
                                working[idx] = renamed
                                rebuildEditorUi()
                            }
                        }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = dp(5)
                    })

                    if (idx > 0) {
                        row.addView(TextView(this).apply {
                            text = "↑"
                            textSize = 13f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(p.bodyColor)
                            gravity = Gravity.CENTER
                            background = roundedBg(p.neutralBtnBg, 8, p.surfaceBorder)
                            setPadding(dp(8), dp(4), dp(8), dp(4))
                            setOnClickListener {
                                val prev = working[idx - 1]
                                working[idx - 1] = item
                                working[idx] = prev
                                rebuildEditorUi()
                            }
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            rightMargin = dp(5)
                        })
                    }
                    row.addView(TextView(this).apply {
                        text = "移除"
                        textSize = 11.2f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#FCA5A5"))
                        background = roundedBg(p.dangerSoftBg, 8)
                        setPadding(dp(8), dp(5), dp(8), dp(5))
                        setOnClickListener {
                            working.removeAt(idx)
                            rebuildEditorUi()
                        }
                    })
                    pinnedContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(7)
                    })
                }
            }

            // Preset quick-pick grid (4 columns)
            presetsContainer.removeAllViews()
            presetsContainer.addView(TextView(this).apply {
                text = "常用一键预设（轻点添加或取消）"
                textSize = 11.8f
                setTextColor(p.mutedColor)
                setPadding(0, dp(10), 0, dp(8))
            })

            val presets = CustomShortcutStore.presetCatalog()
            var i = 0
            while (i < presets.size) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until 4) {
                    val idx = i + c
                    if (idx < presets.size) {
                        val preset = presets[idx]
                        val selected = working.any { it.id == preset.id }
                        val chip = TextView(this).apply {
                            text = preset.label
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            gravity = Gravity.CENTER
                            setTextColor(if (selected) Color.WHITE else p.bodyColor)
                            background = roundedBg(
                                if (selected) p.accent else p.surfaceBg,
                                10,
                                if (selected) Color.parseColor("#60A5FA") else p.surfaceBorder
                            )
                            setPadding(dp(4), dp(9), dp(4), dp(9))
                            setOnClickListener {
                                if (selected) {
                                    working.removeAll { it.id == preset.id }
                                } else {
                                    if (working.size >= CustomShortcutStore.MAX_PINNED_ITEMS) {
                                        Toast.makeText(this@RemoteDesktopActivity, "最多可放置 ${CustomShortcutStore.MAX_PINNED_ITEMS} 个快捷按键，请先移除一个", Toast.LENGTH_SHORT).show()
                                    } else {
                                        working.add(preset)
                                    }
                                }
                                rebuildEditorUi()
                            }
                        }
                        r.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c < 3) marginEnd = dp(6)
                        })
                    } else {
                        r.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    }
                }
                presetsContainer.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
                i += 4
            }

            // Custom Arbitrary Key Combo Button
            val btnAddCustom = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = roundedBg(p.accentSoftBg, 12, Color.parseColor("#3B82F6"))
                setPadding(dp(12), dp(11), dp(12), dp(11))
                setOnClickListener {
                    if (working.size >= CustomShortcutStore.MAX_PINNED_ITEMS) {
                        Toast.makeText(this@RemoteDesktopActivity, "已满 ${CustomShortcutStore.MAX_PINNED_ITEMS} 个按键，请先移除一个再新增", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    showCustomComboCreatorDialog { created ->
                        working.add(created)
                        rebuildEditorUi()
                    }
                }
                addView(
                    FlatIconView(this@RemoteDesktopActivity, FlatIcon.PLUS, Color.parseColor("#93C5FD"), 1.9f),
                    LinearLayout.LayoutParams(dp(15), dp(15)).apply { rightMargin = dp(6) }
                )
                addView(TextView(this@RemoteDesktopActivity).apply {
                    text = "新建自定义组合键（如 Ctrl+Shift+N / F12）"
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#93C5FD"))
                })
            }
            presetsContainer.addView(btnAddCustom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }

        rebuildEditorUi()
        root.addView(pinnedContainer)
        root.addView(presetsContainer)

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "快捷键设置",
            subtitle = "左下角快捷栏 · 自由增删、排序、改名与更换 2D 图标",
            icon = FlatIcon.SHORTCUT_BOLT,
            contentView = root,
            maxWidthDp = 460,
            positiveLabel = "保存生效",
            onPositive = { dlg ->
                val finalItems = if (working.isEmpty()) CustomShortcutStore.defaultItems() else working.toList()
                customShortcuts = finalItems.toMutableList()
                customShortcutStore.save(finalItems)
                populateLeftShortcutRail(leftShortcutRail)
                applyAsymmetricGlassRailHeights()
                Toast.makeText(this, "左侧快捷栏已更新 (${finalItems.size}个)", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            },
            neutralLabel = "恢复默认",
            onNeutral = { dlg ->
                customShortcuts = customShortcutStore.resetToDefault().toMutableList()
                populateLeftShortcutRail(leftShortcutRail)
                applyAsymmetricGlassRailHeights()
                Toast.makeText(this, "已恢复默认（Win / 复制 / 粘贴）", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            },
            negativeLabel = "取消",
            onDismiss = {
                customShortcutDialogShowing = false
                notifyGlassRailTouched()
            }
        )
    }

    private fun showRenameShortcutDialog(item: CustomShortcutItem, onRenamed: (CustomShortcutItem) -> Unit) {
        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val edtName = ModernFlatDialog.makeStyledInput(
            this,
            ModernDialogTheme.DARK,
            hintText = "输入自定义名称（最多 8 字）",
            initialText = item.label
        )
        box.addView(edtName, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        box.addView(TextView(this).apply {
            text = "选择 2D 扁平图标"
            textSize = 11.8f
            setTextColor(p.mutedColor)
            setPadding(0, 0, 0, dp(8))
        })

        val iconChoices = listOf(
            "bolt" to FlatIcon.SHORTCUT_BOLT,
            "win" to FlatIcon.WIN_KEY,
            "copy" to FlatIcon.COPY,
            "paste" to FlatIcon.PASTE,
            "camera" to FlatIcon.CAMERA_SNAP,
            "window" to FlatIcon.ALL_WINDOWS,
            "keyboard" to FlatIcon.KEYBOARD,
            "lock" to FlatIcon.LOCK,
            "shield" to FlatIcon.SHIELD_PRIVACY,
            "game" to FlatIcon.GAMEPAD
        )
        var pickedIconKey = item.iconKey
        val iconViews = mutableMapOf<String, FrameLayout>()

        fun refreshIconSelection() {
            for ((k, frame) in iconViews) {
                val active = k == pickedIconKey
                frame.background = roundedBg(
                    if (active) p.accent else p.surfaceBg,
                    10,
                    if (active) Color.parseColor("#60A5FA") else p.surfaceBorder
                )
            }
        }

        for (chunk in iconChoices.chunked(5)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEachIndexed { idx, (key, icon) ->
                val cell = FrameLayout(this).apply {
                    addView(FlatIconView(this@RemoteDesktopActivity, icon, Color.WHITE, 1.85f), FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
                    setOnClickListener {
                        pickedIconKey = key
                        refreshIconSelection()
                    }
                }
                iconViews[key] = cell
                row.addView(cell, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    if (idx < chunk.lastIndex) rightMargin = dp(6)
                })
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
        }
        refreshIconSelection()

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "修改快捷键名称",
            subtitle = "触发按键：${item.describeCombo()}",
            icon = FlatIcon.EDIT_PEN,
            contentView = box,
            positiveLabel = "确定修改",
            onPositive = { dlg ->
                val newName = edtName.text.toString().trim().take(8)
                if (newName.isEmpty()) {
                    Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show()
                    return@showCustom
                }
                onRenamed(item.copy(label = newName, iconKey = pickedIconKey))
                dlg.dismiss()
            },
            negativeLabel = "取消"
        )
    }

    private fun showCustomComboCreatorDialog(onCreated: (CustomShortcutItem) -> Unit) {
        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val edtLabel = ModernFlatDialog.makeStyledInput(
            this,
            ModernDialogTheme.DARK,
            hintText = "快捷键名称（如 截图 / 刷新 / 背包，最多 8 字）"
        )
        box.addView(edtLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        box.addView(TextView(this).apply {
            text = "修饰键（可多选）"
            textSize = 11.8f
            setTextColor(p.mutedColor)
            setPadding(0, 0, 0, dp(6))
        })

        var mods = 0
        val modDefs = listOf(
            "Ctrl" to CustomShortcutItem.MOD_CTRL,
            "Alt" to CustomShortcutItem.MOD_ALT,
            "Shift" to CustomShortcutItem.MOD_SHIFT,
            "Win" to CustomShortcutItem.MOD_WIN
        )
        val modRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val modChips = mutableListOf<Pair<Int, TextView>>()
        fun refreshMods() {
            for ((bit, tv) in modChips) {
                val active = (mods and bit) != 0
                tv.background = roundedBg(if (active) p.accent else p.surfaceBg, 10, if (active) Color.parseColor("#60A5FA") else p.surfaceBorder)
                tv.setTextColor(if (active) Color.WHITE else p.bodyColor)
            }
        }
        modDefs.forEachIndexed { idx, (name, bit) ->
            val tv = TextView(this).apply {
                text = name
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                setOnClickListener {
                    mods = mods xor bit
                    refreshMods()
                }
            }
            modChips.add(bit to tv)
            modRow.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < modDefs.lastIndex) rightMargin = dp(6)
            })
        }
        refreshMods()
        box.addView(modRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        box.addView(TextView(this).apply {
            text = "主按键"
            textSize = 11.8f
            setTextColor(p.mutedColor)
            setPadding(0, 0, 0, dp(6))
        })
        val keyList = CustomShortcutStore.selectableKeys()
        var selectedKeyIdx = 0
        val txtPickedKey = TextView(this).apply {
            text = keyList[0].first
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.titleColor)
        }
        val keyPickerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(p.surfaceBg, 12, p.surfaceBorder)
            setPadding(dp(13), dp(11), dp(13), dp(11))
            addView(txtPickedKey, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@RemoteDesktopActivity).apply {
                text = "点击更换"
                textSize = 11.5f
                setTextColor(Color.parseColor("#60A5FA"))
            })
            setOnClickListener {
                showFlatKeyGridPicker("选择主按键", keyList) { idx ->
                    selectedKeyIdx = idx
                    txtPickedKey.text = keyList[idx].first
                }
            }
        }
        box.addView(keyPickerRow)

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "新建自定义组合键",
            subtitle = "配置修饰键、主按键与显示名称",
            icon = FlatIcon.KEYBOARD,
            contentView = box,
            positiveLabel = "添加",
            onPositive = { dlg ->
                val (keyName, vk) = keyList[selectedKeyIdx]
                val rawLabel = edtLabel.text.toString().trim()
                val finalLabel = if (rawLabel.isNotEmpty()) rawLabel.take(8) else keyName.substringBefore(" ").take(8)
                onCreated(
                    CustomShortcutItem(
                        id = "custom_${System.currentTimeMillis()}",
                        label = finalLabel,
                        modifiers = mods,
                        vk = vk,
                        shortcutName = "",
                        iconKey = if (vk == HardwareInputMapper.VK_LWIN && mods == 0) "win" else "bolt"
                    )
                )
                dlg.dismiss()
            },
            negativeLabel = "取消"
        )
    }

    private fun showFlatKeyGridPicker(title: String, keys: List<Pair<String, Int>>, onPicked: (Int) -> Unit) {
        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null
        var i = 0
        while (i < keys.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 4) {
                val idx = i + c
                if (idx < keys.size) {
                    val label = keys[idx].first.substringBefore(" (").replace("按键 ", "").replace("数字 ", "")
                    val cell = TextView(this).apply {
                        text = label
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(p.titleColor)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        background = roundedBg(p.surfaceBg, 9, p.surfaceBorder)
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        setOnClickListener {
                            dlgRef?.dismiss()
                            onPicked(idx)
                        }
                    }
                    row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (c < 3) rightMargin = dp(6)
                    })
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
            i += 4
        }
        dlgRef = ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = title,
            icon = FlatIcon.KEYBOARD,
            contentView = grid,
            maxWidthDp = 460,
            negativeLabel = "取消"
        )
    }

    // ==================== v6.0.0 GAME MOUSE & TOUCH KEYMAP OVERLAY HELPERS ====================

    private fun updateGameModeTogglePill() {
        if (!::btnGameModeToggle.isInitialized) return
        val inEdit = ::touchKeymapOverlay.isInitialized && touchKeymapOverlay.editMode
        val shouldShow = !inEdit && (pcReportedRelativeMouse || gameMouseMode != "AUTO" || touchKeymapEnabled || pointerLockEnabled)
        btnGameModeToggle.visibility = if (shouldShow) View.VISIBLE else View.GONE

        val relActive = isEffectiveGameRelativeLookActive()
        if (::touchKeymapOverlay.isInitialized) {
            touchKeymapOverlay.handleFreeCameraLook = relActive
            touchKeymapOverlay.lookSensitivity = gameMouseSensitivity
        }
        if (!shouldShow) return

        val tint = if (relActive) Color.parseColor("#38BDF8") else Color.parseColor("#22C55E")
        iconGameModeToggle.setIconType(if (relActive) FlatIcon.CROSSHAIR_AIM else FlatIcon.CURSOR_TARGET)
        iconGameModeToggle.setTint(tint)
        btnGameModeToggle.background = roundedBg(
            Color.parseColor("#DF131824"),
            18,
            Color.argb(120, Color.red(tint), Color.green(tint), Color.blue(tint)),
            1
        )
        txtGameModeToggle.text = when {
            gameMouseMode == "RELATIVE" -> "3D 视野(锁定) · 点切光标"
            gameMouseMode == "CURSOR" -> "仓库光标(锁定) · 点切视野"
            relActive -> "3D 视野 · 点切光标"
            else -> "光标点选 · 点切视野"
        }
    }

    private fun onGameMouseModeApplied(toastMsg: String? = null) {
        updateVirtualCursorVisual()
        updateGameModeTogglePill()
        session?.updateStreamConfig(hideRemoteCursor = shouldHideRemoteCursorNow())
        persistCurrentHostProfile()
        if (drawerVisible) syncDrawerState()
        if (!toastMsg.isNullOrBlank()) {
            showFloatingFeedbackPill(toastMsg, holdMs = 1400L)
        }
    }

    private fun applyTouchKeymapStateToOverlay() {
        if (!::touchKeymapOverlay.isInitialized) return
        val prof = touchKeymapStore.getProfile(touchKeymapProfileId)
        touchKeymapProfileId = prof.id
        touchKeymapOverlay.setProfile(prof)
        touchKeymapOverlay.overlayAlpha = touchKeymapAlpha
        touchKeymapOverlay.lookSensitivity = gameMouseSensitivity
        touchKeymapOverlay.handleFreeCameraLook = isEffectiveGameRelativeLookActive()
        touchKeymapOverlay.visibility = if (touchKeymapEnabled) View.VISIBLE else View.GONE
        updateGameModeTogglePill()
    }

    private fun buildKeymapEditToolbar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#EB131824"), 18, Color.parseColor("#3B82F6"), 1)
            setPadding(dp(12), dp(7), dp(8), dp(7))
            isClickable = true
        }
        bar.addView(FlatIconView(this, FlatIcon.KEYMAP_BUTTONS, Color.parseColor("#38BDF8"), 1.8f),
            LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(7) })
        bar.addView(TextView(this).apply {
            text = "拖拽调位置 · 点按键编辑"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })

        bar.addView(TextView(this).apply {
            text = "+ 添加按键"
            textSize = 11.8f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#93C5FD"))
            background = roundedBg(Color.parseColor("#1E3A5F"), 10, Color.parseColor("#3B82F6"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { showAddKeymapControlDialog() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })

        bar.addView(TextView(this).apply {
            text = "完成"
            textSize = 11.8f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#2563EB"), 10)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { setTouchKeymapEditMode(false) }
        })
        return bar
    }

    private fun setTouchKeymapEditMode(editing: Boolean) {
        if (!::touchKeymapOverlay.isInitialized) return
        if (editing) {
            if (!touchKeymapEnabled) {
                touchKeymapEnabled = true
                applyTouchKeymapStateToOverlay()
                persistCurrentHostProfile()
            }
            setDrawerVisible(false)
            setKeyboardVisible(false)
            touchKeymapOverlay.visibility = View.VISIBLE
            touchKeymapOverlay.editMode = true
            keymapEditBar.visibility = View.VISIBLE
            updateGameModeTogglePill()
            Toast.makeText(this, "进入按键布局编辑：拖拽任意按键调位置，点击按键改名/改键", Toast.LENGTH_SHORT).show()
        } else {
            touchKeymapOverlay.editMode = false
            keymapEditBar.visibility = View.GONE
            touchKeymapStore.upsertProfile(touchKeymapOverlay.getCurrentProfile())
            updateGameModeTogglePill()
            syncDrawerState()
            showFloatingFeedbackPill("按键布局已保存", holdMs = 1100L)
        }
    }

    private fun showAddKeymapControlDialog() {
        ModernFlatDialog.showActionSheet(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "添加屏幕映射按键",
            subtitle = "新增后可自由拖拽到任意位置",
            icon = FlatIcon.PLUS,
            options = listOf(
                ModernActionOption(FlatIcon.KEYBOARD, "键盘按键", "绑定任意 PC 键盘按键或组合键（如 E / R / F / Space / Tab）") {
                    val created = TouchKeymapControl(
                        id = "key_${System.currentTimeMillis()}",
                        type = TouchKeymapControlType.KEY_BUTTON,
                        label = "技能 E",
                        xNorm = 0.56f,
                        yNorm = 0.54f,
                        sizeDp = 54,
                        vk = 0x45
                    )
                    touchKeymapOverlay.addControl(created)
                    showEditKeymapControlDialog(created)
                },
                ModernActionOption(FlatIcon.CROSSHAIR_AIM, "鼠标按键（左/右/中键）", "适合开火 / 开镜 / 普攻，支持按住同时滑动转视角压枪") {
                    val created = TouchKeymapControl(
                        id = "mouse_${System.currentTimeMillis()}",
                        type = TouchKeymapControlType.MOUSE_BUTTON,
                        label = "开火",
                        xNorm = 0.78f,
                        yNorm = 0.56f,
                        sizeDp = 64,
                        mouseButton = 1
                    )
                    touchKeymapOverlay.addControl(created)
                    showEditKeymapControlDialog(created)
                },
                ModernActionOption(FlatIcon.GAMEPAD, "WASD 虚拟摇杆", "360° 触控摇杆映射 W/A/S/D，支持外推自动 Shift 冲刺") {
                    val created = TouchKeymapControl(
                        id = "wasd_${System.currentTimeMillis()}",
                        type = TouchKeymapControlType.WASD_STICK,
                        label = "移动",
                        xNorm = 0.16f,
                        yNorm = 0.70f,
                        sizeDp = 122,
                        outerSprint = true
                    )
                    touchKeymapOverlay.addControl(created)
                    showEditKeymapControlDialog(created)
                }
            )
        )
    }

    private fun showEditKeymapControlDialog(ctrl: TouchKeymapControl) {
        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val edtLabel = ModernFlatDialog.makeStyledInput(
            this,
            ModernDialogTheme.DARK,
            hintText = "显示名称（最多 8 字）",
            initialText = ctrl.label
        )
        box.addView(edtLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        // Size selector pills
        var pickedSize = ctrl.sizeDp
        val sizeOptions = if (ctrl.type == TouchKeymapControlType.WASD_STICK) {
            listOf("小" to 104, "标准" to 122, "大" to 140)
        } else {
            listOf("小" to 46, "标准" to 56, "大" to 68, "超大" to 82)
        }
        box.addView(TextView(this).apply {
            text = "按键尺寸"
            textSize = 11.8f
            setTextColor(p.mutedColor)
            setPadding(0, 0, 0, dp(6))
        })
        val sizeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sizeChips = mutableListOf<Pair<Int, TextView>>()
        fun refreshSizeChips() {
            for ((sz, tv) in sizeChips) {
                val active = pickedSize == sz
                tv.background = roundedBg(if (active) p.accent else p.surfaceBg, 9, if (active) Color.parseColor("#60A5FA") else p.surfaceBorder)
                tv.setTextColor(if (active) Color.WHITE else p.bodyColor)
            }
        }
        sizeOptions.forEachIndexed { idx, (label, sz) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setOnClickListener { pickedSize = sz; refreshSizeChips() }
            }
            sizeChips.add(sz to tv)
            sizeRow.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < sizeOptions.lastIndex) rightMargin = dp(6)
            })
        }
        refreshSizeChips()
        box.addView(sizeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        var pickedVk = ctrl.vk
        var pickedMods = ctrl.modifiers
        var pickedMouseBtn = ctrl.mouseButton
        var pickedOuterSprint = ctrl.outerSprint

        when (ctrl.type) {
            TouchKeymapControlType.KEY_BUTTON -> {
                val keyCatalog = TouchKeymapStore.bindableKeyCatalog()
                val curIdx = keyCatalog.indexOfFirst { it.second == pickedVk }.coerceAtLeast(0)
                val txtBoundKey = TextView(this).apply {
                    text = keyCatalog[curIdx].first
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(p.titleColor)
                }
                box.addView(TextView(this).apply {
                    text = "绑定 PC 按键"
                    textSize = 11.8f
                    setTextColor(p.mutedColor)
                    setPadding(0, 0, 0, dp(6))
                })
                box.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(p.surfaceBg, 11, p.surfaceBorder)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    addView(txtBoundKey, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(TextView(this@RemoteDesktopActivity).apply {
                        text = "更换按键"
                        textSize = 11.5f
                        setTextColor(Color.parseColor("#60A5FA"))
                    })
                    setOnClickListener {
                        showFlatKeyGridPicker("选择映射按键", keyCatalog) { i ->
                            pickedVk = keyCatalog[i].second
                            txtBoundKey.text = keyCatalog[i].first
                        }
                    }
                })
            }
            TouchKeymapControlType.MOUSE_BUTTON -> {
                box.addView(TextView(this).apply {
                    text = "绑定鼠标按键"
                    textSize = 11.8f
                    setTextColor(p.mutedColor)
                    setPadding(0, 0, 0, dp(6))
                })
                val mbRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val mbChips = mutableListOf<Pair<Int, TextView>>()
                fun refreshMb() {
                    for ((code, tv) in mbChips) {
                        val active = pickedMouseBtn == code
                        tv.background = roundedBg(if (active) p.accent else p.surfaceBg, 9, if (active) Color.parseColor("#60A5FA") else p.surfaceBorder)
                        tv.setTextColor(if (active) Color.WHITE else p.bodyColor)
                    }
                }
                listOf("鼠标左键" to 1, "鼠标右键" to 2, "鼠标中键" to 3).forEachIndexed { idx, (label, code) ->
                    val tv = TextView(this).apply {
                        text = label
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setPadding(dp(4), dp(9), dp(4), dp(9))
                        setOnClickListener { pickedMouseBtn = code; refreshMb() }
                    }
                    mbChips.add(code to tv)
                    mbRow.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) rightMargin = dp(6)
                    })
                }
                refreshMb()
                box.addView(mbRow)
            }
            TouchKeymapControlType.WASD_STICK -> {
                val swRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(p.surfaceBg, 11, p.surfaceBorder)
                    setPadding(dp(12), dp(10), dp(10), dp(10))
                }
                swRow.addView(TextView(this).apply {
                    text = "向前推至外圈自动按住 Shift 疾跑"
                    textSize = 12.5f
                    setTextColor(p.titleColor)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val swSprint = Switch(this).apply {
                    isChecked = pickedOuterSprint
                    setOnCheckedChangeListener { _, c -> pickedOuterSprint = c }
                }
                swRow.addView(swSprint)
                box.addView(swRow)
            }
        }

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "编辑映射按键",
            subtitle = "修改名称、大小或绑定的 PC 按键",
            icon = FlatIcon.KEYMAP_BUTTONS,
            contentView = box,
            positiveLabel = "保存",
            onPositive = { dlg ->
                val newName = edtLabel.text.toString().trim().take(8).ifEmpty { ctrl.label }
                touchKeymapOverlay.updateControl(
                    ctrl.copy(
                        label = newName,
                        sizeDp = pickedSize,
                        vk = pickedVk,
                        modifiers = pickedMods,
                        mouseButton = pickedMouseBtn,
                        outerSprint = pickedOuterSprint
                    )
                )
                dlg.dismiss()
            },
            neutralLabel = "删除按键",
            onNeutral = { dlg ->
                touchKeymapOverlay.removeControl(ctrl.id)
                dlg.dismiss()
            },
            negativeLabel = "取消"
        )
    }

    private fun buildMouseButtonsPad(): LinearLayout {
        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#CC1A1E28"), 14, Color.parseColor("#44586A84"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isClickable = true
        }

        fun padBtn(label: String, onClick: (() -> Unit)? = null): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = roundedBg(Color.parseColor("#313746"), 10)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                if (onClick != null) setOnClickListener { onClick() }
                pad.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                })
            }
        }

        val btnLeft = padBtn("左键")
        btnLeft.setOnTouchListener { v, ev ->
            if (viewOnlyMode) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.background = roundedBg(Color.parseColor("#2F7CF6"), 10)
                    sendMouseAtActivePointer(MouseAction.BUTTON_DOWN, MouseButton.LEFT)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = roundedBg(Color.parseColor("#313746"), 10)
                    sendMouseAtActivePointer(MouseAction.BUTTON_UP, MouseButton.LEFT)
                }
            }
            true
        }

        padBtn("右键") {
            if (!viewOnlyMode) sendMouseAtActivePointer(MouseAction.CLICK_CURRENT, MouseButton.RIGHT)
        }
        padBtn("双击") {
            if (!viewOnlyMode) sendMouseAtActivePointer(MouseAction.DOUBLE_CLICK_CURRENT, MouseButton.LEFT)
        }
        padBtn("滚↑") {
            if (!viewOnlyMode) session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = 180)
        }
        padBtn("滚↓") {
            if (!viewOnlyMode) session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = -180)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }

        return pad
    }

    private fun sendMouseAtActivePointer(action: Byte, button: Byte) {
        if (inputMode == ControlInputMode.VIRTUAL_MOUSE && !isEffectiveGameRelativeLookActive()) {
            when (action) {
                MouseAction.BUTTON_DOWN -> session?.sendMouse(MouseAction.BUTTON_DOWN, button, normX = vMouseNormX, normY = vMouseNormY)
                MouseAction.BUTTON_UP -> session?.sendMouse(MouseAction.BUTTON_UP, button, normX = vMouseNormX, normY = vMouseNormY)
                MouseAction.CLICK_CURRENT -> session?.sendMouse(MouseAction.CLICK_ABSOLUTE, button, normX = vMouseNormX, normY = vMouseNormY)
                MouseAction.DOUBLE_CLICK_CURRENT -> {
                    session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = vMouseNormX, normY = vMouseNormY)
                    session?.sendMouse(MouseAction.DOUBLE_CLICK_CURRENT, button)
                }
            }
        } else {
            session?.sendMouse(action, button)
        }
    }

    private fun updatePointerCaptureState() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val shouldCapture = pointerLockEnabled && !drawerVisible && !keyboardVisible &&
            (fileTransferDialog?.isShowing != true) && loadingOverlay.visibility != View.VISIBLE
        if (shouldCapture) {
            touchLayer.requestFocus()
            if (!touchLayer.hasPointerCapture()) {
                try { touchLayer.requestPointerCapture() } catch (_: Exception) {}
            }
        } else {
            if (touchLayer.hasPointerCapture()) {
                try { touchLayer.releasePointerCapture() } catch (_: Exception) {}
            }
        }
    }

    private fun isOverlayUiBlockingAutoHide(): Boolean =
        drawerVisible || keyboardVisible || customShortcutDialogShowing

    private fun syncOverlayPolicyConfig() {
        if (!::overlayPolicy.isInitialized) return
        overlayPolicy.tabletAutoHideEnabled = autoHideRail
        overlayPolicy.autoHideOnZoomEnabled = autoHideRailOnZoom
        overlayPolicy.customAutoHideDelayMs = railAutoHideSeconds.coerceIn(2, 15) * 1000L
    }

    private fun cancelAutoHideRailTimer() {
        autoHideRailRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRailRunnable = null
    }

    private fun onUserToggleGlassRails(expand: Boolean) {
        val decision = overlayPolicy.onManualToggle(expand, isOverlayUiBlockingAutoHide(), autoHideRail)
        applyOverlayDecision(decision)
    }

    private fun notifyGlassRailTouched() {
        val decision = overlayPolicy.onUserInteractedWithGlassRail(isOverlayUiBlockingAutoHide(), autoHideRail)
        applyOverlayDecision(decision)
    }

    private fun notifyOverlayZoomState() {
        if (!::overlayPolicy.isInitialized) return
        val decision = overlayPolicy.onZoomStateChanged(
            zoomScale = zoomScale,
            scaleMode = displayScaleMode,
            overlayUiOpen = isOverlayUiBlockingAutoHide(),
            userAutoHideSetting = autoHideRail
        )
        applyOverlayDecision(decision)
    }

    private fun applyOverlayDecision(decision: OverlayDecision) {
        when (decision.action) {
            OverlayTransitionAction.EXPAND_NOW -> {
                cancelAutoHideRailTimer()
                animateGlassRails(show = true)
                if (decision.delayMs > 0L) {
                    scheduleOverlayAutoCollapse(decision.delayMs)
                }
            }
            OverlayTransitionAction.COLLAPSE_NOW -> {
                cancelAutoHideRailTimer()
                animateGlassRails(show = false)
            }
            OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE -> {
                if (decision.delayMs > 0L) {
                    scheduleOverlayAutoCollapse(decision.delayMs)
                }
            }
            OverlayTransitionAction.NONE -> {
                val shouldAutoHideNow = autoHideRail || (overlayPolicy.currentlyZoomed && autoHideRailOnZoom)
                if (!shouldAutoHideNow) {
                    cancelAutoHideRailTimer()
                }
            }
        }
    }

    private fun scheduleOverlayAutoCollapse(delayMs: Long) {
        cancelAutoHideRailTimer()
        if (isOverlayUiBlockingAutoHide() || !railVisible) return
        val r = Runnable {
            val d = overlayPolicy.onAutoCollapseTimerFired(isOverlayUiBlockingAutoHide())
            applyOverlayDecision(d)
        }
        autoHideRailRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun scheduleAutoHideRailIfNeeded() {
        if (!::overlayPolicy.isInitialized) return
        val decision = overlayPolicy.onUserInteractedWithGlassRail(isOverlayUiBlockingAutoHide(), autoHideRail)
        applyOverlayDecision(decision)
    }

    private fun cancelActiveRailSprings() {
        for (sp in activeRailSprings) {
            try { sp.cancel() } catch (_: Exception) {}
        }
        activeRailSprings.clear()
    }

    private fun launchGlassSpring(
        target: LiquidGlassCapsuleView,
        prop: DynamicAnimation.ViewProperty,
        finalPos: Float,
        stiffness: Float = 320f,
        dampingRatio: Float = 0.80f,
        onEnd: (() -> Unit)? = null
    ) {
        val anim = SpringAnimation(target, prop, finalPos).apply {
            spring = SpringForce(finalPos).apply {
                this.stiffness = stiffness
                this.dampingRatio = dampingRatio
            }
            addUpdateListener { _, _, _ -> target.invalidateGlassOptics() }
            if (onEnd != null) {
                addEndListener { _, canceled, _, _ ->
                    if (!canceled) onEnd()
                }
            }
        }
        activeRailSprings.add(anim)
        anim.start()
    }

    /**
     * True Liquid-Droplet Physics Morph Animations (ZERO ugly sideways rigid sliding!):
     * - Tablet (Xiaomi Pad 6 Max): Full-height right Glasswork panel literally retracts STRAIGHT UP into the
     *   exact pixel-aligned TOP-RIGHT 46dp circular glass droplet (pivotY = 23dp, zero horizontal drift!),
     *   and pours smoothly downward out of that exact droplet on expand via Jetpack SpringAnimation!
     *   Left 50% lower-half panel condenses cleanly down into its bottom-left anchor and blooms upward!
     * - Phone: Both full-height right and lower-half left panels smoothly condense into and bloom out of
     *   their sleek edge glass droplets with real optical refraction redrawing on every animation frame!
     */
    private fun animateGlassRails(show: Boolean, force: Boolean = false) {
        // Keep ALL floating Liquid Glass rails & collapse droplets completely hidden while keyboard/IME is active!
        if (keyboardVisible) return
        if (!force && railVisible == show && rightQuickRail.visibility == (if (show) View.VISIBLE else View.GONE)) return
        railVisible = show
        cancelActiveRailSprings()
        rightQuickRail.animate().cancel()
        rightQuickRail.contentContainer.animate().cancel()
        leftShortcutRail.animate().cancel()
        leftShortcutRail.contentContainer.animate().cancel()
        rightCollapseTab.animate().cancel()
        leftCollapseTab.animate().cancel()

        val retractEase = PathInterpolator(0.36f, 0f, 0.14f, 1f)
        val rightW = rightQuickRail.width.coerceAtLeast(dp(58)).toFloat()
        val rightH = rightQuickRail.height.coerceAtLeast(dp(360)).toFloat()
        val leftW = leftShortcutRail.width.coerceAtLeast(dp(58)).toFloat()
        val leftH = leftShortcutRail.height.coerceAtLeast(dp(180)).toFloat()

        if (isTabletDevice) {
            val dropSize = dp(46).toFloat()
            val dropScaleX = (dropSize / rightW).coerceIn(0.45f, 0.85f)
            val dropScaleY = (dropSize / rightH).coerceIn(0.05f, 0.28f)
            // Anchor right panel to the EXACT center of the Top-Right 46dp circular droplet!
            rightQuickRail.pivotX = rightW * 0.5f
            rightQuickRail.pivotY = dropSize * 0.5f
            // Anchor left lower-half panel to its bottom-left corner!
            leftShortcutRail.pivotX = leftW * 0.5f
            leftShortcutRail.pivotY = leftH - dp(23).toFloat()

            if (show) {
                // Release Top-Right droplet seamlessly into the pouring right glass panel
                rightCollapseTab.animate()
                    .scaleX(1.14f).scaleY(1.14f).alpha(0f)
                    .setDuration(130).setInterpolator(uiEase)
                    .withEndAction {
                        if (railVisible) {
                            rightCollapseTab.visibility = View.GONE
                            rightCollapseTab.scaleX = 1f; rightCollapseTab.scaleY = 1f; rightCollapseTab.alpha = 1f
                        }
                    }.start()

                // Pour full-height right Glasswork panel straight DOWNWARD from the exact Top-Right droplet!
                rightQuickRail.visibility = View.VISIBLE
                rightQuickRail.translationX = 0f
                rightQuickRail.translationY = 0f
                rightQuickRail.scaleX = dropScaleX
                rightQuickRail.scaleY = dropScaleY
                rightQuickRail.alpha = 0.35f
                rightQuickRail.contentContainer.alpha = 0f
                rightQuickRail.animate().alpha(1f).setDuration(150).start()
                launchGlassSpring(rightQuickRail, DynamicAnimation.SCALE_X, 1f, stiffness = 340f, dampingRatio = 0.78f)
                launchGlassSpring(rightQuickRail, DynamicAnimation.SCALE_Y, 1f, stiffness = 280f, dampingRatio = 0.80f)
                rightQuickRail.contentContainer.animate()
                    .alpha(1f).setStartDelay(95).setDuration(180).setInterpolator(uiEase).start()

                // Bloom lower-half left Glasswork panel smoothly UPWARD from bottom-left!
                leftShortcutRail.visibility = View.VISIBLE
                leftShortcutRail.translationX = 0f
                leftShortcutRail.translationY = 0f
                leftShortcutRail.scaleX = 0.58f
                leftShortcutRail.scaleY = 0.12f
                leftShortcutRail.alpha = 0.1f
                leftShortcutRail.contentContainer.alpha = 0f
                leftShortcutRail.animate().alpha(1f).setDuration(160).start()
                launchGlassSpring(leftShortcutRail, DynamicAnimation.SCALE_X, 1f, stiffness = 340f, dampingRatio = 0.78f)
                launchGlassSpring(leftShortcutRail, DynamicAnimation.SCALE_Y, 1f, stiffness = 300f, dampingRatio = 0.80f)
                leftShortcutRail.contentContainer.animate()
                    .alpha(1f).setStartDelay(95).setDuration(180).setInterpolator(uiEase).start()
            } else {
                // Fade inner icons first so content never squashes during liquid retraction
                rightQuickRail.contentContainer.animate().alpha(0f).setDuration(90).start()
                leftShortcutRail.contentContainer.animate().alpha(0f).setDuration(90).start()

                // Retract full-height right panel STRAIGHT UP into the Top-Right droplet (ZERO sideways slide!)
                rightQuickRail.animate()
                    .scaleX(dropScaleX)
                    .scaleY(dropScaleY)
                    .translationX(0f)
                    .translationY(0f)
                    .alpha(0.18f)
                    .setDuration(270)
                    .setInterpolator(retractEase)
                    .setUpdateListener { rightQuickRail.invalidateGlassOptics() }
                    .withEndAction {
                        if (!railVisible) {
                            rightQuickRail.visibility = View.GONE
                            rightQuickRail.scaleX = 1f; rightQuickRail.scaleY = 1f
                            rightQuickRail.translationX = 0f; rightQuickRail.translationY = 0f
                            rightQuickRail.alpha = 1f; rightQuickRail.contentContainer.alpha = 1f
                        }
                    }.start()

                // Condense lower-half left panel cleanly down into bottom-left bead
                leftShortcutRail.animate()
                    .scaleX(0.45f)
                    .scaleY(0.10f)
                    .translationX(0f)
                    .translationY(0f)
                    .alpha(0f)
                    .setDuration(240)
                    .setInterpolator(retractEase)
                    .setUpdateListener { leftShortcutRail.invalidateGlassOptics() }
                    .withEndAction {
                        if (!railVisible) {
                            leftShortcutRail.visibility = View.GONE
                            leftShortcutRail.scaleX = 1f; leftShortcutRail.scaleY = 1f
                            leftShortcutRail.translationX = 0f; leftShortcutRail.translationY = 0f
                            leftShortcutRail.alpha = 1f; leftShortcutRail.contentContainer.alpha = 1f
                        }
                    }.start()

                // Catch the pooling glass at the exact Top-Right corner with a juicy spring settle!
                rightCollapseTab.visibility = View.VISIBLE
                rightCollapseTab.scaleX = 0.72f
                rightCollapseTab.scaleY = 0.72f
                rightCollapseTab.alpha = 0f
                rightCollapseTab.animate()
                    .alpha(1f)
                    .setStartDelay(165)
                    .setDuration(140)
                    .withStartAction {
                        if (!railVisible) {
                            launchGlassSpring(rightCollapseTab, DynamicAnimation.SCALE_X, 1f, stiffness = 420f, dampingRatio = 0.62f)
                            launchGlassSpring(rightCollapseTab, DynamicAnimation.SCALE_Y, 1f, stiffness = 420f, dampingRatio = 0.62f)
                        }
                    }.start()
            }
        } else {
            // PHONE: Liquid droplet condensation into sleek right-edge & bottom-left-edge glass tabs!
            rightQuickRail.pivotX = rightW
            rightQuickRail.pivotY = rightH * 0.5f
            leftShortcutRail.pivotX = 0f
            leftShortcutRail.pivotY = leftH - dp(25).toFloat()

            if (show) {
                rightCollapseTab.animate().scaleX(0.75f).scaleY(0.75f).alpha(0f).setDuration(120).withEndAction {
                    if (railVisible) {
                        rightCollapseTab.visibility = View.GONE
                        rightCollapseTab.scaleX = 1f; rightCollapseTab.scaleY = 1f; rightCollapseTab.alpha = 1f
                    }
                }.start()
                leftCollapseTab.animate().scaleX(0.75f).scaleY(0.75f).alpha(0f).setDuration(120).withEndAction {
                    if (railVisible) {
                        leftCollapseTab.visibility = View.GONE
                        leftCollapseTab.scaleX = 1f; leftCollapseTab.scaleY = 1f; leftCollapseTab.alpha = 1f
                    }
                }.start()

                rightQuickRail.visibility = View.VISIBLE
                rightQuickRail.translationX = 0f; rightQuickRail.translationY = 0f
                rightQuickRail.scaleX = 0.48f; rightQuickRail.scaleY = 0.16f
                rightQuickRail.alpha = 0.25f; rightQuickRail.contentContainer.alpha = 0f
                rightQuickRail.animate().alpha(1f).setDuration(140).start()
                launchGlassSpring(rightQuickRail, DynamicAnimation.SCALE_X, 1f, stiffness = 360f, dampingRatio = 0.78f)
                launchGlassSpring(rightQuickRail, DynamicAnimation.SCALE_Y, 1f, stiffness = 310f, dampingRatio = 0.80f)
                rightQuickRail.contentContainer.animate().alpha(1f).setStartDelay(85).setDuration(165).start()

                leftShortcutRail.visibility = View.VISIBLE
                leftShortcutRail.translationX = 0f; leftShortcutRail.translationY = 0f
                leftShortcutRail.scaleX = 0.48f; leftShortcutRail.scaleY = 0.18f
                leftShortcutRail.alpha = 0.25f; leftShortcutRail.contentContainer.alpha = 0f
                leftShortcutRail.animate().alpha(1f).setDuration(140).start()
                launchGlassSpring(leftShortcutRail, DynamicAnimation.SCALE_X, 1f, stiffness = 360f, dampingRatio = 0.78f)
                launchGlassSpring(leftShortcutRail, DynamicAnimation.SCALE_Y, 1f, stiffness = 310f, dampingRatio = 0.80f)
                leftShortcutRail.contentContainer.animate().alpha(1f).setStartDelay(85).setDuration(165).start()
            } else {
                rightQuickRail.contentContainer.animate().alpha(0f).setDuration(80).start()
                leftShortcutRail.contentContainer.animate().alpha(0f).setDuration(80).start()

                rightQuickRail.animate()
                    .scaleX(0.45f).scaleY(0.14f).alpha(0.12f)
                    .setDuration(235).setInterpolator(retractEase)
                    .setUpdateListener { rightQuickRail.invalidateGlassOptics() }
                    .withEndAction {
                        if (!railVisible) {
                            rightQuickRail.visibility = View.GONE
                            rightQuickRail.scaleX = 1f; rightQuickRail.scaleY = 1f
                            rightQuickRail.alpha = 1f; rightQuickRail.contentContainer.alpha = 1f
                        }
                    }.start()

                leftShortcutRail.animate()
                    .scaleX(0.45f).scaleY(0.16f).alpha(0.12f)
                    .setDuration(235).setInterpolator(retractEase)
                    .setUpdateListener { leftShortcutRail.invalidateGlassOptics() }
                    .withEndAction {
                        if (!railVisible) {
                            leftShortcutRail.visibility = View.GONE
                            leftShortcutRail.scaleX = 1f; leftShortcutRail.scaleY = 1f
                            leftShortcutRail.alpha = 1f; leftShortcutRail.contentContainer.alpha = 1f
                        }
                    }.start()

                rightCollapseTab.visibility = View.VISIBLE
                rightCollapseTab.scaleX = 0.72f; rightCollapseTab.scaleY = 0.72f; rightCollapseTab.alpha = 0f
                rightCollapseTab.animate().alpha(0.95f).setStartDelay(135).setDuration(140).withStartAction {
                    if (!railVisible) {
                        launchGlassSpring(rightCollapseTab, DynamicAnimation.SCALE_X, 1f, stiffness = 420f, dampingRatio = 0.65f)
                        launchGlassSpring(rightCollapseTab, DynamicAnimation.SCALE_Y, 1f, stiffness = 420f, dampingRatio = 0.65f)
                    }
                }.start()

                leftCollapseTab.visibility = View.VISIBLE
                leftCollapseTab.scaleX = 0.72f; leftCollapseTab.scaleY = 0.72f; leftCollapseTab.alpha = 0f
                leftCollapseTab.animate().alpha(0.92f).setStartDelay(135).setDuration(140).withStartAction {
                    if (!railVisible) {
                        launchGlassSpring(leftCollapseTab, DynamicAnimation.SCALE_X, 1f, stiffness = 420f, dampingRatio = 0.65f)
                        launchGlassSpring(leftCollapseTab, DynamicAnimation.SCALE_Y, 1f, stiffness = 420f, dampingRatio = 0.65f)
                    }
                }.start()
            }
        }

        val lp = operationDrawer.layoutParams as FrameLayout.LayoutParams
        lp.rightMargin = if (show) dp(78) else dp(12)
        operationDrawer.layoutParams = lp
    }

    /**
     * Completely hides BOTH left & right Liquid Glass rails (and edge collapse droplets) while the
     * keyboard/IME is open so zero floating controls ever cover the keyboard or its close button,
     * and smoothly pops them right back up the moment the keyboard dismisses!
     */
    private fun setAllGlassRailsHiddenForKeyboard(hide: Boolean) {
        cancelAutoHideRailTimer()
        cancelActiveRailSprings()
        rightQuickRail.animate().cancel()
        rightQuickRail.contentContainer.animate().cancel()
        leftShortcutRail.animate().cancel()
        leftShortcutRail.contentContainer.animate().cancel()
        rightCollapseTab.animate().cancel()
        leftCollapseTab.animate().cancel()

        if (hide) {
            railsVisibleBeforeKeyboard = railVisible
            rightCollapseTab.visibility = View.GONE
            leftCollapseTab.visibility = View.GONE

            val retractEase = PathInterpolator(0.36f, 0f, 0.14f, 1f)
            if (rightQuickRail.visibility == View.VISIBLE) {
                rightQuickRail.contentContainer.animate().alpha(0f).setDuration(75).start()
                rightQuickRail.animate()
                    .alpha(0f).scaleX(0.84f).scaleY(0.84f)
                    .setDuration(155).setInterpolator(retractEase)
                    .withEndAction {
                        if (keyboardVisible) {
                            rightQuickRail.visibility = View.GONE
                            rightQuickRail.alpha = 1f; rightQuickRail.scaleX = 1f; rightQuickRail.scaleY = 1f
                            rightQuickRail.contentContainer.alpha = 1f
                        }
                    }.start()
            }
            if (leftShortcutRail.visibility == View.VISIBLE) {
                leftShortcutRail.contentContainer.animate().alpha(0f).setDuration(75).start()
                leftShortcutRail.animate()
                    .alpha(0f).scaleX(0.84f).scaleY(0.84f)
                    .setDuration(155).setInterpolator(retractEase)
                    .withEndAction {
                        if (keyboardVisible) {
                            leftShortcutRail.visibility = View.GONE
                            leftShortcutRail.alpha = 1f; leftShortcutRail.scaleX = 1f; leftShortcutRail.scaleY = 1f
                            leftShortcutRail.contentContainer.alpha = 1f
                        }
                    }.start()
            }
        } else {
            if (railsVisibleBeforeKeyboard) {
                // Pop both left & right Liquid Glass rails smoothly back into view!
                animateGlassRails(show = true, force = true)
            } else {
                // Restore discreet edge droplets if rails were already collapsed prior to opening keyboard
                rightQuickRail.visibility = View.GONE
                leftShortcutRail.visibility = View.GONE
                rightCollapseTab.visibility = View.VISIBLE
                rightCollapseTab.alpha = 0f; rightCollapseTab.scaleX = 0.8f; rightCollapseTab.scaleY = 0.8f
                rightCollapseTab.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(uiEase).start()
                if (!isTabletDevice) {
                    leftCollapseTab.visibility = View.VISIBLE
                    leftCollapseTab.alpha = 0f; leftCollapseTab.scaleX = 0.8f; leftCollapseTab.scaleY = 0.8f
                    leftCollapseTab.animate().alpha(0.95f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(uiEase).start()
                }
            }
        }
    }

    private fun setDrawerVisible(show: Boolean) {
        if (drawerVisible == show && operationDrawer.visibility == (if (show) View.VISIBLE else View.GONE)) return
        drawerVisible = show
        if (show) {
            operationDrawer.showMainPage()
            syncDrawerState()

            drawerScrim.animate().cancel()
            drawerScrim.visibility = View.VISIBLE
            drawerScrim.alpha = 0f
            drawerScrim.animate().alpha(1f).setDuration(200).setInterpolator(uiEase).start()

            operationDrawer.animate().cancel()
            operationDrawer.visibility = View.VISIBLE
            operationDrawer.alpha = 0f
            operationDrawer.translationX = dp(44).toFloat()
            operationDrawer.scaleX = 0.96f
            operationDrawer.scaleY = 0.96f
            operationDrawer.animate()
                .translationX(0f)
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(250)
                .setInterpolator(uiEase)
                .start()
        } else {
            drawerScrim.animate().cancel()
            drawerScrim.animate().alpha(0f).setDuration(165).withEndAction {
                if (!drawerVisible) drawerScrim.visibility = View.GONE
            }.start()

            operationDrawer.animate().cancel()
            operationDrawer.animate()
                .translationX(dp(34).toFloat())
                .alpha(0f)
                .scaleX(0.97f)
                .scaleY(0.97f)
                .setDuration(180)
                .setInterpolator(uiEase)
                .withEndAction {
                    if (!drawerVisible) {
                        operationDrawer.visibility = View.GONE
                        operationDrawer.translationX = 0f
                        operationDrawer.alpha = 1f
                        operationDrawer.scaleX = 1f
                        operationDrawer.scaleY = 1f
                    }
                }
                .start()
            scheduleAutoHideRailIfNeeded()
        }
        updatePointerCaptureState()
    }

    private fun setKeyboardVisible(show: Boolean) {
        if (keyboardVisible == show && keyboardPanel.visibility == (if (show) View.VISIBLE else View.GONE)) return
        keyboardVisible = show
        // Keep IME focused while user drags Virtual Mouse in upper screen above keyboard!
        touchLayer.isFocusableInTouchMode = !show
        if (show) {
            setAllGlassRailsHiddenForKeyboard(true)
            keyboardPanel.animate().cancel()
            keyboardPanel.visibility = View.VISIBLE
            keyboardPanel.alpha = 0f
            keyboardPanel.translationY = dp(44).toFloat()
            keyboardPanel.openDefaultImeMode()
            keyboardPanel.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(uiEase)
                .start()
            rootFrame.post { updateKeyboardViewportLift(animate = true, resetManualPan = true) }
        } else {
            keyboardPanel.hideSoftIme()
            keyboardPanel.animate().cancel()
            keyboardPanel.animate()
                .translationY(dp(40).toFloat())
                .alpha(0f)
                .setDuration(165)
                .setInterpolator(uiEase)
                .withEndAction {
                    if (!keyboardVisible) {
                        keyboardPanel.visibility = View.GONE
                        keyboardPanel.translationY = 0f
                        keyboardPanel.alpha = 1f
                    }
                }
                .start()
            updateKeyboardViewportLift(animate = true, resetManualPan = true)
            setAllGlassRailsHiddenForKeyboard(false)
            scheduleAutoHideRailIfNeeded()
        }
        updatePointerCaptureState()
    }

    private fun syncDrawerState() {
        operationDrawer.syncState(
            audio = audioEnabled,
            viewOnly = viewOnlyMode,
            mode = inputMode,
            tpSens = trackpadSensitivity,
            tpAccel = trackpadAcceleration,
            natScroll = naturalScroll,
            vCursorStyle = virtualCursorStyle,
            vCursorSize = virtualCursorSize,
            showMouseBtns = showMouseButtons,
            showHud = showLeftHud,
            autoHideRail = autoHideRail,
            autoHideRailOnZoom = autoHideRailOnZoom,
            railAutoHideSeconds = railAutoHideSeconds,
            hidePcCursorInVirtualMouse = hidePcCursorInVirtualMouse,
            liftScreenForKeyboard = liftScreenForKeyboard,
            keyboardHaptic = keyboardHapticEnabled,
            forceRelay = forceCloudRelaySession,
            curFps = currentFps,
            curBitrateKbps = currentBitrateKbps,
            customBitrateTab = useCustomBitrateTab,
            codecName = currentCodec,
            color444 = color444Enabled,
            hdr = hdrEnabled,
            clipboardSync = clipboardSyncEnabled,
            scale = displayScaleMode,
            curMaxW = currentMaxWidth,
            displayList = displays,
            activeDispId = activeDisplayId,
            caps = hostCapabilities,
            localCaps = clientCapabilities,
            pointerLock = pointerLockEnabled,
            lDz = gamepadController.leftDeadzone,
            rDz = gamepadController.rightDeadzone,
            rStickLook = gamepadController.rightStickMouseLook,
            sAB = gamepadController.swapAB,
            sXY = gamepadController.swapXY,
            remap = gamepadController.customRemap,
            privacyScreen = privacyScreenEnabled,
            muteHostAudio = muteHostAudio,
            matchClientRes = matchClientResolution,
            virtualGamepad = virtualGamepadEnabled,
            vGamepadAlpha = virtualGamepadAlpha,
            externalKbPrefs = externalKbProcessor.prefs,
            streamPriorityMode = streamPriority,
            fpsFloor = fpsPriorityFloor,
            gameMouseModeVal = gameMouseMode,
            gameMouseSensVal = gameMouseSensitivity,
            pcGameRelativeActive = pcReportedRelativeMouse,
            touchKeymapEnabled = touchKeymapEnabled,
            touchKeymapAlphaVal = touchKeymapAlpha,
            activeKeymapId = touchKeymapProfileId,
            allKeymapProfiles = if (::touchKeymapStore.isInitialized) touchKeymapStore.loadProfiles() else emptyList(),
            autoUnlockOn = autoUnlockEnabled,
            hasAutoUnlockPwd = autoUnlockPassword.isNotBlank()
        )
        operationDrawer.updateSessionBanner(currentStatus, hostName, lastStats)
    }

    // ==================== SURFACEVIEW PIXEL-EXACT VIEWPORT TRANSFORM ====================

    private fun currentKeyboardOccludedHeightPx(): Int {
        if (!keyboardVisible) return 0
        val panelH = if (::keyboardPanel.isInitialized && keyboardPanel.height > 0) keyboardPanel.height else dp(44)
        return (currentImeBottomPx + panelH).coerceAtLeast(0)
    }

    private fun activeVisibleViewportHeightPx(): Float {
        val viewH = rootFrame.height.toFloat()
        if (viewH <= 0f) return 0f
        if (!keyboardVisible || !liftScreenForKeyboard) return viewH
        return (viewH - currentKeyboardOccludedHeightPx().toFloat()).coerceIn(dp(110).toFloat(), viewH)
    }

    private fun computeKeyboardShiftBounds(viewH: Float, dispH: Float, visibleTopH: Float): Pair<Float, Float> {
        if (dispH <= visibleTopH) {
            val centerAboveKb = (visibleTopH - viewH) * 0.5f
            return centerAboveKb to centerAboveKb
        }
        val bottomFlushY = visibleTopH - (viewH + dispH) * 0.5f
        val topFlushY = (dispH - viewH) * 0.5f
        return bottomFlushY to topFlushY
    }

    private fun updateKeyboardViewportLift(animate: Boolean, resetManualPan: Boolean = false) {
        if (!::rootFrame.isInitialized) return
        val viewH = rootFrame.height.toFloat()
        if (viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        val fitScale = min(rootFrame.width.toFloat() / videoWidth.toFloat(), viewH / videoHeight.toFloat())
        val baseScale = if (displayScaleMode == DisplayScaleMode.ORIGINAL_1_1) 1.0f else fitScale
        val dispH = videoHeight * (baseScale * zoomScale)

        val targetLift = if (keyboardVisible && liftScreenForKeyboard) {
            val visH = activeVisibleViewportHeightPx()
            val (bottomFlushY, _) = computeKeyboardShiftBounds(viewH, dispH, visH)
            bottomFlushY
        } else {
            0f
        }

        if (!keyboardVisible || !liftScreenForKeyboard || resetManualPan) {
            val combined = keyboardLiftOffsetY + keyboardManualPanY
            keyboardManualPanY = 0f
            keyboardLiftOffsetY = combined
        }

        keyboardLiftAnimator?.cancel()
        if (!animate || abs(targetLift - keyboardLiftOffsetY) < 1f) {
            keyboardLiftOffsetY = targetLift
            applyViewportTransform()
            return
        }

        keyboardLiftAnimator = ValueAnimator.ofFloat(keyboardLiftOffsetY, targetLift).apply {
            duration = if (keyboardVisible) 220L else 175L
            interpolator = uiEase
            addUpdateListener { anim ->
                keyboardLiftOffsetY = anim.animatedValue as Float
                applyViewportTransform()
            }
            start()
        }
    }

    private fun clampVirtualCursorToVisibleViewport() {
        val viewW = rootFrame.width.toFloat()
        val effVisH = activeVisibleViewportHeightPx()
        val dispW = (videoWidth * totalScale).coerceAtLeast(1f)
        val dispH = (videoHeight * totalScale).coerceAtLeast(1f)
        if (viewW <= 0f || effVisH <= 0f) return
        val minNx = ((dp(18) - rectLeft) / dispW).coerceIn(0f, 1f)
        val maxNx = ((viewW - dp(18) - rectLeft) / dispW).coerceIn(minNx, 1f)
        val minNy = ((dp(18) - rectTop) / dispH).coerceIn(0f, 1f)
        val maxNy = ((effVisH - dp(18) - rectTop) / dispH).coerceIn(minNy, 1f)
        vMouseNormX = vMouseNormX.coerceIn(minNx, maxNx)
        vMouseNormY = vMouseNormY.coerceIn(minNy, maxNy)
    }

    private fun applyViewportTransform() {
        val viewW = rootFrame.width.toFloat()
        val viewH = rootFrame.height.toFloat()
        if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        val fitScale = min(viewW / videoWidth.toFloat(), viewH / videoHeight.toFloat())
        val baseW = (videoWidth * fitScale).roundToInt().coerceAtLeast(1)
        val baseH = (videoHeight * fitScale).roundToInt().coerceAtLeast(1)

        // Always keep SurfaceView dimensions within screen bounds (never recreate Surface on 1:1 toggle or pinch!)
        if (baseW != lastBaseSurfaceW || baseH != lastBaseSurfaceH) {
            lastBaseSurfaceW = baseW
            lastBaseSurfaceH = baseH
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            lp.width = baseW
            lp.height = baseH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }

        val baseScale = if (displayScaleMode == DisplayScaleMode.ORIGINAL_1_1) 1.0f else fitScale
        totalScale = baseScale * zoomScale
        val renderScaleRatio = (totalScale / fitScale).coerceAtLeast(0.1f)
        val dispW = videoWidth * totalScale
        val dispH = videoHeight * totalScale

        val maxPanX = ((dispW - viewW) / 2f).coerceAtLeast(0f)
        val maxPanY = ((dispH - viewH) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val effectiveY = if (keyboardVisible && liftScreenForKeyboard) {
            val visH = activeVisibleViewportHeightPx()
            val (minKbY, maxKbY) = computeKeyboardShiftBounds(viewH, dispH, visH)
            val rawY = panY + keyboardLiftOffsetY + keyboardManualPanY
            val clampedY = rawY.coerceIn(minKbY, maxKbY)
            if (keyboardLiftAnimator?.isRunning != true) {
                keyboardManualPanY = clampedY - panY - keyboardLiftOffsetY
            }
            clampedY
        } else {
            panY + keyboardLiftOffsetY
        }

        rectLeft = (viewW - dispW) / 2f + panX
        rectTop = (viewH - dispH) / 2f + effectiveY

        surfaceView.scaleX = renderScaleRatio
        surfaceView.scaleY = renderScaleRatio
        surfaceView.translationX = panX
        surfaceView.translationY = effectiveY

        val imgMatrix = Matrix()
        imgMatrix.setScale(totalScale, totalScale)
        imgMatrix.postTranslate(rectLeft, rectTop)
        jpegImageView.imageMatrix = imgMatrix

        updateVirtualCursorVisual()
        if (::rightQuickRail.isInitialized) {
            rightQuickRail.invalidateGlassOptics()
            leftShortcutRail.invalidateGlassOptics()
            rightCollapseTab.invalidateGlassOptics()
            leftCollapseTab.invalidateGlassOptics()
        }
        notifyOverlayZoomState()
    }

    private fun screenToNormalized(x: Float, y: Float): Pair<Float, Float> {
        val dispW = (videoWidth * totalScale).coerceAtLeast(1f)
        val dispH = (videoHeight * totalScale).coerceAtLeast(1f)
        val nx = ((x - rectLeft) / dispW).coerceIn(0f, 1f)
        val ny = ((y - rectTop) / dispH).coerceIn(0f, 1f)
        return nx to ny
    }

    private fun updateVirtualCursorVisual() {
        if (inputMode != ControlInputMode.VIRTUAL_MOUSE || isEffectiveGameRelativeLookActive()) {
            virtualCursorView.visibility = View.GONE
            return
        }
        virtualCursorView.visibility = View.VISIBLE
        val sx = rectLeft + vMouseNormX * (videoWidth * totalScale)
        val sy = rectTop + vMouseNormY * (videoHeight * totalScale)
        virtualCursorView.updateCursor(sx, sy, isDraggingMouseLeft)
    }

    // ==================== 3-MODE TOUCH + FPS RELATIVE LOOK + BLUETOOTH MOUSE ====================

    /**
     * Calibrated physical dp-to-Windows-mickey base gain:
     * Normalizes away phone screen DPI (2x..3.5x) and keeps 4K calm and controllable
     * (previous 3.90x * raw px was ~5.7x too sensitive on 4K high-DPI phones!).
     * At 0.65x default: 10mm slow finger slide = ~45px surgical precision; 0.15x = ultra-fine aim!
     */
    private fun adaptiveTrackpadBaseGainPerPx(): Float {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val activeDisp = displays.firstOrNull { it.id == activeDisplayId }
        val refW = (activeDisp?.width ?: videoWidth).coerceAtLeast(1280)
        // Mild resolution factor: 1080p -> 1.38 mickeys/dp, 2K -> 1.64 mickeys/dp, 4K -> 1.98 mickeys/dp
        val mickeysPerDp = (1.15f + ((refW - 1280f) / 2560f).coerceIn(0f, 1.2f) * 0.83f)
        return mickeysPerDp / density
    }

    /**
     * Density-independent precision acceleration curve (measured in physical dp/ms, NOT raw px/ms!):
     * - When trackpadAcceleration (精确移动) is ON:
     *   - Micro-aim (< 0.14 dp/ms): calm 0.28x .. 0.52x smoothstep for rock-steady tiny button clicking!
     *   - Normal glide (0.14 .. 0.50 dp/ms): silky 0.52x .. 1.08x natural laptop trackpad curve
     *   - Fast flick (> 0.50 dp/ms): progressive power ramp up to 2.45x to cross 4K in one effortless swipe!
     * - When OFF: strict 1.0x linear scaling by trackpadSensitivity.
     */
    private fun computePointerGain(dx: Float, dy: Float, dtMs: Long): Float {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val dt = dtMs.coerceIn(4L, 80L).toFloat()
        val speedDpPerMs = hypot(dx, dy) / density / dt
        smoothedSpeedPxPerMs = smoothedSpeedPxPerMs * 0.45f + speedDpPerMs * 0.55f
        val v = smoothedSpeedPxPerMs
        val accel = if (!trackpadAcceleration) {
            1.0f
        } else {
            when {
                v < 0.14f -> {
                    val t = (v / 0.14f).coerceIn(0f, 1f)
                    val s = t * t * (3f - 2f * t) // Hermite smoothstep
                    0.28f + s * 0.24f
                }
                v < 0.50f -> {
                    val t = ((v - 0.14f) / 0.36f).coerceIn(0f, 1f)
                    0.52f + (t * t * 0.35f + t * 0.65f) * 0.56f
                }
                else -> {
                    val extra = ((v - 0.50f) / 1.10f).coerceAtLeast(0f)
                    (1.08f + Math.pow(extra.toDouble(), 1.28).toFloat() * 1.25f).coerceAtMost(2.45f)
                }
            }
        }
        return trackpadSensitivity * accel
    }

    /**
     * NetEase UU Remote style Virtual Mouse edge-follow viewport panning:
     * - When zoomed in (e.g. 200%), pushing the virtual cursor toward any visible screen edge smoothly pans the desktop.
     * - When the keyboard is open & screen is lifted, moving Virtual Mouse upward/downward in the visible upper viewport
     *   smoothly pans the entire PC desktop down/up so you can see and click ANY region while typing!
     */
    private fun panViewportToFollowVirtualCursor(moveDy: Float = 0f) {
        val viewW = rootFrame.width.toFloat()
        val viewH = rootFrame.height.toFloat()
        val effVisH = activeVisibleViewportHeightPx()
        val dispW = (videoWidth * totalScale).coerceAtLeast(1f)
        val dispH = (videoHeight * totalScale).coerceAtLeast(1f)
        if (viewW <= 0f || viewH <= 0f || effVisH <= 0f) return

        val kbLifted = keyboardVisible && liftScreenForKeyboard
        val canPanX = dispW > viewW + 2f
        val canPanY = dispH > effVisH + 2f
        if (!canPanX && !canPanY) return

        val sx = rectLeft + vMouseNormX * dispW
        val sy = rectTop + vMouseNormY * dispH
        val edgeMarginX = dp(22).toFloat()
        val edgeMarginY = if (kbLifted) dp(30).toFloat() else dp(22).toFloat()
        var changed = false

        if (canPanX) {
            if (sx < edgeMarginX) {
                panX += (edgeMarginX - sx)
                changed = true
            } else if (sx > viewW - edgeMarginX) {
                panX -= (sx - (viewW - edgeMarginX))
                changed = true
            }
        }
        if (canPanY) {
            if (sy < edgeMarginY && (!kbLifted || moveDy <= 0f)) {
                val need = edgeMarginY - sy
                val step = if (kbLifted && need > dp(42)) {
                    maxOf(abs(moveDy) * 1.45f, dp(12).toFloat()).coerceAtMost(need)
                } else need
                if (kbLifted) keyboardManualPanY += step else panY += step
                changed = true
            } else if (sy > effVisH - edgeMarginY && (!kbLifted || moveDy >= 0f)) {
                val need = sy - (effVisH - edgeMarginY)
                val step = if (kbLifted && need > dp(42)) {
                    maxOf(abs(moveDy) * 1.45f, dp(12).toFloat()).coerceAtMost(need)
                } else need
                if (kbLifted) keyboardManualPanY -= step else panY -= step
                changed = true
            }
        }
        if (changed) {
            applyViewportTransform()
        }
    }

    private fun handleCapturedPointerEvent(ev: MotionEvent): Boolean {
        if (viewOnlyMode) return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                val dx = (ev.x * 1.35f).toInt().coerceIn(-500, 500).toShort()
                val dy = (ev.y * 1.35f).toInt().coerceIn(-500, 500).toShort()
                if (dx.toInt() != 0 || dy.toInt() != 0) {
                    session?.sendMouse(MouseAction.MOVE_RELATIVE, relDx = dx, relDy = dy)
                }
            }
            MotionEvent.ACTION_SCROLL -> {
                val vScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (vScroll != 0f) session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = (vScroll * 120f).toInt().toShort())
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_DOWN -> {
                val btns = ev.buttonState
                val changed = btns and lastBtMouseButtons.inv()
                lastBtMouseButtons = btns
                val b = when {
                    (changed and MotionEvent.BUTTON_SECONDARY) != 0 -> MouseButton.RIGHT
                    (changed and MotionEvent.BUTTON_TERTIARY) != 0 -> MouseButton.MIDDLE
                    else -> MouseButton.LEFT
                }
                session?.sendMouse(MouseAction.BUTTON_DOWN, b)
            }
            MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP -> {
                val btns = ev.buttonState
                val released = lastBtMouseButtons and btns.inv()
                lastBtMouseButtons = btns
                val b = when {
                    (released and MotionEvent.BUTTON_SECONDARY) != 0 -> MouseButton.RIGHT
                    (released and MotionEvent.BUTTON_TERTIARY) != 0 -> MouseButton.MIDDLE
                    else -> MouseButton.LEFT
                }
                session?.sendMouse(MouseAction.BUTTON_UP, b)
            }
        }
        return true
    }

    private fun handleDesktopTouch(ev: MotionEvent): Boolean {
        if (ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            return handleBluetoothMouseMotion(ev)
        }

        val action = ev.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                cancelScrollMomentum()
                activePointerCount = 1
                maxPointersInGesture = 1
                downX = ev.x; downY = ev.y
                lastX = ev.x; lastY = ev.y
                lastMoveTimeMs = ev.eventTime
                smoothedSpeedPxPerMs = 0f
                trackpadRemX = 0f; trackpadRemY = 0f
                hasMovedSignificantly = false
                isDraggingMouseLeft = false
                twoFingerMode = TwoFingerIntent.UNDECIDED
                twoFingerClassifier.reset()
                threeFingerHandled = false
                cancelLongPress()

                if (!viewOnlyMode && !isEffectiveGameRelativeLookActive()) {
                    val runnable = Runnable {
                        if (!hasMovedSignificantly && activePointerCount == 1 && maxPointersInGesture == 1) {
                            vibrateTiny()
                            when (inputMode) {
                                ControlInputMode.TRACKPAD -> {
                                    isDraggingMouseLeft = true
                                    session?.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT)
                                }
                                ControlInputMode.VIRTUAL_MOUSE -> {
                                    isDraggingMouseLeft = true
                                    session?.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, normX = vMouseNormX, normY = vMouseNormY)
                                    updateVirtualCursorVisual()
                                }
                                ControlInputMode.DIRECT_TOUCH -> {
                                    val (nx, ny) = screenToNormalized(downX, downY)
                                    session?.sendMouse(MouseAction.CLICK_ABSOLUTE, MouseButton.RIGHT, normX = nx, normY = ny)
                                    hasMovedSignificantly = true
                                }
                            }
                        }
                    }
                    longPressRunnable = runnable
                    mainHandler.postDelayed(runnable, 350)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPress()
                if (isDraggingMouseLeft) {
                    sendMouseAtActivePointer(MouseAction.BUTTON_UP, MouseButton.LEFT)
                    isDraggingMouseLeft = false
                    updateVirtualCursorVisual()
                }
                activePointerCount = ev.pointerCount
                if (ev.pointerCount > maxPointersInGesture) maxPointersInGesture = ev.pointerCount
                if (ev.pointerCount == 2) {
                    cancelScrollMomentum()
                    twoFingerStartTime = System.currentTimeMillis()
                    lastScrollEventTimeMs = ev.eventTime
                    twoFingerMode = TwoFingerIntent.UNDECIDED
                    twoFingerClassifier.begin(
                        id0 = ev.getPointerId(0), x0 = ev.getX(0), y0 = ev.getY(0),
                        id1 = ev.getPointerId(1), x1 = ev.getX(1), y1 = ev.getY(1),
                        screenDensity = resources.displayMetrics.density
                    )
                    scrollAccumX = 0f
                    scrollAccumY = 0f
                    smoothedScrollSpeedDpPerMs = 0f
                    scrollVelDpPerMsX = 0f
                    scrollVelDpPerMsY = 0f
                    prevPinchDist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                    twoFingerStartDist = prevPinchDist
                    prevMidX = (ev.getX(0) + ev.getX(1)) / 2f
                    prevMidY = (ev.getY(0) + ev.getY(1)) / 2f
                    twoFingerStartMidX = prevMidX
                    twoFingerStartMidY = prevMidY
                } else if (ev.pointerCount == 3) {
                    threeFingerStartTime = System.currentTimeMillis()
                    threeFingerHandled = false
                    threeFingerStartMidX = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
                    threeFingerStartMidY = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount == 3) {
                    if (!threeFingerHandled && !viewOnlyMode) {
                        val midX = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
                        val midY = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
                        val dx3 = midX - threeFingerStartMidX
                        val dy3 = midY - threeFingerStartMidY
                        val threshY = dp(42).toFloat()
                        val threshX = dp(46).toFloat()
                        if (abs(dy3) > threshY && abs(dy3) > abs(dx3) * 1.2f) {
                            threeFingerHandled = true
                            vibrateTiny()
                            if (dy3 < 0) {
                                session?.sendShortcut("TASK_VIEW")
                                Toast.makeText(this, "三指上滑 · 展示所有窗口", Toast.LENGTH_SHORT).show()
                            } else {
                                session?.sendShortcut("SHOW_DESKTOP")
                                Toast.makeText(this, "三指下滑 · 显示桌面", Toast.LENGTH_SHORT).show()
                            }
                        } else if (abs(dx3) > threshX && abs(dx3) > abs(dy3) * 1.2f) {
                            threeFingerHandled = true
                            vibrateTiny()
                            session?.sendShortcut("ALT_TAB")
                            Toast.makeText(this, "三指横滑 · 切换窗口", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else if (ev.pointerCount == 2 && maxPointersInGesture == 2) {
                    // Track both fingers by stable Android pointerId (never breaks if OS reorders pointer indices!)
                    val (pid0, pid1) = twoFingerClassifier.getPointerIds()
                    val idx0 = if (pid0 >= 0) ev.findPointerIndex(pid0) else 0
                    val idx1 = if (pid1 >= 0) ev.findPointerIndex(pid1) else 1
                    val p0x = ev.getX(if (idx0 in 0 until ev.pointerCount) idx0 else 0)
                    val p0y = ev.getY(if (idx0 in 0 until ev.pointerCount) idx0 else 0)
                    val p1x = ev.getX(if (idx1 in 0 until ev.pointerCount) idx1 else 1)
                    val p1y = ev.getY(if (idx1 in 0 until ev.pointerCount) idx1 else 1)

                    val dist = hypot(p0x - p1x, p0y - p1y)
                    val midX = (p0x + p1x) * 0.5f
                    val midY = (p0y + p1y) * 0.5f

                    val totalMidXDelta = abs(midX - twoFingerStartMidX)
                    val totalMidYDelta = abs(midY - twoFingerStartMidY)
                    val dMidX = midX - prevMidX
                    val dMidY = midY - prevMidY

                    var firstScrollCarryX = 0f
                    var firstScrollCarryY = 0f
                    if (twoFingerMode == TwoFingerIntent.UNDECIDED) {
                        val decided = twoFingerClassifier.update(p0x, p0y, p1x, p1y, viewOnlyMode)
                        if (decided != TwoFingerIntent.UNDECIDED) {
                            twoFingerMode = decided
                            if (decided == TwoFingerIntent.PINCH_ZOOM) {
                                // Tactile confirmation + anchor zoom monotonically (blending startDist & lockDist so
                                // zoom responds smoothly the instant it vibrates, with ZERO 120Hz snap-back trap!).
                                vibrateTiny()
                                pinchAnchorZoom = zoomScale
                                pinchAnchorDist = (twoFingerStartDist * 0.55f + dist * 0.45f).coerceAtLeast(16f)
                                prevPinchDist = dist
                                prevMidX = midX
                                prevMidY = midY
                                showZoomPill(zoomScale)
                            } else if (decided == TwoFingerIntent.SCROLL) {
                                // Carry over initial 5.5dp parallel displacement smoothly so micro-scroll feels instant!
                                firstScrollCarryX = (midX - twoFingerStartMidX) - dMidX
                                firstScrollCarryY = (midY - twoFingerStartMidY) - dMidY
                                lastScrollEventTimeMs = ev.eventTime
                                when (inputMode) {
                                    ControlInputMode.VIRTUAL_MOUSE ->
                                        session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = vMouseNormX, normY = vMouseNormY)
                                    ControlInputMode.DIRECT_TOUCH -> {
                                        val (nx, ny) = screenToNormalized(twoFingerStartMidX, twoFingerStartMidY)
                                        session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = nx, normY = ny)
                                    }
                                    ControlInputMode.TRACKPAD -> {}
                                }
                            }
                        }
                    }

                    when (twoFingerMode) {
                        TwoFingerIntent.PINCH_ZOOM -> {
                            if (pinchAnchorDist > 12f) {
                                val prevZoom = zoomScale
                                val newZoom = TwoFingerGestureClassifier.computeAnchoredZoom(
                                    anchorZoom = pinchAnchorZoom,
                                    anchorDistPx = pinchAnchorDist,
                                    currentDistPx = dist,
                                    minZoom = 1.0f,
                                    maxZoom = 5.0f
                                )
                                zoomScale = newZoom
                                // NEVER snap <= 1.03x back to 1.0x mid-gesture! That caused 120Hz/240Hz touch frames
                                // (< 3% per frame) to lock at 1.0x right after vibrating! Snap only on finger lift.
                                if (zoomScale <= 1.001f && displayScaleMode == DisplayScaleMode.FIT_SCREEN) {
                                    zoomScale = 1.0f; panX = 0f; panY = 0f
                                } else {
                                    // Focal-point anchored zoom: pins the exact desktop pixel under the midpoint of your fingers!
                                    val ratio = if (prevZoom > 0.01f) zoomScale / prevZoom else 1f
                                    val focusOffsetX = midX - rootFrame.width * 0.5f
                                    val focusOffsetY = midY - rootFrame.height * 0.5f
                                    panX = focusOffsetX + (panX - focusOffsetX) * ratio + dMidX
                                    panY = focusOffsetY + (panY - focusOffsetY) * ratio + dMidY
                                }
                                applyViewportTransform()
                                showZoomPill(zoomScale)
                                // Keep Virtual Mouse smoothly inside visible zoomed viewport so next move never jumps!
                                if (inputMode == ControlInputMode.VIRTUAL_MOUSE && !isEffectiveGameRelativeLookActive()) {
                                    clampVirtualCursorToVisibleViewport()
                                    updateVirtualCursorVisual()
                                }
                            }
                        }
                        TwoFingerIntent.PAN -> {
                            panX += dMidX
                            panY += dMidY
                            applyViewportTransform()
                        }
                        TwoFingerIntent.SCROLL -> {
                            if (!viewOnlyMode) {
                                val density = resources.displayMetrics.density.coerceAtLeast(1f)
                                val dtMs = (ev.eventTime - lastScrollEventTimeMs).coerceIn(4L, 50L).toFloat()
                                lastScrollEventTimeMs = ev.eventTime

                                val movePxX = dMidX + firstScrollCarryX
                                val movePxY = dMidY + firstScrollCarryY
                                val dxDp = movePxX / density
                                val dyDp = movePxY / density

                                // Instantaneous & smoothed physical scroll velocity (dp/ms) for velocity-responsive gain + inertia!
                                val instVx = dxDp / dtMs
                                val instVy = dyDp / dtMs
                                scrollVelDpPerMsX = scrollVelDpPerMsX * 0.45f + instVx * 0.55f
                                scrollVelDpPerMsY = scrollVelDpPerMsY * 0.45f + instVy * 0.55f
                                val speedDpPerMs = hypot(dxDp, dyDp) / dtMs
                                smoothedScrollSpeedDpPerMs = smoothedScrollSpeedDpPerMs * 0.45f + speedDpPerMs * 0.55f

                                // Precision Touchpad Stepless Gain (wheel units per dp)
                                val v = smoothedScrollSpeedDpPerMs
                                val wheelGainPerDp = when {
                                    v < 0.15f -> 4.2f + (v / 0.15f) * 2.0f
                                    v < 0.65f -> 6.2f + ((v - 0.15f) / 0.50f) * 5.8f
                                    else -> (12.0f + ((v - 0.65f) / 1.0f) * 10.0f).coerceAtMost(22.0f)
                                }

                                // Soft hand-tremor filter: suppresses tiny sideways jitter during pure vertical scroll
                                val minorLockPx = dp(9).toFloat()
                                val allowY = !(abs(dyDp) < abs(dxDp) * 0.18f && totalMidYDelta < minorLockPx)
                                val allowX = !(abs(dxDp) < abs(dyDp) * 0.18f && totalMidXDelta < minorLockPx)

                                val vSign = if (naturalScroll) 1f else -1f
                                val hSign = if (naturalScroll) -1f else 1f

                                if (allowY && dyDp != 0f) {
                                    scrollAccumY += dyDp * wheelGainPerDp * vSign
                                    val emitY = scrollAccumY.toInt().coerceIn(-480, 480)
                                    if (emitY != 0) {
                                        session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = emitY.toShort())
                                        scrollAccumY -= emitY
                                    }
                                }
                                if (allowX && dxDp != 0f) {
                                    scrollAccumX += dxDp * wheelGainPerDp * hSign
                                    val emitX = scrollAccumX.toInt().coerceIn(-480, 480)
                                    if (emitX != 0) {
                                        session?.sendMouse(MouseAction.WHEEL_HORIZONTAL, wheelDelta = emitX.toShort())
                                        scrollAccumX -= emitX
                                    }
                                }
                            }
                        }
                        TwoFingerIntent.UNDECIDED -> {}
                    }

                    prevPinchDist = dist
                    prevMidX = midX
                    prevMidY = midY
                } else if (ev.pointerCount == 1 && activePointerCount == 1 && maxPointersInGesture == 1) {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    val dtMs = ev.eventTime - lastMoveTimeMs
                    if (!hasMovedSignificantly && hypot(ev.x - downX, ev.y - downY) > dp(6)) {
                        hasMovedSignificantly = true
                        cancelLongPress()
                        if (!viewOnlyMode && !isEffectiveGameRelativeLookActive() && inputMode == ControlInputMode.DIRECT_TOUCH) {
                            val (nx, ny) = screenToNormalized(downX, downY)
                            session?.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, normX = nx, normY = ny)
                            isDraggingMouseLeft = true
                        }
                    }

                    if (viewOnlyMode) {
                        if (hasMovedSignificantly && (zoomScale > 1.04f || displayScaleMode == DisplayScaleMode.ORIGINAL_1_1)) {
                            panX += dx; panY += dy
                            applyViewportTransform()
                        }
                    } else if (isEffectiveGameRelativeLookActive()) {
                        // Crisp DPI-normalized linear 360° camera look for 3D games & FPS pointer lock!
                        val density = resources.displayMetrics.density.coerceAtLeast(1f)
                        val gain = (2.6f / density) * gameMouseSensitivity
                        trackpadRemX += dx * gain
                        trackpadRemY += dy * gain
                        val rdx = trackpadRemX.toInt().coerceIn(-500, 500)
                        val rdy = trackpadRemY.toInt().coerceIn(-500, 500)
                        trackpadRemX -= rdx; trackpadRemY -= rdy
                        if (rdx != 0 || rdy != 0) {
                            session?.sendMouse(MouseAction.MOVE_RELATIVE, relDx = rdx.toShort(), relDy = rdy.toShort())
                        }
                    } else if (hasMovedSignificantly || isDraggingMouseLeft) {
                        when (inputMode) {
                            ControlInputMode.TRACKPAD -> {
                                val gain = adaptiveTrackpadBaseGainPerPx() * computePointerGain(dx, dy, dtMs)
                                trackpadRemX += dx * gain
                                trackpadRemY += dy * gain
                                val rdx = trackpadRemX.toInt().coerceIn(-500, 500)
                                val rdy = trackpadRemY.toInt().coerceIn(-500, 500)
                                trackpadRemX -= rdx
                                trackpadRemY -= rdy
                                if (rdx != 0 || rdy != 0) {
                                    session?.sendMouse(MouseAction.MOVE_RELATIVE, relDx = rdx.toShort(), relDy = rdy.toShort())
                                }
                            }
                            ControlInputMode.VIRTUAL_MOUSE -> {
                                val dispW = (videoWidth * totalScale).coerceAtLeast(1f)
                                val dispH = (videoHeight * totalScale).coerceAtLeast(1f)
                                val gain = 0.92f * computePointerGain(dx, dy, dtMs)
                                vMouseNormX = (vMouseNormX + dx * gain / dispW).coerceIn(0f, 1f)
                                vMouseNormY = (vMouseNormY + dy * gain / dispH).coerceIn(0f, 1f)
                                panViewportToFollowVirtualCursor(dy)
                                session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = vMouseNormX, normY = vMouseNormY)
                                updateVirtualCursorVisual()
                            }
                            ControlInputMode.DIRECT_TOUCH -> {
                                val (nx, ny) = screenToNormalized(ev.x, ev.y)
                                session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = nx, normY = ny)
                            }
                        }
                    }
                    lastX = ev.x
                    lastY = ev.y
                    lastMoveTimeMs = ev.eventTime
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (ev.pointerCount == 3 && !threeFingerHandled &&
                    (System.currentTimeMillis() - threeFingerStartTime) < 280
                ) {
                    threeFingerHandled = true
                    vibrateTiny()
                    setKeyboardVisible(!keyboardVisible)
                } else if (ev.pointerCount == 2 && maxPointersInGesture == 2 &&
                    twoFingerMode == TwoFingerIntent.PINCH_ZOOM
                ) {
                    // Clean release-time magnetic snap to 1.0x only when user lifts fingers near 100%
                    if (zoomScale < 1.045f && displayScaleMode == DisplayScaleMode.FIT_SCREEN) {
                        zoomScale = 1.0f; panX = 0f; panY = 0f
                        applyViewportTransform()
                        showZoomPill(1.0f)
                    }
                } else if (!viewOnlyMode && ev.pointerCount == 2 && maxPointersInGesture == 2 &&
                    twoFingerMode == TwoFingerIntent.SCROLL
                ) {
                    // Launch silky Precision Touchpad inertial momentum glide after a fast 2-finger flick!
                    startScrollMomentumIfFast()
                } else if (!viewOnlyMode && ev.pointerCount == 2 && maxPointersInGesture == 2 &&
                    twoFingerMode == TwoFingerIntent.UNDECIDED &&
                    (System.currentTimeMillis() - twoFingerStartTime) < 280
                ) {
                    if (inputMode == ControlInputMode.DIRECT_TOUCH && !isEffectiveGameRelativeLookActive()) {
                        val (nx, ny) = screenToNormalized(twoFingerStartMidX, twoFingerStartMidY)
                        session?.sendMouse(MouseAction.CLICK_ABSOLUTE, MouseButton.RIGHT, normX = nx, normY = ny)
                    } else {
                        sendMouseAtActivePointer(MouseAction.CLICK_CURRENT, MouseButton.RIGHT)
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                if (isDraggingMouseLeft) {
                    sendMouseAtActivePointer(MouseAction.BUTTON_UP, MouseButton.LEFT)
                    isDraggingMouseLeft = false
                    updateVirtualCursorVisual()
                } else if (!viewOnlyMode && activePointerCount == 1 && maxPointersInGesture == 1 && !hasMovedSignificantly && action == MotionEvent.ACTION_UP) {
                    val now = System.currentTimeMillis()
                    val isQuickDoubleTap = (now - lastTapUpTime) < 260 && hypot(ev.x - lastTapUpX, ev.y - lastTapUpY) < dp(32)
                    if (isEffectiveGameRelativeLookActive() || inputMode == ControlInputMode.TRACKPAD || inputMode == ControlInputMode.VIRTUAL_MOUSE) {
                        if (isQuickDoubleTap) {
                            sendMouseAtActivePointer(MouseAction.DOUBLE_CLICK_CURRENT, MouseButton.LEFT)
                            lastTapUpTime = 0L
                        } else {
                            sendMouseAtActivePointer(MouseAction.CLICK_CURRENT, MouseButton.LEFT)
                            lastTapUpTime = now
                            lastTapUpX = ev.x
                            lastTapUpY = ev.y
                        }
                    } else {
                        val (nx, ny) = screenToNormalized(ev.x, ev.y)
                        if (isQuickDoubleTap) {
                            session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = nx, normY = ny)
                            session?.sendMouse(MouseAction.DOUBLE_CLICK_CURRENT, MouseButton.LEFT)
                            lastTapUpTime = 0L
                        } else {
                            session?.sendMouse(MouseAction.CLICK_ABSOLUTE, MouseButton.LEFT, normX = nx, normY = ny)
                            lastTapUpTime = now
                            lastTapUpX = ev.x
                            lastTapUpY = ev.y
                        }
                    }
                }
                activePointerCount = 0
                maxPointersInGesture = 0
            }
        }
        return true
    }

    // ==================== PHYSICAL GAMEPAD, BLUETOOTH KEYBOARD & MOUSE ====================

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (!viewOnlyMode && gamepadController.onGenericMotionEvent(ev)) {
            return true
        }
        if ((ev.source and InputDevice.SOURCE_CLASS_POINTER) != 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            if (handleBluetoothMouseMotion(ev)) return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun handleBluetoothMouseMotion(ev: MotionEvent): Boolean {
        if (viewOnlyMode) return true
        val (nx, ny) = screenToNormalized(ev.x, ev.y)
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                session?.sendMouse(MouseAction.MOVE_ABSOLUTE, normX = nx, normY = ny)
            }
            MotionEvent.ACTION_SCROLL -> {
                val vScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val hScroll = ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (vScroll != 0f) session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = (vScroll * 120f).toInt().toShort())
                if (hScroll != 0f) session?.sendMouse(MouseAction.WHEEL_HORIZONTAL, wheelDelta = (hScroll * 120f).toInt().toShort())
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_DOWN -> {
                val btns = ev.buttonState
                val changed = btns and lastBtMouseButtons.inv()
                lastBtMouseButtons = btns
                val b = when {
                    (changed and MotionEvent.BUTTON_SECONDARY) != 0 -> MouseButton.RIGHT
                    (changed and MotionEvent.BUTTON_TERTIARY) != 0 -> MouseButton.MIDDLE
                    else -> MouseButton.LEFT
                }
                session?.sendMouse(MouseAction.BUTTON_DOWN, b, normX = nx, normY = ny)
            }
            MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP -> {
                val btns = ev.buttonState
                val released = lastBtMouseButtons and btns.inv()
                lastBtMouseButtons = btns
                val b = when {
                    (released and MotionEvent.BUTTON_SECONDARY) != 0 -> MouseButton.RIGHT
                    (released and MotionEvent.BUTTON_TERTIARY) != 0 -> MouseButton.MIDDLE
                    else -> MouseButton.LEFT
                }
                session?.sendMouse(MouseAction.BUTTON_UP, b, normX = nx, normY = ny)
            }
        }
        return true
    }

    private fun handleAccessibilityKeyEvent(event: KeyEvent): Boolean {
        if (viewOnlyMode || drawerVisible || keyboardVisible || customShortcutDialogShowing || loadingOverlay.visibility == View.VISIBLE) {
            return false
        }
        val cmd = externalKbProcessor.processKey(
            action = event.action,
            keyCode = event.keyCode,
            metaState = event.metaState,
            fromAccessibility = true
        )
        if (cmd.consume && cmd.vk != 0) {
            session?.sendKey(cmd.action, 0, cmd.vk)
            return true
        }
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!viewOnlyMode && !drawerVisible && !keyboardVisible && gamepadController.onKeyEvent(event)) {
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_BACK && !GamepadController.isGamepadSource(event.source)) {
            if (event.action == KeyEvent.ACTION_UP) {
                when {
                    ::touchKeymapOverlay.isInitialized && touchKeymapOverlay.editMode -> setTouchKeymapEditMode(false)
                    drawerVisible -> setDrawerVisible(false)
                    keyboardVisible -> setKeyboardVisible(false)
                    pointerLockEnabled -> {
                        onTogglePointerLock(false)
                        Toast.makeText(this, "已退出指针锁定模式", Toast.LENGTH_SHORT).show()
                    }
                    else -> confirmExitDialog()
                }
            }
            return true
        }

        val isHardwareKb = ExternalKeyboardProcessor.isPhysicalHardwareKeyboardEvent(event)
        if (isHardwareKb && !viewOnlyMode && !keyboardVisible) {
            val cmd = externalKbProcessor.processKey(
                action = event.action,
                keyCode = event.keyCode,
                metaState = event.metaState,
                fromAccessibility = false
            )
            if (cmd.consume && cmd.vk != 0) {
                session?.sendKey(cmd.action, 0, cmd.vk)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun confirmExitDialog() {
        ModernFlatDialog.showConfirm(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "退出远程控制",
            message = "确定要断开与 $hostName 的连接并返回设备列表吗？",
            icon = FlatIcon.EXIT_REMOTE,
            positiveLabel = "断开退出",
            negativeLabel = "继续使用",
            danger = true
        ) {
            persistCurrentHostProfile()
            session?.disconnect()
            finish()
        }
    }

    // ==================== DRAWER CALLBACKS (AUTO-SAVED PER PC!) ====================

    override fun onExitRemote() {
        persistCurrentHostProfile()
        session?.disconnect()
        finish()
    }

    override fun onToggleOrientation() {
        isLandscape = !isLandscape
        requestedOrientation = if (isLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    override fun onToggleAudio(enabled: Boolean) {
        audioEnabled = enabled
        audioPlayer.muted = !enabled
        session?.updateStreamConfig(audioEnabled = enabled)
        persistCurrentHostProfile()
    }

    override fun onToggleViewOnly(viewOnly: Boolean) {
        if (hostForcedViewOnly && !viewOnly) {
            Toast.makeText(this, "电脑端本次临时协助仅授权了观看权限", Toast.LENGTH_SHORT).show()
            syncDrawerState()
            return
        }
        viewOnlyMode = viewOnly
        Toast.makeText(this, if (viewOnly) "已进入仅观看模式" else "已恢复远程操控", Toast.LENGTH_SHORT).show()
    }

    override fun onSelectInputMode(mode: ControlInputMode) {
        inputMode = mode
        updateVirtualCursorVisual()
        // Hide duplicate baked-in PC cursor when phone renders its own 0ms Virtual Mouse cursor!
        session?.updateStreamConfig(hideRemoteCursor = shouldHideRemoteCursorNow())
        persistCurrentHostProfile()
        val tip = when (mode) {
            ControlInputMode.DIRECT_TOUCH -> "屏幕触控：点哪按哪，长按/双指点右键，三指轻点弹键盘"
            ControlInputMode.TRACKPAD -> "相对触控板：支持灵敏度与精确移动，双指滚轮，三指快捷手势"
            ControlInputMode.VIRTUAL_MOUSE -> "虚拟鼠标：${virtualCursorStyle.label}，放大后移到边缘自动推屏跟随"
        }
        Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
    }

    override fun onUpdateTrackpadSettings(sensitivity: Float, precisionAcceleration: Boolean, naturalScrollDir: Boolean) {
        trackpadSensitivity = sensitivity.coerceIn(0.10f, 2.00f)
        trackpadAcceleration = precisionAcceleration
        naturalScroll = naturalScrollDir
        persistCurrentHostProfile()
    }

    override fun onUpdateVirtualCursor(style: VirtualCursorStyle, sizeScale: Float) {
        virtualCursorStyle = style
        virtualCursorSize = sizeScale.coerceIn(0.6f, 2.2f)
        virtualCursorView.setStyleAndSize(virtualCursorStyle, virtualCursorSize)
        updateVirtualCursorVisual()
        if (style == VirtualCursorStyle.FOLLOW_PC && shouldHideRemoteCursorNow()) {
            // Ask PC host to re-push its current custom/animated cursor PNG immediately
            session?.updateStreamConfig(hideRemoteCursor = true)
        }
        persistCurrentHostProfile()
    }

    override fun onToggleMouseButtons(show: Boolean) {
        showMouseButtons = show
        mouseButtonPad.visibility = if (show) View.VISIBLE else View.GONE
        persistCurrentHostProfile()
    }

    override fun onToggleHud(show: Boolean) {
        showLeftHud = show
        txtLeftHud.visibility = if (show) View.VISIBLE else View.GONE
        persistCurrentHostProfile()
    }

    override fun onToggleAutoHideRail(enabled: Boolean) {
        autoHideRail = enabled
        autoHideRailExplicitlySet = true
        syncOverlayPolicyConfig()
        persistCurrentHostProfile()
        if (!enabled) cancelAutoHideRailTimer()
        scheduleAutoHideRailIfNeeded()
    }

    override fun onToggleAutoHideRailOnZoom(enabled: Boolean) {
        autoHideRailOnZoom = enabled
        syncOverlayPolicyConfig()
        persistCurrentHostProfile()
        if (!enabled && !autoHideRail) cancelAutoHideRailTimer()
        notifyOverlayZoomState()
    }

    override fun onSelectRailAutoHideSeconds(seconds: Int) {
        railAutoHideSeconds = seconds.coerceIn(2, 15)
        syncOverlayPolicyConfig()
        persistCurrentHostProfile()
        scheduleAutoHideRailIfNeeded()
        Toast.makeText(this, "悬浮栏自动收起倒计时已设为 ${railAutoHideSeconds} 秒", Toast.LENGTH_SHORT).show()
    }

    override fun onToggleHidePcCursorInVirtualMouse(enabled: Boolean) {
        hidePcCursorInVirtualMouse = enabled
        session?.updateStreamConfig(hideRemoteCursor = shouldHideRemoteCursorNow())
        persistCurrentHostProfile()
        Toast.makeText(
            this,
            if (enabled) "虚拟鼠标模式下将自动隐藏电脑原指针" else "已关闭电脑原指针隐藏",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onToggleLiftScreenForKeyboard(enabled: Boolean) {
        liftScreenForKeyboard = enabled
        if (keyboardVisible) {
            updateKeyboardViewportLift(animate = true, resetManualPan = true)
        }
        persistCurrentHostProfile()
        Toast.makeText(
            this,
            if (enabled) "弹键盘时自动顶起画面（支持上半屏虚鼠推屏）" else "已关闭弹键盘自动顶起画面",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onToggleKeyboardHaptic(enabled: Boolean) {
        keyboardHapticEnabled = enabled
        keyboardPanel.setHapticEnabled(enabled)
        persistCurrentHostProfile()
    }

    override fun onToggleForceRelay(enabled: Boolean) {
        forceCloudRelaySession = enabled
        setDrawerVisible(false)
        loadingOverlay.visibility = View.VISIBLE
        txtLoadingTitle.text = "切换连接通道"
        txtLoadingSub.text = if (enabled) "正在切换至安全中转连接..." else "正在切回自动优选连接..."
        session?.disconnect()
        StreamPerfLogger.startNewSession(
            context = applicationContext,
            hostLabel = "$hostName ($hostIp:$hostPort id=$deviceId)",
            requestedSummary = "maxW=$currentMaxWidth fps=$currentFps br=${currentBitrateKbps}k codec=$currentCodec " +
                "prio=$streamPriority floor=$fpsPriorityFloor 444=$color444Enabled hdr=$hdrEnabled audio=$audioEnabled " +
                "forceRelay=$forceCloudRelaySession useRendezvous=$useRelayRendezvous",
            displaySummary = buildDisplayModesSummary()
        )
        startSession()
    }

    override fun onSelectScaleMode(mode: DisplayScaleMode) {
        displayScaleMode = mode
        zoomScale = 1.0f; panX = 0f; panY = 0f
        applyViewportTransform()
        persistCurrentHostProfile()
    }

    override fun onResetZoom() {
        displayScaleMode = DisplayScaleMode.FIT_SCREEN
        zoomScale = 1.0f; panX = 0f; panY = 0f
        applyViewportTransform()
        syncDrawerState()
        persistCurrentHostProfile()
        Toast.makeText(this, "画面缩放已复位", Toast.LENGTH_SHORT).show()
    }

    override fun onSelectFps(fps: Int) {
        currentFps = fps
        videoDecoder.setTargetFps(fps)
        applyPreferredHighRefreshRate(fps)
        session?.updateStreamConfig(fps = fps)
        persistCurrentHostProfile()
        val tiers = DeviceCapabilityProbe.computeEffectiveTiers(hostCapabilities, clientCapabilities)
        if (fps >= 120 && !tiers.availableFpsTiers.contains(fps)) {
            Toast.makeText(this, "已请求 ${fps}fps（当前硬件推荐上限 ${tiers.maxRecommendedFps}fps）", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSelectBitrateKbps(bitrateKbps: Int, isCustomTab: Boolean) {
        currentBitrateKbps = bitrateKbps
        useCustomBitrateTab = isCustomTab
        session?.updateStreamConfig(bitrateKbps = bitrateKbps)
        persistCurrentHostProfile()
    }

    override fun onSelectCodec(codec: String) {
        currentCodec = codec.lowercase()
        if (currentCodec == "hevc") { hevcFailedOnce = false; color444Enabled = false }
        if (currentCodec == "h264") { h264FailedOnce = false; color444Enabled = false }
        session?.updateStreamConfig(codec = currentCodec, colorMode = if (color444Enabled) "444" else "420")
        persistCurrentHostProfile()
    }

    override fun onSelectMaxWidth(maxWidth: Int) {
        currentMaxWidth = maxWidth
        session?.updateStreamConfig(maxWidth = maxWidth)
        persistCurrentHostProfile()
    }

    override fun onSelectMonitor(displayId: Int) {
        activeDisplayId = displayId
        session?.updateStreamConfig(displayId = displayId)
        persistCurrentHostProfile()
    }

    override fun onToggleColor444(enabled: Boolean) {
        color444Enabled = enabled
        currentCodec = if (enabled) "jpeg" else if (clientCapabilities.decoderSupportsHevc) "hevc" else "h264"
        session?.updateStreamConfig(
            colorMode = if (enabled) "444" else "420",
            codec = currentCodec,
            jpegQuality = if (enabled) 95 else 76
        )
        persistCurrentHostProfile()
        Toast.makeText(this, if (enabled) "已开启 4:4:4 精准色彩模式" else "已切回 GPU 硬件低延迟模式 (${currentCodec.uppercase()})", Toast.LENGTH_SHORT).show()
    }

    override fun onToggleHdr(enabled: Boolean) {
        hdrEnabled = enabled
        session?.updateStreamConfig(hdrEnabled = enabled)
        persistCurrentHostProfile()
        val tiers = DeviceCapabilityProbe.computeEffectiveTiers(hostCapabilities, clientCapabilities)
        val msg = if (enabled) {
            if (tiers.supportsHdr) "已启用 HDR10 高动态范围串流" else "已标记 HDR 偏好（请在电脑 Windows 显示设置中开启 HDR）"
        } else "已切换为标准 SDR 色彩范围"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onEnableTabletExtendedScreen() {
        session?.updateStreamConfig(tabletExtendedMode = true)
        Toast.makeText(this, "正在向电脑发送无线扩展副屏指令，请稍候...", Toast.LENGTH_SHORT).show()
    }

    override fun onToggleClipboardSync(enabled: Boolean) {
        if (!clipboardGranted && enabled) {
            Toast.makeText(this, "电脑端未授予剪贴板权限", Toast.LENGTH_SHORT).show()
            syncDrawerState()
            return
        }
        clipboardSyncEnabled = enabled
        session?.updateStreamConfig(clipboardEnabled = enabled)
        persistCurrentHostProfile()
        Toast.makeText(this, if (enabled) "当前会话双向剪贴板同步已开启" else "当前会话双向剪贴板同步已关闭", Toast.LENGTH_SHORT).show()
    }

    override fun onSendClipboard() {
        if (!clipboardGranted || !clipboardSyncEnabled) {
            Toast.makeText(this, "当前会话剪贴板同步已关闭或未授权", Toast.LENGTH_SHORT).show()
            return
        }
        val txt = clipboardManager?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (txt.isNullOrEmpty()) {
            Toast.makeText(this, "手机剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        lastSyncedClipboardText = txt
        session?.sendClipboard(txt)
        Toast.makeText(this, "已发送剪贴板到电脑 (${txt.length}字)", Toast.LENGTH_SHORT).show()
    }

    override fun onOpenFileTransfer() {
        setDrawerVisible(false)
        setKeyboardVisible(false)
        if (fileTransferDialog?.isShowing == true) return
        fileTransferDialog = FileTransferDialog(this, fileTransferManager) { policy, remoteDir ->
            pendingUploadPolicy = policy
            pendingUploadRemoteDir = remoteDir
            pickFilesLauncher.launch(arrayOf("*/*"))
        }.apply {
            setOnDismissListener {
                fileTransferManager.onDirectoryListing = null
                fileTransferManager.onTasksChanged = null
                updatePointerCaptureState()
            }
            show()
        }
        updatePointerCaptureState()
    }

    override fun onTogglePointerLock(enabled: Boolean) {
        pointerLockEnabled = enabled
        updateVirtualCursorVisual()
        updateGameModeTogglePill()
        persistCurrentHostProfile()
        updatePointerCaptureState()
        Toast.makeText(
            this,
            if (enabled) "已开启 FPS 指针锁定（蓝牙鼠标与触屏均为 360° 相对视角，按返回键退出）" else "已关闭指针锁定",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onUpdateGamepadSettings(
        leftDeadzone: Float,
        rightDeadzone: Float,
        rightStickMouseLook: Boolean,
        swapAB: Boolean,
        swapXY: Boolean,
        customRemap: Map<Int, Int>
    ) {
        gamepadController.leftDeadzone = leftDeadzone
        gamepadController.rightDeadzone = rightDeadzone
        gamepadController.rightStickMouseLook = rightStickMouseLook
        gamepadController.swapAB = swapAB
        gamepadController.swapXY = swapXY
        gamepadController.customRemap = customRemap
        persistCurrentHostProfile()
    }

    override fun onLockPc() {
        if (!viewOnlyMode) {
            session?.sendShortcut("LOCK_PC")
            Toast.makeText(this, "已发送锁屏指令", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUnlockPc() {
        if (viewOnlyMode) {
            Toast.makeText(this, "当前为仅观看模式，无法解锁电脑", Toast.LENGTH_SHORT).show()
            return
        }
        setDrawerVisible(false)

        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply {
            text = "输入 Windows 开机 PIN 或登录密码后点击解锁。开启自动输密后，以后每次远程连到锁屏界面都会自动输入密码进入桌面："
            textSize = 12.2f
            setTextColor(p.bodyColor)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, 0, 0, dp(10))
        })

        val edtWinPin = ModernFlatDialog.makeStyledInput(
            this,
            ModernDialogTheme.DARK,
            hintText = "Windows 锁屏 PIN 或登录密码",
            initialText = autoUnlockPassword,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        box.addView(edtWinPin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        var saveForAutoUnlock = autoUnlockEnabled || autoUnlockPassword.isNotBlank()
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(p.surfaceBg, 12, p.surfaceBorder)
            setPadding(dp(12), dp(10), dp(10), dp(10))
        }
        swRow.addView(TextView(this).apply {
            text = "记住密码，下次进入锁屏时自动输入并解锁"
            textSize = 12.5f
            setTextColor(p.titleColor)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swRow.addView(Switch(this).apply {
            isChecked = saveForAutoUnlock
            setOnCheckedChangeListener { _, checked -> saveForAutoUnlock = checked }
        })
        box.addView(swRow)

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "解锁 Windows 锁屏",
            subtitle = "支持 Windows Hello PIN 与账号密码自动登录",
            icon = FlatIcon.UNLOCK,
            contentView = box,
            positiveLabel = "立即解锁",
            onPositive = { dlg ->
                val pwd = edtWinPin.text.toString()
                if (pwd.isEmpty()) {
                    Toast.makeText(this, "请先输入 Windows 锁屏密码或 PIN", Toast.LENGTH_SHORT).show()
                    return@showCustom
                }
                if (saveForAutoUnlock) {
                    autoUnlockEnabled = true
                    autoUnlockPassword = pwd
                } else {
                    autoUnlockEnabled = false
                    autoUnlockPassword = ""
                }
                persistCurrentHostProfile()
                syncDrawerState()
                session?.updateStreamConfig(
                    autoUnlockPassword = pwd,
                    autoUnlockNow = true,
                    saveAutoUnlockOnHost = saveForAutoUnlock
                )
                Toast.makeText(
                    this,
                    if (saveForAutoUnlock) "已发送锁屏自动解锁并记住密码（下次连接自动进入桌面）" else "已发送锁屏解锁指令",
                    Toast.LENGTH_LONG
                ).show()
                dlg.dismiss()
            },
            neutralLabel = "仅唤醒锁屏",
            onNeutral = { dlg ->
                session?.sendShortcut("UNLOCK_SCREEN")
                Toast.makeText(this, "已发送唤醒锁屏指令", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            },
            negativeLabel = "取消"
        )
    }

    override fun onTogglePrivacyScreen(enabled: Boolean) {
        if (viewOnlyMode && enabled) {
            Toast.makeText(this, "当前为仅观看模式，无法控制电脑隐私屏", Toast.LENGTH_SHORT).show()
            syncDrawerState()
            return
        }
        privacyScreenEnabled = enabled
        session?.updateStreamConfig(privacyScreen = enabled)
        persistCurrentHostProfile()
    }

    override fun onToggleMuteHostAudio(enabled: Boolean) {
        if (viewOnlyMode && enabled) {
            Toast.makeText(this, "当前为仅观看模式，无法控制电脑声音", Toast.LENGTH_SHORT).show()
            syncDrawerState()
            return
        }
        muteHostAudio = enabled
        session?.updateStreamConfig(muteHostAudio = enabled)
        persistCurrentHostProfile()
    }

    override fun onToggleMatchClientResolution(enabled: Boolean) {
        if (viewOnlyMode && enabled) {
            Toast.makeText(this, "当前为仅观看模式，无法修改电脑分辨率", Toast.LENGTH_SHORT).show()
            syncDrawerState()
            return
        }
        matchClientResolution = enabled
        if (enabled) {
            val dm = resources.displayMetrics
            val w = maxOf(dm.widthPixels, dm.heightPixels)
            val h = minOf(dm.widthPixels, dm.heightPixels)
            // UU-Remote-style phone-native encode matching: align encode MaxWidth to phone physical display
            // so PC GPU doesn't waste 3x VCN bandwidth encoding 4K pixels invisible on a 1200p/1440p phone!
            val phoneEncodeMaxW = when {
                w >= 3200 -> 3840
                w >= 2200 -> 2560
                else -> 1920
            }
            if (currentMaxWidth > phoneEncodeMaxW) {
                currentMaxWidth = phoneEncodeMaxW
            }
            session?.updateStreamConfig(
                maxWidth = currentMaxWidth,
                matchClientWidth = w,
                matchClientHeight = h
            )
            Toast.makeText(this, "已匹配手机屏幕 (${w}×${h} · 编码 ${currentMaxWidth}p 满帧)", Toast.LENGTH_SHORT).show()
        } else {
            session?.updateStreamConfig(restoreDisplayMode = true)
            Toast.makeText(this, "正在恢复电脑原生分辨率...", Toast.LENGTH_SHORT).show()
        }
        persistCurrentHostProfile()
        syncDrawerState()
    }

    override fun onToggleVirtualGamepad(enabled: Boolean) {
        virtualGamepadEnabled = enabled
        if (!enabled) virtualGamepadView.releaseAll()
        virtualGamepadView.visibility = if (enabled) View.VISIBLE else View.GONE
        persistCurrentHostProfile()
        Toast.makeText(
            this,
            if (enabled) "屏幕虚拟 Xbox 手柄已开启（支持双摇杆+多点触控）" else "屏幕虚拟手柄已关闭",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onVirtualGamepadAlphaChanged(alpha: Float) {
        virtualGamepadAlpha = alpha.coerceIn(0.25f, 0.95f)
        virtualGamepadView.overlayAlpha = virtualGamepadAlpha
        persistCurrentHostProfile()
    }

    override fun onRemotePowerAction(action: String) {
        if (viewOnlyMode) {
            Toast.makeText(this, "当前为仅观看模式，无法执行电源操作", Toast.LENGTH_SHORT).show()
            return
        }
        setDrawerVisible(false)
        session?.sendShortcut(action)
        val msg = when (action) {
            "WAKE_DISPLAY" -> "已发送显示器唤醒指令"
            "SLEEP_PC" -> "已发送休眠指令，电脑即将进入睡眠"
            "RESTART_PC" -> "已发送远程重启指令（3 秒后重启）"
            "SHUTDOWN_PC" -> "已发送远程关机指令（3 秒后关机）"
            else -> "已发送指令"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onUpdateExternalKeyboardPrefs(prefs: ExternalKeyboardPrefs) {
        externalKbProcessor.prefs = prefs
        externalKbStore.save(prefs)
    }

    override fun onOpenAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "请在无障碍服务中找到并开启「LanDesk 远程键盘外设」", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "请前往系统设置 -> 无障碍 -> 开启「LanDesk 远程键盘外设」", Toast.LENGTH_LONG).show()
        }
    }

    override fun onUpdateStreamPriority(priority: String, fpsFloor: Int) {
        val prevPrio = streamPriority
        streamPriority = if (priority.equals("fps", ignoreCase = true)) "fps" else "quality"
        // If user switches to FPS Priority while targeting 120/144fps and floor was still the old 60fps default,
        // automatically raise the protection floor to 100fps (or 80fps at 90Hz) so 120fps is genuinely protected!
        val smartFloor = if (streamPriority == "fps" && prevPrio != "fps" && fpsFloor == 60 && currentFps >= 90) {
            if (currentFps >= 120) 100 else 80
        } else {
            fpsFloor
        }
        fpsPriorityFloor = smartFloor.coerceIn(24, 144)
        session?.updateStreamConfig(
            streamPriority = streamPriority,
            fpsPriorityFloor = fpsPriorityFloor
        )
        persistCurrentHostProfile()
        syncDrawerState()
        val msg = if (streamPriority == "fps") {
            "帧率优先已开启：自动优化码率/分辨率保底 ${fpsPriorityFloor}fps"
        } else {
            "已切换为画质优先模式"
        }
        showFloatingFeedbackPill(msg, holdMs = 1400L)
    }

    override fun onUpdateGameMouseSettings(mode: String, sensitivity: Float) {
        gameMouseMode = when (mode.uppercase()) {
            "RELATIVE", "CURSOR", "AUTO" -> mode.uppercase()
            else -> "AUTO"
        }
        gameMouseSensitivity = sensitivity.coerceIn(0.30f, 3.00f)
        onGameMouseModeApplied()
    }

    override fun onToggleTouchKeymap(enabled: Boolean) {
        touchKeymapEnabled = enabled
        if (!enabled && ::touchKeymapOverlay.isInitialized) {
            touchKeymapOverlay.editMode = false
            keymapEditBar.visibility = View.GONE
            touchKeymapOverlay.releaseAll()
        }
        applyTouchKeymapStateToOverlay()
        persistCurrentHostProfile()
        syncDrawerState()
        showFloatingFeedbackPill(
            if (enabled) "按键映射已开启（支持多指移动+压枪）" else "按键映射已关闭",
            holdMs = 1200L
        )
    }

    override fun onSelectTouchKeymapProfile(profileId: String) {
        touchKeymapProfileId = profileId
        applyTouchKeymapStateToOverlay()
        persistCurrentHostProfile()
        syncDrawerState()
    }

    override fun onTouchKeymapAlphaChanged(alpha: Float) {
        touchKeymapAlpha = alpha.coerceIn(0.20f, 0.95f)
        if (::touchKeymapOverlay.isInitialized) {
            touchKeymapOverlay.overlayAlpha = touchKeymapAlpha
        }
        persistCurrentHostProfile()
    }

    override fun onEnterTouchKeymapEditMode() {
        setTouchKeymapEditMode(true)
    }

    override fun onCreateTouchKeymapProfile(name: String) {
        val clean = name.trim().take(16).ifEmpty { "自定义方案" }
        val base = touchKeymapStore.getProfile(touchKeymapProfileId)
        val created = TouchKeymapProfile(
            id = "km_${System.currentTimeMillis()}",
            name = clean,
            controls = base.controls
        )
        touchKeymapStore.upsertProfile(created)
        touchKeymapProfileId = created.id
        applyTouchKeymapStateToOverlay()
        persistCurrentHostProfile()
        syncDrawerState()
        Toast.makeText(this, "已新建按键方案「$clean」", Toast.LENGTH_SHORT).show()
    }

    override fun onRenameTouchKeymapProfile(profileId: String, newName: String) {
        val clean = newName.trim().take(16)
        if (clean.isEmpty()) return
        val prof = touchKeymapStore.getProfile(profileId)
        touchKeymapStore.upsertProfile(prof.copy(name = clean))
        if (touchKeymapProfileId == profileId) applyTouchKeymapStateToOverlay()
        syncDrawerState()
        Toast.makeText(this, "方案已重命名为「$clean」", Toast.LENGTH_SHORT).show()
    }

    override fun onDeleteTouchKeymapProfile(profileId: String) {
        val remain = touchKeymapStore.deleteProfile(profileId)
        if (touchKeymapProfileId == profileId || remain.none { it.id == touchKeymapProfileId }) {
            touchKeymapProfileId = remain.first().id
        }
        applyTouchKeymapStateToOverlay()
        persistCurrentHostProfile()
        syncDrawerState()
        Toast.makeText(this, "已删除按键方案", Toast.LENGTH_SHORT).show()
    }

    override fun onResetTouchKeymapProfile(profileId: String) {
        touchKeymapStore.resetProfileToDefault(profileId)
        if (touchKeymapProfileId == profileId) applyTouchKeymapStateToOverlay()
        syncDrawerState()
        Toast.makeText(this, "已重置该按键映射方案为默认布局", Toast.LENGTH_SHORT).show()
    }

    override fun onUpdateAutoUnlockSettings(enabled: Boolean, password: String?, triggerNow: Boolean) {
        autoUnlockEnabled = enabled
        if (password != null) {
            autoUnlockPassword = password
        }
        persistCurrentHostProfile()
        syncDrawerState()
        if (enabled && autoUnlockPassword.isNotBlank()) {
            session?.updateStreamConfig(
                autoUnlockPassword = autoUnlockPassword,
                autoUnlockNow = triggerNow,
                saveAutoUnlockOnHost = true
            )
        } else if (!enabled) {
            session?.updateStreamConfig(
                autoUnlockPassword = "",
                autoUnlockNow = false,
                saveAutoUnlockOnHost = true
            )
        }
        Toast.makeText(
            this,
            when {
                triggerNow -> "已发送开机/锁屏自动解锁密码"
                enabled && autoUnlockPassword.isNotBlank() -> "开机/锁屏自动输密已开启（下次进入锁屏将自动输入进入桌面）"
                enabled -> "自动输密已开启，请设置 Windows 锁屏密码"
                else -> "开机/锁屏自动输密已关闭"
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onOpenPerfLog() {
        setDrawerVisible(false)
        PerfLogDialog.show(this, ModernDialogTheme.DARK)
    }

    override fun onCloseDrawer() = setDrawerVisible(false)

    // ==================== SURFACEVIEW & SESSION CALLBACKS ====================

    override fun surfaceCreated(holder: SurfaceHolder) {
        StreamPerfLogger.logEvent("SURFACE", "created valid=${holder.surface?.isValid}")
        applySurfaceFrameRate(holder.surface, currentFps)
        videoDecoder.setSurface(holder.surface)
        session?.requestKeyframe()
        applyViewportTransform()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        StreamPerfLogger.logEvent("SURFACE", "changed ${width}x${height} fmt=$format")
        applySurfaceFrameRate(holder.surface, currentFps)
        videoDecoder.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder.setSurface(null)
    }

    override fun onStatusChanged(status: ConnectionStatus, detail: String) {
        currentStatus = status
        txtLoadingTitle.text = status.label
        txtLoadingSub.text = detail
        if (status == ConnectionStatus.CONNECTING || status == ConnectionStatus.WAITING_APPROVAL || status == ConnectionStatus.RECONNECTING) {
            loadingOverlay.visibility = View.VISIBLE
        }
        operationDrawer.updateSessionBanner(status, detail, lastStats)
    }

    override fun onPinRequired(hostName: String, deviceId: String, nonce: String) {
        this.hostName = hostName
        if (deviceId.isNotEmpty()) this.deviceId = deviceId

        val p = ModernFlatDialog.palette(ModernDialogTheme.DARK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val input = ModernFlatDialog.makeStyledInput(
            this,
            ModernDialogTheme.DARK,
            hintText = "请输入电脑端显示的 6 位连接密码",
            inputType = InputType.TYPE_CLASS_NUMBER
        ).apply {
            textSize = 18f
            gravity = Gravity.CENTER
        }
        box.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        var rememberPin = true
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(p.surfaceBg, 11, p.surfaceBorder)
            setPadding(dp(12), dp(9), dp(10), dp(9))
        }
        swRow.addView(TextView(this).apply {
            text = "记住此电脑密码（下次打开一键直连）"
            textSize = 12.5f
            setTextColor(p.titleColor)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swRow.addView(Switch(this).apply {
            isChecked = true
            setOnCheckedChangeListener { _, checked -> rememberPin = checked }
        })
        box.addView(swRow)

        ModernFlatDialog.showCustom(
            context = this,
            theme = ModernDialogTheme.DARK,
            title = "连接到 $hostName",
            subtitle = "身份安全校验",
            icon = FlatIcon.KEY_CREDENTIAL,
            contentView = box,
            cancelable = false,
            positiveLabel = "验证连接",
            onPositive = { dlg ->
                val entered = input.text.toString().trim()
                lastEnteredPin = if (rememberPin) entered else ""
                txtLoadingTitle.text = "验证中..."
                txtLoadingSub.text = "正在核对 6 位连接密码"
                session?.submitPin(entered)
                dlg.dismiss()
            },
            negativeLabel = "取消",
            onNegative = { dlg ->
                dlg.dismiss()
                session?.disconnect()
                finish()
            }
        )
    }

    override fun onConnected(ack: HelloAck) {
        val prevId = deviceId
        val prevName = hostName
        hostName = ack.hostName
        if (ack.deviceId.isNotEmpty()) deviceId = ack.deviceId
        displays = ack.displays
        videoWidth = ack.videoWidth
        videoHeight = ack.videoHeight
        hostCapabilities = ack.capabilities
        audioPlayer.muted = !audioEnabled
        hostForcedViewOnly = ack.viewOnlyGranted
        if (hostForcedViewOnly) viewOnlyMode = true
        clipboardGranted = ack.clipboardGranted

        // Reload canonical profile if initial intent lacked canonical deviceId or real hostName!
        val hadWeakKey = prevId.isBlank() || prevId.startsWith("tcp-", ignoreCase = true) ||
            prevName.startsWith("PC (", ignoreCase = true)
        var needStreamPatch = false
        var needAutoUnlockPatch = false
        if (hadWeakKey && profileStore.hasSavedProfile(deviceId, hostIp, hostName)) {
            val prevW = currentMaxWidth; val prevFps = currentFps; val prevBr = currentBitrateKbps
            val prevCodec = currentCodec; val prevDisp = activeDisplayId
            val prevPrio = streamPriority; val prevFloor = fpsPriorityFloor
            val prevUnlockPwd = autoUnlockPassword; val prevUnlockOn = autoUnlockEnabled
            applyLoadedProfile(profileStore.load(deviceId, hostIp, hostName))
            mouseButtonPad.visibility = if (showMouseButtons) View.VISIBLE else View.GONE
            txtLeftHud.visibility = if (showLeftHud) View.VISIBLE else View.GONE
            virtualCursorView.setStyleAndSize(virtualCursorStyle, virtualCursorSize)
            applyTouchKeymapStateToOverlay()
            audioPlayer.muted = !audioEnabled
            needStreamPatch = (prevW != currentMaxWidth || prevFps != currentFps || prevBr != currentBitrateKbps ||
                prevCodec != currentCodec || prevDisp != activeDisplayId ||
                prevPrio != streamPriority || prevFloor != fpsPriorityFloor)
            needAutoUnlockPatch = (autoUnlockEnabled && autoUnlockPassword.isNotBlank() &&
                (prevUnlockPwd != autoUnlockPassword || !prevUnlockOn))
        }

        // Validate saved activeDisplayId against connected displays
        val validDisp = displays.any { it.id == activeDisplayId }
        val wantSwitchDisp = validDisp && activeDisplayId != ack.activeDisplayId
        if (!validDisp) activeDisplayId = ack.activeDisplayId

        val wantHideRemoteCursor = shouldHideRemoteCursorNow()
        val wantMatchRes = matchClientResolution && !viewOnlyMode
        val dm = resources.displayMetrics
        val clientLandW = maxOf(dm.widthPixels, dm.heightPixels)
        val clientLandH = minOf(dm.widthPixels, dm.heightPixels)

        if (needStreamPatch || needAutoUnlockPatch || wantSwitchDisp || wantHideRemoteCursor || !clipboardSyncEnabled ||
            color444Enabled || hdrEnabled || privacyScreenEnabled || muteHostAudio || wantMatchRes
        ) {
            session?.updateStreamConfig(
                displayId = if (wantSwitchDisp) activeDisplayId else null,
                maxWidth = if (needStreamPatch) currentMaxWidth else null,
                fps = if (needStreamPatch) currentFps else null,
                bitrateKbps = if (needStreamPatch) currentBitrateKbps else null,
                codec = if (needStreamPatch || color444Enabled) currentCodec else null,
                audioEnabled = if (needStreamPatch) audioEnabled else null,
                clipboardEnabled = if (!clipboardSyncEnabled) false else null,
                colorMode = if (color444Enabled) "444" else null,
                hdrEnabled = if (hdrEnabled) true else null,
                hideRemoteCursor = if (wantHideRemoteCursor) true else null,
                privacyScreen = if (privacyScreenEnabled && !viewOnlyMode) true else null,
                muteHostAudio = if (muteHostAudio && !viewOnlyMode) true else null,
                matchClientWidth = if (wantMatchRes) clientLandW else null,
                matchClientHeight = if (wantMatchRes) clientLandH else null,
                streamPriority = if (needStreamPatch) streamPriority else null,
                fpsPriorityFloor = if (needStreamPatch) fpsPriorityFloor else null,
                autoUnlockPassword = if (needAutoUnlockPatch && sessionType == "personal") autoUnlockPassword else null,
                autoUnlockNow = if (needAutoUnlockPatch && sessionType == "personal") true else null,
                saveAutoUnlockOnHost = if (needAutoUnlockPatch && sessionType == "personal") true else null
            )
        }

        // Always re-save under canonical (deviceId, hostName, ip) so every future launch finds exact profile!
        persistCurrentHostProfile()

        if (sessionType == "personal") {
            savedStore.saveOrUpdate(
                SavedHost(
                    deviceId = deviceId,
                    hostName = hostName,
                    ip = hostIp,
                    port = hostPort,
                    savedPin = lastEnteredPin,
                    lastConnectedMs = System.currentTimeMillis(),
                    connectionType = connectionType,
                    macAddress = ack.capabilities?.macAddress ?: ""
                )
            )
        }

        if (hostForcedViewOnly) {
            Toast.makeText(this, "电脑端已同意本次临时协助（仅观看模式）", Toast.LENGTH_LONG).show()
        } else if (!ack.isElevated) {
            showHostNotice("提示：电脑端当前为标准权限，若要操控游戏或管理员窗口，请在电脑端点击「以管理员模式重启」", 5000L)
        } else if (GamepadController.listConnectedGamepads().isNotEmpty()) {
            val driverTip = if (ack.capabilities?.hasVirtualGamepadDriver == true) "已直通电脑 Xbox 360 手柄" else "已自动启用键鼠映射"
            Toast.makeText(this, "检测到实体手柄，$driverTip", Toast.LENGTH_LONG).show()
        }

        updateGameModeTogglePill()
        syncDrawerState()
        applyPreferredHighRefreshRate(currentFps)
        applyViewportTransform()
        updatePointerCaptureState()
        session?.requestKeyframe()

        if (openFileTransferOnConnect && !openedInitialFileTransfer) {
            openedInitialFileTransfer = true
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) onOpenFileTransfer()
            }, 320)
        }
    }

    override fun onCursorShapeUpdated(shape: CursorShapeData) {
        val relChanged = (pcReportedRelativeMouse != shape.relativeMouseMode)
        pcReportedRelativeMouse = shape.relativeMouseMode
        if (relChanged) {
            updateVirtualCursorVisual()
            updateGameModeTogglePill()
            if (gameMouseMode == "AUTO") {
                showFloatingFeedbackPill(
                    if (pcReportedRelativeMouse) "检测到 3D 游戏战场 · 自动切换视野模式" else "检测到游戏界面/仓库 · 自动恢复光标模式",
                    holdMs = 1500L
                )
            }
            if (drawerVisible) syncDrawerState()
        }

        if (!shape.visible || shape.pngBytes.isEmpty()) {
            latestCursorSeq++
            virtualCursorView.updatePcCursorBitmap(null, 0, 0, visible = false)
            return
        }
        val seq = ++latestCursorSeq
        val key = (shape.pngBytes.size.toLong() shl 32) or (shape.pngBytes.contentHashCode().toLong() and 0xFFFFFFFFL)
        val cached = synchronized(cursorBitmapCache) { cursorBitmapCache[key]?.takeIf { !it.isRecycled } }
        if (cached != null) {
            virtualCursorView.updatePcCursorBitmap(cached, shape.hotspotX, shape.hotspotY, visible = true)
            return
        }
        val pngBytes = shape.pngBytes
        val hotX = shape.hotspotX
        val hotY = shape.hotspotY
        cursorDecodeExecutor.execute {
            try {
                val bmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) ?: return@execute
                synchronized(cursorBitmapCache) { cursorBitmapCache[key] = bmp }
                if (latestCursorSeq == seq && !isFinishing && !isDestroyed) {
                    mainHandler.post {
                        if (latestCursorSeq == seq && !isFinishing && !isDestroyed && !bmp.isRecycled) {
                            virtualCursorView.updatePcCursorBitmap(bmp, hotX, hotY, visible = true)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onWallpaperThumbReceived(jpegBytes: ByteArray) {
        Thread({
            try {
                WallpaperCacheStore.saveJpeg(this, deviceId, hostIp, hostName, jpegBytes)
            } catch (_: Exception) {}
        }, "LanDesk-WallpaperSave").apply { isDaemon = true; start() }
    }

    override fun onHostNotice(message: String) {
        showHostNotice(message, 7500L)
    }

    private fun showHostNotice(text: String, durationMs: Long) {
        hideNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        txtHostNoticeBanner.text = text
        txtHostNoticeBanner.visibility = View.VISIBLE
        val r = Runnable { txtHostNoticeBanner.visibility = View.GONE }
        hideNoticeRunnable = r
        mainHandler.postDelayed(r, durationMs)
    }

    override fun onDisplaysUpdated(displays: List<DisplayInfo>, activeDisplayId: Int) {
        this.displays = displays
        this.activeDisplayId = activeDisplayId
        syncDrawerState()
        val cur = displays.firstOrNull { it.id == activeDisplayId }
        Toast.makeText(
            this,
            if (cur != null) "已切换至 ${cur.name} (${cur.width}×${cur.height})" else "显示器列表已更新 (${displays.size} 块屏)",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onVideoFrame(frame: IncomingVideoFrame) = videoDecoder.submitFrame(frame)

    override fun onAudioFrame(sampleRate: Int, channels: Int, pcmData: ByteArray) = audioPlayer.submitPcm(sampleRate, channels, pcmData)

    override fun onClipboardFromHost(text: String) {
        if (!clipboardGranted || !clipboardSyncEnabled) return
        try {
            lastSyncedClipboardText = text
            clipboardManager?.setPrimaryClip(ClipData.newPlainText("LanDesk", text))
            Toast.makeText(this, "已同步电脑剪贴板 (${text.length}字)", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    override fun onFilePacket(pkt: PacketFrame) {
        fileTransferManager.handleIncomingPacket(pkt)
    }

    override fun onStatsUpdated(stats: StreamStats) {
        lastStats = stats
        if (showLeftHud) {
            val h = stats.durationSec / 3600
            val m = (stats.durationSec % 3600) / 60
            val s = stats.durationSec % 60
            txtLeftHud.text = buildString {
                appendLine("%02d:%02d:%02d".format(h, m, s))
                appendLine("${stats.connectionModeLabel} · ${stats.codecLabel}")
                appendLine("${"%.0f".format(stats.fps)}fps")
                appendLine("${"%.1f".format(stats.bitrateMbps)}Mbps")
                appendLine("${stats.latencyMs}ms")
                appendLine("${stats.frameIntervalMs}ms frm.")
                appendLine("${"%.1f".format(stats.lossPercent)}% loss")
                appendLine("${stats.width}x${stats.height}")
                append(stats.networkLabel)
                if (color444Enabled) append(" · 4:4:4")
                if (streamPriority == "fps") append("\n[帧率优先≥${fpsPriorityFloor}fps]")
                if (isEffectiveGameRelativeLookActive()) append("\n[3D 视野]")
                if (touchKeymapEnabled) append("\n[按键映射]")
                if (privacyScreenEnabled) append("\n[隐私防窥]")
                if (muteHostAudio) append("\n[被控静音]")
                if (virtualGamepadEnabled) append("\n[虚拟手柄]")
            }
        }
        operationDrawer.updateSessionBanner(currentStatus, hostName, stats)
    }

    override fun onDisconnected(reason: String) {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun showZoomPill(scale: Float) {
        val label = if (scale <= 1.02f) "1.0x 已还原" else "${"%.1f".format(scale)}x"
        showFloatingFeedbackPill(label, holdMs = 700L)
    }

    private fun showFloatingFeedbackPill(label: String, holdMs: Long = 850L) {
        if (!::txtZoomPill.isInitialized) return
        txtZoomPill.text = label
        hideZoomPillRunnable?.let { mainHandler.removeCallbacks(it) }
        if (txtZoomPill.visibility != View.VISIBLE || txtZoomPill.alpha < 0.95f) {
            txtZoomPill.visibility = View.VISIBLE
            txtZoomPill.animate().cancel()
            txtZoomPill.animate().alpha(1f).setDuration(130).start()
        }
        val r = Runnable {
            txtZoomPill.animate().alpha(0f).setDuration(220).withEndAction {
                txtZoomPill.visibility = View.GONE
            }.start()
        }
        hideZoomPillRunnable = r
        mainHandler.postDelayed(r, holdMs)
    }

    private fun cancelScrollMomentum() {
        scrollMomentumRunnable?.let { mainHandler.removeCallbacks(it) }
        scrollMomentumRunnable = null
    }

    private fun startScrollMomentumIfFast() {
        cancelScrollMomentum()
        val speed = hypot(scrollVelDpPerMsX, scrollVelDpPerMsY)
        if (speed < 0.24f || viewOnlyMode) return

        // Suppress minor orthogonal axis during momentum glide so fast vertical flicks don't drift sideways
        var vx = if (abs(scrollVelDpPerMsX) < abs(scrollVelDpPerMsY) * 0.25f) 0f else scrollVelDpPerMsX.coerceIn(-2.8f, 2.8f)
        var vy = if (abs(scrollVelDpPerMsY) < abs(scrollVelDpPerMsX) * 0.25f) 0f else scrollVelDpPerMsY.coerceIn(-2.8f, 2.8f)
        val vSign = if (naturalScroll) 1f else -1f
        val hSign = if (naturalScroll) -1f else 1f
        var remX = 0f
        var remY = 0f

        val tick = object : Runnable {
            override fun run() {
                if (viewOnlyMode || activePointerCount > 0) {
                    cancelScrollMomentum()
                    return
                }
                val mag = hypot(vx, vy)
                if (mag < 0.028f) {
                    cancelScrollMomentum()
                    return
                }
                val gain = (5.5f + mag * 8.5f).coerceAtMost(18.0f)
                val dtMs = 12f
                if (vy != 0f) {
                    remY += vy * dtMs * gain * vSign
                    val emitY = remY.toInt().coerceIn(-360, 360)
                    if (emitY != 0) {
                        session?.sendMouse(MouseAction.WHEEL_VERTICAL, wheelDelta = emitY.toShort())
                        remY -= emitY
                    }
                }
                if (vx != 0f) {
                    remX += vx * dtMs * gain * hSign
                    val emitX = remX.toInt().coerceIn(-360, 360)
                    if (emitX != 0) {
                        session?.sendMouse(MouseAction.WHEEL_HORIZONTAL, wheelDelta = emitX.toShort())
                        remX -= emitX
                    }
                }
                vx *= 0.89f
                vy *= 0.89f
                mainHandler.postDelayed(this, 12L)
            }
        }
        scrollMomentumRunnable = tick
        mainHandler.postDelayed(tick, 12L)
    }

    private fun cancelLongPress() {
        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun vibrateTiny() {
        try {
            @Suppress("DEPRECATION")
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(20)
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        StreamPerfLogger.endSession("activity_destroy")
        KeyboardInterceptBridge.unregisterActiveSession(accessibilityKeyHandler)
        persistCurrentHostProfile()
        releaseWifiLowLatencyLock()
        cancelScrollMomentum()
        cancelLongPress()
        cancelActiveRailSprings()
        liveBackdropSampler?.stop()
        keyboardLiftAnimator?.cancel()
        hideNoticeRunnable?.let { mainHandler.removeCallbacks(it) }
        hideZoomPillRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRailRunnable?.let { mainHandler.removeCallbacks(it) }
        try { clipboardManager?.removePrimaryClipChangedListener(clipboardListener) } catch (_: Exception) {}
        if (::virtualGamepadView.isInitialized) virtualGamepadView.releaseAll()
        if (::touchKeymapOverlay.isInitialized) touchKeymapOverlay.releaseAll()
        gamepadController.releaseAll()
        fileTransferManager.shutdown()
        try { fileTransferDialog?.dismiss() } catch (_: Exception) {}
        session?.disconnect()
        videoDecoder.stop()
        audioPlayer.stop()
        try { cursorDecodeExecutor.shutdownNow() } catch (_: Exception) {}
        synchronized(cursorBitmapCache) { cursorBitmapCache.clear() }
        super.onDestroy()
    }
}
