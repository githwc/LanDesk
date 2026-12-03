package com.landesk.client.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-healing Adaptive Ultra-Low-Latency Android PCM AudioTrack engine:
 * - Routes through Android FastMixer (USAGE_GAME + PERFORMANCE_MODE_LOW_LATENCY) and starts
 *   with a tight 20ms active AudioTrack buffer via API 24+ setBufferSizeInFrames() so LAN audio
 *   stays tightly synced with 15-25ms video (~35-50ms total end-to-end).
 * - Dynamically monitors AudioTrack.underrunCount: if Wi-Fi/5G jitter causes an underrun, smoothly
 *   expands the active buffer (up to 60ms) in-place without restarting AudioTrack or causing gaps,
 *   then gently shrinks back down after 8s of clean playback.
 * - Automatically detects ERROR_DEAD_OBJECT / audio-route hot-swap (Bluetooth/headset changes)
 *   and seamlessly rebuilds AudioTrack without silent lockups.
 */
class AudioPlayerEngine {
    companion object {
        private const val MIN_ACTIVE_BUFFER_MS = 20
        private const val MAX_ACTIVE_BUFFER_MS = 60
        private const val CAPACITY_BUFFER_MS = 80
        private const val SHRINK_CLEAN_WINDOW_MS = 8_000L
        private const val SILENCE_GAP_FLUSH_MS = 250L
    }

    private val queue = LinkedBlockingQueue<ByteArray>(12)
    private val running = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var currentSampleRate = 0
    private var currentChannels = 0
    private var thread: Thread? = null

    @Volatile
    private var activeTargetMs: Int = MIN_ACTIVE_BUFFER_MS
    private var lastUnderrunCount: Int = 0
    private var lastUnderrunElapsedMs: Long = 0L
    private var lastSubmitElapsedMs: Long = 0L

    @Volatile
    var muted: Boolean = false
        set(value) {
            field = value
            if (value) {
                queue.clear()
            }
        }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}
            var consecutiveErrors = 0
            while (running.get()) {
                val chunk = try {
                    queue.poll(80, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                if (muted) continue
                try {
                    val activeTrack = track
                    if (activeTrack == null || activeTrack.state != AudioTrack.STATE_INITIALIZED) {
                        if (currentSampleRate > 0 && currentChannels > 0) {
                            initTrack(currentSampleRate, currentChannels)
                        }
                        continue
                    }
                    // WRITE_BLOCKING on dedicated urgent audio thread prevents half-dropped chunk crackles!
                    val written = activeTrack.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        // ERROR_DEAD_OBJECT / Bluetooth route switch -> rebuild AudioTrack immediately!
                        consecutiveErrors++
                        val sr = currentSampleRate
                        val ch = currentChannels
                        if (sr > 0 && ch > 0) {
                            initTrack(sr, ch)
                            if (consecutiveErrors > 3) {
                                try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                            }
                        }
                    } else {
                        consecutiveErrors = 0
                        adaptBufferSizeIfNeeded(activeTrack)
                    }
                } catch (_: Exception) {
                    val sr = currentSampleRate
                    val ch = currentChannels
                    if (sr > 0 && ch > 0) initTrack(sr, ch)
                }
            }
            releaseTrack()
        }, "LanDesk-AudioPlayer").apply { isDaemon = true; start() }
    }

    fun submitPcm(sampleRate: Int, channels: Int, pcmBytes: ByteArray) {
        if (!running.get() || muted || pcmBytes.isEmpty()) return
        if (track == null || currentSampleRate != sampleRate || currentChannels != channels) {
            initTrack(sampleRate, channels)
        }

        val now = SystemClock.elapsedRealtime()
        if (lastSubmitElapsedMs > 0L && now - lastSubmitElapsedMs > SILENCE_GAP_FLUSH_MS) {
            queue.clear()
        }
        lastSubmitElapsedMs = now

        val bytesPerMs = maxOf(1, (sampleRate * channels * 2) / 1000)
        val chunkMs = maxOf(5, pcmBytes.size / bytesPerMs)
        // Allow ~20-30ms queue on clean LAN (2-3 x 10ms chunks), scaling up smoothly if jitter detected
        val maxQueueChunks = ((activeTargetMs + 10) / chunkMs).coerceIn(2, 6)
        while (queue.size >= maxQueueChunks) {
            queue.poll()
        }
        queue.offer(pcmBytes)
    }

    private fun adaptBufferSizeIfNeeded(activeTrack: AudioTrack) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val sr = currentSampleRate
        if (sr <= 0) return

        val now = SystemClock.elapsedRealtime()
        val curUnderruns = try { activeTrack.underrunCount } catch (_: Exception) { return }
        if (curUnderruns > lastUnderrunCount) {
            lastUnderrunCount = curUnderruns
            lastUnderrunElapsedMs = now
            val nextMs = (activeTargetMs + 10).coerceAtMost(MAX_ACTIVE_BUFFER_MS)
            if (nextMs != activeTargetMs) {
                activeTargetMs = nextMs
                applyActiveBufferFrames(activeTrack, sr, nextMs)
            }
        } else if (activeTargetMs > MIN_ACTIVE_BUFFER_MS && now - lastUnderrunElapsedMs >= SHRINK_CLEAN_WINDOW_MS) {
            lastUnderrunElapsedMs = now
            val nextMs = (activeTargetMs - 5).coerceAtLeast(MIN_ACTIVE_BUFFER_MS)
            if (nextMs != activeTargetMs) {
                activeTargetMs = nextMs
                applyActiveBufferFrames(activeTrack, sr, nextMs)
            }
        }
    }

    private fun applyActiveBufferFrames(activeTrack: AudioTrack, sampleRate: Int, targetMs: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val capacityFrames = activeTrack.bufferCapacityInFrames
            val desiredFrames = ((sampleRate * targetMs) / 1000).coerceIn(240, maxOf(240, capacityFrames))
            activeTrack.setBufferSizeInFrames(desiredFrames)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun initTrack(sampleRate: Int, channels: Int) {
        releaseTrack()
        try {
            val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val bytesPerFrame = channels * 2
            val capacityBytes = maxOf(minBuf, (sampleRate * CAPACITY_BUFFER_MS / 1000) * bytesPerFrame)

            // USAGE_GAME + CONTENT_TYPE_UNKNOWN avoids Android/HyperOS deep-buffer music offload so AudioFlinger
            // keeps this track on the hardware low-latency FastMixer path!
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(capacityBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            val created = builder.build()
            activeTargetMs = MIN_ACTIVE_BUFFER_MS
            applyActiveBufferFrames(created, sampleRate, activeTargetMs)
            created.play()

            track = created
            currentSampleRate = sampleRate
            currentChannels = channels
            lastUnderrunCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try { created.underrunCount } catch (_: Exception) { 0 }
            } else 0
            lastUnderrunElapsedMs = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            releaseTrack()
        }
    }

    @Synchronized
    private fun releaseTrack() {
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
        currentSampleRate = 0
        currentChannels = 0
    }

    fun stop() {
        running.set(false)
        queue.clear()
        thread?.interrupt()
        releaseTrack()
    }
}
