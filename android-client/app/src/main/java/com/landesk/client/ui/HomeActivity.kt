package com.landesk.client.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.*
import android.widget.LinearLayout.HORIZONTAL
import android.widget.LinearLayout.VERTICAL
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.landesk.client.R
import com.landesk.client.discovery.*
import com.landesk.client.protocol.PacketCodec
import com.landesk.client.protocol.ProtocolConstants
import com.landesk.client.protocol.RelayHostEntry
import com.landesk.client.protocol.RelayRendezvousClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * 网易 UU 远程风格手机端首页 & 设备详情页 (v3.5.0 液态玻璃 & 真实壁纸版):
 * - 点击卡片左侧【真实电脑壁纸缩略图】直接一键进入远程桌面；点击右侧【电脑名称/信息区】丝滑滑入二级详情页
 * - 自动读取并缓存每台 Windows 电脑的真实桌面壁纸（离线也保留缓存壁纸），多台电脑一眼区分
 * - Apple iOS 26 / Glisse 风格悬浮液态玻璃底部导航栏（实时毛玻璃 + 光学高光折射边 + 弹性液态滑块胶囊）
 * - 二级详情页支持 iOS 级视差缩放 + 弹性错峰入场过渡动画，卡片按压回弹、分组丝滑折叠
 */
class HomeActivity : ComponentActivity() {

    private enum class BottomTab { DEVICES, FAVORITES, MINE }
    private enum class DeviceFilter(val label: String) {
        ALL("全部设备"),
        ONLINE_ONLY("仅看在线"),
        FAVORITES("收藏设备")
    }

    private data class UnifiedDeviceItem(
        val deviceId: String,
        val hostName: String,
        val ip: String,
        val port: Int,
        val online: Boolean,
        val resolutionLabel: String,
        val isFavorite: Boolean,
        val savedPin: String,
        val lastConnectedMs: Long,
        val viaCloudService: Boolean,
        val macAddress: String = ""
    ) {
        val addressLabel: String get() = if (port == ProtocolConstants.DEFAULT_TCP_PORT) ip else "$ip:$port"
        val stableKey: String get() = deviceId.ifBlank { "$ip:$port" }
    }

    // Light UU Remote visual palette
    private val bgCanvas = Color.parseColor("#F2F5FA")
    private val bgCard = Color.WHITE
    private val bgSoftPill = Color.parseColor("#E8EEF7")
    private val bgAddrPill = Color.parseColor("#EFF6FF")
    private val bgAddrPillOffline = Color.parseColor("#F1F5F9")
    private val borderSubtle = Color.parseColor("#E4E9F2")
    private val txtPrimary = Color.parseColor("#111827")
    private val txtSecondary = Color.parseColor("#6B7280")
    private val txtMuted = Color.parseColor("#9CA3AF")
    private val uuBlue = Color.parseColor("#2563EB")
    private val uuGreen = Color.parseColor("#22C55E")
    private val uuAmber = Color.parseColor("#F59E0B")

    // Apple-inspired fluid easing curves
    private val easeOutQuint = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val easeInOutCubic = PathInterpolator(0.32f, 0f, 0.2f, 1f)

    private lateinit var savedStore: SavedHostStore
    private lateinit var profileStore: PerHostProfileStore
    private lateinit var scanner: LanDiscoveryScanner

    // Root switcher: main shell (scroll + floating Liquid Glass dock) vs animated Detail page
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainShell: FrameLayout
    private lateinit var detailShell: LinearLayout

    // Main Shell Views
    private lateinit var mainScrollView: ScrollView
    private lateinit var mainScrollContent: LinearLayout
    private lateinit var pageDevicesWrap: LinearLayout
    private lateinit var pageMineWrap: LinearLayout
    private lateinit var txtTopTitle: TextView
    private lateinit var btnFilterPill: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var devicesListContainer: LinearLayout
    private lateinit var mineSummaryContainer: LinearLayout
    private lateinit var liquidGlassDock: LiquidGlassDockView

    // Device Detail Shell Views
    private lateinit var detailNavBar: LinearLayout
    private lateinit var detailBody: LinearLayout
    private lateinit var detailHeroBannerFrame: FrameLayout
    private lateinit var detailTopStatusBadge: LinearLayout
    private lateinit var detailTopStatusDot: View
    private lateinit var detailTopStatusText: TextView
    private lateinit var detailTopHostName: TextView
    private lateinit var detailBtnMenu: TextView
    private lateinit var detailHeroCard: LinearLayout
    private lateinit var detailHeroThumb: WindowsDesktopThumbView
    private lateinit var detailHeroWallpaper: ImageView
    private lateinit var detailHeroCta: TextView
    private lateinit var detailActionFile: LinearLayout
    private lateinit var detailActionViewOnly: LinearLayout
    private lateinit var detailActionQuality: LinearLayout
    private lateinit var detailActionMore: LinearLayout
    private lateinit var detailAddrSection: LinearLayout
    private lateinit var detailAddressText: TextView
    private lateinit var detailMetaText: TextView
    private lateinit var detailWolBtn: TextView
    private lateinit var detailConnectBtn: TextView
    private lateinit var detailProfSection: LinearLayout
    private lateinit var detailProfileSummary: TextView
    private lateinit var detailResetProfileBtn: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cloudPollInFlight = AtomicBoolean(false)
    private val wallpaperFetchLastMs = ConcurrentHashMap<String, Long>()
    private val wallpaperEpoch = AtomicInteger(0)
    private var isResumedActive = false
    private var isDetailTransitioning = false
    private var isTabletDevice = false

    private var currentTab = BottomTab.DEVICES
    private var currentFilter = DeviceFilter.ALL
    private var onlineExpanded = true
    private var offlineExpanded = true
    private var activeDetailDevice: UnifiedDeviceItem? = null

    private var discoveredHosts: List<DiscoveredHost> = emptyList()
    private var cloudOnlineHosts: List<RelayHostEntry> = emptyList()
    private var lastDevicesRenderSignature: String = ""
    private var lastMineRenderSignature: String = ""
    private var didInitialCardStagger = false

    private val autoPollRunnable = object : Runnable {
        override fun run() {
            if (!isResumedActive) return
            refreshCloudOnlineHostsAsync()
            mainHandler.postDelayed(this, 4500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isTabletDevice = resources.configuration.smallestScreenWidthDp >= 600
        // Phone keeps sleek portrait orientation; Tablet (e.g., Xiaomi Pad 6 Max) seamlessly supports Landscape & Portrait!
        requestedOrientation = if (isTabletDevice) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        savedStore = SavedHostStore(this)
        profileStore = PerHostProfileStore(this)

        configureLightSystemBars()
        applyMaxRefreshRateForHomeUi()
        setContentView(buildRootUi())
        applyResponsiveLayoutMetrics()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeDetailDevice != null) {
                    closeDeviceDetail()
                } else if (currentTab != BottomTab.DEVICES) {
                    switchBottomTab(BottomTab.DEVICES, animate = true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        scanner = LanDiscoveryScanner(this) { hosts ->
            discoveredHosts = hosts
            fetchWallpapersForOnlineHostsAsync(hosts)
            renderAll()
        }
        switchBottomTab(BottomTab.DEVICES, animate = false)
    }

    private fun configureLightSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        @Suppress("DEPRECATION")
        window.statusBarColor = bgCanvas
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgCanvas
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
    }

    private fun applyMaxRefreshRateForHomeUi() {
        try {
            val disp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) display else {
                @Suppress("DEPRECATION") windowManager.defaultDisplay
            }
            if (disp != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                val cur = disp.mode
                val best = disp.supportedModes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                    ?: disp.supportedModes.maxByOrNull { it.refreshRate }
                if (best != null) {
                    val lp = window.attributes
                    lp.preferredDisplayModeId = best.modeId
                    lp.preferredRefreshRate = best.refreshRate
                    window.attributes = lp
                }
            }
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        isResumedActive = true
        scanner.start()
        scanner.triggerImmediateProbe()
        refreshCloudOnlineHostsAsync()
        // Force refresh render signature in case a remote session saved a new wallpaper or profile!
        lastDevicesRenderSignature = ""
        lastMineRenderSignature = ""
        mainHandler.removeCallbacks(autoPollRunnable)
        mainHandler.postDelayed(autoPollRunnable, 4500L)
        renderAll()
    }

    override fun onPause() {
        super.onPause()
        isResumedActive = false
        mainHandler.removeCallbacks(autoPollRunnable)
        scanner.stop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isTabletDevice = newConfig.smallestScreenWidthDp >= 600
        applyResponsiveLayoutMetrics()
        lastDevicesRenderSignature = ""
        renderAll()
    }

    /**
     * Responsive Phone + Tablet (Xiaomi Pad 6 Max 14" Landscape & Portrait) layout metrics:
     * - Phone: full-bleed portrait cards with 16dp side margin & floating bottom Liquid Glass dock
     * - Tablet Landscape (sw >= 600dp, width >= 720dp): centered 860dp editorial canvas matching UU Pad layout,
     *   panoramic 340dp hero wallpaper card, and sleek centered 420dp floating Liquid Glass dock!
     */
    private fun applyResponsiveLayoutMetrics() {
        val screenWdp = resources.configuration.screenWidthDp
        val isLandscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val sidePadDp = when {
            isTabletDevice && screenWdp >= 720 -> ((screenWdp - 860) / 2).coerceAtLeast(56)
            isTabletDevice -> 32
            else -> 16
        }
        val sidePadPx = dp(sidePadDp)

        mainScrollContent.setPadding(sidePadPx, dp(if (isTabletDevice) 20 else 14), sidePadPx, dp(108))

        val dockLp = liquidGlassDock.layoutParams as FrameLayout.LayoutParams
        if (isTabletDevice) {
            dockLp.width = dp(420)
            dockLp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            dockLp.leftMargin = 0
            dockLp.rightMargin = 0
            dockLp.bottomMargin = dp(16)
        } else {
            dockLp.width = ViewGroup.LayoutParams.MATCH_PARENT
            dockLp.gravity = Gravity.BOTTOM
            dockLp.leftMargin = dp(22)
            dockLp.rightMargin = dp(22)
            dockLp.bottomMargin = dp(14)
        }
        liquidGlassDock.layoutParams = dockLp

        detailNavBar.setPadding(sidePadPx - dp(6), dp(if (isTabletDevice) 16 else 12), sidePadPx - dp(4), dp(12))
        detailBody.setPadding(sidePadPx, dp(6), sidePadPx, dp(32))

        val heroH = when {
            isTabletDevice && isLandscapeNow -> dp(340)
            isTabletDevice -> dp(268)
            else -> dp(200)
        }
        (detailHeroBannerFrame.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.height != heroH) {
                lp.height = heroH
                detailHeroBannerFrame.layoutParams = lp
            }
        }
        (detailHeroThumb.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.height = heroH
            detailHeroThumb.layoutParams = lp
        }
        (detailHeroWallpaper.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.height = heroH
            detailHeroWallpaper.layoutParams = lp
        }
    }

    private fun refreshCloudOnlineHostsAsync() {
        val prefs = savedStore.loadRelayPrefs()
        if (prefs.serverHost.isBlank() || prefs.accessToken.isBlank()) {
            if (cloudOnlineHosts.isNotEmpty()) {
                cloudOnlineHosts = emptyList()
                renderAll()
            }
            return
        }
        if (!cloudPollInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val (list, err) = RelayRendezvousClient.fetchOnlineHosts(
                    prefs.serverHost,
                    prefs.serverPort,
                    prefs.accessToken
                )
                if (err == null) {
                    runOnUiThread {
                        cloudOnlineHosts = list
                        renderAll()
                    }
                }
            } finally {
                cloudPollInFlight.set(false)
            }
        }, "LanDesk-OnlinePoll").apply { isDaemon = true; start() }
    }

    private fun fetchWallpapersForOnlineHostsAsync(hosts: List<DiscoveredHost>) {
        if (hosts.isEmpty()) return
        val now = System.currentTimeMillis()
        val wifiFactory = LanDiscoveryScanner.getWifiNetworkAndIp(this).first?.socketFactory
        for (h in hosts) {
            val key = "${h.ip}:${h.port}"
            val last = wallpaperFetchLastMs[key] ?: 0L
            // Refresh each online LAN host's real desktop wallpaper every 45s (or immediately if not cached yet)
            val hasCached = WallpaperCacheStore.getBitmap(this, h.deviceId, h.ip, h.hostName) != null
            val cooldown = if (hasCached) 45_000L else 6_000L
            if (now - last < cooldown) continue
            wallpaperFetchLastMs[key] = now

            Thread({
                val jpeg = PacketCodec.fetchWallpaperThumbFromLan(h.ip, h.port, wifiFactory, timeoutMs = 2600)
                if (jpeg != null) {
                    val bmp = WallpaperCacheStore.saveJpeg(this, h.deviceId, h.ip, h.hostName, jpeg)
                    if (bmp != null) {
                        wallpaperEpoch.incrementAndGet()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                lastDevicesRenderSignature = ""
                                renderAll()
                            }
                        }
                    }
                }
            }, "LanDesk-WpFetch-${h.ip}").apply { isDaemon = true; start() }
        }
    }

    // ==================== BUILD ROOT UI (MAIN SHELL + DETAIL PAGE) ====================

    private fun buildRootUi(): View {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(bgCanvas)
        }

        mainShell = buildMainShell()
        detailShell = buildDetailShell().apply {
            visibility = View.GONE
            elevation = dp(18).toFloat()
        }

        rootFrame.addView(mainShell, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rootFrame.addView(detailShell, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return rootFrame
    }

    private fun buildMainShell(): FrameLayout {
        val shell = FrameLayout(this).apply {
            setBackgroundColor(bgCanvas)
            clipChildren = false
        }

        // Scrollable content extends full height underneath the floating Liquid Glass dock!
        mainScrollView = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        mainScrollContent = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(104))
        }
        mainScrollView.addView(mainScrollContent, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        shell.addView(mainScrollView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // --- Devices Page Content ---
        pageDevicesWrap = LinearLayout(this).apply { orientation = VERTICAL }

        val topBar = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        txtTopTitle = TextView(this).apply {
            text = "可控设备"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            maxLines = 1
        }
        topBar.addView(txtTopTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        btnFilterPill = TextView(this).apply {
            text = "⊞ 全部设备"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            gravity = Gravity.CENTER
            background = lightRoundedBg(bgSoftPill, 18)
            setPadding(dp(13), dp(7), dp(13), dp(7))
            attachSpringPress(this, 0.94f)
            setOnClickListener {
                currentFilter = when (currentFilter) {
                    DeviceFilter.ALL -> DeviceFilter.ONLINE_ONLY
                    DeviceFilter.ONLINE_ONLY -> DeviceFilter.FAVORITES
                    DeviceFilter.FAVORITES -> DeviceFilter.ALL
                }
                btnFilterPill.text = "⊞ ${currentFilter.label}"
                animateListTransition()
                lastDevicesRenderSignature = ""
                renderAll()
            }
        }
        topBar.addView(btnFilterPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(8) })

        btnRefresh = TextView(this).apply {
            text = "↻"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            gravity = Gravity.CENTER
            background = lightRoundedBg(bgSoftPill, 17)
            attachSpringPress(this, 0.90f)
            setOnClickListener {
                it.animate().rotationBy(360f).setDuration(480).setInterpolator(easeOutQuint).start()
                wallpaperFetchLastMs.clear()
                scanner.triggerImmediateProbe()
                refreshCloudOnlineHostsAsync()
                fetchWallpapersForOnlineHostsAsync(discoveredHosts)
                Toast.makeText(this@HomeActivity, "正在刷新在线电脑与壁纸...", Toast.LENGTH_SHORT).show()
            }
        }
        topBar.addView(btnRefresh, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(8) })

        val btnAddIp = TextView(this).apply {
            text = "＋"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uuBlue)
            gravity = Gravity.CENTER
            background = lightRoundedBg(bgAddrPill, 17, Color.parseColor("#BFDBFE"))
            attachSpringPress(this, 0.90f)
            setOnClickListener { showManualConnectDialog() }
        }
        topBar.addView(btnAddIp, LinearLayout.LayoutParams(dp(34), dp(34)))

        pageDevicesWrap.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        devicesListContainer = LinearLayout(this).apply { orientation = VERTICAL }
        pageDevicesWrap.addView(devicesListContainer)
        mainScrollContent.addView(pageDevicesWrap)

        // --- Mine / Settings Tab Content ---
        pageMineWrap = LinearLayout(this).apply {
            orientation = VERTICAL
            visibility = View.GONE
        }
        mineSummaryContainer = LinearLayout(this).apply { orientation = VERTICAL }
        pageMineWrap.addView(mineSummaryContainer)
        mainScrollContent.addView(pageMineWrap)

        // --- Whisper-light bottom vignette so scrolling wallpaper cards refract vividly through the Liquid Glass dock! ---
        val bottomAura = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#38F2F5FA"), Color.parseColor("#6CF2F5FA"))
            )
            isClickable = false
            isFocusable = false
        }
        shell.addView(bottomAura, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88), Gravity.BOTTOM))

        // --- kubai087/glasswork Live Refracting Liquid Glass Bottom Dock ---
        liquidGlassDock = LiquidGlassDockView(
            context = this,
            items = listOf(
                FlatIcon.HOME_DEVICES to "我的设备",
                FlatIcon.HOME_FAVORITE to "收藏",
                FlatIcon.HOME_MINE to "我的"
            )
        ) { idx ->
            val target = when (idx) {
                0 -> BottomTab.DEVICES
                1 -> BottomTab.FAVORITES
                else -> BottomTab.MINE
            }
            switchBottomTab(target, animate = true)
        }
        shell.addView(
            liquidGlassDock,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64), Gravity.BOTTOM).apply {
                leftMargin = dp(22)
                rightMargin = dp(22)
                bottomMargin = dp(14)
            }
        )

        // Max-FPS VSync-paced cropped bottom-strip backdrop capture for Glisse Liquid Glass Dock (~0.5ms/frame -> locked 120 FPS!)
        var dockBufA: Bitmap? = null
        var dockBufB: Bitmap? = null
        var useDockA = true
        var dockBackdropGen = 0L
        var dockCapturePending = false
        val dockCanvas = Canvas()
        fun performDockBackdropCapture() {
            dockCapturePending = false
            val sw = mainScrollView.width
            val sh = mainScrollView.height
            if (sw < 32 || sh < 32 || liquidGlassDock.visibility != View.VISIBLE || liquidGlassDock.height <= 0) return

            // Capture ONLY the vertical band around the floating dock (dock ± 36dp) -> 8x faster than full-screen redraw!
            val padY = dp(36).toFloat()
            val bandTop = (liquidGlassDock.top - padY).coerceIn(0f, (sh - 32).toFloat())
            val bandBottom = (liquidGlassDock.bottom + padY).coerceIn(bandTop + 32f, sh.toFloat())
            val bandH = bandBottom - bandTop

            val scale = 0.60f
            val bw = (sw * scale).toInt().coerceIn(256, 680)
            val bh = (bandH * scale).toInt().coerceIn(96, 260)
            val cur = if (useDockA) dockBufA else dockBufB
            val bmp = if (cur != null && !cur.isRecycled && cur.width == bw && cur.height == bh) {
                cur
            } else {
                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
                    if (useDockA) dockBufA = it else dockBufB = it
                }
            }
            useDockA = !useDockA

            dockCanvas.setBitmap(bmp)
            dockCanvas.drawColor(bgCanvas)
            val save = dockCanvas.save()
            val sx = bw.toFloat() / sw.toFloat()
            val sy = bh.toFloat() / bandH
            dockCanvas.scale(sx, sy)
            dockCanvas.translate(0f, -bandTop)
            mainScrollView.draw(dockCanvas)
            dockCanvas.restoreToCount(save)

            val shader = GlassworkToneAdapter.createLinearBitmapShader(bmp)
            liquidGlassDock.updateLiveBackdrop(
                LiveGlassBackdropSnapshot(
                    bitmap = bmp,
                    shader = shader,
                    videoRectInRoot = RectF(0f, bandTop, sw.toFloat(), bandBottom),
                    generation = ++dockBackdropGen
                )
            )
        }
        fun scheduleDockBackdropOnVsync() {
            if (dockCapturePending) return
            dockCapturePending = true
            android.view.Choreographer.getInstance().postFrameCallback { performDockBackdropCapture() }
        }
        mainScrollView.setOnScrollChangeListener { _, _, _, _, _ -> scheduleDockBackdropOnVsync() }
        mainScrollContent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleDockBackdropOnVsync() }
        liquidGlassDock.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleDockBackdropOnVsync() }

        return shell
    }

    // ==================== BUILD UU-STYLE DEVICE DETAIL SHELL ====================

    private fun buildDetailShell(): LinearLayout {
        val shell = LinearLayout(this).apply {
            orientation = VERTICAL
            setBackgroundColor(bgCanvas)
            isClickable = true
        }

        // Top Navigation Bar:  <  [● 在线]  Windows PC   ⋮
        detailNavBar = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(12), dp(12), dp(12))
        }
        val navBar = detailNavBar
        val btnBack = TextView(this).apply {
            text = "‹"
            textSize = 30f
            setTextColor(txtPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(10), dp(2))
            attachSpringPress(this, 0.88f)
            setOnClickListener { closeDeviceDetail() }
        }
        navBar.addView(btnBack)

        detailTopStatusBadge = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lightRoundedBg(Color.parseColor("#181C24"), 13)
            setPadding(dp(9), dp(4), dp(10), dp(4))
        }
        detailTopStatusDot = View(this).apply {
            background = lightRoundedBg(uuGreen, 4)
        }
        detailTopStatusBadge.addView(detailTopStatusDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(5) })
        detailTopStatusText = TextView(this).apply {
            text = "在线"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        detailTopStatusBadge.addView(detailTopStatusText)
        navBar.addView(detailTopStatusBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(10)
        })

        detailTopHostName = TextView(this).apply {
            text = "Windows PC"
            textSize = 18.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        navBar.addView(detailTopHostName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })

        detailBtnMenu = TextView(this).apply {
            text = "⋮"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            gravity = Gravity.CENTER
            attachSpringPress(this, 0.90f)
            setOnClickListener { activeDetailDevice?.let { showDeviceMoreMenu(it) } }
        }
        navBar.addView(detailBtnMenu, LinearLayout.LayoutParams(dp(36), dp(36)))
        shell.addView(navBar)

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        detailBody = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        val body = detailBody
        scroll.addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        shell.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // --- Hero Preview + 4 Action Icons Card ---
        detailHeroCard = LinearLayout(this).apply {
            orientation = VERTICAL
            background = lightRoundedBg(bgCard, 18, borderSubtle)
            elevation = dp(2).toFloat()
            outlineProvider = RoundedOutlineProvider(dp(18).toFloat())
            clipToOutline = true
        }

        detailHeroBannerFrame = FrameLayout(this)
        val heroBannerFrame = detailHeroBannerFrame
        detailHeroThumb = WindowsDesktopThumbView(this, isHero = true)
        heroBannerFrame.addView(detailHeroThumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))

        // Real PC Desktop Wallpaper layer (shown whenever captured/cached!)
        detailHeroWallpaper = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        heroBannerFrame.addView(detailHeroWallpaper, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))

        // Bottom dark gradient overlay with crisp centered 「进入桌面 ›」
        val bottomScrim = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#B0050A14"), Color.parseColor("#E6060B16"))
            )
        }
        detailHeroCta = TextView(this).apply {
            text = "进入桌面  ›"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        bottomScrim.addView(detailHeroCta, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        heroBannerFrame.addView(bottomScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64), Gravity.BOTTOM))

        attachSpringPress(heroBannerFrame, 0.975f)
        heroBannerFrame.setOnClickListener {
            activeDetailDevice?.let { connectDeviceDirect(it) }
        }
        detailHeroCard.addView(heroBannerFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))

        // 4-Column Quick Action Row below preview (Crisp Flat Monochrome Vector Icons matching Pad Screenshot 2!)
        val actionsRow = LinearLayout(this).apply {
            orientation = HORIZONTAL
            setBackgroundColor(bgCard)
            setPadding(dp(6), dp(15), dp(6), dp(15))
        }
        detailActionFile = buildDetailActionBtn(FlatIcon.FILE_TRANSFER, "文件传输") {
            activeDetailDevice?.let { connectDeviceDirect(it, openFileTransfer = true) }
        }
        detailActionViewOnly = buildDetailActionBtn(FlatIcon.VIEW_ONLY, "观看模式") {
            activeDetailDevice?.let { connectDeviceDirect(it, startViewOnly = true) }
        }
        detailActionQuality = buildDetailActionBtn(FlatIcon.QUALITY_SLIDERS, "画质预设") {
            activeDetailDevice?.let { showQuickProfileDialog(it) }
        }
        detailActionMore = buildDetailActionBtn(FlatIcon.MORE_GRID, "更多") {
            activeDetailDevice?.let { showDeviceMoreMenu(it) }
        }
        for (btn in listOf(detailActionFile, detailActionViewOnly, detailActionQuality, detailActionMore)) {
            actionsRow.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        detailHeroCard.addView(actionsRow)
        body.addView(detailHeroCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(18)
        })

        // --- Default Connection Address Section ---
        detailAddrSection = LinearLayout(this).apply { orientation = VERTICAL }
        detailAddrSection.addView(TextView(this).apply {
            text = "默认连接地址"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            setPadding(dp(2), 0, 0, dp(10))
        })

        val addrCard = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lightRoundedBg(bgCard, 16, borderSubtle)
            setPadding(dp(16), dp(14), dp(14), dp(14))
            attachSpringPress(this, 0.975f)
            setOnClickListener { activeDetailDevice?.let { connectDeviceDirect(it) } }
        }
        val addrInfo = LinearLayout(this).apply { orientation = VERTICAL }
        detailAddressText = TextView(this).apply {
            text = "192.168.1.100:21118"
            textSize = 15.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(uuBlue)
        }
        detailMetaText = TextView(this).apply {
            text = "点击地址直接进入桌面"
            textSize = 12f
            setTextColor(txtSecondary)
            setPadding(0, dp(4), 0, 0)
        }
        addrInfo.addView(detailAddressText)
        addrInfo.addView(detailMetaText)
        addrCard.addView(addrInfo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })

        detailWolBtn = TextView(this).apply {
            text = "⚡ 开机"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#B45309"))
            gravity = Gravity.CENTER
            background = lightRoundedBg(Color.parseColor("#FEF3C7"), 11, Color.parseColor("#FCD34D"))
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
            attachSpringPress(this, 0.94f)
            setOnClickListener { activeDetailDevice?.let { triggerWakeOnLan(it) } }
        }
        addrCard.addView(detailWolBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })

        detailConnectBtn = TextView(this).apply {
            text = "立即连接"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = lightRoundedBg(uuBlue, 11)
            setPadding(dp(15), 0, dp(15), 0)
            attachSpringPress(this, 0.94f)
            setOnClickListener { activeDetailDevice?.let { connectDeviceDirect(it) } }
        }
        addrCard.addView(detailConnectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        detailAddrSection.addView(addrCard)
        body.addView(detailAddrSection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // --- Saved Per-PC Profile Summary Card ---
        detailProfSection = LinearLayout(this).apply { orientation = VERTICAL }
        detailProfSection.addView(TextView(this).apply {
            text = "已为该电脑记住的远控配置"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            setPadding(dp(2), 0, 0, dp(10))
        })

        val profCard = LinearLayout(this).apply {
            orientation = VERTICAL
            background = lightRoundedBg(bgCard, 16, borderSubtle)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        detailProfileSummary = TextView(this).apply {
            text = "正在加载配置..."
            textSize = 13f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(txtPrimary)
        }
        profCard.addView(detailProfileSummary)

        val profBtns = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        val btnEditProf = TextView(this).apply {
            text = "修改预设"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uuBlue)
            background = lightRoundedBg(bgAddrPill, 9)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            attachSpringPress(this, 0.94f)
            setOnClickListener { activeDetailDevice?.let { showQuickProfileDialog(it) } }
        }
        profBtns.addView(btnEditProf, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })

        detailResetProfileBtn = TextView(this).apply {
            text = "恢复默认"
            textSize = 12.5f
            setTextColor(txtSecondary)
            background = lightRoundedBg(bgSoftPill, 9)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            attachSpringPress(this, 0.94f)
            setOnClickListener {
                val dev = activeDetailDevice ?: return@setOnClickListener
                profileStore.save(dev.deviceId, dev.ip, HostProfile(), dev.hostName)
                bindDetailView(dev)
                Toast.makeText(this@HomeActivity, "已恢复 ${dev.hostName} 为默认画质与操控配置", Toast.LENGTH_SHORT).show()
            }
        }
        profBtns.addView(detailResetProfileBtn)
        profCard.addView(profBtns)
        detailProfSection.addView(profCard)
        body.addView(detailProfSection)

        return shell
    }

    private fun buildDetailActionBtn(icon: FlatIcon, label: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            attachSpringPress(this, 0.91f)
            setOnClickListener { onClick() }
            addView(
                FlatIconView(context, icon, Color.parseColor("#334155"), 1.75f),
                LinearLayout.LayoutParams(dp(23), dp(23))
            )
            addView(TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(txtPrimary)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(7), 0, 0)
            })
        }
    }

    // ==================== TAB & FLUID PAGE TRANSITIONS ====================

    private fun switchBottomTab(tab: BottomTab, animate: Boolean = true) {
        val tabIndex = when (tab) {
            BottomTab.DEVICES -> 0
            BottomTab.FAVORITES -> 1
            BottomTab.MINE -> 2
        }
        val changed = tab != currentTab
        currentTab = tab
        liquidGlassDock.selectTab(tabIndex, animate = animate, notify = false)

        val targetView: View = when (tab) {
            BottomTab.DEVICES -> {
                pageDevicesWrap.visibility = View.VISIBLE
                pageMineWrap.visibility = View.GONE
                txtTopTitle.text = "可控设备"
                btnFilterPill.visibility = View.VISIBLE
                btnFilterPill.text = "⊞ ${currentFilter.label}"
                pageDevicesWrap
            }
            BottomTab.FAVORITES -> {
                pageDevicesWrap.visibility = View.VISIBLE
                pageMineWrap.visibility = View.GONE
                txtTopTitle.text = "收藏设备"
                btnFilterPill.visibility = View.GONE
                pageDevicesWrap
            }
            BottomTab.MINE -> {
                pageDevicesWrap.visibility = View.GONE
                pageMineWrap.visibility = View.VISIBLE
                pageMineWrap
            }
        }

        lastDevicesRenderSignature = ""
        renderAll()

        if (animate && changed) {
            mainScrollView.scrollTo(0, 0)
            targetView.animate().cancel()
            targetView.alpha = 0.25f
            targetView.translationY = dp(12).toFloat()
            targetView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(240)
                .setInterpolator(easeOutQuint)
                .start()
        }
    }

    /**
     * Fluid Apple iOS-style secondary detail transition:
     * - mainShell recedes smoothly with subtle parallax slide & scale-down
     * - detailShell glides in smoothly from the right with staggered card reveal!
     */
    private fun openDeviceDetail(item: UnifiedDeviceItem) {
        if (isDetailTransitioning) return
        activeDetailDevice = item
        bindDetailView(item)

        val w = rootFrame.width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat()
        isDetailTransitioning = true

        detailShell.animate().cancel()
        mainShell.animate().cancel()
        detailShell.visibility = View.VISIBLE
        detailShell.translationX = w * 0.30f
        detailShell.alpha = 0f
        detailShell.scaleX = 0.975f
        detailShell.scaleY = 0.975f

        mainShell.animate()
            .translationX(-w * 0.08f)
            .scaleX(0.955f)
            .scaleY(0.955f)
            .alpha(0.68f)
            .setDuration(320)
            .setInterpolator(easeOutQuint)
            .start()

        detailShell.animate()
            .translationX(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320)
            .setInterpolator(easeOutQuint)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    detailShell.animate().setListener(null)
                    if (activeDetailDevice != null) {
                        mainShell.visibility = View.INVISIBLE
                    }
                    isDetailTransitioning = false
                }
            })
            .start()

        // Crisp staggered spring reveal of the 3 detail sections
        val staggerSections = listOf(detailHeroCard, detailAddrSection, detailProfSection)
        staggerSections.forEachIndexed { idx, v ->
            v.animate().cancel()
            v.alpha = 0f
            v.translationY = dp(18).toFloat()
            v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(45L + idx * 55L)
                .setDuration(310)
                .setInterpolator(easeOutQuint)
                .start()
        }
    }

    private fun closeDeviceDetail() {
        if (activeDetailDevice == null) return
        val w = rootFrame.width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat()
        activeDetailDevice = null
        isDetailTransitioning = true

        detailShell.animate().cancel()
        mainShell.animate().cancel()
        mainShell.visibility = View.VISIBLE

        mainShell.animate()
            .translationX(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(270)
            .setInterpolator(easeOutQuint)
            .start()

        detailShell.animate()
            .translationX(w * 0.34f)
            .alpha(0f)
            .scaleX(0.965f)
            .scaleY(0.965f)
            .setDuration(250)
            .setInterpolator(easeInOutCubic)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    detailShell.animate().setListener(null)
                    if (activeDetailDevice == null) {
                        detailShell.visibility = View.GONE
                        detailShell.translationX = 0f
                        detailShell.alpha = 1f
                        detailShell.scaleX = 1f
                        detailShell.scaleY = 1f
                    }
                    isDetailTransitioning = false
                    renderAll()
                }
            })
            .start()
    }

    private fun animateListTransition() {
        try {
            val tr = AutoTransition().apply {
                duration = 220
                interpolator = DecelerateInterpolator()
            }
            TransitionManager.beginDelayedTransition(devicesListContainer, tr)
        } catch (_: Exception) {}
    }

    private fun attachSpringPress(view: View, pressedScale: Float = 0.965f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(90)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(210)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .start()
                }
            }
            false
        }
    }

    // ==================== UNIFIED DEVICE AGGREGATION ====================

    private fun buildUnifiedDevices(): List<UnifiedDeviceItem> {
        val saved = savedStore.loadAll()
        val result = mutableListOf<UnifiedDeviceItem>()
        val usedIps = mutableSetOf<String>()
        val usedIds = mutableSetOf<String>()

        // 1. Same-network online computers ALWAYS take priority -> direct zero-latency connection
        for (d in discoveredHosts) {
            val match = saved.firstOrNull {
                (d.deviceId.isNotEmpty() && it.deviceId == d.deviceId) || it.ip == d.ip
            }
            usedIps.add(d.ip)
            if (d.deviceId.isNotEmpty()) usedIds.add(d.deviceId)
            result.add(
                UnifiedDeviceItem(
                    deviceId = d.deviceId,
                    hostName = d.hostName,
                    ip = d.ip,
                    port = d.port,
                    online = true,
                    resolutionLabel = "${d.screenWidth}×${d.screenHeight}",
                    isFavorite = match?.isFavorite == true,
                    savedPin = match?.savedPin ?: "",
                    lastConnectedMs = match?.lastConnectedMs ?: 0L,
                    viaCloudService = false,
                    macAddress = d.macAddress.ifBlank { match?.macAddress ?: "" }
                )
            )
            // Silently learn & persist physical MAC address on first LAN discovery so WOL works automatically!
            if (d.macAddress.isNotBlank() && match != null && match.macAddress.isBlank()) {
                savedStore.updateMacAddress(d.deviceId, d.hostName, d.ip, d.port, d.macAddress)
            }
        }

        // 2. Online computers synced via built-in background service (5G / external network!)
        for (ch in cloudOnlineHosts) {
            if (ch.deviceId.isNotEmpty() && usedIds.contains(ch.deviceId)) continue
            val firstEp = ch.lanEndpoints.firstOrNull() ?: ""
            val epParts = firstEp.split(":")
            val lanIp = epParts.getOrNull(0)?.ifBlank { ch.publicIp } ?: ch.publicIp
            val lanPort = epParts.getOrNull(1)?.toIntOrNull() ?: ProtocolConstants.DEFAULT_TCP_PORT
            if (lanIp.isNotEmpty() && usedIps.contains(lanIp)) continue

            val match = saved.firstOrNull {
                (ch.deviceId.isNotEmpty() && it.deviceId == ch.deviceId) ||
                    (lanIp.isNotEmpty() && it.ip == lanIp) ||
                    (it.deviceId.isBlank() && it.hostName.equals(ch.hostName, ignoreCase = true))
            }
            if (ch.deviceId.isNotEmpty()) usedIds.add(ch.deviceId)
            if (lanIp.isNotEmpty()) usedIps.add(lanIp)

            result.add(
                UnifiedDeviceItem(
                    deviceId = ch.deviceId,
                    hostName = ch.hostName,
                    ip = lanIp.ifBlank { ch.publicIp },
                    port = lanPort,
                    online = true,
                    resolutionLabel = "${ch.screenWidth}×${ch.screenHeight}",
                    isFavorite = match?.isFavorite == true,
                    savedPin = match?.savedPin ?: "",
                    lastConnectedMs = match?.lastConnectedMs ?: 0L,
                    viaCloudService = true,
                    macAddress = ch.macAddress.ifBlank { match?.macAddress ?: "" }
                )
            )
        }

        // 3. Previously connected computers currently offline (keep distinct IPs visible even if same hostname!)
        for (s in saved) {
            if (usedIps.contains(s.ip)) continue
            if (s.deviceId.isNotEmpty() && usedIds.contains(s.deviceId)) continue
            usedIps.add(s.ip)
            result.add(
                UnifiedDeviceItem(
                    deviceId = s.deviceId,
                    hostName = s.hostName,
                    ip = s.ip,
                    port = s.port,
                    online = false,
                    resolutionLabel = "",
                    isFavorite = s.isFavorite,
                    savedPin = s.savedPin,
                    lastConnectedMs = s.lastConnectedMs,
                    viaCloudService = false,
                    macAddress = s.macAddress
                )
            )
        }

        return result.sortedWith(
            compareByDescending<UnifiedDeviceItem> { it.online }
                .thenByDescending { it.isFavorite }
                .thenByDescending { it.lastConnectedMs }
                .thenBy { it.hostName.lowercase() }
        )
    }

    // ==================== RENDER LISTS, DETAIL & MINE TAB ====================

    private fun renderAll() {
        val all = buildUnifiedDevices()

        // Keep Device Detail live-synced if currently open
        activeDetailDevice?.let { openDev ->
            val updated = all.firstOrNull {
                (openDev.deviceId.isNotEmpty() && it.deviceId == openDev.deviceId) || it.ip == openDev.ip
            }
            if (updated != null) {
                activeDetailDevice = updated
                bindDetailView(updated)
            }
        }

        renderDevicesPage(all)
        renderMinePage(all)
    }

    private fun renderDevicesPage(all: List<UnifiedDeviceItem>) {
        val filtered = when {
            currentTab == BottomTab.FAVORITES -> all.filter { it.isFavorite }
            currentFilter == DeviceFilter.ONLINE_ONLY -> all.filter { it.online }
            currentFilter == DeviceFilter.FAVORITES -> all.filter { it.isFavorite }
            else -> all
        }

        val sig = buildString {
            append(currentTab.name).append('|').append(currentFilter.name)
            append('|').append(onlineExpanded).append('|').append(offlineExpanded)
            append('|').append(wallpaperEpoch.get())
            for (d in filtered) {
                append(';').append(d.deviceId).append(',').append(d.hostName).append(',')
                    .append(d.ip).append(':').append(d.port).append(',')
                    .append(d.online).append(',').append(d.isFavorite).append(',').append(d.resolutionLabel)
                    .append(',').append(d.macAddress)
            }
        }
        if (sig == lastDevicesRenderSignature) return
        lastDevicesRenderSignature = sig

        devicesListContainer.removeAllViews()

        val onlineList = filtered.filter { it.online }
        val offlineList = filtered.filter { !it.online }

        if (filtered.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = lightRoundedBg(bgCard, 18, borderSubtle)
                setPadding(dp(20), dp(32), dp(20), dp(28))
            }
            emptyCard.addView(TextView(this).apply {
                text = if (currentTab == BottomTab.FAVORITES) "暂无收藏设备" else "暂未检测到在线电脑"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(txtPrimary)
            })
            emptyCard.addView(TextView(this).apply {
                text = if (currentTab == BottomTab.FAVORITES) {
                    "在设备卡片或详情页点击「☆」即可置顶收藏。"
                } else {
                    "请确认电脑已开机运行 LanDesk，开机上线后将自动出现在这里；也可点击右上角「＋」输入电脑 IP 直连。"
                }
                textSize = 13f
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(txtSecondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(18))
            })
            if (currentTab != BottomTab.FAVORITES) {
                emptyCard.addView(TextView(this).apply {
                    text = "＋ 输入电脑 IP 手动连接"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = lightRoundedBg(uuBlue, 11)
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    attachSpringPress(this, 0.95f)
                    setOnClickListener { showManualConnectDialog() }
                })
            }
            devicesListContainer.addView(emptyCard)
            return
        }

        val shouldStagger = !didInitialCardStagger
        var cardOrder = 0

        // --- Group 1: 在线设备 N ^ ---
        if (onlineList.isNotEmpty() || currentFilter != DeviceFilter.FAVORITES) {
            devicesListContainer.addView(buildGroupHeader("在线设备", onlineList.size, onlineExpanded) {
                onlineExpanded = !onlineExpanded
                animateListTransition()
                lastDevicesRenderSignature = ""
                renderAll()
            })
            if (onlineExpanded) {
                if (onlineList.isEmpty()) {
                    devicesListContainer.addView(TextView(this).apply {
                        text = "当前暂无在线电脑，正在自动搜索..."
                        textSize = 12.5f
                        setTextColor(txtMuted)
                        background = lightRoundedBg(bgCard, 14, borderSubtle)
                        setPadding(dp(16), dp(14), dp(16), dp(14))
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(16)
                    })
                } else {
                    for ((idx, item) in onlineList.withIndex()) {
                        val card = buildUuDeviceCard(item)
                        devicesListContainer.addView(
                            card,
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = if (idx == onlineList.lastIndex) dp(18) else dp(11)
                            }
                        )
                        if (shouldStagger) {
                            animateCardEntrance(card, cardOrder++)
                        }
                    }
                }
            }
        }

        // --- Group 2: 离线设备 N ^ ---
        if (offlineList.isNotEmpty()) {
            devicesListContainer.addView(buildGroupHeader("离线设备", offlineList.size, offlineExpanded) {
                offlineExpanded = !offlineExpanded
                animateListTransition()
                lastDevicesRenderSignature = ""
                renderAll()
            })
            if (offlineExpanded) {
                for ((idx, item) in offlineList.withIndex()) {
                    val card = buildUuDeviceCard(item)
                    devicesListContainer.addView(
                        card,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = if (idx == offlineList.lastIndex) dp(8) else dp(11)
                        }
                    )
                    if (shouldStagger) {
                        animateCardEntrance(card, cardOrder++)
                    }
                }
            }
        }

        if (shouldStagger && cardOrder > 0) {
            didInitialCardStagger = true
        }
    }

    private fun animateCardEntrance(card: View, index: Int) {
        card.alpha = 0f
        card.translationY = dp(14).toFloat()
        card.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay((index * 42L).coerceAtMost(240L))
            .setDuration(290)
            .setInterpolator(easeOutQuint)
            .start()
    }

    private fun buildGroupHeader(title: String, count: Int, expanded: Boolean, onToggle: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(4), dp(10))
            setOnClickListener { onToggle() }
            addView(TextView(context).apply {
                text = "$title $count"
                textSize = 13.5f
                setTextColor(txtSecondary)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
            addView(TextView(context).apply {
                text = if (expanded) "⌃" else "⌄"
                textSize = 15f
                setTextColor(txtSecondary)
            })
        }
    }

    /**
     * NetEase UU Remote Split Card (v3.5.0 Interaction & Real Desktop Wallpaper):
     * - LEFT desktop wallpaper thumbnail: real PC wallpaper! Tapping DIRECTLY jumps into Remote Desktop!
     * - RIGHT PC info area (name, status, chevron ›): Tapping glides smoothly into Secondary Detail Page!
     * - Explicit IP Address pill: distinguishes multiple PCs clearly & also 1-tap connects!
     */
    private fun buildUuDeviceCard(item: UnifiedDeviceItem): View {
        val card = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lightRoundedBg(bgCard, 16, borderSubtle)
            elevation = dp(2).toFloat()
            outlineProvider = RoundedOutlineProvider(dp(16).toFloat())
            clipToOutline = true
        }

        // LEFT ZONE: Real PC Desktop Wallpaper Thumbnail -> DIRECT LAUNCH REMOTE DESKTOP!
        val thumbFrame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            attachSpringPress(this, 0.94f)
            setOnClickListener { connectDeviceDirect(item) }
            setOnLongClickListener {
                showRemoveDeviceDialog(item)
                true
            }
        }
        val fallbackThumb = WindowsDesktopThumbView(this, isHero = false).apply {
            isOnlineVisual = item.online
        }
        thumbFrame.addView(fallbackThumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val cachedWp = WallpaperCacheStore.getBitmap(this, item.deviceId, item.ip, item.hostName)
        if (cachedWp != null) {
            val wpView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(cachedWp)
                alpha = if (item.online) 1.0f else 0.68f
            }
            thumbFrame.addView(wpView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // Subtle bottom edge scrim so the direct-connect hint stays legible over bright anime/art wallpapers
            thumbFrame.addView(View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT, Color.parseColor("#6608101E"))
                )
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32), Gravity.BOTTOM))
        }

        if (item.online) {
            val onlinePill = LinearLayout(this).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = lightRoundedBg(Color.parseColor("#CC101622"), 10)
                setPadding(dp(7), dp(3), dp(8), dp(3))
            }
            onlinePill.addView(View(this).apply { background = lightRoundedBg(uuGreen, 4) },
                LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(4) })
            onlinePill.addView(TextView(this).apply {
                text = "在线"
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            thumbFrame.addView(onlinePill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(7), dp(7), 0, 0)
            })

            // Subtle glass quick-enter badge on bottom-right of thumbnail
            val quickEnterBadge = TextView(this).apply {
                text = "进入 ▶"
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = lightRoundedBg(Color.parseColor("#B81E40AF"), 8, Color.parseColor("#88FFFFFF"))
                setPadding(dp(6), dp(2), dp(6), dp(2))
            }
            thumbFrame.addView(quickEnterBadge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(6), dp(6))
            })
        }
        val thumbW = if (isTabletDevice) dp(156) else dp(124)
        val thumbH = if (isTabletDevice) dp(96) else dp(92)
        card.addView(thumbFrame, LinearLayout.LayoutParams(thumbW, thumbH))

        // RIGHT ZONE: Hostname + Address + Meta + Chevron -> OPENS SECONDARY DEVICE DETAIL PAGE!
        val rightCol = LinearLayout(this).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(13), dp(10), dp(12), dp(10))
            attachSpringPress(this, 0.975f)
            setOnClickListener { openDeviceDetail(item) }
            setOnLongClickListener {
                showRemoveDeviceDialog(item)
                true
            }
        }

        // Row 1: Bold PC Name + Favorite Star + Chevron
        val topRow = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = item.hostName
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (item.online) txtPrimary else txtSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })

        topRow.addView(TextView(this).apply {
            text = if (item.isFavorite) "★" else "☆"
            textSize = 15.5f
            setTextColor(if (item.isFavorite) uuAmber else txtMuted)
            setPadding(dp(4), 0, dp(6), 0)
            attachSpringPress(this, 0.85f)
            setOnClickListener {
                savedStore.toggleFavorite(item.deviceId, item.hostName, item.ip, item.port)
                lastDevicesRenderSignature = ""
                renderAll()
            }
        })
        topRow.addView(TextView(this).apply {
            text = "›"
            textSize = 20f
            setTextColor(txtMuted)
        })
        rightCol.addView(topRow)

        // Row 2: Explicit Default IP Address Pill (Distinguishes every PC clearly!)
        val addrRow = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val addrPill = TextView(this).apply {
            text = if (item.online) "⚡ ${item.addressLabel}" else "地址 ${item.addressLabel}"
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (item.online) uuBlue else txtSecondary)
            background = lightRoundedBg(
                if (item.online) bgAddrPill else bgAddrPillOffline,
                8,
                if (item.online) Color.parseColor("#BFDBFE") else borderSubtle
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(3), dp(8), dp(3))
            attachSpringPress(this, 0.94f)
            setOnClickListener { connectDeviceDirect(item) }
        }
        addrRow.addView(addrPill)
        if (!item.online && item.macAddress.isNotBlank()) {
            val wolPill = TextView(this).apply {
                text = "⚡ 开机"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#B45309"))
                background = lightRoundedBg(Color.parseColor("#FEF3C7"), 8, Color.parseColor("#FCD34D"))
                setPadding(dp(8), dp(3), dp(8), dp(3))
                attachSpringPress(this, 0.92f)
                setOnClickListener { triggerWakeOnLan(item) }
            }
            addrRow.addView(wolPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
        }
        rightCol.addView(addrRow)

        // Row 3: Windows Blue Icon Badge + Resolution / Hint
        val metaRow = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        metaRow.addView(WindowsLogoBadgeView(this, item.online), LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
        val metaLabel = buildString {
            if (item.online && item.resolutionLabel.isNotEmpty()) {
                append("${item.resolutionLabel} · 点右侧看详情")
            } else if (!item.online) {
                append("离线 · 点左图重连 / 右侧详情")
            } else {
                append("Windows 桌面 · 点右侧看详情")
            }
        }
        metaRow.addView(TextView(this).apply {
            text = metaLabel
            textSize = 11.5f
            setTextColor(txtMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        rightCol.addView(metaRow)

        card.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun bindDetailView(item: UnifiedDeviceItem) {
        detailTopHostName.text = item.hostName
        detailTopStatusBadge.background = lightRoundedBg(
            if (item.online) Color.parseColor("#181C24") else Color.parseColor("#CBD5E1"),
            13
        )
        detailTopStatusDot.background = lightRoundedBg(if (item.online) uuGreen else txtSecondary, 4)
        detailTopStatusText.text = if (item.online) "在线" else "离线"
        detailTopStatusText.setTextColor(if (item.online) Color.WHITE else txtPrimary)

        detailHeroThumb.isOnlineVisual = item.online
        val wpBmp = WallpaperCacheStore.getBitmap(this, item.deviceId, item.ip, item.hostName)
        if (wpBmp != null) {
            detailHeroWallpaper.setImageBitmap(wpBmp)
            detailHeroWallpaper.alpha = if (item.online) 1f else 0.72f
            detailHeroWallpaper.visibility = View.VISIBLE
        } else {
            detailHeroWallpaper.setImageDrawable(null)
            detailHeroWallpaper.visibility = View.GONE
        }
        detailHeroCta.text = if (item.online) "进入桌面  ›" else "尝试连接桌面  ›"

        detailAddressText.text = item.addressLabel
        detailMetaText.text = buildString {
            if (item.resolutionLabel.isNotEmpty()) append("分辨率 ${item.resolutionLabel}  ·  ")
            if (item.macAddress.isNotBlank()) append("MAC ${item.macAddress}")
            else if (item.deviceId.isNotEmpty()) append("设备ID ${item.deviceId}")
            else append("默认直连地址")
        }
        detailWolBtn.visibility = if (!item.online) View.VISIBLE else View.GONE
        detailConnectBtn.text = if (item.online) "立即连接" else "尝试重连"

        val prof = profileStore.load(item.deviceId, item.ip, item.hostName)
        val resText = when (prof.maxWidth) {
            3840 -> "4K 原画"
            2560 -> "2K"
            1920 -> "1080P"
            1600 -> "900P"
            1280 -> "720P"
            else -> "540P"
        }
        val modeText = ControlInputMode.entries.firstOrNull { it.name == prof.inputModeName }?.label ?: "相对触控板"
        val curText = VirtualCursorStyle.fromKey(prof.virtualCursorStyle).label
        val codecText = when (prof.codec.lowercase()) {
            "hevc", "h265" -> "H.265 极速"
            "h264" -> "H.264 通用"
            "jpeg" -> "JPEG 4:4:4"
            else -> "H.265 自动"
        }
        detailProfileSummary.text = buildString {
            appendLine("画面规格：$resText · ${prof.fps}帧 · ${prof.bitrateKbps / 1000}M · $codecText")
            appendLine("操控方式：$modeText · 灵敏度 ${"%.2f".format(prof.trackpadSensitivity)}x · ${if (prof.trackpadAcceleration) "精确移动" else "线性"}")
            append("虚拟鼠标：$curText (${(prof.virtualCursorSize * 100f).roundToInt()}%) · 声音${if (prof.audioEnabled) "开" else "关"} · 剪贴板${if (prof.clipboardSyncEnabled) "同步" else "关闭"}")
        }
    }

    private fun renderMinePage(all: List<UnifiedDeviceItem>) {
        val onlineCnt = all.count { it.online }
        val sig = "$onlineCnt/${all.size}"
        if (sig == lastMineRenderSignature) return
        lastMineRenderSignature = sig

        mineSummaryContainer.removeAllViews()

        mineSummaryContainer.addView(TextView(this).apply {
            text = "我的"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
            setPadding(0, 0, 0, dp(16))
        })

        // Brand Identity Card
        val brandCard = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lightRoundedBg(bgCard, 18, borderSubtle)
            elevation = dp(1).toFloat()
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        brandCard.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(14) })
        val bCol = LinearLayout(this).apply { orientation = VERTICAL }
        bCol.addView(TextView(this).apply {
            text = "LanDesk 远程控制"
            textSize = 17.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(txtPrimary)
        })
        bCol.addView(TextView(this).apply {
            text = "个人免密直连 · 当前在线 $onlineCnt / 共 ${all.size} 台设备"
            textSize = 12.5f
            setTextColor(txtSecondary)
            setPadding(0, dp(4), 0, 0)
        })
        brandCard.addView(bCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mineSummaryContainer.addView(brandCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        // Action List Card
        val menuCard = LinearLayout(this).apply {
            orientation = VERTICAL
            background = lightRoundedBg(bgCard, 16, borderSubtle)
            elevation = dp(1).toFloat()
        }
        menuCard.addView(buildMineRow("⚡", "手动输入 IP 地址直连", "支持自定义局域网或 IPv6 直连端口") { showManualConnectDialog() })
        menuCard.addView(View(this).apply { setBackgroundColor(borderSubtle) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(16); marginEnd = dp(16) })
        val relayCfg = savedStore.loadRelayPrefs()
        val relaySub = if (relayCfg.serverHost.isNotBlank() && relayCfg.accessToken.isNotBlank()) {
            "已配置：${relayCfg.serverHost}:${relayCfg.serverPort}"
        } else {
            "留空为纯局域网模式（如需异网/5G穿透可自行填写自建服务器）"
        }
        menuCard.addView(buildMineRow("🌐", "公网信令 / 中继服务器（可选）", relaySub) { showRelayServerConfigDialog() })
        menuCard.addView(View(this).apply { setBackgroundColor(borderSubtle) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(16); marginEnd = dp(16) })
        menuCard.addView(buildMineRow("🔄", "立即重新扫描在线设备与壁纸", "同步局域网/后台在线列表及桌面壁纸缩略图") {
            wallpaperFetchLastMs.clear()
            scanner.triggerImmediateProbe()
            refreshCloudOnlineHostsAsync()
            fetchWallpapersForOnlineHostsAsync(discoveredHosts)
            Toast.makeText(this, "已触发全面刷新", Toast.LENGTH_SHORT).show()
        })
        menuCard.addView(View(this).apply { setBackgroundColor(borderSubtle) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(16); marginEnd = dp(16) })
        menuCard.addView(buildMineRow("🚀", "v5.9.0 零马赛克高斯液态玻璃 · 双端预热秒连 P2P · 键盘自动收起侧栏", "FILTER_MODE_LINEAR + 13 抽头高斯模糊彻底消除马赛克 · PC 预热待命 + 手机并行开池 · 左侧对齐居中") {
            AlertDialog.Builder(this)
                .setTitle("LanDesk v5.9.0 零马赛克液态玻璃与双端极速直连版")
                .setMessage(
                    "1. 彻底修复 Android AGSL 采样马赛克问题：启用硬件双线性过滤 (FILTER_MODE_LINEAR)、提升实时采样精度至 640p，并升级为 13 抽头双环真高斯模糊 + Glisse 球面弯月折射，实现苹果/Glisse 级丝滑满帧液态玻璃。\n" +
                    "2. 双端极速公网 P2P 握手：电脑端新增后台预热待命 UDP 通道（0ms 响应，彻底取消 750ms 海外 IPv6 STUN 死等）+ 极速梳状扫描；手机端在信令往返期间并行预开 160 路 NIO 通道并即时唤醒交接，同网络二次直连大幅提速。\n" +
                    "3. 唤起手机键盘/输入法时自动完整隐藏左右液态玻璃侧栏，收起键盘后自动平滑弹回，彻底告别遮挡。\n" +
                    "4. 左侧 1~2 个快捷键时自动与右侧液态玻璃保持相同居中边距和自然宽度，顶部刚好自然贴合摄像头挖孔外缘。"
                )
                .setPositiveButton("知道了", null)
                .show()
        })
        mineSummaryContainer.addView(menuCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        // Version Footer Card
        val verCard = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lightRoundedBg(bgCard, 16, borderSubtle)
            elevation = dp(1).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        verCard.addView(TextView(this).apply {
            text = "客户端版本"
            textSize = 14f
            setTextColor(txtPrimary)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        verCard.addView(TextView(this).apply {
            text = "v5.9.0"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uuBlue)
        })
        mineSummaryContainer.addView(verCard)
    }

    private fun buildMineRow(icon: String, title: String, sub: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
            attachSpringPress(this, 0.98f)
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply { text = icon; textSize = 18f; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        val col = LinearLayout(this).apply { orientation = VERTICAL }
        col.addView(TextView(this).apply { text = title; textSize = 14.5f; setTypeface(null, Typeface.BOLD); setTextColor(txtPrimary) })
        col.addView(TextView(this).apply { text = sub; textSize = 12f; setTextColor(txtSecondary); setPadding(0, dp(2), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(TextView(this).apply { text = "›"; textSize = 20f; setTextColor(txtMuted) })
        return row
    }

    // ==================== DIALOGS & ACTIONS ====================

    private fun showDeviceMoreMenu(item: UnifiedDeviceItem) {
        val macHint = if (item.macAddress.isNotBlank()) item.macAddress else "未设置"
        val options = arrayOf(
            if (item.isFavorite) "取消收藏此电脑" else "收藏置顶此电脑",
            "⚡ 发送远程开机信号 (WOL)",
            "🏷️ 设置网卡 MAC 地址 ($macHint)",
            "修改默认连接地址 (${item.addressLabel})",
            "修改此电脑画质与操控预设",
            "从设备列表移除"
        )
        AlertDialog.Builder(this)
            .setTitle(item.hostName)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        savedStore.toggleFavorite(item.deviceId, item.hostName, item.ip, item.port)
                        lastDevicesRenderSignature = ""
                        renderAll()
                    }
                    1 -> triggerWakeOnLan(item)
                    2 -> showEditMacDialog(item)
                    3 -> showEditAddressDialog(item)
                    4 -> showQuickProfileDialog(item)
                    5 -> showRemoveDeviceDialog(item)
                }
            }
            .show()
    }

    private fun triggerWakeOnLan(item: UnifiedDeviceItem) {
        if (item.macAddress.isBlank()) {
            showEditMacDialog(item, sendAfterSave = true)
            return
        }
        WakeOnLanSender.sendWakeOnLan(this, item.macAddress, item.ip) { ok, msg ->
            Toast.makeText(this, msg, if (ok) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            if (ok) {
                mainHandler.postDelayed({
                    scanner.triggerImmediateProbe()
                    refreshCloudOnlineHostsAsync()
                }, 4000L)
            }
        }
    }

    private fun showEditMacDialog(item: UnifiedDeviceItem, sendAfterSave: Boolean = false) {
        val box = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        box.addView(TextView(this).apply {
            text = "电脑局域网在线时会自动获取 MAC 地址；若尚未自动记录，可在此手动填写（格式如 AA:BB:CC:DD:EE:FF）："
            textSize = 12.5f
            setTextColor(txtSecondary)
            setPadding(0, 0, 0, dp(10))
        })
        val edtMac = EditText(this).apply {
            hint = "AA:BB:CC:DD:EE:FF"
            setText(item.macAddress)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        box.addView(edtMac)

        AlertDialog.Builder(this)
            .setTitle("设置 ${item.hostName} 网卡 MAC (WOL)")
            .setView(box)
            .setPositiveButton(if (sendAfterSave) "保存并开机" else "保存") { _, _ ->
                val norm = WakeOnLanSender.normalizeMac(edtMac.text.toString())
                if (norm == null) {
                    Toast.makeText(this, "MAC 地址格式无效，请输入 12 位十六进制字符", Toast.LENGTH_SHORT).show()
                } else {
                    savedStore.updateMacAddress(item.deviceId, item.hostName, item.ip, item.port, norm)
                    val updated = item.copy(macAddress = norm)
                    if (activeDetailDevice?.stableKey == item.stableKey) {
                        activeDetailDevice = updated
                        bindDetailView(updated)
                    }
                    lastDevicesRenderSignature = ""
                    renderAll()
                    if (sendAfterSave) triggerWakeOnLan(updated)
                    else Toast.makeText(this, "已保存 MAC: $norm", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditAddressDialog(item: UnifiedDeviceItem) {
        val box = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val edtIp = EditText(this).apply {
            hint = "电脑 IP 地址"
            setText(item.ip)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val edtPort = EditText(this).apply {
            hint = "端口 (默认 21118)"
            setText(item.port.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(edtIp)
        box.addView(edtPort)

        AlertDialog.Builder(this)
            .setTitle("编辑 ${item.hostName} 默认地址")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newIp = edtIp.text.toString().trim()
                val newPort = edtPort.text.toString().trim().toIntOrNull() ?: ProtocolConstants.DEFAULT_TCP_PORT
                if (newIp.isNotEmpty()) {
                    savedStore.removeByIp(item.ip)
                    savedStore.saveOrUpdate(
                        SavedHost(
                            deviceId = item.deviceId,
                            hostName = item.hostName,
                            ip = newIp,
                            port = newPort,
                            savedPin = item.savedPin,
                            isFavorite = item.isFavorite,
                            lastConnectedMs = System.currentTimeMillis()
                        )
                    )
                    activeDetailDevice = item.copy(ip = newIp, port = newPort)
                    lastDevicesRenderSignature = ""
                    renderAll()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showQuickProfileDialog(item: UnifiedDeviceItem) {
        val current = profileStore.load(item.deviceId, item.ip, item.hostName)
        val presets = arrayOf(
            "原生 4K 120 帧游戏 (4K · 120帧 · 200M动态 · H.265)",
            "极速 2K 120 帧游戏 (2K · 120帧 · 80M动态 · H.265)",
            "1080P 高帧流畅 (1080P · 120帧 · 40M动态 · H.265)",
            "办公文字锐利 (2K · 60帧 · 50M动态 · 虚拟鼠标)",
            "5G / 弱网省流 (720P · 30帧 · 6M动态 · H.265)"
        )
        AlertDialog.Builder(this)
            .setTitle("为 ${item.hostName} 选择预设")
            .setItems(presets) { _, idx ->
                val updated = when (idx) {
                    0 -> current.copy(maxWidth = 3840, fps = 120, bitrateKbps = 200_000, codec = "hevc", colorMode = "420")
                    1 -> current.copy(maxWidth = 2560, fps = 120, bitrateKbps = 80_000, codec = "hevc", colorMode = "420")
                    2 -> current.copy(maxWidth = 1920, fps = 120, bitrateKbps = 40_000, codec = "hevc", colorMode = "420")
                    3 -> current.copy(maxWidth = 2560, fps = 60, bitrateKbps = 50_000, codec = "hevc", inputModeName = ControlInputMode.VIRTUAL_MOUSE.name)
                    else -> current.copy(maxWidth = 1280, fps = 30, bitrateKbps = 6_000, codec = "hevc", colorMode = "420")
                }
                profileStore.save(item.deviceId, item.ip, updated, item.hostName)
                bindDetailView(item)
                Toast.makeText(this, "已保存预设，下次进入桌面自动生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRemoveDeviceDialog(item: UnifiedDeviceItem) {
        AlertDialog.Builder(this)
            .setTitle("移除设备")
            .setMessage("要从列表中移除 ${item.hostName} (${item.addressLabel}) 吗？")
            .setPositiveButton("移除") { _, _ ->
                savedStore.removeByIp(item.ip)
                lastDevicesRenderSignature = ""
                if (activeDetailDevice?.ip == item.ip) closeDeviceDetail() else renderAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManualConnectDialog() {
        val box = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val edtHost = EditText(this).apply {
            hint = "输入电脑 IP 地址 (如 192.168.1.100)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val edtPort = EditText(this).apply {
            hint = "端口 (默认 21118)"
            setText(ProtocolConstants.DEFAULT_TCP_PORT.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(edtHost)
        box.addView(edtPort)

        AlertDialog.Builder(this)
            .setTitle("手动连接设备")
            .setView(box)
            .setPositiveButton("立即连接") { _, _ ->
                val ip = edtHost.text.toString().trim()
                val port = edtPort.text.toString().trim().toIntOrNull() ?: ProtocolConstants.DEFAULT_TCP_PORT
                if (ip.isNotEmpty()) {
                    launchRemoteSession(
                        ip = ip,
                        port = port,
                        hostName = "PC ($ip)",
                        deviceId = "",
                        savedPin = savedStore.findSavedPin("", ip),
                        useCloudService = false
                    )
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRelayServerConfigDialog() {
        val cur = savedStore.loadRelayPrefs()
        val box = LinearLayout(this).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        box.addView(TextView(this).apply {
            text = "开源版默认纯局域网零配置直连。如需在 5G / 异地 Wi-Fi 下通过自建信令/中继服务器穿透连接，可在此填写您自己的服务器信息："
            textSize = 12.5f
            setTextColor(txtSecondary)
            setPadding(0, 0, 0, dp(10))
        })
        val edtHost = EditText(this).apply {
            hint = "服务器地址（留空禁用，如 relay.example.com）"
            setText(cur.serverHost)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val edtPort = EditText(this).apply {
            hint = "端口（默认 18443）"
            setText(cur.serverPort.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val edtToken = EditText(this).apply {
            hint = "访问密钥 Token（留空禁用）"
            setText(cur.accessToken)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        box.addView(edtHost)
        box.addView(edtPort)
        box.addView(edtToken)

        AlertDialog.Builder(this)
            .setTitle("自建公网信令 / 中继服务器（可选）")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val host = edtHost.text.toString().trim()
                val port = edtPort.text.toString().trim().toIntOrNull()
                    ?.takeIf { it in 1..65535 } ?: ProtocolConstants.DEFAULT_RELAY_PORT
                val token = edtToken.text.toString().trim()
                savedStore.saveRelayPrefs(PublicRelayPrefs(host, port, token))
                lastMineRenderSignature = ""
                if (host.isNotEmpty() && token.isNotEmpty()) {
                    refreshCloudOnlineHostsAsync()
                    Toast.makeText(this, "已保存自建服务器 $host:$port", Toast.LENGTH_SHORT).show()
                } else {
                    cloudOnlineHosts = emptyList()
                    Toast.makeText(this, "已切换为纯局域网直连模式", Toast.LENGTH_SHORT).show()
                }
                renderAll()
            }
            .setNeutralButton("清空（纯局域网）") { _, _ ->
                savedStore.saveRelayPrefs(PublicRelayPrefs("", ProtocolConstants.DEFAULT_RELAY_PORT, ""))
                cloudOnlineHosts = emptyList()
                lastMineRenderSignature = ""
                renderAll()
                Toast.makeText(this, "已清空服务器配置，当前为纯局域网模式", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun connectDeviceDirect(
        item: UnifiedDeviceItem,
        startViewOnly: Boolean = false,
        openFileTransfer: Boolean = false
    ) {
        launchRemoteSession(
            ip = item.ip,
            port = item.port,
            hostName = item.hostName,
            deviceId = item.deviceId,
            savedPin = item.savedPin.ifBlank { null },
            useCloudService = item.viaCloudService,
            startViewOnly = startViewOnly,
            openFileTransfer = openFileTransfer
        )
    }

    private fun launchRemoteSession(
        ip: String,
        port: Int,
        hostName: String,
        deviceId: String,
        savedPin: String?,
        useCloudService: Boolean = false,
        startViewOnly: Boolean = false,
        openFileTransfer: Boolean = false
    ) {
        val intent = Intent(this, RemoteDesktopActivity::class.java).apply {
            putExtra("host_ip", ip)
            putExtra("host_port", port)
            putExtra("host_name", hostName)
            putExtra("device_id", deviceId)
            putExtra("session_type", "personal")
            putExtra("use_relay_rendezvous", useCloudService)
            putExtra("start_view_only", startViewOnly)
            putExtra("open_file_transfer", openFileTransfer)
            if (!savedPin.isNullOrBlank()) putExtra("saved_pin", savedPin)
        }
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun lightRoundedBg(fill: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
    }

    private class RoundedOutlineProvider(private val radiusPx: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    /**
     * Fallback vector-drawn Windows desktop thumbnail (shown before a PC's real desktop wallpaper is captured).
     */
    private class WindowsDesktopThumbView(context: Context, private val isHero: Boolean) : View(context) {
        var isOnlineVisual: Boolean = true
            set(value) {
                field = value
                invalidate()
            }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val panePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val colors = if (isOnlineVisual) {
                intArrayOf(Color.parseColor("#00B4F5"), Color.parseColor("#0078D7"), Color.parseColor("#00439C"))
            } else {
                intArrayOf(Color.parseColor("#7DD3FC"), Color.parseColor("#60A5FA"), Color.parseColor("#3B82F6"))
            }
            bgPaint.shader = LinearGradient(0f, 0f, w, h, colors, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val cx = w * 0.72f
            val cy = h * 0.48f
            glowPaint.shader = RadialGradient(
                cx, cy, w * 0.58f,
                intArrayOf(Color.parseColor("#55FFFFFF"), Color.parseColor("#1838BDF8"), Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, glowPaint)

            val logoW = w * (if (isHero) 0.24f else 0.30f)
            val logoH = h * (if (isHero) 0.44f else 0.46f)
            val left = w * (if (isHero) 0.62f else 0.55f)
            val top = h * (if (isHero) 0.24f else 0.27f)
            val gap = (logoW * 0.06f).coerceAtLeast(2f)
            val halfW = (logoW - gap) / 2f
            val halfH = (logoH - gap) / 2f
            val tilt = logoH * 0.09f

            panePaint.color = if (isOnlineVisual) Color.parseColor("#78E0F4FF") else Color.parseColor("#66FFFFFF")

            fun drawQuad(x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
                val p = Path().apply {
                    moveTo(x0, y0); lineTo(x1, y1); lineTo(x2, y2); lineTo(x3, y3); close()
                }
                canvas.drawPath(p, panePaint)
            }

            drawQuad(left, top + tilt, left + halfW, top + tilt * 0.45f, left + halfW, top + halfH, left, top + halfH)
            drawQuad(left + halfW + gap, top + tilt * 0.40f, left + logoW, top, left + logoW, top + halfH, left + halfW + gap, top + halfH)
            drawQuad(left, top + halfH + gap, left + halfW, top + halfH + gap, left + halfW, top + logoH - tilt * 0.45f, left, top + logoH - tilt)
            drawQuad(left + halfW + gap, top + halfH + gap, left + logoW, top + halfH + gap, left + logoW, top + logoH, left + halfW + gap, top + logoH - tilt * 0.40f)
        }
    }

    /**
     * Crisp 16dp Windows 4-pane square badge matching UU Remote device cards!
     */
    private class WindowsLogoBadgeView(context: Context, private val online: Boolean) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (online) Color.parseColor("#2563EB") else Color.parseColor("#9CA3AF")
        }
        private val panePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = w * 0.22f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)
            val pad = w * 0.23f
            val gap = (w * 0.08f).coerceAtLeast(1.5f)
            val cell = (w - pad * 2 - gap) / 2f
            canvas.drawRect(pad, pad, pad + cell, pad + cell, panePaint)
            canvas.drawRect(pad + cell + gap, pad, pad + cell * 2 + gap, pad + cell, panePaint)
            canvas.drawRect(pad, pad + cell + gap, pad + cell, pad + cell * 2 + gap, panePaint)
            canvas.drawRect(pad + cell + gap, pad + cell + gap, pad + cell * 2 + gap, pad + cell * 2 + gap, panePaint)
        }
    }
}
