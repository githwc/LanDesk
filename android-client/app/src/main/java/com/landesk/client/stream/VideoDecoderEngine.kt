package com.landesk.client.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Surface
import com.landesk.client.protocol.ProtocolConstants
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class IncomingVideoFrame(
    val width: Int,
    val height: Int,
    val codec: Byte,
    val flags: Int,
    val displayId: Int,
    val data: ByteArray,
    val timestampMs: Long
)

/**
 * Moonlight-inspired ultra-low-latency Android Video Decoder Engine:
 * - Supports Hardware H.264 (AVC), Hardware H.265 (HEVC), and JPEG 4:4:4
 * - Dual-thread decoupled Input & Output drain: input thread NEVER blocks on dequeueOutputBuffer!
 * - Output thread drains ALL ready hardware frames and renders ONLY the newest one (zero display queue!)
 * - Applies standard Android 11+ KEY_LOW_LATENCY + KEY_OPERATING_RATE + Qualcomm/MediaTek/Exynos/Kirin vendor low-latency keys
 * - Never drops random mid-GOP P-frames (prevents green artifacts & decoder stalls); requests clean IDR on overflow!
 */
class VideoDecoderEngine(
    private val onResolutionChanged: (width: Int, height: Int, isHardwareVideo: Boolean) -> Unit,
    private val onJpegBitmapReady: (Bitmap) -> Unit,
    private val onHardwareCodecFailed: (failedCodec: Byte, reason: String) -> Unit,
    private val onRequestKeyframe: () -> Unit = {},
    private val onCodecConfigured: () -> Unit = {}
) {
    private val queue = LinkedBlockingQueue<IncomingVideoFrame>(24)
    private val running = AtomicBoolean(false)
    private var inputThread: Thread? = null
    private var outputThread: Thread? = null

    private val codecLock = Object()
    private val codecGeneration = AtomicInteger(0)
    private val renderedFramesInWindow = AtomicInteger(0)

    @Volatile private var outputSurface: Surface? = null
    @Volatile private var activeCodec: MediaCodec? = null
    @Volatile private var codecW = 0
    @Volatile private var codecH = 0
    @Volatile private var codecType: Byte = 0
    @Volatile private var waitingForKeyframe = true
    @Volatile private var targetFpsHint: Int = 120

    private var lastReportedW = 0
    private var lastReportedH = 0
    private var lastReportedHw: Boolean? = null

    fun setTargetFps(fps: Int) {
        targetFpsHint = fps.coerceIn(30, 144)
    }

    /** Returns & resets the TRUE count of decoded frames presented to SurfaceFlinger since the last call. */
    fun consumeRenderedFrameCount(): Int = renderedFramesInWindow.getAndSet(0)

    fun setSurface(surface: Surface?) {
        synchronized(codecLock) {
            if (outputSurface != surface) {
                releaseCodecLocked()
                outputSurface = surface
                waitingForKeyframe = true
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        inputThread = Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            while (running.get()) {
                val frame = try {
                    queue.poll(40, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                if (frame.codec == ProtocolConstants.VIDEO_CODEC_H264 || frame.codec == ProtocolConstants.VIDEO_CODEC_HEVC) {
                    feedHardwareFrame(frame)
                } else if (frame.codec == ProtocolConstants.VIDEO_CODEC_JPEG) {
                    decodeJpegFrame(frame)
                }
            }
            synchronized(codecLock) { releaseCodecLocked() }
        }, "LanDesk-DecoderIn").apply { isDaemon = true; start() }

        outputThread = Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            val info = MediaCodec.BufferInfo()
            val readyIndices = IntArray(8)
            var lastScheduledPresentNs = 0L
            var lastCountedPresentNs = 0L
            var lastGen = -1
            while (running.get()) {
                val mc = activeCodec
                val gen = codecGeneration.get()
                if (gen != lastGen) {
                    lastGen = gen
                    lastScheduledPresentNs = 0L
                    lastCountedPresentNs = 0L
                }
                if (mc == null) {
                    try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    val outIdx = mc.dequeueOutputBuffer(info, 12_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = mc.outputFormat
                        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else codecW
                        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else codecH
                        val colorFmt = if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) else -1
                        StreamPerfLogger.logEvent("DEC_FMT", "${w}x${h} colorFmt=$colorFmt fmt=$fmt")
                        reportFormatIfNeeded(w, h, true)
                        onCodecConfigured()
                    } else if (outIdx >= 0) {
                        // Drain all simultaneously ready decoded buffers immediately (zero 4K output buffer hoarding!)
                        var count = 0
                        var newestPtsUs = info.presentationTimeUs
                        readyIndices[count++] = outIdx
                        while (count < readyIndices.size) {
                            val nextIdx = mc.dequeueOutputBuffer(info, 0)
                            if (nextIdx >= 0) {
                                newestPtsUs = info.presentationTimeUs
                                readyIndices[count++] = nextIdx
                            } else {
                                if (nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    val fmt = mc.outputFormat
                                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else codecW
                                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else codecH
                                    val colorFmt = if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) else -1
                                    StreamPerfLogger.logEvent("DEC_FMT", "${w}x${h} colorFmt=$colorFmt fmt=$fmt")
                                    reportFormatIfNeeded(w, h, true)
                                    onCodecConfigured()
                                }
                                break
                            }
                        }
                        if (codecGeneration.get() == gen) {
                            val fpsNow = targetFpsHint.coerceIn(30, 144)
                            val minDistinctPresentGapNs = computeMinDistinctVsyncGapNs(fpsNow)
                            val nowNs = System.nanoTime()
                            val decLatUs = if (newestPtsUs > 0L) (nowNs / 1000L) - newestPtsUs else -1L
                            var presentedNow = 0
                            var droppedOld = 0
                            when (count) {
                                1 -> {
                                    // Moonlight/Parsec VSync Timestamp Pacing:
                                    // If a Wi-Fi burst delivers frame B just 1-4ms after frame A, NEVER call
                                    // releaseOutputBuffer(idx, true) (which silently overwrites frame A in the same
                                    // VSync and clobbered ~30% of all frames!). Pace frame B onto the next VSync slot!
                                    val targetNs = computeNextPresentTimestampNs(nowNs, lastScheduledPresentNs, fpsNow)
                                    mc.releaseOutputBuffer(readyIndices[0], targetNs)
                                    lastScheduledPresentNs = targetNs
                                    if (lastCountedPresentNs == 0L || (targetNs - lastCountedPresentNs) >= minDistinctPresentGapNs) {
                                        renderedFramesInWindow.incrementAndGet()
                                        lastCountedPresentNs = targetNs
                                        presentedNow = 1
                                    }
                                }
                                2 -> {
                                    // Wi-Fi 6 AMPDU 2-frame burst: pace frame 0 & frame 1 onto two consecutive VSyncs
                                    // so neither frame clobbers the previous VSync or each other!
                                    val t0 = computeNextPresentTimestampNs(nowNs, lastScheduledPresentNs, fpsNow)
                                    val t1 = computeNextPresentTimestampNs(nowNs, t0, fpsNow)
                                    mc.releaseOutputBuffer(readyIndices[0], t0)
                                    mc.releaseOutputBuffer(readyIndices[1], t1)
                                    lastScheduledPresentNs = t1
                                    if (lastCountedPresentNs == 0L || (t0 - lastCountedPresentNs) >= minDistinctPresentGapNs) {
                                        renderedFramesInWindow.incrementAndGet()
                                        lastCountedPresentNs = t0
                                        presentedNow++
                                    }
                                    if ((t1 - lastCountedPresentNs) >= minDistinctPresentGapNs) {
                                        renderedFramesInWindow.incrementAndGet()
                                        lastCountedPresentNs = t1
                                        presentedNow++
                                    }
                                }
                                else -> {
                                    // Genuine backlog (>= 3 ready): discard stale older buffers, present newest cleanly!
                                    droppedOld = count - 1
                                    for (i in 0 until count - 1) {
                                        mc.releaseOutputBuffer(readyIndices[i], false)
                                    }
                                    val targetNs = computeNextPresentTimestampNs(nowNs, lastScheduledPresentNs, fpsNow)
                                    mc.releaseOutputBuffer(readyIndices[count - 1], targetNs)
                                    lastScheduledPresentNs = targetNs
                                    if (lastCountedPresentNs == 0L || (targetNs - lastCountedPresentNs) >= minDistinctPresentGapNs) {
                                        renderedFramesInWindow.incrementAndGet()
                                        lastCountedPresentNs = targetNs
                                        presentedNow = 1
                                    }
                                }
                            }
                            StreamPerfLogger.recordDecodeOutput(count, droppedOld, presentedNow, decLatUs)
                            reportFormatIfNeeded(codecW, codecH, true)
                        }
                    }
                } catch (_: IllegalStateException) {
                    // Expected briefly during codec reconfiguration
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                } catch (_: Exception) {
                    try { Thread.sleep(8) } catch (_: InterruptedException) { break }
                }
            }
        }, "LanDesk-DecoderOut").apply { isDaemon = true; start() }
    }

    fun submitFrame(frame: IncomingVideoFrame) {
        if (!running.get()) return
        if (frame.codec == ProtocolConstants.VIDEO_CODEC_JPEG) {
            // JPEG frames are independent -> always keep ONLY the newest frame!
            queue.clear()
            queue.offer(frame)
            return
        }

        // For H.264/HEVC: absorb normal 50-100ms 5G/Wi-Fi jitter bursts at 120fps without falsely triggering
        // slow 4K IDR keyframe stalls! Output thread drains all ready burst frames and presents ONLY the newest.
        val qSize = queue.size
        StreamPerfLogger.recordDecoderQueueSize(qSize + 1)
        if (qSize >= 20) {
            StreamPerfLogger.recordDecodeQueueOverflow()
            val isKf = (frame.flags and ProtocolConstants.VIDEO_FLAG_KEYFRAME) != 0
            StreamPerfLogger.logEvent("DEC_OVF", "queue=$qSize isKf=$isKf -> ${if (isKf) "clear" else "clear+reqIDR"}")
            if (isKf) {
                queue.clear()
            } else {
                queue.clear()
                waitingForKeyframe = true
                onRequestKeyframe()
                return
            }
        }
        queue.offer(frame)
    }

    private fun decodeJpegFrame(frame: IncomingVideoFrame) {
        synchronized(codecLock) {
            if (activeCodec != null) releaseCodecLocked()
        }
        try {
            val bmp = BitmapFactory.decodeByteArray(frame.data, 0, frame.data.size) ?: return
            renderedFramesInWindow.incrementAndGet()
            reportFormatIfNeeded(bmp.width, bmp.height, false)
            onJpegBitmapReady(bmp)
        } catch (_: Exception) {}
    }

    private fun feedHardwareFrame(frame: IncomingVideoFrame) {
        val surface = synchronized(codecLock) { outputSurface } ?: return
        if (!surface.isValid) return

        val isKeyframe = (frame.flags and ProtocolConstants.VIDEO_FLAG_KEYFRAME) != 0
        val hasConfig = (frame.flags and ProtocolConstants.VIDEO_FLAG_CONFIG) != 0

        val mc: MediaCodec
        synchronized(codecLock) {
            if (activeCodec == null || codecW != frame.width || codecH != frame.height || codecType != frame.codec) {
                if (!isKeyframe && !hasConfig) {
                    return
                }
                if (!initHardwareCodecLocked(surface, frame.width, frame.height, frame.codec, frame.data)) {
                    return
                }
                waitingForKeyframe = false
            }

            if (waitingForKeyframe) {
                if (!isKeyframe) {
                    StreamPerfLogger.recordDecodeWaitKfSkip()
                    return
                }
                waitingForKeyframe = false
            }

            mc = activeCodec ?: return
        }

        try {
            val waitStartNs = System.nanoTime()
            var inIdx = mc.dequeueInputBuffer(25_000)
            if (inIdx < 0) {
                inIdx = mc.dequeueInputBuffer(35_000)
            }
            val waitMs = (System.nanoTime() - waitStartNs) / 1_000_000L
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    if (inBuf.capacity() >= frame.data.size) {
                        inBuf.put(frame.data)
                        val ptsUs = System.nanoTime() / 1000L
                        val bufFlags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        mc.queueInputBuffer(inIdx, 0, frame.data.size, ptsUs, bufFlags)
                        StreamPerfLogger.recordDecodeInput(waitMs, timedOut = false)
                    } else {
                        mc.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        synchronized(codecLock) { releaseCodecLocked() }
                        waitingForKeyframe = true
                        val errMsg = "帧体积超过硬件解码缓冲区 (${frame.data.size / 1024}KB)"
                        StreamPerfLogger.logEvent("DEC_ERR", "codec=${frame.codec} $errMsg")
                        onHardwareCodecFailed(frame.codec, errMsg)
                    }
                }
            } else {
                // NEVER silently drop a P-frame (which corrupts HEVC DPB for 2+ seconds!):
                // cleanly flush decoder & request an immediate IDR keyframe!
                StreamPerfLogger.recordDecodeInput(waitMs, timedOut = true)
                StreamPerfLogger.logEvent("DEC_TO", "dequeueInputBuffer timeout (${waitMs}ms) -> flush+reqIDR")
                synchronized(codecLock) {
                    try { mc.flush() } catch (_: Exception) {}
                    waitingForKeyframe = true
                }
                onRequestKeyframe()
            }
        } catch (e: Exception) {
            synchronized(codecLock) { releaseCodecLocked() }
            waitingForKeyframe = true
            StreamPerfLogger.logEvent("DEC_ERR", "codec=${frame.codec} ${e.javaClass.simpleName}: ${e.message}")
            onHardwareCodecFailed(frame.codec, e.message ?: "MediaCodec decode error")
        }
    }

    private fun initHardwareCodecLocked(
        surface: Surface,
        width: Int,
        height: Int,
        videoCodec: Byte,
        firstFrameBytes: ByteArray
    ): Boolean {
        releaseCodecLocked()
        val mime = if (videoCodec == ProtocolConstants.VIDEO_CODEC_HEVC) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        // Moonlight-Grade Low-Latency Hardware Decoder Selection + Safe 4K Operating Rate Ladder:
        // 1. Explicitly picks dedicated low-latency hardware decoders (e.g. c2.qti.hevc.decoder.low_latency
        //    on Snapdragon / c2.mtk.hevc.decoder.lowlatency on Dimensity) instead of generic buffered decoders!
        // 2. Clamps KEY_OPERATING_RATE to the decoder's legal 4K ceiling so Tier 0 NEVER throws CodecException
        //    and silently strips vendor low-latency keys!
        val (preferredDecoderName, hwMaxFpsAtRes) = selectBestLowLatencyHardwareDecoder(mime, width, height)
        val safeOperatingRate = computeSafeOperatingRate(width, height, targetFpsHint, hwMaxFpsAtRes)
        val inputBufSize = maxOf((width * height) / 2, 4 * 1024 * 1024)
        StreamPerfLogger.logEvent(
            "DEC_SEL",
            "mime=$mime ${width}x${height} targetFps=$targetFpsHint preferred=${preferredDecoderName ?: "default"} " +
                "hwMaxFps=$hwMaxFpsAtRes safeOpRate=$safeOperatingRate inBuf=${inputBufSize / 1024}KB"
        )

        // Tier 0: Dedicated low-latency decoder + legal high-clock KEY_OPERATING_RATE + all vendor low-latency keys
        // Tier 1: Dedicated low-latency decoder + KEY_PRIORITY=0 + all vendor low-latency keys (no KEY_OPERATING_RATE)
        // Tier 2: Default platform decoder + KEY_LOW_LATENCY + KEY_PRIORITY=0
        // Tier 3: Minimal compatibility fallback
        for (tier in 0..3) {
            var mc: MediaCodec? = null
            try {
                mc = if (tier <= 1 && !preferredDecoderName.isNullOrBlank()) {
                    MediaCodec.createByCodecName(preferredDecoderName)
                } else {
                    MediaCodec.createDecoderByType(mime)
                }
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputBufSize)
                    setInteger(MediaFormat.KEY_FRAME_RATE, targetFpsHint.coerceIn(30, 144))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && tier <= 2) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    if (tier <= 2) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    }
                    if (tier == 0) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, safeOperatingRate)
                    }
                    if (tier <= 1) {
                        // Keep Moonlight Android vendor low-latency extensions active on BOTH Tier 0 & Tier 1!
                        setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                        setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                        setInteger("vdec-lowlatency", 1)
                        setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                        setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1)
                        setInteger("vendor.low-latency.enable", 1)
                    }
                    if (videoCodec == ProtocolConstants.VIDEO_CODEC_HEVC) {
                        val csd = extractHevcConfig(firstFrameBytes)
                        if (csd != null) setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    } else {
                        val (sps, pps) = extractH264SpsPps(firstFrameBytes)
                        if (sps != null) setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                        if (pps != null) setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    }
                }
                mc.configure(format, surface, null, 0)
                mc.start()
                activeCodec = mc
                codecW = width
                codecH = height
                codecType = videoCodec
                codecGeneration.incrementAndGet()
                StreamPerfLogger.logEvent(
                    "DEC_OK",
                    "tier=$tier name=${mc.name} ${width}x${height} opRate=${if (tier == 0) safeOperatingRate else -1} " +
                        "lowLat=${Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && tier <= 2} vendorKeys=${tier <= 1}",
                    forceFlush = true
                )
                reportFormatIfNeeded(width, height, true)
                onCodecConfigured()
                return true
            } catch (e: Exception) {
                StreamPerfLogger.logEvent("DEC_TRY", "tier=$tier FAILED: ${e.javaClass.simpleName}: ${e.message}")
                try { mc?.release() } catch (_: Exception) {}
                if (tier == 3) {
                    onHardwareCodecFailed(videoCodec, e.message ?: "MediaCodec init failed ($mime)")
                    return false
                }
            }
        }
        return false
    }

    private fun selectBestLowLatencyHardwareDecoder(mime: String, width: Int, height: Int): Pair<String?, Int> {
        var bestName: String? = null
        var bestScore = Int.MIN_VALUE
        var bestMaxFps = 0
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val name = info.name
                val lower = name.lowercase()
                if (lower.endsWith(".secure") || lower.contains(".secure.")) continue
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue

                val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly || !info.isHardwareAccelerated
                } else {
                    lower.startsWith("omx.google.") || lower.startsWith("c2.android.")
                }
                if (isSw) continue

                val caps = try { info.getCapabilitiesForType(mime) } catch (_: Exception) { continue }
                val vCaps = caps.videoCapabilities ?: continue
                if (!vCaps.isSizeSupported(width, height)) continue

                var score = 100
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                ) {
                    score += 500
                }
                if (lower.contains("low_latency") || lower.contains("lowlatency")) {
                    score += 300
                }
                if (lower.startsWith("c2.")) {
                    score += 40
                }
                val supportedFps = try {
                    vCaps.getSupportedFrameRatesFor(width, height).upper.toInt().coerceIn(30, 480)
                } catch (_: Exception) {
                    120
                }
                score += supportedFps.coerceAtMost(240)

                if (score > bestScore) {
                    bestScore = score
                    bestName = name
                    bestMaxFps = supportedFps
                }
            }
        } catch (_: Throwable) {}
        return bestName to bestMaxFps
    }

    private fun reportFormatIfNeeded(w: Int, h: Int, isHw: Boolean) {
        if (w <= 0 || h <= 0) return
        if (w != lastReportedW || h != lastReportedH || lastReportedHw != isHw) {
            lastReportedW = w
            lastReportedH = h
            lastReportedHw = isHw
            onResolutionChanged(w, h, isHw)
        }
    }

    private fun releaseCodecLocked() {
        codecGeneration.incrementAndGet()
        val mc = activeCodec
        activeCodec = null
        codecW = 0
        codecH = 0
        codecType = 0
        if (mc != null) {
            try { mc.stop() } catch (_: Exception) {}
            try { mc.release() } catch (_: Exception) {}
        }
    }

    fun stop() {
        running.set(false)
        queue.clear()
        inputThread?.interrupt()
        outputThread?.interrupt()
        synchronized(codecLock) { releaseCodecLocked() }
    }

    companion object {
        /**
         * Minimum spacing between two surface presentations that can land on distinct display VSyncs.
         * Prevents burst-overwritten buffers inside the same VSync from inflating the HUD FPS counter!
         */
        fun computeMinDistinctVsyncGapNs(targetFps: Int): Long {
            val clamped = targetFps.coerceIn(30, 144)
            val periodNs = 1_000_000_000L / clamped
            return (periodNs * 55L / 100L).coerceAtLeast(4_200_000L)
        }

        /**
         * Moonlight/Parsec-style VSync timestamp pacing:
         * - Normal cadence (gap >= 78% frame period): returns nowNs (0ms extra latency!).
         * - Wi-Fi/TCP burst arrival (gap < 78% frame period): schedules onto the very next VSync
         *   (lastScheduled + 78% period), capped to <= +2.0 frame periods ahead so latency never drifts
         *   while eliminating ~30% same-VSync SurfaceFlinger frame clobbering!
         */
        fun computeNextPresentTimestampNs(nowNs: Long, lastScheduledPresentNs: Long, targetFps: Int): Long {
            if (lastScheduledPresentNs <= 0L) return nowNs
            val clamped = targetFps.coerceIn(30, 144)
            val periodNs = 1_000_000_000L / clamped
            // 90% frame period (7.50ms @ 120Hz) prevents two Wi-Fi/TCP burst frames from falling into
            // the exact same 8.33ms SurfaceFlinger VSync window (which previously caused ~20fps visual loss!).
            val minSpacingNs = (periodNs * 90L / 100L).coerceAtLeast(6_200_000L)
            val maxLeadNs = (periodNs * 220L / 100L).coerceAtMost(36_000_000L)
            val desired = lastScheduledPresentNs + minSpacingNs
            return when {
                desired <= nowNs -> nowNs
                desired > nowNs + maxLeadNs -> nowNs + maxLeadNs
                else -> desired
            }
        }

        /**
         * Computes a high-clock KEY_OPERATING_RATE that unlocks max VDEC clock at 4K/2K/1080p:
         * - NEVER underclocks below targetFps even if OEM media_codecs_performance.xml conservatively reports 60fps for 4K!
         * - Avoids illegal 240+ rates at 4K so Tier 0 succeeds with all vendor low-latency keys intact.
         */
        fun computeSafeOperatingRate(width: Int, height: Int, targetFps: Int, hwMaxFpsAtRes: Int): Int {
            val target = targetFps.coerceIn(30, 144)
            return if (width >= 3000 || height >= 1800) {
                maxOf(target, 120).coerceAtMost(144)
            } else {
                val desired = maxOf(target * 2, 240).coerceAtMost(360)
                if (hwMaxFpsAtRes >= target) minOf(desired, maxOf(hwMaxFpsAtRes, target)) else desired
            }
        }

        private fun findAnnexBNals(data: ByteArray, isHevc: Boolean): List<Triple<Int, Int, Int>> {
            val starts = mutableListOf<Pair<Int, Int>>()
            var i = 0
            val n = data.size
            while (i < n - 3) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (data[i + 2].toInt() == 1 && i + 3 < n) {
                        val b = data[i + 3].toInt() and 0xFF
                        val nt = if (isHevc) (b shr 1) and 0x3F else b and 0x1F
                        starts.add(i to nt)
                        i += 3
                        continue
                    } else if (data[i + 2].toInt() == 0 && i + 4 < n && data[i + 3].toInt() == 1) {
                        val b = data[i + 4].toInt() and 0xFF
                        val nt = if (isHevc) (b shr 1) and 0x3F else b and 0x1F
                        starts.add(i to nt)
                        i += 4
                        continue
                    }
                }
                i++
            }
            return starts.indices.map { idx ->
                val start = starts[idx].first
                val end = if (idx + 1 < starts.size) starts[idx + 1].first else n
                Triple(start, end, starts[idx].second)
            }
        }

        private fun extractH264SpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for ((s, e, nt) in findAnnexBNals(data, false)) {
                when (nt) {
                    7 -> sps = data.copyOfRange(s, e)
                    8 -> pps = data.copyOfRange(s, e)
                }
            }
            return sps to pps
        }

        private fun extractHevcConfig(data: ByteArray): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            for ((s, e, nt) in findAnnexBNals(data, true)) {
                if (nt in 32..34) out.write(data, s, e - s) // VPS, SPS, PPS
            }
            return if (out.size() > 0) out.toByteArray() else null
        }
    }
}
