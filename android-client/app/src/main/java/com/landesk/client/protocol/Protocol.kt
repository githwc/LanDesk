package com.landesk.client.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

object ProtocolConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_TCP_PORT = 21118
    const val DEFAULT_DISCOVERY_PORT = 21119
    const val DEFAULT_RELAY_PORT = 18443

    // Built-in silent background online & direct-first relay service
    const val BUILTIN_RELAY_HOST = ""
    const val BUILTIN_RELAY_PORT = 18443
    const val BUILTIN_RELAY_TOKEN = ""

    const val HEADER_SIZE = 12
    const val MAX_PAYLOAD_SIZE = 32 * 1024 * 1024

    const val DISCOVERY_PROBE_MAGIC = "LANDESK_DISCOVER_V1"
    const val DISCOVERY_HOST_MAGIC = "LANDESK_HOST_V1"
    const val DISCOVERY_MULTICAST_GROUP = "239.255.211.19"

    const val VIDEO_CODEC_H264: Byte = 1
    const val VIDEO_CODEC_JPEG: Byte = 2
    const val VIDEO_CODEC_HEVC: Byte = 3

    const val VIDEO_FLAG_KEYFRAME: Int = 0x01
    const val VIDEO_FLAG_CONFIG: Int = 0x02

    const val CURSOR_FLAG_RELATIVE_MOUSE: Int = 0x10
}

object PacketType {
    const val HELLO: Byte = 0x01
    const val HELLO_ACK: Byte = 0x02
    const val AUTH_RESPONSE: Byte = 0x03
    const val STREAM_CONFIG: Byte = 0x04
    const val REQUEST_KEYFRAME: Byte = 0x05
    const val DISCOVERY_QUERY: Byte = 0x06
    const val WALLPAPER_QUERY: Byte = 0x07

    const val VIDEO_FRAME: Byte = 0x10
    const val AUDIO_FRAME: Byte = 0x11

    const val INPUT_MOUSE: Byte = 0x20
    const val INPUT_KEY: Byte = 0x21
    const val INPUT_TEXT: Byte = 0x22
    const val INPUT_SHORTCUT: Byte = 0x23
    const val INPUT_GAMEPAD: Byte = 0x24

    const val CLIPBOARD_SYNC: Byte = 0x30

    const val PING: Byte = 0x40
    const val PONG: Byte = 0x41

    const val DISPLAY_LIST: Byte = 0x50
    const val HOST_NOTICE: Byte = 0x51
    const val CURSOR_SHAPE: Byte = 0x52
    const val WALLPAPER_THUMB: Byte = 0x53

    // Rendezvous, P2P NAT Hole-Punching & Rate-Limited Relay Protocol
    const val RELAY_REGISTER: Byte = 0x60
    const val RELAY_DIAL: Byte = 0x61
    const val RELAY_ACK: Byte = 0x62
    const val RELAY_LIST: Byte = 0x63
    const val RELAY_INCOMING: Byte = 0x64
    const val RELAY_BIND: Byte = 0x65
    const val RELAY_P2P_INIT: Byte = 0x66
    const val RELAY_P2P_OFFER: Byte = 0x67
    const val RELAY_P2P_ANSWER: Byte = 0x68

    // Bidirectional Resumable File Transfer Protocol
    const val FILE_LIST_REQ: Byte = 0x70
    const val FILE_LIST_RESP: Byte = 0x71
    const val FILE_OFFER: Byte = 0x72
    const val FILE_ACCEPT: Byte = 0x73
    const val FILE_CHUNK: Byte = 0x74
    const val FILE_COMPLETE: Byte = 0x75
    const val FILE_CONTROL: Byte = 0x76

    const val DISCONNECT: Byte = 0xFF.toByte()
}

object MouseAction {
    const val MOVE_ABSOLUTE: Byte = 1
    const val MOVE_RELATIVE: Byte = 2
    const val BUTTON_DOWN: Byte = 3
    const val BUTTON_UP: Byte = 4
    const val WHEEL_VERTICAL: Byte = 5
    const val WHEEL_HORIZONTAL: Byte = 6
    const val CLICK_ABSOLUTE: Byte = 7
    const val CLICK_CURRENT: Byte = 8
    const val DOUBLE_CLICK_CURRENT: Byte = 9
}

object MouseButton {
    const val NONE: Byte = 0
    const val LEFT: Byte = 1
    const val RIGHT: Byte = 2
    const val MIDDLE: Byte = 3
}

object KeyAction {
    const val DOWN: Byte = 1
    const val UP: Byte = 2
    const val TAP: Byte = 3
}

data class PacketFrame(
    val type: Byte,
    val flags: Byte,
    val aux: Int,
    val timestampMs: Long,
    val payload: ByteArray
)

data class DisplayInfo(
    val id: Int,
    val name: String,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val isPrimary: Boolean
)

data class CursorShapeData(
    val width: Int,
    val height: Int,
    val hotspotX: Int,
    val hotspotY: Int,
    val visible: Boolean,
    val pngBytes: ByteArray,
    val relativeMouseMode: Boolean = false
)

data class HostCapabilities(
    val gpuName: String = "",
    val maxMonitorWidth: Int = 1920,
    val maxMonitorHeight: Int = 1080,
    val maxRefreshHz: Int = 60,
    val supportedFpsTiers: List<Int> = listOf(30, 60),
    val supports4K: Boolean = false,
    val supportsHdr: Boolean = false,
    val supports444: Boolean = true,
    val hasVirtualDisplayDriver: Boolean = false,
    val virtualDisplayDrivers: List<String> = emptyList(),
    val isHeadlessHost: Boolean = false,
    val hasVirtualGamepadDriver: Boolean = false,
    val supportsPrivacyScreen: Boolean = true,
    val supportsHostMute: Boolean = true,
    val hasVirtualAudioDevice: Boolean = false,
    val macAddress: String = ""
) {
    companion object {
        fun fromJson(j: JSONObject?): HostCapabilities? {
            if (j == null) return null
            val tiers = mutableListOf<Int>()
            j.optJSONArray("supportedFpsTiers")?.let { arr ->
                for (i in 0 until arr.length()) tiers.add(arr.optInt(i))
            }
            val vDrivers = mutableListOf<String>()
            j.optJSONArray("virtualDisplayDrivers")?.let { arr ->
                for (i in 0 until arr.length()) vDrivers.add(arr.optString(i))
            }
            return HostCapabilities(
                gpuName = j.optString("gpuName", ""),
                maxMonitorWidth = j.optInt("maxMonitorWidth", 1920),
                maxMonitorHeight = j.optInt("maxMonitorHeight", 1080),
                maxRefreshHz = j.optInt("maxRefreshHz", 60),
                supportedFpsTiers = if (tiers.isNotEmpty()) tiers else listOf(30, 60),
                supports4K = j.optBoolean("supports4K", j.optBoolean("supports4k", false)),
                supportsHdr = j.optBoolean("supportsHdr", false),
                supports444 = j.optBoolean("supports444", true),
                hasVirtualDisplayDriver = j.optBoolean("hasVirtualDisplayDriver", false),
                virtualDisplayDrivers = vDrivers,
                isHeadlessHost = j.optBoolean("isHeadlessHost", false),
                hasVirtualGamepadDriver = j.optBoolean("hasVirtualGamepadDriver", false),
                supportsPrivacyScreen = j.optBoolean("supportsPrivacyScreen", true),
                supportsHostMute = j.optBoolean("supportsHostMute", true),
                hasVirtualAudioDevice = j.optBoolean("hasVirtualAudioDevice", false),
                macAddress = j.optString("macAddress", "")
            )
        }
    }
}

data class HelloAck(
    val accepted: Boolean,
    val authRequired: Boolean,
    val waitingApproval: Boolean,
    val approvalMessage: String?,
    val authNonce: String?,
    val errorCode: String?,
    val errorMessage: String?,
    val hostName: String,
    val deviceId: String,
    val displays: List<DisplayInfo>,
    val activeDisplayId: Int,
    val codec: String,
    val videoWidth: Int,
    val videoHeight: Int,
    val fps: Int,
    val audioEnabled: Boolean,
    val isElevated: Boolean,
    val viewOnlyGranted: Boolean,
    val clipboardGranted: Boolean,
    val capabilities: HostCapabilities? = null,
    val hostVersion: String = "",
    val encoderName: String = "",
    val captureBackend: String = "",
    val hardwareGpus: List<String> = emptyList(),
    val backgroundVideoEncoders: List<String> = emptyList()
) {
    companion object {
        fun fromJson(jsonStr: String): HelloAck {
            val j = JSONObject(jsonStr)
            val displayList = parseDisplaysArray(j.optJSONArray("displays"))
            val hwGpus = mutableListOf<String>()
            j.optJSONArray("hardwareGpus")?.let { arr ->
                for (i in 0 until arr.length()) hwGpus.add(arr.optString(i))
            }
            val bgEncs = mutableListOf<String>()
            j.optJSONArray("backgroundVideoEncoders")?.let { arr ->
                for (i in 0 until arr.length()) bgEncs.add(arr.optString(i))
            }
            return HelloAck(
                accepted = j.optBoolean("accepted", false),
                authRequired = j.optBoolean("authRequired", false),
                waitingApproval = j.optBoolean("waitingApproval", false),
                approvalMessage = j.optString("approvalMessage", "").ifEmpty { null },
                authNonce = j.optString("authNonce", "").ifEmpty { null },
                errorCode = j.optString("errorCode", "").ifEmpty { null },
                errorMessage = j.optString("errorMessage", "").ifEmpty { null },
                hostName = j.optString("hostName", "PC"),
                deviceId = j.optString("deviceId", ""),
                displays = displayList,
                activeDisplayId = j.optInt("activeDisplayId", 0),
                codec = j.optString("codec", "h264"),
                videoWidth = j.optInt("videoWidth", 1280),
                videoHeight = j.optInt("videoHeight", 720),
                fps = j.optInt("fps", 30),
                audioEnabled = j.optBoolean("audioEnabled", false),
                isElevated = j.optBoolean("isElevated", false),
                viewOnlyGranted = j.optBoolean("viewOnlyGranted", false),
                clipboardGranted = j.optBoolean("clipboardGranted", true),
                capabilities = HostCapabilities.fromJson(j.optJSONObject("capabilities")),
                hostVersion = j.optString("hostVersion", ""),
                encoderName = j.optString("encoderName", ""),
                captureBackend = j.optString("captureBackend", ""),
                hardwareGpus = hwGpus,
                backgroundVideoEncoders = bgEncs
            )
        }

        fun parseDisplaysArray(arr: JSONArray?): List<DisplayInfo> {
            val displayList = mutableListOf<DisplayInfo>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val d = arr.getJSONObject(i)
                    displayList.add(
                        DisplayInfo(
                            id = d.optInt("id", i),
                            name = d.optString("name", "显示器 ${i + 1}"),
                            left = d.optInt("left", 0),
                            top = d.optInt("top", 0),
                            width = d.optInt("width", 1920),
                            height = d.optInt("height", 1080),
                            isPrimary = d.optBoolean("isPrimary", i == 0)
                        )
                    )
                }
            }
            return displayList
        }
    }
}

object PacketCodec {
    fun writePacket(
        out: OutputStream,
        type: Byte,
        payload: ByteArray = ByteArray(0),
        flags: Byte = 0,
        aux: Int = 0,
        timestampMs: Long = System.currentTimeMillis() and 0xFFFFFFFFL
    ) {
        val totalLen = ProtocolConstants.HEADER_SIZE + payload.size
        val combined = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(combined, 0, ProtocolConstants.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(payload.size)
        bb.put(type)
        bb.put(flags)
        bb.putShort(aux.toShort())
        bb.putInt(timestampMs.toInt())
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, combined, ProtocolConstants.HEADER_SIZE, payload.size)
        }
        // Single coalesced write: halves TCP syscalls AND packs header+payload into 1 single UDP P2P datagram!
        out.write(combined)
        out.flush()
    }

    fun writeJson(out: OutputStream, type: Byte, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        writePacket(out, type, bytes)
    }

    fun readPacket(input: DataInputStream): PacketFrame? {
        val headerBytes = ByteArray(ProtocolConstants.HEADER_SIZE)
        try {
            input.readFully(headerBytes)
        } catch (_: EOFException) {
            return null
        }

        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
        val payloadLen = buf.int
        if (payloadLen < 0 || payloadLen > ProtocolConstants.MAX_PAYLOAD_SIZE) {
            throw IllegalStateException("Invalid packet length: $payloadLen")
        }
        val type = buf.get()
        val flags = buf.get()
        val aux = buf.short.toInt() and 0xFFFF
        val ts = buf.int.toLong() and 0xFFFFFFFFL

        val payload = if (payloadLen > 0) {
            ByteArray(payloadLen).also { input.readFully(it) }
        } else {
            ByteArray(0)
        }
        return PacketFrame(type, flags, aux, ts, payload)
    }

    fun buildMousePayload(
        action: Byte,
        button: Byte = MouseButton.NONE,
        wheelDelta: Short = 0,
        normX: Float = -1f,
        normY: Float = -1f,
        relDx: Short = 0,
        relDy: Short = 0
    ): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        bb.put(action)
        bb.put(button)
        bb.putShort(wheelDelta)
        bb.putFloat(normX)
        bb.putFloat(normY)
        bb.putShort(relDx)
        bb.putShort(relDy)
        return bb.array()
    }

    fun buildKeyPayload(action: Byte, modifiers: Int, vkCode: Int, scanCode: Int = 0): ByteArray {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        bb.put(action)
        bb.put(modifiers.toByte())
        bb.putShort(vkCode.toShort())
        bb.putShort(scanCode.toShort())
        bb.putShort(0)
        return bb.array()
    }

    /**
     * 16-byte big-endian INPUT_GAMEPAD wire payload matching PC VirtualGamepadInjector.cs:
     * [uint16 buttonsMask][uint8 l2][uint8 r2][int16 lx][int16 ly][int16 rx][int16 ry][uint8 flags][3 reserved]
     */
    fun buildGamepadPayload(
        buttonsMask: Int,
        l2: Int,
        r2: Int,
        lx: Short,
        ly: Short,
        rx: Short,
        ry: Short,
        flags: Int = 0
    ): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        bb.putShort((buttonsMask and 0xFFFF).toShort())
        bb.put((l2 and 0xFF).toByte())
        bb.put((r2 and 0xFF).toByte())
        bb.putShort(lx)
        bb.putShort(ly)
        bb.putShort(rx)
        bb.putShort(ry)
        bb.put((flags and 0xFF).toByte())
        bb.put(0)
        bb.put(0)
        bb.put(0)
        return bb.array()
    }

    fun buildFileChunkPayload(transferId: String, offset: Long, data: ByteArray, length: Int): ByteArray {
        val idBytes = transferId.toByteArray(Charsets.UTF_8)
        val bb = ByteBuffer.allocate(2 + idBytes.size + 8 + length).order(ByteOrder.BIG_ENDIAN)
        bb.putShort(idBytes.size.toShort())
        bb.put(idBytes)
        bb.putLong(offset)
        bb.put(data, 0, length)
        return bb.array()
    }

    fun computePinProof(nonce: String, pin: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest("$nonce:$pin".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Zero-auth lightweight LAN fetch of a PC's real desktop wallpaper thumbnail JPEG (480x270, ~20KB).
     */
    fun fetchWallpaperThumbFromLan(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_TCP_PORT,
        socketFactory: javax.net.SocketFactory? = null,
        timeoutMs: Int = 1500
    ): ByteArray? {
        return try {
            val s = try { socketFactory?.createSocket() ?: Socket() } catch (_: Exception) { Socket() }
            s.use { sock ->
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(host.trim(), port), timeoutMs)
                sock.soTimeout = timeoutMs
                writePacket(sock.getOutputStream(), PacketType.WALLPAPER_QUERY)
                val dis = DataInputStream(java.io.BufferedInputStream(sock.getInputStream(), 65536))
                val pkt = readPacket(dis) ?: return null
                if (pkt.type == PacketType.WALLPAPER_THUMB &&
                    pkt.payload.size > 200 &&
                    (pkt.payload[0].toInt() and 0xFF) == 0xFF &&
                    (pkt.payload[1].toInt() and 0xFF) == 0xD8
                ) {
                    pkt.payload
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Transport abstraction shared between Phase 1 (LAN Direct TCP) and Phase 2 (Self-Hosted Public Relay).
 */
interface RemoteTransport : Closeable {
    val transportName: String
    val endpointLabel: String
    val transportDetail: String get() = ""
    val inputStream: InputStream
    val outputStream: OutputStream
    val isConnected: Boolean
}

class LanTcpTransport(
    private val host: String,
    private val port: Int,
    connectTimeoutMs: Int = 5000,
    socketFactory: javax.net.SocketFactory? = null,
    override val transportName: String = "LAN-TCP"
) : RemoteTransport {
    private val socket: Socket = try {
        socketFactory?.createSocket() ?: Socket()
    } catch (_: Exception) {
        Socket()
    }

    init {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        // 1.5 MB receive window (>= 2x PC SendBufferSize) so 4K@120fps IDRs & Wi-Fi 6 AMPDU bursts never stall RWIN!
        socket.receiveBufferSize = 1536 * 1024
        socket.sendBufferSize = 256 * 1024
        try { socket.trafficClass = 0xB8 } catch (_: Exception) {}
        socket.soTimeout = 0
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
    }

    override val endpointLabel: String = if (host.contains(":")) "[$host]:$port" else "$host:$port"
    override val transportDetail: String
        get() = try {
            "rcvBuf=${socket.receiveBufferSize} sndBuf=${socket.sendBufferSize} noDelay=${socket.tcpNoDelay}"
        } catch (_: Exception) { "" }
    override val inputStream: InputStream = socket.getInputStream()
    override val outputStream: OutputStream = DataOutputStream(socket.getOutputStream())
    override val isConnected: Boolean get() = socket.isConnected && !socket.isClosed

    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }
}

class PreConnectedSocketTransport(
    private val socket: Socket,
    override val transportName: String,
    override val endpointLabel: String
) : RemoteTransport {
    override val transportDetail: String
        get() = try {
            "rcvBuf=${socket.receiveBufferSize} sndBuf=${socket.sendBufferSize} noDelay=${socket.tcpNoDelay}"
        } catch (_: Exception) { "" }
    override val inputStream: InputStream = socket.getInputStream()
    override val outputStream: OutputStream = DataOutputStream(socket.getOutputStream())
    override val isConnected: Boolean get() = socket.isConnected && !socket.isClosed
    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }
}

data class RelayHostEntry(
    val deviceId: String,
    val hostName: String,
    val lanEndpoints: List<String>,
    val publicIp: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val monitorCount: Int,
    val requiresPin: Boolean,
    val relayAvailable: Boolean,
    val relayCapKbps: Int,
    val macAddress: String = "",
    val ipv6Endpoints: List<String> = emptyList(),
    val p2pCapable: Boolean = false
)

data class ResolvedTransportResult(
    val transport: RemoteTransport,
    val modeLabel: String,
    val isRelayed: Boolean,
    val relayCapKbps: Int,
    val fallbackReason: String = "",
    val winningRoute: CachedRouteEntry? = null
)

object RelayRendezvousClient {
    private fun parseStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) list.add(s)
        }
        return list
    }

    fun fetchOnlineHosts(relayHost: String, relayPort: Int, token: String): Pair<List<RelayHostEntry>, String?> {
        return try {
            Socket().use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(relayHost.trim(), relayPort), 2800)
                s.soTimeout = 3500
                PacketCodec.writeJson(s.getOutputStream(), PacketType.RELAY_LIST, JSONObject().put("token", token.trim()))
                val dis = DataInputStream(java.io.BufferedInputStream(s.getInputStream()))
                val pkt = PacketCodec.readPacket(dis) ?: return emptyList<RelayHostEntry>() to "在线服务无响应"
                val j = JSONObject(String(pkt.payload, Charsets.UTF_8))
                if (!j.optBoolean("ok", false)) {
                    return emptyList<RelayHostEntry>() to j.optString("message", "服务校验失败")
                }
                val list = mutableListOf<RelayHostEntry>()
                val arr = j.optJSONArray("hosts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val h = arr.getJSONObject(i)
                        list.add(
                            RelayHostEntry(
                                deviceId = h.optString("deviceId", ""),
                                hostName = h.optString("hostName", "Windows PC"),
                                lanEndpoints = parseStringArray(h.optJSONArray("lanEndpoints")),
                                publicIp = h.optString("publicIp", ""),
                                screenWidth = h.optInt("screenWidth", 1920),
                                screenHeight = h.optInt("screenHeight", 1080),
                                monitorCount = h.optInt("monitorCount", 1),
                                requiresPin = h.optBoolean("requiresPin", false),
                                relayAvailable = h.optBoolean("relayAvailable", false),
                                relayCapKbps = h.optInt("relayCapKbps", 1500),
                                macAddress = h.optString("macAddress", ""),
                                ipv6Endpoints = parseStringArray(h.optJSONArray("ipv6Endpoints")),
                                p2pCapable = h.optBoolean("p2pCapable", false)
                            )
                        )
                    }
                }
                list to null
            }
        } catch (e: Exception) {
            emptyList<RelayHostEntry>() to "${e.message}"
        }
    }

    /**
     * 4-Tier Direct-First Connection Waterfall with Same-Network Fast-Path Cache (0 bytes media on Self-Hosted for Tiers 1-3!):
     *   Fast-Path (when phone networkFingerprint is unchanged):
     *     - Cached LAN_TCP / IPV6_TCP -> dials cached direct endpoint immediately (~15-80ms, 0ms Self-Hosted overhead!)
     *     - Cached P2P_IPV4 / P2P_IPV6 -> skips RELAY_DIAL, skips dead LAN/IPv6 TCP, uses 1-RTT fastest STUN (~200-450ms!)
     *     - Cached CLOUD_RELAY (short 10m TTL) -> connects directly to unlimited relay in ~80-120ms!
     *   Standard Full Waterfall (first connect on a new network, or graceful fallback on cache miss):
     *     Tier 1: Same-LAN IPv4 Direct TCP ("极速直连")
     *     Tier 2: Public IPv6 Dual-Stack Direct TCP ("公网直连 (IPv6)")
     *     Tier 3: Simultaneous Bidirectional IPv6 + IPv4 UDP NAT Hole-Punching ("P2P直连")
     *     Tier 4: Self-Hosted Cloud Relay Bridge ("云端中转")
     */
    fun openDirectFirstOrRelay(
        relayHost: String,
        relayPort: Int,
        token: String,
        targetDeviceId: String,
        clientName: String,
        wifiSocketFactory: javax.net.SocketFactory?,
        tryLanDirect: Boolean = true,
        forceCloudRelayOnly: Boolean = false,
        onProgress: ((String) -> Unit)? = null,
        directTcpSocketFactory: javax.net.SocketFactory? = null,
        directUdpSocketBinder: ((java.net.DatagramSocket) -> Unit)? = null,
        activeGlobalIpv6s: List<String>? = null,
        vpnActive: Boolean = false,
        networkFingerprint: String = "",
        cachedRouteHint: CachedRouteEntry? = null
    ): ResolvedTransportResult {
        val localGlobalV6s = activeGlobalIpv6s ?: StunClient.getLocalGlobalIpv6Addresses()

        // ==================== SAME-NETWORK FAST-PATH (2nd+ connect in unchanged environment!) ====================
        if (!forceCloudRelayOnly && cachedRouteHint != null &&
            (networkFingerprint.isBlank() || cachedRouteHint.networkFingerprint == networkFingerprint)
        ) {
            when (cachedRouteHint.tier) {
                CachedRouteTier.LAN_TCP -> {
                    val ep = StunClient.parseEndpoint(cachedRouteHint.directEndpoint)
                    val ip = ep?.address?.hostAddress
                    if (tryLanDirect && ep != null && ip != null) {
                        onProgress?.invoke("相同网络极速直连中...")
                        try {
                            val direct = LanTcpTransport(ip, ep.port, 650, wifiSocketFactory, "Direct-LAN-Fast")
                            return ResolvedTransportResult(
                                transport = direct,
                                modeLabel = "极速直连",
                                isRelayed = false,
                                relayCapKbps = 0,
                                winningRoute = cachedRouteHint.copy(savedAtMs = System.currentTimeMillis())
                            )
                        } catch (_: Exception) {}
                    }
                }
                CachedRouteTier.IPV6_TCP -> {
                    if (cachedRouteHint.directEndpoint.isNotBlank() && localGlobalV6s.isNotEmpty()) {
                        onProgress?.invoke("相同网络公网 IPv6 极速直连中...")
                        val v6Fast = tryConnectIpv6Parallel(
                            ipv6Endpoints = listOf(cachedRouteHint.directEndpoint),
                            timeoutMs = 950,
                            directSocketFactory = directTcpSocketFactory
                        )
                        if (v6Fast != null) {
                            return ResolvedTransportResult(
                                transport = v6Fast,
                                modeLabel = "公网直连 (IPv6)",
                                isRelayed = false,
                                relayCapKbps = 0,
                                winningRoute = cachedRouteHint.copy(savedAtMs = System.currentTimeMillis())
                            )
                        }
                    }
                }
                CachedRouteTier.P2P_IPV6, CachedRouteTier.P2P_IPV4 -> {
                    onProgress?.invoke("相同网络公网 P2P 极速直连中...")
                    val fastP2p = tryUdpP2pPunch(
                        relayHost = relayHost,
                        relayPort = relayPort,
                        token = token,
                        targetDeviceId = targetDeviceId,
                        clientName = clientName,
                        stunServersV4 = StunClient.DEFAULT_STUN_V4,
                        stunServersV6 = StunClient.DEFAULT_STUN_V6,
                        localGlobalV6s = localGlobalV6s,
                        directUdpSocketBinder = directUdpSocketBinder,
                        networkFingerprint = networkFingerprint,
                        fastRouteHint = cachedRouteHint
                    )
                    if (fastP2p.transport != null) {
                        val label = if (fastP2p.transport.transportName.contains("IPv6", true)) "P2P直连 (IPv6)" else "P2P直连 (IPv4)"
                        return ResolvedTransportResult(
                            transport = fastP2p.transport,
                            modeLabel = label,
                            isRelayed = false,
                            relayCapKbps = 0,
                            winningRoute = fastP2p.routeEntry
                        )
                    }
                }
                CachedRouteTier.CLOUD_RELAY -> {
                    // Never trap future reconnects on Cloud Relay! Always re-attempt Direct IPv6 / UDP P2P first.
                }
            }
        }

        // ==================== STANDARD 4-TIER DIRECT-FIRST WATERFALL ====================
        // Step 1: Query online host's LAN, IPv6, P2P & STUN metadata (~300 bytes over TCP 18443)
        val lanEndpoints: List<String>
        val ipv6Endpoints: List<String>
        val stunServersV4: List<String>
        val stunServersV6: List<String>
        val hostPublicIp: String
        val clientObservedIp: String
        val p2pCapable: Boolean
        val relayAvailable: Boolean
        val relayCapKbps: Int

        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(relayHost.trim(), relayPort), 4000)
            s.soTimeout = 5000
            val req = JSONObject().apply {
                put("token", token.trim())
                put("targetDeviceId", targetDeviceId.trim())
                put("clientName", clientName)
                put("preferDirect", !forceCloudRelayOnly)
                put("requestRelay", false)
            }
            PacketCodec.writeJson(s.getOutputStream(), PacketType.RELAY_DIAL, req)
            val dis = DataInputStream(java.io.BufferedInputStream(s.getInputStream()))
            val ack = PacketCodec.readPacket(dis) ?: throw IllegalStateException("在线服务连接超时")
            val j = JSONObject(String(ack.payload, Charsets.UTF_8))
            if (!j.optBoolean("ok", false)) {
                throw IllegalStateException(j.optString("message", "目标电脑当前不在线"))
            }
            lanEndpoints = parseStringArray(j.optJSONArray("lanEndpoints"))
            ipv6Endpoints = parseStringArray(j.optJSONArray("ipv6Endpoints"))
            stunServersV4 = parseStringArray(j.optJSONArray("stunServersV4"))
            stunServersV6 = parseStringArray(j.optJSONArray("stunServersV6"))
            hostPublicIp = j.optString("publicIp", "").trim()
            clientObservedIp = j.optString("clientObservedIp", "").trim()
            p2pCapable = j.optBoolean("p2pCapable", false)
            relayAvailable = j.optBoolean("relayAvailable", false)
            relayCapKbps = j.optInt("relayCapKbps", 0)
        }

        val diagNotes = mutableListOf<String>()
        if (vpnActive) diagNotes.add("VPN已开启(已绕过)")

        // Tier 1: Same-LAN IPv4 Direct TCP (skip immediately when public IPs prove different networks -> saves 900ms!)
        val likelySameLan = hostPublicIp.isBlank() || clientObservedIp.isBlank() || hostPublicIp == clientObservedIp
        if (tryLanDirect && !forceCloudRelayOnly && likelySameLan) {
            for (ep in lanEndpoints) {
                val parsed = StunClient.parseEndpoint(ep) ?: continue
                val ip = parsed.address.hostAddress ?: continue
                try {
                    val direct = LanTcpTransport(ip, parsed.port, 900, wifiSocketFactory, "Direct-LAN")
                    val cached = if (networkFingerprint.isNotBlank()) CachedRouteEntry(
                        deviceId = targetDeviceId.trim(),
                        networkFingerprint = networkFingerprint,
                        tier = CachedRouteTier.LAN_TCP,
                        directEndpoint = "$ip:${parsed.port}"
                    ) else null
                    return ResolvedTransportResult(direct, "极速直连", isRelayed = false, relayCapKbps = 0, winningRoute = cached)
                } catch (_: Exception) {}
            }
        }

        // Tier 2: Public IPv6 Direct TCP (parallel race over physical non-VPN network + default fallback, 1800ms budget!)
        if (!forceCloudRelayOnly) {
            if (ipv6Endpoints.isEmpty()) {
                diagNotes.add("电脑未上报IPv6")
            } else if (localGlobalV6s.isEmpty()) {
                diagNotes.add("当前网络无IPv6")
            } else {
                onProgress?.invoke("正在尝试公网 IPv6 满速直连...")
                val v6Direct = tryConnectIpv6Parallel(
                    ipv6Endpoints = ipv6Endpoints,
                    timeoutMs = 1800,
                    directSocketFactory = directTcpSocketFactory
                )
                if (v6Direct != null) {
                    val cached = if (networkFingerprint.isNotBlank()) CachedRouteEntry(
                        deviceId = targetDeviceId.trim(),
                        networkFingerprint = networkFingerprint,
                        tier = CachedRouteTier.IPV6_TCP,
                        directEndpoint = v6Direct.endpointLabel
                    ) else null
                    return ResolvedTransportResult(v6Direct, "公网直连 (IPv6)", isRelayed = false, relayCapKbps = 0, winningRoute = cached)
                }
                diagNotes.add("IPv6直连超时")
            }
        }

        // Tier 3: Simultaneous Bidirectional IPv6 + IPv4 NAT3<->NAT4 UDP Hole-Punching (Birthday Paradox + Port Prediction!)
        if (!forceCloudRelayOnly && p2pCapable) {
            onProgress?.invoke("正在建立公网 P2P 满速穿透...")
            val p2pOutcome = tryUdpP2pPunch(
                relayHost = relayHost,
                relayPort = relayPort,
                token = token,
                targetDeviceId = targetDeviceId,
                clientName = clientName,
                stunServersV4 = stunServersV4,
                stunServersV6 = stunServersV6,
                localGlobalV6s = localGlobalV6s,
                directUdpSocketBinder = directUdpSocketBinder,
                networkFingerprint = networkFingerprint,
                fastRouteHint = null
            )
            if (p2pOutcome.transport != null) {
                val p2pTransport = p2pOutcome.transport
                val label = if (p2pTransport.transportName.contains("IPv6", true)) "P2P直连 (IPv6)" else "P2P直连 (IPv4)"
                return ResolvedTransportResult(
                    transport = p2pTransport,
                    modeLabel = label,
                    isRelayed = false,
                    relayCapKbps = 0,
                    winningRoute = p2pOutcome.routeEntry
                )
            }
            if (p2pOutcome.errorNote.isNotBlank()) diagNotes.add(p2pOutcome.errorNote)
        }

        // Tier 4: Last-resort Self-Hosted Cloud Relay Bridge
        val fallbackSummary = if (forceCloudRelayOnly) "手动强制云端中转" else diagNotes.joinToString(" · ")
        if (!relayAvailable) {
            throw IllegalStateException("直连与 P2P 穿透均不可达 ($fallbackSummary)，且云端保底中转未开启")
        }
        onProgress?.invoke("正在切换云端保底中转通道...")
        return openCloudRelaySocket(
            relayHost = relayHost,
            relayPort = relayPort,
            token = token,
            targetDeviceId = targetDeviceId,
            clientName = clientName,
            fallbackSummary = fallbackSummary,
            defaultRelayCapKbps = relayCapKbps,
            networkFingerprint = if (forceCloudRelayOnly) "" else networkFingerprint
        )
    }

    private fun openCloudRelaySocket(
        relayHost: String,
        relayPort: Int,
        token: String,
        targetDeviceId: String,
        clientName: String,
        fallbackSummary: String,
        defaultRelayCapKbps: Int,
        networkFingerprint: String
    ): ResolvedTransportResult {
        val relaySock = Socket()
        try {
            relaySock.tcpNoDelay = true
            relaySock.keepAlive = true
            relaySock.receiveBufferSize = 256 * 1024
            relaySock.sendBufferSize = 128 * 1024
            relaySock.connect(InetSocketAddress(relayHost.trim(), relayPort), 5000)
            relaySock.soTimeout = 14000
            val req = JSONObject().apply {
                put("token", token.trim())
                put("targetDeviceId", targetDeviceId.trim())
                put("clientName", clientName)
                put("requestRelay", true)
                if (fallbackSummary.isNotBlank()) put("fallbackReason", fallbackSummary)
            }
            PacketCodec.writeJson(relaySock.getOutputStream(), PacketType.RELAY_DIAL, req)
            // Unbuffered DataInputStream ensures zero read-ahead bytes are ever lost when handing off socket!
            val dis = DataInputStream(relaySock.getInputStream())
            val ack = PacketCodec.readPacket(dis) ?: throw IllegalStateException("远程连接建连超时")
            val j = JSONObject(String(ack.payload, Charsets.UTF_8))
            if (!j.optBoolean("ok", false)) {
                throw IllegalStateException(j.optString("message", "远程连接失败"))
            }
            relaySock.soTimeout = 0
            val cap = j.optInt("maxRelayKbps", defaultRelayCapKbps)
            val transport = PreConnectedSocketTransport(relaySock, "Cloud-Bridge", "$relayHost:$relayPort")
            // Do NOT cache CLOUD_RELAY as a winning route so subsequent connects always re-try Direct / P2P!
            return ResolvedTransportResult(
                transport = transport,
                modeLabel = "云端中转",
                isRelayed = true,
                relayCapKbps = cap,
                fallbackReason = fallbackSummary,
                winningRoute = null
            )
        } catch (e: Exception) {
            try { relaySock.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun tryConnectIpv6Parallel(
        ipv6Endpoints: List<String>,
        timeoutMs: Int,
        directSocketFactory: javax.net.SocketFactory? = null
    ): RemoteTransport? {
        val parsed = ipv6Endpoints.mapNotNull { raw ->
            StunClient.parseEndpoint(raw)?.takeIf { it.address is java.net.Inet6Address }?.let { it to raw }
        }
        if (parsed.isEmpty()) return null

        val winner = java.util.concurrent.atomic.AtomicReference<Pair<Socket, String>?>(null)
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        val openedSockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())

        fun spawnAttempt(addr: InetSocketAddress, rawLabel: String, factory: javax.net.SocketFactory?) {
            Thread({
                val s = try {
                    factory?.createSocket() ?: Socket()
                } catch (_: Exception) {
                    if (factory != null) return@Thread
                    Socket()
                }
                openedSockets.add(s)
                try {
                    s.tcpNoDelay = true
                    s.keepAlive = true
                    s.receiveBufferSize = 512 * 1024
                    s.sendBufferSize = 256 * 1024
                    s.soTimeout = 0
                    s.connect(addr, timeoutMs)
                    if (!aborted.get() && winner.compareAndSet(null, s to rawLabel)) {
                        latch.countDown()
                    } else {
                        try { s.close() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    try { s.close() } catch (_: Exception) {}
                }
            }, "LanDesk-IPv6Race").apply { isDaemon = true; start() }
        }

        for ((addr, rawLabel) in parsed) {
            // Race physical non-VPN socket (bypasses Android Clash/v2ray tun0!) + default socket in parallel!
            if (directSocketFactory != null) {
                spawnAttempt(addr, rawLabel, directSocketFactory)
            }
            spawnAttempt(addr, rawLabel, null)
        }

        try {
            latch.await(timeoutMs.toLong() + 80L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {}

        aborted.set(true)
        val win = winner.get()
        for (s in openedSockets.toList()) {
            if (s !== win?.first) {
                try { s.close() } catch (_: Exception) {}
            }
        }
        return win?.let { (sock, label) -> PreConnectedSocketTransport(sock, "Direct-IPv6", label) }
    }

    private data class P2pAttemptOutcome(
        val transport: UdpP2pTransport?,
        val errorNote: String,
        val routeEntry: CachedRouteEntry? = null
    )

    private fun tryUdpP2pPunch(
        relayHost: String,
        relayPort: Int,
        token: String,
        targetDeviceId: String,
        clientName: String,
        stunServersV4: List<String>,
        stunServersV6: List<String>,
        localGlobalV6s: List<String>,
        directUdpSocketBinder: ((java.net.DatagramSocket) -> Unit)? = null,
        networkFingerprint: String = "",
        fastRouteHint: CachedRouteEntry? = null
    ): P2pAttemptOutcome {
        val candidates = mutableListOf<UdpCandidateSocket>()
        var v6Sock: java.net.DatagramSocket? = null
        var v4Sock: java.net.DatagramSocket? = null
        val preOpenPoolRef = java.util.concurrent.atomic.AtomicReference<PreOpenedNioPool?>(null)
        var preOpenThread: Thread? = null
        var poolHandedOff = false
        val preSigSockRef = java.util.concurrent.atomic.AtomicReference<Socket?>(null)
        var preSigThread: Thread? = null
        var preSigConsumed = false
        try {
            val fastV4Only = fastRouteHint?.tier == CachedRouteTier.P2P_IPV4
            // Start Self-Hosted signaling TCP 3-way handshake IN PARALLEL with STUN + NIO pool pre-open!
            // Cuts a full ~40-80ms WAN TCP handshake right off every same-network P2P connect!
            preSigThread = Thread({
                val s = Socket()
                try {
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(relayHost.trim(), relayPort), if (fastRouteHint != null) 2200 else 3500)
                    s.soTimeout = if (fastRouteHint != null) 3400 else 4800
                    preSigSockRef.set(s)
                } catch (_: Exception) {
                    try { s.close() } catch (_: Exception) {}
                }
            }, "LanDesk-PreSigTcp").apply { isDaemon = true; start() }

            // If cached network is ALREADY known to be Symmetric NAT4, immediately start pre-opening all NIO sockets
            // IN PARALLEL with STUN + Self-Hosted signaling -> zero 150ms post-answer lag!
            if (fastRouteHint != null && fastRouteHint.localNatType.equals("symmetric", ignoreCase = true)) {
                val hintCount = if (kotlin.math.abs(fastRouteHint.localPortDelta) > 64) 160 else 32
                preOpenThread = Thread({
                    preOpenPoolRef.set(UdpP2pPuncher.preOpenNioPool(hintCount, directUdpSocketBinder))
                }, "LanDesk-PreOpenNio").apply { isDaemon = true; start() }
            }
            if (!fastV4Only && localGlobalV6s.isNotEmpty()) {
                try {
                    val s6 = java.net.DatagramSocket(InetSocketAddress(java.net.InetAddress.getByName("::"), 0))
                    try { directUdpSocketBinder?.invoke(s6) } catch (_: Exception) {}
                    v6Sock = s6
                    candidates.add(UdpCandidateSocket(s6, isIpv6 = true))
                } catch (_: Exception) {}
            }
            try {
                val s4 = java.net.DatagramSocket(InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"), 0))
                try { directUdpSocketBinder?.invoke(s4) } catch (_: Exception) {}
                v4Sock = s4
                candidates.add(UdpCandidateSocket(s4, isIpv6 = false))
            } catch (_: Exception) {}

            if (candidates.isEmpty()) return P2pAttemptOutcome(null, "无法创建UDP套接字")

            // Parallel IPv6 + IPv4 Multi-STUN NAT classification:
            // - First connect on new network: full 2-server NAT classification (~40-180ms)
            // - Same-network 2nd+ connect (fastRouteHint != null): 1-RTT fastest-server STUN (~18-25ms!) and skips dead IPv6 STUN!
            val v6ProbeRef = java.util.concurrent.atomic.AtomicReference(StunNatProbeResult(null, null, "unknown", 0))
            val v4ProbeRef = java.util.concurrent.atomic.AtomicReference(StunNatProbeResult(null, null, "unknown", 0))
            val stunThreads = mutableListOf<Thread>()
            if (!fastV4Only) {
                v6Sock?.let { s6 ->
                    stunThreads.add(Thread({
                        v6ProbeRef.set(
                            StunClient.probeNatMapping(
                                boundSocket = s6,
                                isIpv6 = true,
                                stunServerEndpoints = stunServersV6.ifEmpty { null },
                                timeoutMs = if (fastRouteHint != null) 380 else 680,
                                preferredFirstServer = fastRouteHint?.fastestStunV6
                            )
                        )
                    }, "LanDesk-StunV6").apply { isDaemon = true; start() })
                }
            }
            v4Sock?.let { s4 ->
                stunThreads.add(Thread({
                    v4ProbeRef.set(
                        StunClient.probeNatMapping(
                            boundSocket = s4,
                            isIpv6 = false,
                            stunServerEndpoints = stunServersV4.ifEmpty { null },
                            timeoutMs = if (fastRouteHint != null) 500 else 800,
                            preferredFirstServer = fastRouteHint?.fastestStunV4,
                            fastKnownNatType = fastRouteHint?.localNatType,
                            fastKnownPortDelta = fastRouteHint?.localPortDelta ?: 0
                        )
                    )
                }, "LanDesk-StunV4").apply { isDaemon = true; start() })
            }
            val joinCapMs = if (fastRouteHint != null) 540L else 850L
            for (t in stunThreads) {
                try { t.join(joinCapMs) } catch (_: Exception) {}
            }

            var v6Probe = v6ProbeRef.get()
            var v4Probe = v4ProbeRef.get()

            // If physical-network-bound STUN returned no IPv4 mapping (e.g., right after Wi-Fi switch or OS bind restriction),
            // retry once on an unbound default DatagramSocket before giving up on P2P!
            if (v4Probe.primaryMapped == null && directUdpSocketBinder != null) {
                try {
                    val unboundS4 = java.net.DatagramSocket(InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"), 0))
                    val retryProbe = StunClient.probeNatMapping(
                        boundSocket = unboundS4,
                        isIpv6 = false,
                        stunServerEndpoints = stunServersV4.ifEmpty { null },
                        timeoutMs = 700
                    )
                    if (retryProbe.primaryMapped != null) {
                        v4Probe = retryProbe
                        v4Sock?.let { old -> try { old.close() } catch (_: Exception) {} }
                        candidates.removeAll { !it.isIpv6 }
                        v4Sock = unboundS4
                        candidates.add(UdpCandidateSocket(unboundS4, isIpv6 = false))
                    } else {
                        try { unboundS4.close() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {}
            }

            val clientEndpoints = mutableListOf<String>()
            fun addEp(ep: String) {
                if (ep.isNotBlank() && clientEndpoints.none { it.equals(ep, ignoreCase = true) }) {
                    clientEndpoints.add(ep)
                }
            }
            v6Probe.primaryMapped?.let { addEp(StunClient.formatEndpoint(it)) }
            v6Sock?.localPort?.takeIf { it > 0 }?.let { port6 ->
                for (g6 in localGlobalV6s) addEp("[$g6]:$port6")
            }
            v4Probe.primaryMapped?.let { addEp(StunClient.formatEndpoint(it)) }
            v4Probe.secondaryMapped?.let { addEp(StunClient.formatEndpoint(it)) }

            if (clientEndpoints.isEmpty()) {
                for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
                return P2pAttemptOutcome(null, "STUN探测无公网UDP端点")
            }

            // If cold STUN just discovered Symmetric NAT4, start pre-opening NIO sockets NOW in parallel with RELAY_P2P_INIT RTT!
            if (preOpenThread == null && v4Probe.isSymmetric) {
                val coldCount = if (kotlin.math.abs(v4Probe.portDelta) > 64) 160 else 32
                preOpenThread = Thread({
                    preOpenPoolRef.set(UdpP2pPuncher.preOpenNioPool(coldCount, directUdpSocketBinder))
                }, "LanDesk-PreOpenNio").apply { isDaemon = true; start() }
            }

            // Exchange endpoints + NAT type metadata with PC Host via Self-Hosted TCP 18443 signaling (reusing parallel pre-connected socket!)
            var sessionToken = ""
            val hostEndpoints = mutableListOf<String>()
            var hostNatType = "unknown"
            var hostPortDelta = 0
            try { preSigThread?.join(if (fastRouteHint != null) 2200L else 3500L) } catch (_: Exception) {}
            val sigSock = preSigSockRef.getAndSet(null) ?: Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(relayHost.trim(), relayPort), if (fastRouteHint != null) 2500 else 3500)
                soTimeout = if (fastRouteHint != null) 3400 else 4800
            }
            preSigConsumed = true
            sigSock.use { s ->
                val req = JSONObject().apply {
                    put("token", token.trim())
                    put("targetDeviceId", targetDeviceId.trim())
                    put("clientName", clientName)
                    put("clientEndpoints", JSONArray(clientEndpoints))
                    put("clientNatType", v4Probe.natType)
                    put("clientPortDelta", v4Probe.portDelta)
                }
                PacketCodec.writeJson(s.getOutputStream(), PacketType.RELAY_P2P_INIT, req)
                val dis = DataInputStream(java.io.BufferedInputStream(s.getInputStream()))
                val ack = PacketCodec.readPacket(dis) ?: run {
                    for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
                    return P2pAttemptOutcome(null, "P2P信令无响应")
                }
                val j = JSONObject(String(ack.payload, Charsets.UTF_8))
                if (!j.optBoolean("ok", false)) {
                    for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
                    return P2pAttemptOutcome(null, j.optString("message", "P2P信令协商失败"))
                }
                sessionToken = j.optString("sessionToken", "")
                hostEndpoints.addAll(parseStringArray(j.optJSONArray("hostEndpoints")))
                hostNatType = j.optString("hostNatType", "unknown")
                hostPortDelta = j.optInt("hostPortDelta", 0)
            }

            if (sessionToken.isBlank() || hostEndpoints.isEmpty()) {
                for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
                return P2pAttemptOutcome(null, "电脑未返回P2P候选端点")
            }

            val peerEps = hostEndpoints.mapNotNull { StunClient.parseEndpoint(it) }.toMutableList()
            // On same-network reconnect, if cached peer endpoint shares the same public IP, include it as bonus target!
            if (fastRouteHint != null && fastRouteHint.peerP2pEndpoint.isNotBlank()) {
                val cachedPeer = StunClient.parseEndpoint(fastRouteHint.peerP2pEndpoint)
                if (cachedPeer != null && peerEps.any { it.address == cachedPeer.address } &&
                    peerEps.none { it.address == cachedPeer.address && it.port == cachedPeer.port }
                ) {
                    peerEps.add(cachedPeer)
                }
            }

            val hostIsSymmetric = hostNatType.equals("symmetric", ignoreCase = true)
            val localWideStride = v4Probe.isSymmetric && kotlin.math.abs(v4Probe.portDelta) > 64
            val hostWideStride = hostIsSymmetric && kotlin.math.abs(hostPortDelta) > 64
            val openExtraSymSockets = v4Probe.isSymmetric || (v4Probe.natType == "unknown" && !hostIsSymmetric)
            val extraCount = when {
                localWideStride -> 160
                v4Probe.isSymmetric -> 32
                else -> 16
            }
            try { preOpenThread?.join(250) } catch (_: Exception) {}
            val readyPool = preOpenPoolRef.getAndSet(null)
            poolHandedOff = true

            val punchOptions = UdpPunchOptions(
                localIsSymmetric = openExtraSymSockets,
                peerIsSymmetric = hostIsSymmetric,
                peerPortDelta = hostPortDelta,
                extraSymmetricSockets = extraCount,
                birthdaySprayCount = if (hostWideStride) 900 else 320,
                udpSocketBinder = directUdpSocketBinder,
                localPortDelta = v4Probe.portDelta,
                preOpenedNioPool = readyPool
            )

            val punchTimeoutMs = when {
                fastRouteHint != null && !(localWideStride || hostWideStride) -> 2400
                localWideStride || hostWideStride -> 4800
                else -> 3800
            }
            val punchRes = UdpP2pPuncher.punch(
                candidates = candidates,
                peerEndpoints = peerEps,
                sessionToken = sessionToken,
                isHost = false,
                options = punchOptions,
                timeoutMs = punchTimeoutMs
            )
            if (punchRes != null) {
                val transport = UdpP2pTransport(punchRes.socket, punchRes.remote, sessionToken, isHost = false)
                val cached = if (networkFingerprint.isNotBlank()) CachedRouteEntry(
                    deviceId = targetDeviceId.trim(),
                    networkFingerprint = networkFingerprint,
                    tier = if (punchRes.isIpv6) CachedRouteTier.P2P_IPV6 else CachedRouteTier.P2P_IPV4,
                    peerP2pEndpoint = StunClient.formatEndpoint(punchRes.remote),
                    fastestStunV4 = v4Probe.fastestServer.ifBlank { fastRouteHint?.fastestStunV4 ?: "" },
                    fastestStunV6 = v6Probe.fastestServer.ifBlank { fastRouteHint?.fastestStunV6 ?: "" },
                    localNatType = v4Probe.natType,
                    localPortDelta = v4Probe.portDelta,
                    hostNatType = hostNatType,
                    hostPortDelta = hostPortDelta
                ) else null
                return P2pAttemptOutcome(transport, "", cached)
            }

            for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
            return P2pAttemptOutcome(null, "P2P打洞超时(本机NAT=${v4Probe.natType},电脑NAT=$hostNatType)")
        } catch (e: Exception) {
            for (c in candidates) try { c.socket.close() } catch (_: Exception) {}
            return P2pAttemptOutcome(null, "P2P异常(${e.message ?: "unknown"})")
        } finally {
            if (!preSigConsumed) {
                try { preSigThread?.join(80) } catch (_: Exception) {}
                try { preSigSockRef.getAndSet(null)?.close() } catch (_: Exception) {}
            }
            if (!poolHandedOff) {
                try { preOpenThread?.join(120) } catch (_: Exception) {}
                preOpenPoolRef.getAndSet(null)?.closeAll()
            }
        }
    }
}
