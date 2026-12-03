package com.landesk.client.ui

import android.animation.ValueAnimator
import android.app.AlertDialog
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
        keyboardPanel.setHapticEnabled(keyboardHapticEnabled)
        virtualCursorView.setStyleAndSize(virtualCursorStyle, virtualCursorSize)
        updateVirtualCursorVisual()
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
            }
        ).apply {
            setTargetFps(currentFps)
            start()
        }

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
                virtualGamepadAlpha = virtualGamepadAlpha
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
            routeCacheStore = routeCacheStore
        ).also { it.connect() }
    }

    private fun shouldHideRemoteCursorNow(): Boolean =
        inputMode == ControlInputMode.VIRTUAL_MOUSE && hidePcCursorInVirtualMouse && !pointerLockEnabled

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /**
     * Unlocks true 90/120/144Hz panel refresh rate on Xiaomi HyperOS, OnePlus, Samsung, and Pixel devices
     * by requesting both Window.attributes.preferredDisplayModeId AND Surface.setFrameRate(FIXED_SOURCE)!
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
                // Pick the lowest refresh rate >= targetFps (or the maximum available refresh rate, e.g. 120Hz/144Hz)
                val chosen = sameResModes
                    .filter { it.refreshRate >= wantHz - 2f }
                    .minByOrNull { it.refreshRate }
                    ?: sameResModes.maxByOrNull { it.refreshRate }
                if (chosen != null) {
                    val lp = window.attributes
                    if (lp.preferredDisplayModeId != chosen.modeId || lp.preferredRefreshRate != chosen.refreshRate) {
                        lp.preferredDisplayModeId = chosen.modeId
                        lp.preferredRefreshRate = chosen.refreshRate
                        window.attributes = lp
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            if (::surfaceView.isInitialized && surfaceView.holder.surface?.isValid == true) {
                applySurfaceFrameRate(surfaceView.holder.surface, targetFps)
            }
        } catch (_: Exception) {}
    }

    private fun applySurfaceFrameRate(surface: Surface?, targetFps: Int) {
        if (surface == null || !surface.isValid) return
        try {
            val hz = targetFps.coerceIn(30, 144).toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        } catch (_: Exception) {}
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

        // 5c. Floating Frosted Zoom Level Pill (appears smoothly during 2-finger pinch-zoom & auto-fades!)
        txtZoomPill = TextView(this).apply {
            text = "🔍 1.0x"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#CC111827"), 18, Color.parseColor("#5560A5FA"))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            gravity = Gravity.CENTER
            visibility = View.GONE
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        rootFrame.addView(txtZoomPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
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

        // Start zero-stutter asynchronous live SurfaceView/JPEG backdrop refraction sampler for Glasswork optics!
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
            }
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
            val iconType = when (item.iconKey) {
                "win" -> FlatIcon.WIN_KEY
                "copy" -> FlatIcon.COPY
                "paste" -> FlatIcon.PASTE
                else -> FlatIcon.SHORTCUT_BOLT
            }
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
                    textSize = 9.2f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(inkColor)
                    gravity = Gravity.CENTER
                    maxLines = 1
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

    private fun showCustomShortcutEditorDialog() {
        customShortcutDialogShowing = true
        cancelAutoHideRailTimer()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        val working = customShortcuts.toMutableList()
        val pinnedContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val presetsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun rebuildEditorUi() {
            pinnedContainer.removeAllViews()
            pinnedContainer.addView(TextView(this).apply {
                text = "当前左侧液态玻璃快捷键 (${working.size}/${CustomShortcutStore.MAX_PINNED_ITEMS}) · 设1~2个时对齐右侧边距并贴合摄像头下方"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 0, 0, dp(8))
            })

            if (working.isEmpty()) {
                pinnedContainer.addView(TextView(this).apply {
                    text = "请从下方选择或新增至少 1 个快捷键"
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#F59E0B"))
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                })
            } else {
                working.forEachIndexed { idx, item ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = roundedBg(Color.parseColor("#252B39"), 10, Color.parseColor("#3B4457"))
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                    }
                    row.addView(TextView(this).apply {
                        text = "${item.label}   (${item.describeCombo()})"
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    if (idx > 0) {
                        row.addView(TextView(this).apply {
                            text = "↑"
                            textSize = 14f
                            setTextColor(Color.parseColor("#93C5FD"))
                            gravity = Gravity.CENTER
                            setPadding(dp(8), dp(4), dp(8), dp(4))
                            setOnClickListener {
                                val prev = working[idx - 1]
                                working[idx - 1] = item
                                working[idx] = prev
                                rebuildEditorUi()
                            }
                        })
                    }
                    row.addView(TextView(this).apply {
                        text = "移除"
                        textSize = 12f
                        setTextColor(Color.parseColor("#FCA5A5"))
                        setPadding(dp(8), dp(4), dp(6), dp(4))
                        setOnClickListener {
                            working.removeAt(idx)
                            rebuildEditorUi()
                        }
                    })
                    pinnedContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(6)
                    })
                }
            }

            // Rebuild preset quick-pick grid (4 columns)
            presetsContainer.removeAllViews()
            presetsContainer.addView(TextView(this).apply {
                text = "常用一键快捷键预设（点击加入或取消）"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(10), 0, dp(8))
            })

            val presets = CustomShortcutStore.presetCatalog()
            var i = 0
            while (i < presets.size) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until 4) {
                    val idx = i + c
                    if (idx < presets.size) {
                        val p = presets[idx]
                        val selected = working.any { it.id == p.id }
                        val chip = TextView(this).apply {
                            text = p.label
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            gravity = Gravity.CENTER
                            setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
                            background = roundedBg(
                                if (selected) Color.parseColor("#2563EB") else Color.parseColor("#1E2430"),
                                9,
                                if (selected) Color.parseColor("#60A5FA") else Color.parseColor("#334155")
                            )
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                            setOnClickListener {
                                if (selected) {
                                    working.removeAll { it.id == p.id }
                                } else {
                                    if (working.size >= CustomShortcutStore.MAX_PINNED_ITEMS) {
                                        Toast.makeText(this@RemoteDesktopActivity, "最多可放置 ${CustomShortcutStore.MAX_PINNED_ITEMS} 个快捷按键，请先移除一个", Toast.LENGTH_SHORT).show()
                                    } else {
                                        working.add(p)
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
            val btnAddCustom = TextView(this).apply {
                text = "＋ 添加自定义组合键（如 Ctrl+Shift+N / F12 等）"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#93C5FD"))
                gravity = Gravity.CENTER
                background = roundedBg(Color.parseColor("#1C2740"), 10, Color.parseColor("#3B82F6"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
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
            }
            presetsContainer.addView(btnAddCustom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }

        rebuildEditorUi()
        root.addView(pinnedContainer)
        root.addView(presetsContainer)

        val scroll = ScrollView(this).apply { addView(root) }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("自定义一键快捷键")
            .setView(scroll)
            .setPositiveButton("保存生效") { _, _ ->
                val finalItems = if (working.isEmpty()) CustomShortcutStore.defaultItems() else working.toList()
                customShortcuts = finalItems.toMutableList()
                customShortcutStore.save(finalItems)
                populateLeftShortcutRail(leftShortcutRail)
                applyAsymmetricGlassRailHeights()
                val tip = if (finalItems.size <= 2) {
                    "已设为 ${finalItems.size} 个快捷键，已对齐右侧居中并自然贴合摄像头下方"
                } else {
                    "左侧快捷液态玻璃栏已更新 (${finalItems.size}个)"
                }
                Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("恢复默认") { _, _ ->
                customShortcuts = customShortcutStore.resetToDefault().toMutableList()
                populateLeftShortcutRail(leftShortcutRail)
                applyAsymmetricGlassRailHeights()
                Toast.makeText(this, "已恢复默认（Win / 复制 / 粘贴）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener {
                customShortcutDialogShowing = false
                notifyGlassRailTouched()
            }
            .show()
    }

    private fun showCustomComboCreatorDialog(onCreated: (CustomShortcutItem) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
        }
        val edtLabel = EditText(this).apply {
            hint = "按钮短名称（如 截图 / 刷新 / F5，最多4字）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg(Color.parseColor("#252B39"), 9, Color.parseColor("#475569"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        box.addView(edtLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        box.addView(TextView(this).apply {
            text = "修饰键（可多选）"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(6))
        })
        val modRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chkCtrl = CheckBox(this).apply { text = "Ctrl"; setTextColor(Color.WHITE) }
        val chkAlt = CheckBox(this).apply { text = "Alt"; setTextColor(Color.WHITE) }
        val chkShift = CheckBox(this).apply { text = "Shift"; setTextColor(Color.WHITE) }
        val chkWin = CheckBox(this).apply { text = "Win"; setTextColor(Color.WHITE) }
        for (c in listOf(chkCtrl, chkAlt, chkShift, chkWin)) {
            modRow.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        box.addView(modRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        box.addView(TextView(this).apply {
            text = "主按键"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(6))
        })
        val keyList = CustomShortcutStore.selectableKeys()
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@RemoteDesktopActivity, android.R.layout.simple_spinner_dropdown_item, keyList.map { it.first })
        }
        box.addView(spinner)

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("新增自定义组合键")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                var mods = 0
                if (chkCtrl.isChecked) mods = mods or CustomShortcutItem.MOD_CTRL
                if (chkAlt.isChecked) mods = mods or CustomShortcutItem.MOD_ALT
                if (chkShift.isChecked) mods = mods or CustomShortcutItem.MOD_SHIFT
                if (chkWin.isChecked) mods = mods or CustomShortcutItem.MOD_WIN
                val (keyName, vk) = keyList[spinner.selectedItemPosition]
                val rawLabel = edtLabel.text.toString().trim()
                val finalLabel = if (rawLabel.isNotEmpty()) rawLabel.take(4) else keyName.substringBefore(" ").take(4)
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
            }
            .setNegativeButton("取消", null)
            .show()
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
        if (inputMode == ControlInputMode.VIRTUAL_MOUSE && !pointerLockEnabled) {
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
            externalKbPrefs = externalKbProcessor.prefs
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
        if (inputMode != ControlInputMode.VIRTUAL_MOUSE || pointerLockEnabled) {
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

                if (!viewOnlyMode && !pointerLockEnabled) {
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
                                if (inputMode == ControlInputMode.VIRTUAL_MOUSE && !pointerLockEnabled) {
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
                        if (!viewOnlyMode && !pointerLockEnabled && inputMode == ControlInputMode.DIRECT_TOUCH) {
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
                    } else if (pointerLockEnabled) {
                        val gain = 1.8f * computePointerGain(dx, dy, dtMs)
                        trackpadRemX += dx * gain
                        trackpadRemY += dy * gain
                        val rdx = trackpadRemX.toInt().coerceIn(-450, 450)
                        val rdy = trackpadRemY.toInt().coerceIn(-450, 450)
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
                    if (inputMode == ControlInputMode.DIRECT_TOUCH) {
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
                    if (pointerLockEnabled || inputMode == ControlInputMode.TRACKPAD || inputMode == ControlInputMode.VIRTUAL_MOUSE) {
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
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("退出远程控制")
            .setMessage("确定要断开与 $hostName 的连接吗？")
            .setPositiveButton("断开退出") { _, _ ->
                persistCurrentHostProfile()
                session?.disconnect()
                finish()
            }
            .setNegativeButton("继续使用", null)
            .show()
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
        // Wake display & trigger Windows SAS / dismiss lock screen curtain first!
        session?.sendShortcut("UNLOCK_SCREEN")

        val prefs = getSharedPreferences("landesk_unlock_vault", Context.MODE_PRIVATE)
        val key = "winpin_${deviceId.ifBlank { hostIp }}"
        val savedWinPin = prefs.getString(key, "") ?: ""

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val hintTv = TextView(this).apply {
            text = "已唤醒锁屏界面。输入 Windows 开机 PIN 或密码即可直接解锁桌面（仅保存在本机，可随时清除）："
            textSize = 12f
            setTextColor(UiColors.TEXT_SECONDARY)
            setPadding(0, 0, 0, dp(10))
        }
        val edtWinPin = EditText(this).apply {
            hint = "Windows 锁屏 PIN 或登录密码"
            setText(savedWinPin)
            setHintTextColor(UiColors.TEXT_SECONDARY)
            setTextColor(UiColors.TEXT_PRIMARY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = roundedBg(UiColors.BG_CARD_ALT, 10, UiColors.BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val chkSave = CheckBox(this).apply {
            text = "记住本机锁屏密码（下次点一下自动解锁）"
            setTextColor(UiColors.TEXT_PRIMARY)
            isChecked = savedWinPin.isNotEmpty()
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(hintTv)
        box.addView(edtWinPin)
        box.addView(chkSave)

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("🔓 解锁 Windows 锁屏")
            .setView(box)
            .setPositiveButton("发送并回车解锁") { _, _ ->
                val pwd = edtWinPin.text.toString()
                if (chkSave.isChecked && pwd.isNotEmpty()) {
                    prefs.edit().putString(key, pwd).apply()
                } else {
                    prefs.edit().remove(key).apply()
                }
                if (pwd.isNotEmpty()) {
                    session?.sendShortcut("UNLOCK_SCREEN")
                    mainHandler.postDelayed({
                        session?.sendUnicodeText(pwd + "\n")
                        Toast.makeText(this, "已发送解锁密码到锁屏界面", Toast.LENGTH_SHORT).show()
                    }, 380)
                }
            }
            .setNeutralButton("仅唤醒 / Ctrl+Alt+Del") { _, _ ->
                session?.sendShortcut("UNLOCK_SCREEN")
                Toast.makeText(this, "已发送 Ctrl+Alt+Del 唤醒锁屏", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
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
            session?.updateStreamConfig(matchClientWidth = w, matchClientHeight = h)
            Toast.makeText(this, "正在匹配手机分辨率 (${w}×${h})...", Toast.LENGTH_SHORT).show()
        } else {
            session?.updateStreamConfig(restoreDisplayMode = true)
            Toast.makeText(this, "正在恢复电脑原生分辨率...", Toast.LENGTH_SHORT).show()
        }
        persistCurrentHostProfile()
    }

    override fun onToggleVirtualGamepad(enabled: Boolean) {
        virtualGamepadEnabled = enabled
        if (!enabled) virtualGamepadView.releaseAll()
        virtualGamepadView.visibility = if (enabled) View.VISIBLE else View.GONE
        persistCurrentHostProfile()
        Toast.makeText(
            this,
            if (enabled) "🕹️ 屏幕虚拟 Xbox 手柄已开启（支持双摇杆+多点触控）" else "屏幕虚拟手柄已关闭",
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

    override fun onCloseDrawer() = setDrawerVisible(false)

    // ==================== SURFACEVIEW & SESSION CALLBACKS ====================

    override fun surfaceCreated(holder: SurfaceHolder) {
        applySurfaceFrameRate(holder.surface, currentFps)
        videoDecoder.setSurface(holder.surface)
        session?.requestKeyframe()
        applyViewportTransform()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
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

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val input = EditText(this).apply {
            hint = "请输入电脑端显示的 6 位密码"
            setHintTextColor(UiColors.TEXT_SECONDARY)
            setTextColor(UiColors.TEXT_PRIMARY)
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 18f
            gravity = Gravity.CENTER
            background = roundedBg(UiColors.BG_CARD_ALT, 10, UiColors.BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val chkRemember = CheckBox(this).apply {
            text = "记住此电脑密码 (下次打开一键直连)"
            setTextColor(UiColors.TEXT_PRIMARY)
            isChecked = true
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(input)
        box.addView(chkRemember)

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("连接到 $hostName")
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("验证连接") { _, _ ->
                val entered = input.text.toString().trim()
                lastEnteredPin = if (chkRemember.isChecked) entered else ""
                txtLoadingTitle.text = "验证中..."
                txtLoadingSub.text = "正在核对 6 位连接密码"
                session?.submitPin(entered)
            }
            .setNegativeButton("取消") { _, _ ->
                session?.disconnect()
                finish()
            }
            .show()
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
        if (hadWeakKey && profileStore.hasSavedProfile(deviceId, hostIp, hostName)) {
            val prevW = currentMaxWidth; val prevFps = currentFps; val prevBr = currentBitrateKbps; val prevCodec = currentCodec; val prevDisp = activeDisplayId
            applyLoadedProfile(profileStore.load(deviceId, hostIp, hostName))
            mouseButtonPad.visibility = if (showMouseButtons) View.VISIBLE else View.GONE
            txtLeftHud.visibility = if (showLeftHud) View.VISIBLE else View.GONE
            virtualCursorView.setStyleAndSize(virtualCursorStyle, virtualCursorSize)
            audioPlayer.muted = !audioEnabled
            needStreamPatch = (prevW != currentMaxWidth || prevFps != currentFps || prevBr != currentBitrateKbps || prevCodec != currentCodec || prevDisp != activeDisplayId)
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

        if (needStreamPatch || wantSwitchDisp || wantHideRemoteCursor || !clipboardSyncEnabled ||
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
                matchClientHeight = if (wantMatchRes) clientLandH else null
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
            Toast.makeText(this, "🎮 检测到实体手柄，$driverTip", Toast.LENGTH_LONG).show()
        }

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
        if (!shape.visible || shape.pngBytes.isEmpty()) {
            virtualCursorView.updatePcCursorBitmap(null, 0, 0, visible = false)
            return
        }
        try {
            val bmp = BitmapFactory.decodeByteArray(shape.pngBytes, 0, shape.pngBytes.size)
            if (bmp != null) {
                virtualCursorView.updatePcCursorBitmap(bmp, shape.hotspotX, shape.hotspotY, visible = true)
            }
        } catch (_: Exception) {}
    }

    override fun onWallpaperThumbReceived(jpegBytes: ByteArray) {
        Thread({
            try {
                WallpaperCacheStore.saveJpeg(this, deviceId, hostIp, hostName, jpegBytes)
            } catch (_: Exception) {}
        }, "LanDesk-WallpaperSave").apply { isDaemon = true; start() }
    }

    override fun onHostNotice(message: String) {
        showHostNotice("⚠️ $message", 7500L)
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
                if (privacyScreenEnabled) append("\n🛡️ 隐私防窥")
                if (muteHostAudio) append("\n🔇 被控静音")
                if (virtualGamepadEnabled) append("\n🕹️ 虚拟手柄")
                if (pointerLockEnabled) append("\n🎯 视角锁定")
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
        gamepadController.releaseAll()
        fileTransferManager.shutdown()
        try { fileTransferDialog?.dismiss() } catch (_: Exception) {}
        session?.disconnect()
        videoDecoder.stop()
        audioPlayer.stop()
        super.onDestroy()
    }
}
