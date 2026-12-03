package com.landesk.client.stream

import android.os.Build
import android.os.Handler
import android.os.Looper
import com.landesk.client.protocol.*
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ConnectionStatus(val label: String) {
    CONNECTING("连接中"),
    WAITING_APPROVAL("等待电脑确认"),
    AUTH_REQUIRED("等待密码验证"),
    CONNECTED("已连接"),
    RECONNECTING("正在重连"),
    OFFLINE("已断开")
}

data class StreamStats(
    val durationSec: Long,
    val connectionModeLabel: String,
    val fps: Float,
    val bitrateMbps: Float,
    val targetBitrateMbps: Float,
    val latencyMs: Int,
    val frameIntervalMs: Int,
    val lossPercent: Float,
    val width: Int,
    val height: Int,
    val codecLabel: String,
    val networkLabel: String,
    val remoteIp: String = "",
    val localIp: String = "",
    val isRelayed: Boolean = false,
    val fallbackReason: String = ""
)

data class LivePhysicalRouteContext(
    val tcpSocketFactory: javax.net.SocketFactory? = null,
    val udpSocketBinder: ((java.net.DatagramSocket) -> Unit)? = null,
    val activeGlobalIpv6s: List<String>? = null,
    val vpnActive: Boolean = false,
    val networkFingerprint: String = ""
)

interface SessionListener {
    fun onStatusChanged(status: ConnectionStatus, detail: String)
    fun onPinRequired(hostName: String, deviceId: String, nonce: String)
    fun onConnected(ack: HelloAck)
    fun onDisplaysUpdated(displays: List<DisplayInfo>, activeDisplayId: Int) {}
    fun onHostNotice(message: String) {}
    fun onCursorShapeUpdated(shape: CursorShapeData) {}
    fun onWallpaperThumbReceived(jpegBytes: ByteArray) {}
    fun onVideoFrame(frame: IncomingVideoFrame)
    fun onAudioFrame(sampleRate: Int, channels: Int, pcmData: ByteArray)
    fun onClipboardFromHost(text: String)
    fun onFilePacket(pkt: PacketFrame) {}
    fun onStatsUpdated(stats: StreamStats)
    fun onDisconnected(reason: String)
}

class RemoteSessionClient(
    private val host: String,
    private val port: Int,
    private val initialPin: String?,
    private val sessionType: String = "personal", // "personal" or "assist"
    private val assistCode: String? = null,
    private val targetDeviceId: String? = null,
    private val targetHostName: String? = null,
    private val localClientIp: String = "",
    private val connectionModeLabel: String = "极速直连",
    private val networkLabel: String = "Wi-Fi",
    private val preferredCodec: String = "hevc",
    private val maxWidth: Int = 1920,
    private val targetFps: Int = 60,
    private val bitrateKbps: Int = 20000,
    private val audioEnabled: Boolean = true,
    private val listener: SessionListener,
    private val lanSocketFactory: javax.net.SocketFactory? = null,
    private val hasLocalWifi: Boolean = true,
    private val useRelayRendezvous: Boolean = false,
    private val forceCloudRelayOnly: Boolean = false,
    private val relayHost: String? = ProtocolConstants.BUILTIN_RELAY_HOST,
    private val relayPort: Int = ProtocolConstants.BUILTIN_RELAY_PORT,
    private val relayToken: String? = ProtocolConstants.BUILTIN_RELAY_TOKEN,
    private val networkResolver: (() -> Pair<javax.net.SocketFactory?, String?>)? = null,
    private val physicalRouteResolver: (() -> LivePhysicalRouteContext)? = null,
    private val renderedFramesConsumer: (() -> Int)? = null,
    private val initialHideRemoteCursorProvider: (() -> Boolean)? = null,
    private val routeCacheStore: NetworkRouteCacheStore? = null,
    private val initialStreamPriority: String = "quality",
    private val initialFpsPriorityFloor: Int = 60,
    private val autoUnlockPasswordProvider: (() -> String?)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val userRequestedDisconnect = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<Pair<Byte, ByteArray>>(256)
    private var transport: RemoteTransport? = null
    private var pendingNonce: String? = null

    @Volatile private var isAuthenticated: Boolean = false
    @Volatile private var lastRttMs: Int = 0
    @Volatile private var lastCodecLabel: String = preferredCodec.uppercase()
    @Volatile private var lastWidth: Int = 0
    @Volatile private var lastHeight: Int = 0
    @Volatile private var currentTargetBitrateKbps: Int = bitrateKbps
    @Volatile private var latestPin: String? = initialPin
    private var sessionStartMs: Long = 0L

    fun connect() {
        if (!running.compareAndSet(false, true)) return
        userRequestedDisconnect.set(false)
        Thread({ runWithAutoReconnect() }, "LanDesk-Session").apply { isDaemon = true; start() }
    }

    fun submitPin(pin: String) {
        val nonce = pendingNonce ?: return
        latestPin = pin.trim()
        val proof = PacketCodec.computePinProof(nonce, pin.trim())
        val j = JSONObject().put("proof", proof)
        enqueuePacket(PacketType.AUTH_RESPONSE, j.toString().toByteArray(Charsets.UTF_8))
    }

    fun sendMouse(
        action: Byte,
        button: Byte = MouseButton.NONE,
        wheelDelta: Short = 0,
        normX: Float = -1f,
        normY: Float = -1f,
        relDx: Short = 0,
        relDy: Short = 0
    ) {
        if (!isAuthenticated) return
        val payload = PacketCodec.buildMousePayload(action, button, wheelDelta, normX, normY, relDx, relDy)
        if ((action == MouseAction.MOVE_ABSOLUTE || action == MouseAction.MOVE_RELATIVE) && sendQueue.size > 24) {
            return
        }
        enqueuePacket(PacketType.INPUT_MOUSE, payload)
    }

    fun sendKey(action: Byte, modifiers: Int, vkCode: Int) {
        if (!isAuthenticated) return
        enqueuePacket(PacketType.INPUT_KEY, PacketCodec.buildKeyPayload(action, modifiers, vkCode))
    }

    fun sendUnicodeText(text: String) {
        if (!isAuthenticated || text.isEmpty()) return
        enqueuePacket(PacketType.INPUT_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun sendShortcut(name: String) {
        if (!isAuthenticated) return
        val j = JSONObject().put("name", name)
        enqueuePacket(PacketType.INPUT_SHORTCUT, j.toString().toByteArray(Charsets.UTF_8))
    }

    fun sendGamepad(payload: ByteArray) {
        if (!isAuthenticated) return
        if (sendQueue.size > 48) return
        enqueuePacket(PacketType.INPUT_GAMEPAD, payload)
    }

    fun sendFilePacket(type: Byte, payload: ByteArray, blocking: Boolean = false): Boolean {
        if (!isAuthenticated || !running.get()) return false
        return if (blocking) {
            try {
                // Keep headroom in sendQueue so mouse/keyboard/gamepad packets stay responsive during bulk file upload
                var waited = 0
                while (running.get() && isAuthenticated && sendQueue.size > 40 && waited < 4000) {
                    Thread.sleep(6)
                    waited += 6
                }
                if (!running.get() || !isAuthenticated) return false
                sendQueue.offer(type to payload, 5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                false
            }
        } else {
            sendQueue.offer(type to payload)
        }
    }

    fun sendClipboard(text: String) {
        if (!isAuthenticated || text.isEmpty()) return
        enqueuePacket(PacketType.CLIPBOARD_SYNC, text.toByteArray(Charsets.UTF_8))
    }

    fun requestKeyframe() {
        if (!isAuthenticated) return
        enqueuePacket(PacketType.REQUEST_KEYFRAME, ByteArray(0))
    }

    fun sendPingNow() {
        if (!isAuthenticated) return
        val bb = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(System.currentTimeMillis())
        bb.putInt(lastRttMs)
        enqueuePacket(PacketType.PING, bb.array())
    }

    fun updateStreamConfig(
        displayId: Int? = null,
        maxWidth: Int? = null,
        fps: Int? = null,
        bitrateKbps: Int? = null,
        codec: String? = null,
        jpegQuality: Int? = null,
        audioEnabled: Boolean? = null,
        clipboardEnabled: Boolean? = null,
        colorMode: String? = null,
        hdrEnabled: Boolean? = null,
        tabletExtendedMode: Boolean? = null,
        hideRemoteCursor: Boolean? = null,
        privacyScreen: Boolean? = null,
        muteHostAudio: Boolean? = null,
        matchClientWidth: Int? = null,
        matchClientHeight: Int? = null,
        restoreDisplayMode: Boolean? = null,
        streamPriority: String? = null,
        fpsPriorityFloor: Int? = null,
        autoUnlockPassword: String? = null,
        autoUnlockNow: Boolean? = null,
        saveAutoUnlockOnHost: Boolean? = null
    ) {
        if (!isAuthenticated) return
        bitrateKbps?.let { currentTargetBitrateKbps = it }
        val j = JSONObject()
        displayId?.let { j.put("displayId", it) }
        maxWidth?.let { j.put("maxWidth", it) }
        fps?.let { j.put("fps", it) }
        bitrateKbps?.let { j.put("bitrateKbps", it) }
        codec?.let { j.put("codec", it) }
        jpegQuality?.let { j.put("jpegQuality", it) }
        audioEnabled?.let { j.put("audioEnabled", it) }
        clipboardEnabled?.let { j.put("clipboardEnabled", it) }
        colorMode?.let { j.put("colorMode", it) }
        hdrEnabled?.let { j.put("hdrEnabled", it) }
        tabletExtendedMode?.let { j.put("tabletExtendedMode", it) }
        hideRemoteCursor?.let { j.put("hideRemoteCursor", it) }
        privacyScreen?.let { j.put("privacyScreen", it) }
        muteHostAudio?.let { j.put("muteHostAudio", it) }
        matchClientWidth?.let { j.put("matchClientWidth", it) }
        matchClientHeight?.let { j.put("matchClientHeight", it) }
        restoreDisplayMode?.let { j.put("restoreDisplayMode", it) }
        streamPriority?.let { j.put("streamPriority", it) }
        fpsPriorityFloor?.let { j.put("fpsPriorityFloor", it) }
        autoUnlockPassword?.let { j.put("autoUnlockPassword", it) }
        autoUnlockNow?.let { j.put("autoUnlockNow", it) }
        saveAutoUnlockOnHost?.let { j.put("saveAutoUnlockOnHost", it) }
        // Log config update with password strictly redacted!
        val safeLogJson = JSONObject(j.toString()).apply {
            if (has("autoUnlockPassword")) put("autoUnlockPassword", "***")
        }
        StreamPerfLogger.logEvent("CONFIG", safeLogJson.toString())
        enqueuePacket(PacketType.STREAM_CONFIG, j.toString().toByteArray(Charsets.UTF_8))
    }

    fun disconnect() {
        userRequestedDisconnect.set(true)
        isAuthenticated = false
        if (running.compareAndSet(true, false)) {
            enqueuePacket(PacketType.DISCONNECT, ByteArray(0))
            Thread {
                try { Thread.sleep(60) } catch (_: Exception) {}
                try { transport?.close() } catch (_: Exception) {}
            }.start()
        } else {
            try { transport?.close() } catch (_: Exception) {}
        }
    }

    private fun enqueuePacket(type: Byte, payload: ByteArray) {
        if (!running.get() && type != PacketType.DISCONNECT) return
        sendQueue.offer(type to payload)
    }

    private fun runWithAutoReconnect() {
        var attempt = 0
        var everConnected = false
        var lastReason = "连接已断开"

        val maxRetries = 8
        while (running.get() && !userRequestedDisconnect.get()) {
            val outcome = runSingleSessionAttempt(attempt, maxRetries)
            lastReason = outcome.reason
            if (outcome.everAuthenticated) {
                everConnected = true
                // Reset retry counter after a genuinely stable session!
                attempt = 0
            }

            // Auto-reconnect across Wi-Fi dips AND live Wi-Fi <-> 5G seamless failover,
            // PLUS 1 silent fast recovery retry if an initial pre-auth P2P/cached-route handshake drops!
            val allowInitialRecovery = !everConnected &&
                attempt == 0 &&
                sessionType == "personal" &&
                !outcome.fatalReject &&
                !userRequestedDisconnect.get() &&
                running.get()

            val canRetry = (everConnected || allowInitialRecovery) &&
                sessionType == "personal" &&
                !outcome.fatalReject &&
                !userRequestedDisconnect.get() &&
                running.get() &&
                attempt < maxRetries

            if (!canRetry) break

            if (allowInitialRecovery) {
                // Invalidate stale cached route before silent retry so full waterfall can also recover cleanly
                val dev = targetDeviceId?.trim() ?: ""
                if (dev.isNotEmpty() && !dev.startsWith("tcp-", ignoreCase = true)) {
                    routeCacheStore?.invalidate(dev)
                }
            }

            attempt++
            val backoffMs = when {
                allowInitialRecovery -> 150L
                attempt <= 2 -> 1000L
                attempt <= 5 -> 1800L
                else -> 2600L
            }
            mainHandler.post {
                val msg = if (allowInitialRecovery) {
                    "直连握手波动，正在极速重连..."
                } else {
                    "网络波动/切换，正在智能重连 ($attempt/$maxRetries)..."
                }
                listener.onStatusChanged(
                    if (allowInitialRecovery) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING,
                    msg
                )
            }
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
        }

        running.set(false)
        isAuthenticated = false
        mainHandler.post {
            listener.onStatusChanged(ConnectionStatus.OFFLINE, lastReason)
            listener.onDisconnected(lastReason)
        }
    }

    private data class AttemptOutcome(val reason: String, val everAuthenticated: Boolean, val fatalReject: Boolean)

    private fun runSingleSessionAttempt(attempt: Int, maxRetries: Int): AttemptOutcome {
        var writerThread: Thread? = null
        var pingThread: Thread? = null
        var disconnectReason = "连接已断开"
        var authenticated = false
        var fatalReject = false
        isAuthenticated = false
        sendQueue.clear()

        // Dynamically re-evaluate LIVE Wi-Fi vs 5G network on EVERY attempt -> seamless Wi-Fi <-> 5G failover!
        val liveNet = try { networkResolver?.invoke() } catch (_: Exception) { null }
        val liveSocketFactory = if (networkResolver != null) liveNet?.first else lanSocketFactory
        val liveLocalIp = liveNet?.second ?: localClientIp
        val liveHasWifi = if (networkResolver != null) (liveNet?.second != null) else hasLocalWifi
        val liveNetworkLabel = if (networkResolver != null) {
            if (liveHasWifi) "Wi-Fi" else "移动网络"
        } else networkLabel

        var activeModeLabel = connectionModeLabel
        var isRelayedConnection = false
        var activeFallbackReason = ""
        var effectiveBitrateKbps = currentTargetBitrateKbps
        var effectiveMaxWidth = maxWidth
        var effectiveFps = targetFps
        val physRoute = try { physicalRouteResolver?.invoke() } catch (_: Exception) { null }

        val rHost = relayHost?.trim()?.ifBlank { ProtocolConstants.BUILTIN_RELAY_HOST } ?: ProtocolConstants.BUILTIN_RELAY_HOST
        val rPort = if (relayPort > 0) relayPort else ProtocolConstants.BUILTIN_RELAY_PORT
        val rToken = relayToken?.trim()?.ifBlank { ProtocolConstants.BUILTIN_RELAY_TOKEN } ?: ProtocolConstants.BUILTIN_RELAY_TOKEN
        val cloudConfigured = rHost.isNotBlank() && rToken.isNotBlank()

        fun isPrivateLanIp(ip: String): Boolean {
            return ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.") || ip.startsWith("127.")
        }

        fun resolveCanonicalCloudDeviceId(): String {
            val raw = targetDeviceId?.trim() ?: ""
            if (raw.isNotEmpty() && !raw.startsWith("tcp-", ignoreCase = true)) return raw
            // Fallback for legacy saved records without deviceId: look up live online hosts by hostName!
            val (onlineList, _) = RelayRendezvousClient.fetchOnlineHosts(rHost, rPort, rToken)
            val byName = if (!targetHostName.isNullOrBlank()) {
                onlineList.firstOrNull { it.hostName.equals(targetHostName.trim(), ignoreCase = true) }
            } else null
            val chosen = byName ?: if (onlineList.size == 1) onlineList.first() else null
            return chosen?.deviceId ?: throw IllegalStateException("目标电脑当前不在线，请确认电脑已开机运行 LanDesk")
        }

        val physFingerprint = physRoute?.networkFingerprint ?: ""
        val cacheKeyDeviceId = targetDeviceId?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("tcp-", ignoreCase = true) } ?: ""
        val cachedRoute = if (!forceCloudRelayOnly && cacheKeyDeviceId.isNotEmpty() && physFingerprint.isNotBlank()) {
            routeCacheStore?.lookup(cacheKeyDeviceId, physFingerprint)
        } else null

        fun resolveViaCloud(): RemoteTransport {
            val resolvedId = resolveCanonicalCloudDeviceId()
            val resolved = RelayRendezvousClient.openDirectFirstOrRelay(
                relayHost = rHost,
                relayPort = rPort,
                token = rToken,
                targetDeviceId = resolvedId,
                clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                wifiSocketFactory = liveSocketFactory,
                tryLanDirect = liveHasWifi && !forceCloudRelayOnly,
                forceCloudRelayOnly = forceCloudRelayOnly,
                onProgress = { msg ->
                    mainHandler.post {
                        listener.onStatusChanged(
                            if (attempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING,
                            msg
                        )
                    }
                },
                directTcpSocketFactory = physRoute?.tcpSocketFactory,
                directUdpSocketBinder = physRoute?.udpSocketBinder,
                activeGlobalIpv6s = physRoute?.activeGlobalIpv6s,
                vpnActive = physRoute?.vpnActive == true,
                networkFingerprint = physFingerprint,
                cachedRouteHint = if (resolvedId == cacheKeyDeviceId) cachedRoute else routeCacheStore?.lookup(resolvedId, physFingerprint)
            )
            resolved.winningRoute?.let { routeCacheStore?.record(it) }
            activeModeLabel = resolved.modeLabel
            isRelayedConnection = resolved.isRelayed
            activeFallbackReason = resolved.fallbackReason
            if (resolved.isRelayed && resolved.relayCapKbps > 0) {
                effectiveBitrateKbps = minOf(effectiveBitrateKbps, maxOf(400, resolved.relayCapKbps - 200))
                effectiveMaxWidth = minOf(effectiveMaxWidth, 1280)
                effectiveFps = minOf(effectiveFps, 25)
            }
            return resolved.transport
        }

        try {
            val t: RemoteTransport
            val skipDirectPrivateOnCellular = !liveHasWifi && isPrivateLanIp(host)
            // If we already know this exact Wi-Fi/5G network connects via Public IPv6 / P2P / Cloud Relay (NOT same LAN),
            // skip the dead 1600ms private-LAN TCP timeout immediately so 2nd connect is lightning fast!
            val skipDeadLanByCache = cachedRoute != null && cachedRoute.tier != CachedRouteTier.LAN_TCP && isPrivateLanIp(host)
            if ((useRelayRendezvous || forceCloudRelayOnly || skipDirectPrivateOnCellular || skipDeadLanByCache) && cloudConfigured) {
                mainHandler.post {
                    val statusMsg = if (attempt == 0) {
                        if (cachedRoute != null) "同网络极速重连中..." else "正在连接电脑..."
                    } else "网络切换中，正在重连 ($attempt/$maxRetries)..."
                    listener.onStatusChanged(if (attempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING, statusMsg)
                }
                t = resolveViaCloud()
            } else {
                val statusMsg = if (attempt == 0) "正在连接电脑..." else "网络波动，正在自动重连 ($attempt/$maxRetries)..."
                mainHandler.post { listener.onStatusChanged(if (attempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING, statusMsg) }
                t = try {
                    LanTcpTransport(host, port, if (cloudConfigured) 1600 else 4500, liveSocketFactory).also {
                        activeModeLabel = "极速直连"
                        isRelayedConnection = false
                        if (cacheKeyDeviceId.isNotEmpty() && physFingerprint.isNotBlank()) {
                            routeCacheStore?.record(
                                CachedRouteEntry(
                                    deviceId = cacheKeyDeviceId,
                                    networkFingerprint = physFingerprint,
                                    tier = CachedRouteTier.LAN_TCP,
                                    directEndpoint = "$host:$port"
                                )
                            )
                        }
                    }
                } catch (directErr: Exception) {
                    if (cloudConfigured) {
                        mainHandler.post {
                            listener.onStatusChanged(ConnectionStatus.CONNECTING, "正在切换最佳连接线路...")
                        }
                        resolveViaCloud()
                    } else {
                        throw directErr
                    }
                }
            }
            transport = t
            StreamPerfLogger.logEvent(
                "ROUTE",
                "attempt=$attempt mode=$activeModeLabel transport=${t.transportName} ep=${t.endpointLabel} " +
                    "relayed=$isRelayedConnection net=$liveNetworkLabel localIp=$liveLocalIp vpn=${physRoute?.vpnActive} " +
                    "cached=${cachedRoute?.tier ?: "none"} detail=[${t.transportDetail}] fb=$activeFallbackReason",
                forceFlush = true
            )

            val attemptAlive = AtomicBoolean(true)
            writerThread = Thread({
                try {
                    while (attemptAlive.get() && (running.get() || sendQueue.isNotEmpty())) {
                        val item = sendQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        PacketCodec.writePacket(t.outputStream, item.first, item.second)
                        if (item.first == PacketType.DISCONNECT) break
                    }
                } catch (_: Exception) {}
            }, "LanDesk-Writer").apply { isDaemon = true; start() }

            // Send HELLO
            val helloJson = JSONObject().apply {
                put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
                put("clientName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("preferredCodec", preferredCodec)
                put("maxWidth", effectiveMaxWidth)
                put("fps", effectiveFps)
                put("bitrateKbps", effectiveBitrateKbps)
                put("jpegQuality", 72)
                put("audioEnabled", audioEnabled)
                put("transportMode", if (isRelayedConnection) "relay" else "lan")
                put("sessionType", sessionType)
                put("streamPriority", initialStreamPriority)
                put("fpsPriorityFloor", initialFpsPriorityFloor)
                if (initialHideRemoteCursorProvider?.invoke() == true) put("hideRemoteCursor", true)
                if (sessionType == "personal") {
                    val autoPwd = autoUnlockPasswordProvider?.invoke()
                    if (!autoPwd.isNullOrEmpty()) {
                        put("autoUnlockPassword", autoPwd)
                        put("saveAutoUnlockOnHost", true)
                    }
                }
                if (!latestPin.isNullOrBlank()) put("directPin", latestPin!!.trim())
                if (!assistCode.isNullOrBlank()) put("assistCode", assistCode.trim())
                if (!targetDeviceId.isNullOrBlank()) put("targetDeviceId", targetDeviceId.trim())
            }
            StreamPerfLogger.logEvent(
                "HELLO",
                "codec=$preferredCodec maxW=$effectiveMaxWidth fps=$effectiveFps br=${effectiveBitrateKbps}k " +
                    "prio=$initialStreamPriority floor=$initialFpsPriorityFloor audio=$audioEnabled mode=${if (isRelayedConnection) "relay" else "lan"}"
            )
            enqueuePacket(PacketType.HELLO, helloJson.toString().toByteArray(Charsets.UTF_8))

            val dis = DataInputStream(BufferedInputStream(t.inputStream, 524288))
            var framesInWindow = 0
            var bytesInWindow = 0L
            var statWindowStart = System.currentTimeMillis()
            var lastVideoSeq = -1
            var lastVideoRxNs = 0L
            var lastPcTsMs = -1L
            var droppedInWindow = 0
            var expectedInWindow = 0
            val lastRxMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

            while (running.get()) {
                val pkt = PacketCodec.readPacket(dis) ?: break
                lastRxMs.set(System.currentTimeMillis())

                when (pkt.type) {
                    PacketType.HELLO_ACK -> {
                        val ack = HelloAck.fromJson(String(pkt.payload, Charsets.UTF_8))
                        if (ack.waitingApproval) {
                            mainHandler.post {
                                listener.onStatusChanged(
                                    ConnectionStatus.WAITING_APPROVAL,
                                    ack.approvalMessage ?: "正在等待电脑端确认本次协助权限..."
                                )
                            }
                        } else if (ack.authRequired && !ack.authNonce.isNullOrEmpty()) {
                            pendingNonce = ack.authNonce
                            mainHandler.post {
                                listener.onStatusChanged(ConnectionStatus.AUTH_REQUIRED, "请输入 6 位安全连接密码")
                                listener.onPinRequired(ack.hostName, ack.deviceId, ack.authNonce)
                            }
                        } else if (ack.accepted) {
                            authenticated = true
                            isAuthenticated = true
                            if (sessionStartMs == 0L) sessionStartMs = System.currentTimeMillis()
                            lastCodecLabel = ack.codec.uppercase()
                            lastWidth = ack.videoWidth
                            lastHeight = ack.videoHeight
                            StreamPerfLogger.logEvent(
                                "H_ACK",
                                "host=${ack.hostName} hostVer=${ack.hostVersion.ifEmpty { "<6.3" }} res=${ack.videoWidth}x${ack.videoHeight} fps=${ack.fps} codec=${ack.codec} " +
                                    "enc=[${ack.encoderName.ifEmpty { "?" }}] cap=[${ack.captureBackend.ifEmpty { "?" }}] " +
                                    "elev=${ack.isElevated} gpu=${ack.capabilities?.gpuName ?: "?"} maxHz=${ack.capabilities?.maxRefreshHz ?: 0} " +
                                    "gpus=[${ack.hardwareGpus.joinToString(",")}] bgEnc=[${ack.backgroundVideoEncoders.joinToString(",")}] " +
                                    "displays=${ack.displays.size} activeDisp=${ack.activeDisplayId}",
                                forceFlush = true
                            )
                            mainHandler.post {
                                listener.onStatusChanged(ConnectionStatus.CONNECTED, "已连接 ${ack.hostName}")
                                listener.onConnected(ack)
                            }

                            if (pingThread == null) {
                                pingThread = Thread({
                                    while (attemptAlive.get() && running.get()) {
                                        try {
                                            Thread.sleep(600)
                                            // 8.5s zombie-socket watchdog: if Wi-Fi silently dropped (or phone switched to 5G),
                                            // force-close the dead socket immediately so seamless auto-reconnect fires!
                                            val idleMs = System.currentTimeMillis() - lastRxMs.get()
                                            if (idleMs > 8500L) {
                                                disconnectReason = "网络中断 (${idleMs / 1000}s 无响应)"
                                                try { t.close() } catch (_: Exception) {}
                                                break
                                            }
                                            // 12-byte PING: [8B clientTsMs][4B lastRttMs] -> feeds PC host live congestion controller!
                                            val bb = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                                            bb.putLong(System.currentTimeMillis())
                                            bb.putInt(lastRttMs)
                                            enqueuePacket(PacketType.PING, bb.array())
                                        } catch (_: InterruptedException) {
                                            break
                                        }
                                    }
                                }, "LanDesk-Ping").apply { isDaemon = true; start() }
                            }
                        } else {
                            fatalReject = true
                            disconnectReason = ack.errorMessage ?: "电脑端拒绝连接 (${ack.errorCode ?: "REJECTED"})"
                            break
                        }
                    }

                    PacketType.VIDEO_FRAME -> {
                        if (pkt.payload.size > 8) {
                            val bb = ByteBuffer.wrap(pkt.payload, 0, 8).order(ByteOrder.BIG_ENDIAN)
                            val w = bb.short.toInt() and 0xFFFF
                            val h = bb.short.toInt() and 0xFFFF
                            val codec = bb.get()
                            val flags = bb.get().toInt() and 0xFF
                            val displayId = bb.short.toInt() and 0xFFFF
                            val raw = pkt.payload.copyOfRange(8, pkt.payload.size)

                            // Sequence-based loss calculation (pkt.aux holds 16-bit frame seq)
                            val seq = pkt.aux
                            var seqDroppedNow = 0
                            if (lastVideoSeq >= 0) {
                                val delta = (seq - lastVideoSeq) and 0xFFFF
                                if (delta in 1..1000) {
                                    expectedInWindow += delta
                                    if (delta > 1) {
                                        seqDroppedNow = delta - 1
                                        droppedInWindow += seqDroppedNow
                                    }
                                } else {
                                    expectedInWindow++
                                }
                            } else {
                                expectedInWindow++
                            }
                            lastVideoSeq = seq

                            val rxNowNs = System.nanoTime()
                            val rxGapMs = if (lastVideoRxNs > 0L) (rxNowNs - lastVideoRxNs) / 1_000_000L else -1L
                            lastVideoRxNs = rxNowNs
                            val pcTsDeltaMs = if (lastPcTsMs >= 0L) ((pkt.timestampMs - lastPcTsMs) and 0xFFFFFFFFL) else -1L
                            lastPcTsMs = pkt.timestampMs
                            val isKf = (flags and ProtocolConstants.VIDEO_FLAG_KEYFRAME) != 0
                            StreamPerfLogger.recordNetFrame(pkt.payload.size, isKf, seqDroppedNow, rxGapMs, pcTsDeltaMs)

                            lastWidth = w
                            lastHeight = h
                            lastCodecLabel = when (codec) {
                                ProtocolConstants.VIDEO_CODEC_HEVC -> "HEVC"
                                ProtocolConstants.VIDEO_CODEC_H264 -> "H.264"
                                else -> "JPEG"
                            }
                            listener.onVideoFrame(IncomingVideoFrame(w, h, codec, flags, displayId, raw, pkt.timestampMs))

                            framesInWindow++
                            bytesInWindow += pkt.payload.size
                            val now = System.currentTimeMillis()
                            val elapsed = now - statWindowStart
                            if (elapsed >= 1000 && authenticated) {
                                val rendered = renderedFramesConsumer?.invoke() ?: -1
                                // Honest real-playback FPS: when hardware decoder counter is attached, NEVER substitute
                                // raw network packet count when decoder actually rendered 0/low frames!
                                val effectiveFrames = if (rendered >= 0) rendered else framesInWindow
                                val fps = effectiveFrames * 1000f / elapsed
                                val mbps = bytesInWindow * 8f / (elapsed * 1000f)
                                val frmMs = if (fps > 0.5f) (1000f / fps).toInt() else 0
                                val lossPct = if (expectedInWindow > 0) (droppedInWindow * 100f / expectedInWindow).coerceIn(0f, 100f) else 0f
                                val durSec = ((now - sessionStartMs) / 1000L).coerceAtLeast(0L)
                                StreamPerfLogger.flushSecondSummary(
                                    elapsedMs = elapsed,
                                    resolutionLabel = "${lastWidth}x${lastHeight}",
                                    codecLabel = lastCodecLabel,
                                    modeLabel = activeModeLabel,
                                    targetBitrateMbps = currentTargetBitrateKbps / 1000f,
                                    hudFps = fps
                                )
                                val stats = StreamStats(
                                    durationSec = durSec,
                                    connectionModeLabel = activeModeLabel,
                                    fps = fps,
                                    bitrateMbps = mbps,
                                    targetBitrateMbps = currentTargetBitrateKbps / 1000f,
                                    latencyMs = lastRttMs,
                                    frameIntervalMs = frmMs,
                                    lossPercent = lossPct,
                                    width = lastWidth,
                                    height = lastHeight,
                                    codecLabel = lastCodecLabel,
                                    networkLabel = liveNetworkLabel,
                                    remoteIp = t.endpointLabel.ifBlank { host },
                                    localIp = liveLocalIp.ifBlank { if (liveHasWifi) "" else "5G/公网" },
                                    isRelayed = isRelayedConnection,
                                    fallbackReason = activeFallbackReason
                                )
                                mainHandler.post { listener.onStatsUpdated(stats) }
                                framesInWindow = 0
                                bytesInWindow = 0L
                                droppedInWindow = 0
                                expectedInWindow = 0
                                statWindowStart = now
                            }
                        }
                    }

                    PacketType.AUDIO_FRAME -> {
                        if (pkt.payload.size > 8) {
                            StreamPerfLogger.recordAudioPacket()
                            val bb = ByteBuffer.wrap(pkt.payload, 0, 8).order(ByteOrder.BIG_ENDIAN)
                            val sr = bb.int
                            val ch = bb.get().toInt() and 0xFF
                            val pcm = pkt.payload.copyOfRange(8, pkt.payload.size)
                            listener.onAudioFrame(sr, ch, pcm)
                        }
                    }

                    PacketType.CLIPBOARD_SYNC -> {
                        val txt = String(pkt.payload, Charsets.UTF_8)
                        mainHandler.post { listener.onClipboardFromHost(txt) }
                    }

                    PacketType.DISPLAY_LIST -> {
                        try {
                            val j = JSONObject(String(pkt.payload, Charsets.UTF_8))
                            val list = HelloAck.parseDisplaysArray(j.optJSONArray("displays"))
                            val activeId = j.optInt("activeDisplayId", 0)
                            mainHandler.post { listener.onDisplaysUpdated(list, activeId) }
                        } catch (_: Exception) {}
                    }

                    PacketType.HOST_NOTICE -> {
                        val msg = String(pkt.payload, Charsets.UTF_8)
                        if (msg.isNotBlank()) {
                            StreamPerfLogger.logEvent("NOTICE", msg)
                            mainHandler.post { listener.onHostNotice(msg) }
                        }
                    }

                    PacketType.CURSOR_SHAPE -> {
                        if (pkt.payload.size >= 10) {
                            StreamPerfLogger.recordCursorShapePacket()
                            val bb = ByteBuffer.wrap(pkt.payload, 0, 10).order(ByteOrder.BIG_ENDIAN)
                            val cw = bb.short.toInt() and 0xFFFF
                            val ch = bb.short.toInt() and 0xFFFF
                            val hotX = bb.short.toInt() and 0xFFFF
                            val hotY = bb.short.toInt() and 0xFFFF
                            val vis = bb.get().toInt() != 0
                            val fmtFlags = bb.get().toInt() and 0xFF
                            val relativeMode = !vis || (fmtFlags and ProtocolConstants.CURSOR_FLAG_RELATIVE_MOUSE) != 0
                            val png = if (pkt.payload.size > 10) pkt.payload.copyOfRange(10, pkt.payload.size) else ByteArray(0)
                            val shape = CursorShapeData(cw, ch, hotX, hotY, vis, png, relativeMode)
                            mainHandler.post { listener.onCursorShapeUpdated(shape) }
                        }
                    }

                    PacketType.WALLPAPER_THUMB -> {
                        if (pkt.payload.size > 200) {
                            val bytes = pkt.payload
                            mainHandler.post { listener.onWallpaperThumbReceived(bytes) }
                        }
                    }

                    PacketType.FILE_LIST_RESP,
                    PacketType.FILE_ACCEPT,
                    PacketType.FILE_CHUNK,
                    PacketType.FILE_COMPLETE,
                    PacketType.FILE_CONTROL -> {
                        listener.onFilePacket(pkt)
                    }

                    PacketType.PONG -> {
                        if (pkt.payload.size >= 8) {
                            val sent = ByteBuffer.wrap(pkt.payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long
                            lastRttMs = (System.currentTimeMillis() - sent).toInt().coerceIn(0, 9999)
                            StreamPerfLogger.setLatestRtt(lastRttMs)
                        }
                    }

                    PacketType.DISCONNECT -> {
                        fatalReject = true
                        disconnectReason = if (pkt.payload.isNotEmpty()) {
                            String(pkt.payload, Charsets.UTF_8)
                        } else {
                            "电脑端已断开连接"
                        }
                        break
                    }
                }
            }
            attemptAlive.set(false)
        } catch (e: Exception) {
            if (running.get() && !userRequestedDisconnect.get()) {
                disconnectReason = "连接失败: ${e.message ?: "无法连接到 $host:$port"}"
            }
            StreamPerfLogger.logEvent("ERR", "attempt=$attempt exception=${e.javaClass.simpleName}: ${e.message}")
        } finally {
            StreamPerfLogger.logEvent("ATTEMPT", "end attempt=$attempt auth=$authenticated fatal=$fatalReject reason=$disconnectReason", forceFlush = true)
            isAuthenticated = false
            pingThread?.interrupt()
            writerThread?.interrupt()
            try { transport?.close() } catch (_: Exception) {}
            transport = null
        }
        return AttemptOutcome(disconnectReason, authenticated, fatalReject)
    }
}
