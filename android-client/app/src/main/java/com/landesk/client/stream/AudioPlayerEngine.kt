package com.landesk.client.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-healing ultra-low-latency Android PCM AudioTrack engine:
 * - Automatically detects ERROR_DEAD_OBJECT / audio-route hot-swap (plugging/unplugging Bluetooth
 *   earbuds or wired headset mid-stream) and seamlessly rebuilds AudioTrack without silent lockups!
 * - Flushes stale PCM buffers on mute/unmute transitions for zero lag/echo.
 */
class AudioPlayerEngine {
    private val queue = LinkedBlockingQueue<ByteArray>(8)
    private val running = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var currentSampleRate = 0
    private var currentChannels = 0
    private var thread: Thread? = null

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
        if (!running.get() || muted) return
        if (track == null || currentSampleRate != sampleRate || currentChannels != channels) {
            initTrack(sampleRate, channels)
        }
        // Keep max 3 chunks (~60ms) queued so audio stays tightly synced with low-latency video
        while (queue.size >= 3) {
            queue.poll()
        }
        queue.offer(pcmBytes)
    }

    @Synchronized
    private fun initTrack(sampleRate: Int, channels: Int) {
        releaseTrack()
        try {
            val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf, 4096)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            track = builder.build().apply { play() }
            currentSampleRate = sampleRate
            currentChannels = channels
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
