package com.landesk.client.stream

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Pure JVM-testable snapshot of one 1-second streaming telemetry window.
 */
data class PerfWindowSnapshot(
    val elapsedMs: Long,
    val rxFrames: Int,
    val rxBytes: Long,
    val rxKeyframes: Int,
    val rxSeqDrops: Int,
    val rxMaxFrameBytes: Int,
    val rxGapMaxMs: Long,
    val pcTsDeltaSumMs: Long,
    val pcTsDeltaCount: Int,
    val pcTsDeltaMaxMs: Long,
    val rxQueueMax: Int,
    val rttMs: Int,
    val decInFrames: Int,
    val decInWaitMaxMs: Long,
    val decInTimeouts: Int,
    val decQueueOverflows: Int,
    val decWaitKfSkips: Int,
    val decOutFrames: Int,
    val decBatch1: Int,
    val decBatch2: Int,
    val decBatch3Plus: Int,
    val decDroppedOld: Int,
    val decPresentedFrames: Int,
    val decLatSumUs: Long,
    val decLatCount: Int,
    val decLatMaxUs: Long,
    val panelHz: Float,
    val vsyncTicks: Int,
    val vsyncMaxGapMs: Long,
    val glassCopyOk: Int,
    val glassCopyFail: Int,
    val glassCopySumUs: Long,
    val glassCopyMaxUs: Long,
    val audioPackets: Int,
    val cursorPackets: Int
)

/**
 * Zero-overhead, lock-free on-device streaming performance diagnostic logger for LanDesk Android.
 *
 * Captures end-to-end telemetry across every stage of the 4K remote desktop pipeline:
 *  - Device/SoC hardware decoder capabilities & display refresh modes
 *  - Transport route selection (LAN-TCP vs IPv6 vs UDP-P2P vs Relay), HELLO / HELLO_ACK / STREAM_CONFIG
 *  - MediaCodec decoder selection, tier fallbacks, output format, input waits, timeouts, queue depth & decode latency
 *  - Per-second NET / DEC / UI+Glass breakdown so any stutter or bitrate ceiling is immediately isolated to its exact stage!
 *
 * Persists automatically to app external files (`landesk_perf_log.txt`) so logs survive disconnects and app restarts.
 */
object StreamPerfLogger {
    private const val LOG_FILE_NAME = "landesk_perf_log.txt"
    private const val MAX_MEMORY_LINES = 1800
    private const val MAX_DISK_BYTES = 260 * 1024L

    @Volatile private var appContext: Context? = null
    @Volatile private var loadedFromDisk = false

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_MEMORY_LINES + 16)
    private val pendingDiskLines = ArrayList<String>(64)
    private var lastDiskFlushMs = 0L

    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LanDesk-PerfLogIO").apply { isDaemon = true }
    }

    // ---- Lock-free per-second accumulators (ZERO allocation on hot streaming threads!) ----
    private val rxFrames = AtomicInteger(0)
    private val rxBytes = AtomicLong(0L)
    private val rxKeyframes = AtomicInteger(0)
    private val rxSeqDrops = AtomicInteger(0)
    private val rxMaxFrameBytes = AtomicInteger(0)
    private val rxGapMaxMs = AtomicLong(0L)
    private val pcTsDeltaSumMs = AtomicLong(0L)
    private val pcTsDeltaCount = AtomicInteger(0)
    private val pcTsDeltaMaxMs = AtomicLong(0L)
    private val rxQueueMax = AtomicInteger(0)
    private val latestRttMs = AtomicInteger(0)

    private val decInFrames = AtomicInteger(0)
    private val decInWaitMaxMs = AtomicLong(0L)
    private val decInTimeouts = AtomicInteger(0)
    private val decQueueOverflows = AtomicInteger(0)
    private val decWaitKfSkips = AtomicInteger(0)
    private val decOutFrames = AtomicInteger(0)
    private val decBatch1 = AtomicInteger(0)
    private val decBatch2 = AtomicInteger(0)
    private val decBatch3Plus = AtomicInteger(0)
    private val decDroppedOld = AtomicInteger(0)
    private val decPresentedFrames = AtomicInteger(0)
    private val decLatSumUs = AtomicLong(0L)
    private val decLatCount = AtomicInteger(0)
    private val decLatMaxUs = AtomicLong(0L)

    private val panelHzTimes10 = AtomicInteger(600)
    private val vsyncTicks = AtomicInteger(0)
    private val vsyncMaxGapMs = AtomicLong(0L)
    private val glassCopyOk = AtomicInteger(0)
    private val glassCopyFail = AtomicInteger(0)
    private val glassCopySumUs = AtomicLong(0L)
    private val glassCopyMaxUs = AtomicLong(0L)

    private val audioPackets = AtomicInteger(0)
    private val cursorPackets = AtomicInteger(0)

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!loadedFromDisk) {
            synchronized(lock) {
                if (!loadedFromDisk) {
                    loadedFromDisk = true
                    loadExistingTailLocked(ctx)
                }
            }
        }
    }

    private fun logFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, LOG_FILE_NAME)
    }

    private fun loadExistingTailLocked(context: Context) {
        try {
            val f = logFile(context)
            if (!f.exists() || f.length() <= 0L) return
            val all = f.readLines(Charsets.UTF_8)
            val start = max(0, all.size - MAX_MEMORY_LINES)
            lines.clear()
            for (i in start until all.size) {
                lines.addLast(all[i])
            }
        } catch (_: Throwable) {}
    }

    private fun updateMax(target: AtomicInteger, value: Int) {
        while (true) {
            val prev = target.get()
            if (value <= prev) return
            if (target.compareAndSet(prev, value)) return
        }
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val prev = target.get()
            if (value <= prev) return
            if (target.compareAndSet(prev, value)) return
        }
    }

    fun resetWindowCounters() {
        rxFrames.set(0)
        rxBytes.set(0L)
        rxKeyframes.set(0)
        rxSeqDrops.set(0)
        rxMaxFrameBytes.set(0)
        rxGapMaxMs.set(0L)
        pcTsDeltaSumMs.set(0L)
        pcTsDeltaCount.set(0)
        pcTsDeltaMaxMs.set(0L)
        rxQueueMax.set(0)
        decInFrames.set(0)
        decInWaitMaxMs.set(0L)
        decInTimeouts.set(0)
        decQueueOverflows.set(0)
        decWaitKfSkips.set(0)
        decOutFrames.set(0)
        decBatch1.set(0)
        decBatch2.set(0)
        decBatch3Plus.set(0)
        decDroppedOld.set(0)
        decPresentedFrames.set(0)
        decLatSumUs.set(0L)
        decLatCount.set(0)
        decLatMaxUs.set(0L)
        vsyncTicks.set(0)
        vsyncMaxGapMs.set(0L)
        glassCopyOk.set(0)
        glassCopyFail.set(0)
        glassCopySumUs.set(0L)
        glassCopyMaxUs.set(0L)
        audioPackets.set(0)
        cursorPackets.set(0)
    }

    // ---- Lock-free hot-path recording hooks ----

    fun recordNetFrame(
        payloadBytes: Int,
        isKeyframe: Boolean,
        seqDropped: Int,
        rxGapMs: Long,
        pcTsDeltaMs: Long
    ) {
        rxFrames.incrementAndGet()
        rxBytes.addAndGet(payloadBytes.toLong())
        if (isKeyframe) rxKeyframes.incrementAndGet()
        if (seqDropped > 0) rxSeqDrops.addAndGet(seqDropped)
        updateMax(rxMaxFrameBytes, payloadBytes)
        if (rxGapMs in 0..10_000) updateMax(rxGapMaxMs, rxGapMs)
        if (pcTsDeltaMs in 0..5_000) {
            pcTsDeltaSumMs.addAndGet(pcTsDeltaMs)
            pcTsDeltaCount.incrementAndGet()
            updateMax(pcTsDeltaMaxMs, pcTsDeltaMs)
        }
    }

    fun recordDecoderQueueSize(size: Int) {
        updateMax(rxQueueMax, size)
    }

    fun setLatestRtt(rttMs: Int) {
        latestRttMs.set(rttMs.coerceIn(0, 9999))
    }

    fun recordDecodeInput(waitMs: Long, timedOut: Boolean) {
        if (timedOut) {
            decInTimeouts.incrementAndGet()
        } else {
            decInFrames.incrementAndGet()
        }
        if (waitMs >= 0L) updateMax(decInWaitMaxMs, waitMs)
    }

    fun recordDecodeQueueOverflow() {
        decQueueOverflows.incrementAndGet()
    }

    fun recordDecodeWaitKfSkip() {
        decWaitKfSkips.incrementAndGet()
    }

    fun recordDecodeOutput(
        batchCount: Int,
        droppedOld: Int,
        presentedCount: Int,
        decodeLatencyUs: Long
    ) {
        decOutFrames.addAndGet(batchCount)
        when {
            batchCount <= 1 -> decBatch1.incrementAndGet()
            batchCount == 2 -> decBatch2.incrementAndGet()
            else -> decBatch3Plus.incrementAndGet()
        }
        if (droppedOld > 0) decDroppedOld.addAndGet(droppedOld)
        if (presentedCount > 0) decPresentedFrames.addAndGet(presentedCount)
        if (decodeLatencyUs in 1..2_000_000L) {
            decLatSumUs.addAndGet(decodeLatencyUs)
            decLatCount.incrementAndGet()
            updateMax(decLatMaxUs, decodeLatencyUs)
        }
    }

    fun recordDisplayVsync(gapMs: Long, panelHz: Float) {
        vsyncTicks.incrementAndGet()
        if (gapMs in 0..5_000) updateMax(vsyncMaxGapMs, gapMs)
        if (panelHz in 10f..480f) {
            panelHzTimes10.set((panelHz * 10f).toInt())
        }
    }

    fun recordGlassCopy(durationUs: Long, success: Boolean) {
        if (success) {
            glassCopyOk.incrementAndGet()
        } else {
            glassCopyFail.incrementAndGet()
        }
        if (durationUs in 0..5_000_000L) {
            glassCopySumUs.addAndGet(durationUs)
            updateMax(glassCopyMaxUs, durationUs)
        }
    }

    fun recordAudioPacket() {
        audioPackets.incrementAndGet()
    }

    fun recordCursorShapePacket() {
        cursorPackets.incrementAndGet()
    }

    // ---- Session & Event Logging ----

    fun startNewSession(
        context: Context,
        hostLabel: String,
        requestedSummary: String,
        displaySummary: String
    ) {
        init(context)
        resetWindowCounters()
        val nowFull = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val socInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "SoC=${Build.SOC_MANUFACTURER}/${Build.SOC_MODEL}"
        } else {
            "HW=${Build.HARDWARE}"
        }
        val header = buildList {
            add("")
            add("==================== LANDESK PERF SESSION $nowFull ====================")
            add("APP     LanDesk-Android v6.1.0 | Target=$hostLabel")
            add("DEVICE  ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | $socInfo")
            add("DISPLAY $displaySummary")
            add("REQUEST $requestedSummary")
            add("HWDECS  ${probeHardwareDecodersSummary()}")
        }
        appendLines(header, forceDiskFlush = true)
    }

    fun endSession(reason: String) {
        logEvent("SESSION", "END reason=$reason", forceFlush = true)
    }

    fun logEvent(tag: String, message: String, forceFlush: Boolean = false) {
        val ts = formatTimeMs(System.currentTimeMillis())
        appendLines(listOf("[$ts] ${tag.padEnd(7)} $message"), forceDiskFlush = forceFlush)
    }

    fun consumeWindowSnapshot(elapsedMs: Long): PerfWindowSnapshot {
        return PerfWindowSnapshot(
            elapsedMs = elapsedMs.coerceAtLeast(1L),
            rxFrames = rxFrames.getAndSet(0),
            rxBytes = rxBytes.getAndSet(0L),
            rxKeyframes = rxKeyframes.getAndSet(0),
            rxSeqDrops = rxSeqDrops.getAndSet(0),
            rxMaxFrameBytes = rxMaxFrameBytes.getAndSet(0),
            rxGapMaxMs = rxGapMaxMs.getAndSet(0L),
            pcTsDeltaSumMs = pcTsDeltaSumMs.getAndSet(0L),
            pcTsDeltaCount = pcTsDeltaCount.getAndSet(0),
            pcTsDeltaMaxMs = pcTsDeltaMaxMs.getAndSet(0L),
            rxQueueMax = rxQueueMax.getAndSet(0),
            rttMs = latestRttMs.get(),
            decInFrames = decInFrames.getAndSet(0),
            decInWaitMaxMs = decInWaitMaxMs.getAndSet(0L),
            decInTimeouts = decInTimeouts.getAndSet(0),
            decQueueOverflows = decQueueOverflows.getAndSet(0),
            decWaitKfSkips = decWaitKfSkips.getAndSet(0),
            decOutFrames = decOutFrames.getAndSet(0),
            decBatch1 = decBatch1.getAndSet(0),
            decBatch2 = decBatch2.getAndSet(0),
            decBatch3Plus = decBatch3Plus.getAndSet(0),
            decDroppedOld = decDroppedOld.getAndSet(0),
            decPresentedFrames = decPresentedFrames.getAndSet(0),
            decLatSumUs = decLatSumUs.getAndSet(0L),
            decLatCount = decLatCount.getAndSet(0),
            decLatMaxUs = decLatMaxUs.getAndSet(0L),
            panelHz = panelHzTimes10.get() / 10f,
            vsyncTicks = vsyncTicks.getAndSet(0),
            vsyncMaxGapMs = vsyncMaxGapMs.getAndSet(0L),
            glassCopyOk = glassCopyOk.getAndSet(0),
            glassCopyFail = glassCopyFail.getAndSet(0),
            glassCopySumUs = glassCopySumUs.getAndSet(0L),
            glassCopyMaxUs = glassCopyMaxUs.getAndSet(0L),
            audioPackets = audioPackets.getAndSet(0),
            cursorPackets = cursorPackets.getAndSet(0)
        )
    }

    fun formatWindowLines(
        tsLabel: String,
        snap: PerfWindowSnapshot,
        resolutionLabel: String,
        codecLabel: String,
        modeLabel: String,
        targetBitrateMbps: Float,
        hudFps: Float
    ): List<String> {
        val sec = snap.elapsedMs / 1000.0
        val rxFps = snap.rxFrames / sec
        val wireMbps = (snap.rxBytes * 8.0) / (snap.elapsedMs * 1000.0)
        val avgKB = if (snap.rxFrames > 0) (snap.rxBytes / snap.rxFrames) / 1024L else 0L
        val maxKB = snap.rxMaxFrameBytes / 1024
        val pcTsAvg = if (snap.pcTsDeltaCount > 0) snap.pcTsDeltaSumMs.toDouble() / snap.pcTsDeltaCount else 0.0

        val inFps = snap.decInFrames / sec
        val outFps = snap.decOutFrames / sec
        val rendFps = snap.decPresentedFrames / sec
        val decLatAvgMs = if (snap.decLatCount > 0) (snap.decLatSumUs / 1000.0) / snap.decLatCount else 0.0
        val decLatMaxMs = snap.decLatMaxUs / 1000.0

        val vsyncFps = snap.vsyncTicks / sec
        val glassTotal = snap.glassCopyOk + snap.glassCopyFail
        val glassFps = snap.glassCopyOk / sec
        val glassAvgMs = if (glassTotal > 0) (snap.glassCopySumUs / 1000.0) / glassTotal else 0.0
        val glassMaxMs = snap.glassCopyMaxUs / 1000.0

        val line1 = String.format(
            Locale.US,
            "[%s] NET rxFps=%.1f hudFps=%.1f (%s %s %s) | wire=%.2fM/tgt=%.1fM | avgKB=%d maxKB=%d kf=%d dropSeq=%d | rtt=%dms rxGapMax=%dms pcTs=%.1f/%dms qMax=%d",
            tsLabel, rxFps, hudFps, resolutionLabel, codecLabel, modeLabel,
            wireMbps, targetBitrateMbps, avgKB, maxKB, snap.rxKeyframes, snap.rxSeqDrops,
            snap.rttMs, snap.rxGapMaxMs, pcTsAvg, snap.pcTsDeltaMaxMs, snap.rxQueueMax
        )
        val line2 = String.format(
            Locale.US,
            "[%s] DEC in=%.1f out=%.1f rend=%.1f | inWaitMax=%dms inTo=%d qOvf=%d skipKf=%d | batch(1/2/3+)=%d/%d/%d dropOld=%d | decLat=%.1f/%.1fms",
            tsLabel, inFps, outFps, rendFps,
            snap.decInWaitMaxMs, snap.decInTimeouts, snap.decQueueOverflows, snap.decWaitKfSkips,
            snap.decBatch1, snap.decBatch2, snap.decBatch3Plus, snap.decDroppedOld,
            decLatAvgMs, decLatMaxMs
        )
        val line3 = String.format(
            Locale.US,
            "[%s] UI  panel=%.0fHz vsync=%.1f(maxGap=%dms) | glass=%.1f(avg=%.1fms max=%.1fms fail=%d) | aud=%d cur=%d",
            tsLabel, snap.panelHz, vsyncFps, snap.vsyncMaxGapMs,
            glassFps, glassAvgMs, glassMaxMs, snap.glassCopyFail,
            snap.audioPackets, snap.cursorPackets
        )
        return listOf(line1, line2, line3)
    }

    fun flushSecondSummary(
        elapsedMs: Long,
        resolutionLabel: String,
        codecLabel: String,
        modeLabel: String,
        targetBitrateMbps: Float,
        hudFps: Float
    ) {
        val snap = consumeWindowSnapshot(elapsedMs)
        val ts = formatTimeMs(System.currentTimeMillis())
        val formatted = formatWindowLines(ts, snap, resolutionLabel, codecLabel, modeLabel, targetBitrateMbps, hudFps)
        appendLines(formatted, forceDiskFlush = false)
    }

    private fun appendLines(newLines: List<String>, forceDiskFlush: Boolean) {
        val now = System.currentTimeMillis()
        var batchToWrite: List<String>? = null
        synchronized(lock) {
            for (line in newLines) {
                if (lines.size >= MAX_MEMORY_LINES) lines.removeFirst()
                lines.addLast(line)
                pendingDiskLines.add(line)
            }
            if (forceDiskFlush || pendingDiskLines.size >= 12 || (now - lastDiskFlushMs) >= 2000L) {
                batchToWrite = ArrayList(pendingDiskLines)
                pendingDiskLines.clear()
                lastDiskFlushMs = now
            }
        }
        val toWrite = batchToWrite
        val ctx = appContext
        if (!toWrite.isNullOrEmpty() && ctx != null) {
            diskExecutor.execute { writeBatchToDisk(ctx, toWrite) }
        }
    }

    private fun writeBatchToDisk(context: Context, batch: List<String>) {
        try {
            val f = logFile(context)
            f.parentFile?.mkdirs()
            val text = buildString {
                for (l in batch) {
                    append(l).append('\n')
                }
            }
            f.appendText(text, Charsets.UTF_8)
            if (f.length() > MAX_DISK_BYTES) {
                val allBytes = f.readBytes()
                val keepBytes = (MAX_DISK_BYTES * 3L / 4L).toInt().coerceAtMost(allBytes.size)
                var startIdx = allBytes.size - keepBytes
                while (startIdx < allBytes.size && allBytes[startIdx] != '\n'.code.toByte()) {
                    startIdx++
                }
                if (startIdx < allBytes.size) startIdx++
                f.writeBytes(allBytes.copyOfRange(startIdx.coerceIn(0, allBytes.size), allBytes.size))
            }
        } catch (_: Throwable) {}
    }

    fun flushNowSync(context: Context) {
        init(context)
        val batch: List<String>
        synchronized(lock) {
            batch = ArrayList(pendingDiskLines)
            pendingDiskLines.clear()
            lastDiskFlushMs = System.currentTimeMillis()
        }
        if (batch.isNotEmpty()) {
            writeBatchToDisk(context.applicationContext, batch)
        }
    }

    fun getRecentLogText(context: Context, maxLines: Int = 220): String {
        init(context)
        synchronized(lock) {
            if (lines.isEmpty()) return ""
            val list = lines.toList()
            val start = max(0, list.size - maxLines)
            return list.subList(start, list.size).joinToString("\n")
        }
    }

    fun getFullLogText(context: Context): String {
        flushNowSync(context)
        synchronized(lock) {
            if (lines.isNotEmpty()) {
                return lines.joinToString("\n")
            }
        }
        return try {
            val f = logFile(context)
            if (f.exists()) f.readText(Charsets.UTF_8) else ""
        } catch (_: Throwable) {
            ""
        }
    }

    fun getLineCount(context: Context): Int {
        init(context)
        synchronized(lock) { return lines.size }
    }

    fun clearLog(context: Context) {
        init(context)
        synchronized(lock) {
            lines.clear()
            pendingDiskLines.clear()
        }
        diskExecutor.execute {
            try {
                val f = logFile(context.applicationContext)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
    }

    /**
     * Writes a timestamped snapshot into app cacheDir suitable for FileProvider Intent.ACTION_SEND sharing.
     */
    fun prepareShareFile(context: Context): File? {
        val text = getFullLogText(context)
        if (text.isBlank()) return null
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outDir = File(context.cacheDir, "perf_logs").apply { mkdirs() }
            // Keep cache tidy (delete older exported snapshots)
            outDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach {
                try { it.delete() } catch (_: Throwable) {}
            }
            val file = File(outDir, "LanDesk_PerfLog_$stamp.txt")
            file.writeText(text, Charsets.UTF_8)
            file
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Exports a timestamped .txt copy into public Download/ folder (zero storage permissions needed on Android 10+!).
     * Returns the display path on success, or null on failure.
     */
    fun exportToDownloads(context: Context): String? {
        val text = getFullLogText(context)
        if (text.isBlank()) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "LanDesk_PerfLog_$stamp.txt"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LanDesk")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
                resolver.openOutputStream(uri)?.use { os ->
                    os.write(text.toByteArray(Charsets.UTF_8))
                    os.flush()
                }
                "Download/LanDesk/$fileName"
            } else {
                val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "LanDesk").apply { mkdirs() }
                val f = File(dir, fileName)
                f.writeText(text, Charsets.UTF_8)
                f.absolutePath
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return sdf.format(Date(ms))
    }

    private fun probeHardwareDecodersSummary(): String {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val entries = ArrayList<String>()
            for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
                val tag = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "AVC"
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
                    val caps = try { info.getCapabilitiesForType(mime) } catch (_: Throwable) { continue }
                    val vCaps = caps.videoCapabilities ?: continue
                    val ll = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    } else false
                    val fps4k = try {
                        if (vCaps.isSizeSupported(3840, 2160)) vCaps.getSupportedFrameRatesFor(3840, 2160).upper.toInt() else -1
                    } catch (_: Throwable) { -2 }
                    entries.add("$tag:$name(ll=$ll,4kMax=${fps4k}fps)")
                }
            }
            if (entries.isEmpty()) "none" else entries.joinToString("; ")
        } catch (t: Throwable) {
            "probeErr:${t.message}"
        }
    }
}
