package com.landesk.client.stream

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import android.view.WindowManager
import com.landesk.client.protocol.HostCapabilities
import kotlin.math.roundToInt

data class ClientDeviceCapabilities(
    val displayMaxHz: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val isTablet: Boolean,
    val screenSupportsHdr: Boolean,
    val decoderSupports4K: Boolean,
    val decoderSupportsHevc: Boolean,
    val decoderMaxFpsAt1080p: Int,
    val decoderMaxFpsAt4K: Int,
    val hwDecoderName: String
)

data class EffectiveCapabilityTiers(
    val availableFpsTiers: List<Int>,
    val maxRecommendedFps: Int,
    val supports4K: Boolean,
    val supportsHdr: Boolean,
    val supports444: Boolean,
    val summaryText: String
)

object DeviceCapabilityProbe {

    fun probeClient(context: Context): ClientDeviceCapabilities {
        var maxHz = 60
        var sw = context.resources.displayMetrics.widthPixels
        var sh = context.resources.displayMetrics.heightPixels
        var screenHdr = false

        try {
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display
            } else {
                @Suppress("DEPRECATION")
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
            }
            if (display != null) {
                for (mode in display.supportedModes) {
                    val hz = mode.refreshRate.roundToInt()
                    if (hz > maxHz) maxHz = hz
                    if (mode.physicalWidth > sw) sw = mode.physicalWidth
                    if (mode.physicalHeight > sh) sh = mode.physicalHeight
                }
                val hdrTypes = display.hdrCapabilities?.supportedHdrTypes
                screenHdr = hdrTypes != null && hdrTypes.isNotEmpty()
            }
        } catch (_: Exception) {}

        val isTablet = context.resources.configuration.smallestScreenWidthDp >= 600

        var dec4K = false
        var decHevc = false
        var dec1080Fps = 60
        var dec4KFps = 30
        var decName = "H.264 硬件解码器"

        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val isSw = info.name.startsWith("OMX.google.", true) ||
                    info.name.startsWith("c2.android.", true)
                if (!isSw && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) {
                    decHevc = true
                }
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) continue
                val caps = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
                } catch (_: Exception) { null } ?: continue

                if (!isSw) decName = info.name

                if (caps.isSizeSupported(3840, 2160)) {
                    dec4K = true
                    val r4k = caps.getAchievableFrameRatesFor(3840, 2160)
                        ?: caps.getSupportedFrameRatesFor(3840, 2160)
                    dec4KFps = maxOf(dec4KFps, r4k.upper.toInt().coerceAtMost(144))
                }
                if (caps.isSizeSupported(1920, 1080)) {
                    val r1080 = caps.getAchievableFrameRatesFor(1920, 1080)
                        ?: caps.getSupportedFrameRatesFor(1920, 1080)
                    dec1080Fps = maxOf(dec1080Fps, r1080.upper.toInt().coerceAtMost(144))
                }
            }
        } catch (_: Exception) {}

        return ClientDeviceCapabilities(
            displayMaxHz = maxHz.coerceIn(60, 240),
            screenWidth = maxOf(sw, sh),
            screenHeight = minOf(sw, sh),
            isTablet = isTablet,
            screenSupportsHdr = screenHdr,
            decoderSupports4K = dec4K,
            decoderSupportsHevc = decHevc,
            decoderMaxFpsAt1080p = dec1080Fps.coerceIn(30, 144),
            decoderMaxFpsAt4K = if (dec4K) dec4KFps.coerceIn(30, 144) else 0,
            hwDecoderName = decName
        )
    }

    /**
     * Intersects PC Host hardware capabilities and local Android screen/decoder capabilities
     * so 4K and 120/144 fps are clearly labeled as hardware-gated high-spec tiers.
     */
    fun computeEffectiveTiers(host: HostCapabilities?, client: ClientDeviceCapabilities): EffectiveCapabilityTiers {
        val pcMaxHz = host?.maxRefreshHz ?: 60
        val pcTiers = host?.supportedFpsTiers ?: listOf(30, 60)
        val clientMaxFps = minOf(client.displayMaxHz, client.decoderMaxFpsAt1080p)

        val candidateTiers = listOf(30, 60, 90, 120, 144)
        val available = candidateTiers.filter { tier ->
            tier <= 60 || (pcTiers.contains(tier) && (client.displayMaxHz >= tier - 2) && (client.decoderMaxFpsAt1080p >= tier - 5))
        }.ifEmpty { listOf(30, 60) }

        val supports4K = (host?.supports4K ?: false) && client.decoderSupports4K
        val supportsHdr = (host?.supportsHdr ?: false) && client.screenSupportsHdr
        val supports444 = host?.supports444 ?: true
        val maxFps = available.maxOrNull() ?: 60

        val summary = buildString {
            append("电脑: ${host?.gpuName?.ifBlank { "Windows PC" } ?: "检测中"}")
            append(" (${host?.maxMonitorWidth ?: 1920}×${host?.maxMonitorHeight ?: 1080} @${pcMaxHz}Hz)")
            append("\n本机: ${client.screenWidth}×${client.screenHeight} @${client.displayMaxHz}Hz")
            append(if (client.isTablet) " [平板]" else " [手机]")
            append(" · 解码上限: ${if (client.decoderSupports4K) "4K@${client.decoderMaxFpsAt4K}fps" else "1080p@${client.decoderMaxFpsAt1080p}fps"}")
            append("\n可用高规格档位: ")
            append(available.joinToString("/") { "${it}fps" })
            if (supports4K) append(" · 4K原画")
            if (supportsHdr) append(" · HDR10")
            if (supports444) append(" · 4:4:4")
            if (host?.hasVirtualGamepadDriver == true) append(" · Xbox手柄直通")
            if (host?.hasVirtualDisplayDriver == true) append(" · 虚拟屏就绪")
            if (host?.isHeadlessHost == true) append(" · 无头主机适配")
        }

        return EffectiveCapabilityTiers(
            availableFpsTiers = available,
            maxRecommendedFps = maxFps,
            supports4K = supports4K,
            supportsHdr = supportsHdr,
            supports444 = supports444,
            summaryText = summary
        )
    }
}
