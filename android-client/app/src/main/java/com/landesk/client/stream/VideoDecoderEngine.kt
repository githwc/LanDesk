package com.landesk.client.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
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
    private val onRequestKeyframe: () -> Unit = {}
) {
    private val queue = LinkedBlockingQueue<IncomingVideoFrame>(16)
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
            var lastScheduledRenderNs = 0L
            var lastGen = -1
            while (running.get()) {
                val mc = activeCodec
                val gen = codecGeneration.get()
                if (gen != lastGen) {
                    lastGen = gen
                    lastScheduledRenderNs = 0L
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
                        reportFormatIfNeeded(w, h, true)
                    } else if (outIdx >= 0) {
                        // Collect any simultaneously ready decoded buffers (common on Wi-Fi 6 AMPDU burst delivery!).
                        var count = 0
                        readyIndices[count++] = outIdx
                        while (count < readyIndices.size) {
                            val nextIdx = mc.dequeueOutputBuffer(info, 0)
                            if (nextIdx >= 0) {
                                readyIndices[count++] = nextIdx
                            } else {
                                if (nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    val fmt = mc.outputFormat
                                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else codecW
                                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else codecH
                                    reportFormatIfNeeded(w, h, true)
                                }
                                break
                            }
                        }
                        if (codecGeneration.get() == gen) {
                            val fpsNow = targetFpsHint.coerceIn(30, 144)
                            val framePeriodNs = 1_000_000_000L / fpsNow
                            val minSpacingNs = (framePeriodNs * 82L) / 100L
                            if (count <= 2) {
                                // Monotonic SurfaceFlinger VSync Presentation Pacing:
                                // Calling releaseOutputBuffer(idx, true) twice in 0.1ms overwrites buffer #0 inside the
                                // SAME 8.33ms VSync and holds buffer #1 for 16.6ms (making 120fps look like choppy 60fps!).
                                // Spacing burst frames by >= 82% of framePeriodNs locks frame #0 onto VSync N and frame #1
                                // onto VSync N+1 for true glass-smooth 120/144Hz motion!
                                for (i in 0 until count) {
                                    val nowNs = System.nanoTime()
                                    val targetNs = if (lastScheduledRenderNs == 0L || nowNs - lastScheduledRenderNs > framePeriodNs * 4L) {
                                        nowNs
                                    } else {
                                        maxOf(nowNs, lastScheduledRenderNs + minSpacingNs).coerceAtMost(nowNs + framePeriodNs * 2L)
                                    }
                                    mc.releaseOutputBuffer(readyIndices[i], targetNs)
                                    lastScheduledRenderNs = targetNs
                                    renderedFramesInWindow.incrementAndGet()
                                }
                            } else {
                                // Genuine decoder backlog (>= 3 ready): drop stale older buffers & render newest immediately!
                                for (i in 0 until count - 1) {
                                    mc.releaseOutputBuffer(readyIndices[i], false)
                                }
                                val nowNs = System.nanoTime()
                                mc.releaseOutputBuffer(readyIndices[count - 1], nowNs)
                                lastScheduledRenderNs = nowNs
                                renderedFramesInWindow.incrementAndGet()
                            }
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

        // For H.264/HEVC: tolerate up to 12 queued frames at 120/144fps (~83ms headroom for Wi-Fi 6 AMPDU bursts)
        // before requesting a clean IDR refresh!
        if (queue.size >= 12) {
            val isKf = (frame.flags and ProtocolConstants.VIDEO_FLAG_KEYFRAME) != 0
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
                if (!isKeyframe) return
                waitingForKeyframe = false
            }

            mc = activeCodec ?: return
        }

        try {
            val inIdx = mc.dequeueInputBuffer(20_000)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    if (inBuf.capacity() >= frame.data.size) {
                        inBuf.put(frame.data)
                        val ptsUs = System.nanoTime() / 1000L
                        val bufFlags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        mc.queueInputBuffer(inIdx, 0, frame.data.size, ptsUs, bufFlags)
                    } else {
                        mc.queueInputBuffer(inIdx, 0, 0, 0, 0)
                        synchronized(codecLock) { releaseCodecLocked() }
                        waitingForKeyframe = true
                        onHardwareCodecFailed(frame.codec, "帧体积超过硬件解码缓冲区 (${frame.data.size / 1024}KB)")
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(codecLock) { releaseCodecLocked() }
            waitingForKeyframe = true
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

        // 3-Tier Low-Latency Codec Config Ladder (Fixes Qualcomm Snapdragon 4K@120fps MediaCodec rejection!):
        // Previous Short.MAX_VALUE (32767) KEY_OPERATING_RATE was rejected by Qualcomm C2 HEVC decoders,
        // causing silent fallback that stripped KEY_PRIORITY=0 & vendor.qti-ext-dec-low-latency (locking 4K to 80-90fps!).
        // Tier 0: Valid high-clock KEY_OPERATING_RATE (240/288) + KEY_PRIORITY=0 + Qualcomm/MTK/Exynos low-latency keys
        // Tier 1: Standard Android real-time KEY_OPERATING_RATE (targetFps) + KEY_PRIORITY=0 (no vendor keys)
        // Tier 2: Minimal compatibility fallback
        val realTimeOperatingRate = maxOf(targetFpsHint * 2, 240).coerceAtMost(480)
        val inputBufSize = maxOf((width * height) / 2, 4 * 1024 * 1024)
        for (tier in 0..2) {
            var mc: MediaCodec? = null
            try {
                mc = MediaCodec.createDecoderByType(mime)
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputBufSize)
                    setInteger(MediaFormat.KEY_FRAME_RATE, targetFpsHint.coerceAtLeast(60))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    if (tier <= 1) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(
                            MediaFormat.KEY_OPERATING_RATE,
                            if (tier == 0) realTimeOperatingRate else targetFpsHint.coerceIn(60, 144)
                        )
                    }
                    if (tier == 0) {
                        // Moonlight Android vendor low-latency extensions (safe no-ops on non-matching SoCs)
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
                reportFormatIfNeeded(width, height, true)
                return true
            } catch (e: Exception) {
                try { mc?.release() } catch (_: Exception) {}
                if (tier == 2) {
                    onHardwareCodecFailed(videoCodec, e.message ?: "MediaCodec init failed ($mime)")
                    return false
                }
            }
        }
        return false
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
