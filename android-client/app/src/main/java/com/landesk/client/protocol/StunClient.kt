package com.landesk.client.protocol

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

data class StunNatProbeResult(
    val primaryMapped: InetSocketAddress?,
    val secondaryMapped: InetSocketAddress?,
    val natType: String, // "cone" | "symmetric" | "unknown"
    val portDelta: Int,
    val fastestServer: String = ""
) {
    val isSymmetric: Boolean get() = natType.equals("symmetric", ignoreCase = true)
}

/**
 * Pure-Kotlin RFC 5389 STUN Binding client (IPv4 & IPv6) bit-compatible with PC StunClient.cs:
 * - Uses verified fast mainland China + global numeric STUN endpoints (zero DNS blocking / zero Fake-IP interference).
 * - Queries >=2 distinct STUN servers concurrently over the SAME bound DatagramSocket with unique txIds
 *   to classify Cone NAT vs Symmetric NAT4 and measure port-stride delta in ~25-60ms!
 */
object StunClient {
    val DEFAULT_STUN_V4 = listOf(
        "175.6.157.101:3478",     // stun.hitv.com (CN ~19ms)
        "106.12.251.31:3478",     // stun.chat.bilibili.com #1 (CN ~25ms)
        "180.76.162.88:3478",     // stun.chat.bilibili.com #2 (CN ~25ms, distinct IP for NAT-type check)
        "118.253.141.179:18000",  // stun.douyucdn.cn (CN ~34ms)
        "162.159.207.0:3478"      // stun.cloudflare.com (global backup)
    )

    val DEFAULT_STUN_V6 = listOf(
        "[2606:4700:49::]:3478",             // stun.cloudflare.com
        "[2a01:4f8:200:1053::2]:3478",       // stun.hot-chilli.net
        "[2a01:4f8:1c1e:d769::1]:443",       // stun.nextcloud.com
        "[2001:4860:4864:5:8000::1]:19302"   // stun.l.google.com
    )

    private const val STUN_MAGIC_COOKIE = 0x2112A442
    private val rng = SecureRandom()

    fun parseEndpoint(text: String?): InetSocketAddress? {
        if (text.isNullOrBlank()) return null
        val s = text.trim()
        return try {
            if (s.startsWith("[")) {
                val close = s.indexOf(']')
                if (close <= 1 || close + 2 > s.length || s[close + 1] != ':') return null
                val ipStr = s.substring(1, close)
                val port = s.substring(close + 2).toIntOrNull() ?: return null
                if (port !in 1..65535) return null
                val addr = InetAddress.getByName(ipStr)
                InetSocketAddress(addr, port)
            } else {
                val colon = s.lastIndexOf(':')
                if (colon <= 0 || colon == s.length - 1) return null
                val ipStr = s.substring(0, colon)
                val port = s.substring(colon + 1).toIntOrNull() ?: return null
                if (port !in 1..65535) return null
                val addr = InetAddress.getByName(ipStr)
                InetSocketAddress(addr, port)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun formatEndpoint(ep: InetSocketAddress): String {
        val raw = ep.address.hostAddress ?: return ""
        val clean = raw.substringBefore('%')
        return if (ep.address is Inet6Address) "[$clean]:${ep.port}" else "$clean:${ep.port}"
    }

    /**
     * Lists active global unicast IPv6 addresses (2000::/3) assigned to this Android device
     * (e.g. China Telecom/Mobile/Unicom 5G native public IPv6).
     */
    fun getLocalGlobalIpv6Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("lo") || n.startsWith("wg")) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress && !addr.isMulticastAddress
                    ) {
                        val b = addr.address
                        if (b.size == 16 && (b[0].toInt() and 0xE0) == 0x20) {
                            val clean = (addr.hostAddress ?: continue).substringBefore('%')
                            if (clean !in result) result.add(clean)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return result
    }

    fun discoverMappedEndpoint(
        boundSocket: DatagramSocket,
        isIpv6: Boolean,
        stunServerEndpoints: List<String>? = null,
        timeoutMs: Int = 850
    ): InetSocketAddress? {
        return probeNatMapping(boundSocket, isIpv6, stunServerEndpoints, timeoutMs).primaryMapped
    }

    /**
     * Probes >=2 distinct STUN servers concurrently over the SAME bound DatagramSocket using unique
     * transaction IDs per server to classify Cone vs Symmetric NAT4 and measure port-stride delta.
     *
     * When [fastKnownNatType] is already cached for an unchanged network fingerprint ("cone" or "symmetric"),
     * returns immediately on the VERY FIRST STUN reply (~18-25ms, 1-RTT!) instead of waiting for a 2nd server!
     */
    fun probeNatMapping(
        boundSocket: DatagramSocket,
        isIpv6: Boolean,
        stunServerEndpoints: List<String>? = null,
        timeoutMs: Int = 900,
        preferredFirstServer: String? = null,
        fastKnownNatType: String? = null,
        fastKnownPortDelta: Int = 0
    ): StunNatProbeResult {
        val list = if (!stunServerEndpoints.isNullOrEmpty()) stunServerEndpoints
        else if (isIpv6) DEFAULT_STUN_V6 else DEFAULT_STUN_V4

        val targets = mutableListOf<InetSocketAddress>()
        fun addUnique(ep: InetSocketAddress) {
            if (targets.none { it.address == ep.address && it.port == ep.port }) targets.add(ep)
        }
        // Prioritize the fastest responding STUN server cached for this exact network!
        parseEndpoint(preferredFirstServer)?.let { ep ->
            if (isIpv6 && ep.address is Inet6Address) addUnique(ep)
            else if (!isIpv6 && ep.address is Inet4Address) addUnique(ep)
        }
        for (raw in list) {
            val ep = parseEndpoint(raw) ?: continue
            if (isIpv6 && ep.address is Inet6Address) addUnique(ep)
            else if (!isIpv6 && ep.address is Inet4Address) addUnique(ep)
        }
        if (targets.isEmpty()) {
            val fallback = if (isIpv6) DEFAULT_STUN_V6 else DEFAULT_STUN_V4
            for (raw in fallback) {
                val ep = parseEndpoint(raw) ?: continue
                if (isIpv6 && ep.address is Inet6Address) addUnique(ep)
                else if (!isIpv6 && ep.address is Inet4Address) addUnique(ep)
            }
        }
        if (targets.isEmpty()) return StunNatProbeResult(null, null, "unknown", 0)

        val useFastSingleReply = !fastKnownNatType.isNullOrBlank() &&
            (fastKnownNatType.equals("cone", ignoreCase = true) || fastKnownNatType.equals("symmetric", ignoreCase = true))

        val probes = mutableListOf<Pair<InetSocketAddress, ByteArray>>()
        val maxProbes = if (useFastSingleReply) 3 else 5
        for (target in targets.take(maxProbes)) {
            val txId = ByteArray(12).also { rng.nextBytes(it) }
            val req = buildBindingRequest(txId)
            probes.add(target to txId)
            try {
                boundSocket.send(DatagramPacket(req, req.size, target))
            } catch (_: Exception) {}
        }

        val buf = ByteArray(1024)
        val overallDeadline = System.currentTimeMillis() + timeoutMs
        var secondReplyDeadline = Long.MAX_VALUE
        val answeredIdx = HashSet<Int>()
        val observed = mutableListOf<InetSocketAddress>()
        var fastestServer = ""
        val prevTimeout = try { boundSocket.soTimeout } catch (_: Exception) { 0 }
        try {
            while (true) {
                val activeDeadline = minOf(overallDeadline, secondReplyDeadline)
                val rem = (activeDeadline - System.currentTimeMillis()).toInt()
                if (rem <= 0) break
                boundSocket.soTimeout = rem.coerceAtLeast(20)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    boundSocket.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: java.net.PortUnreachableException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                if (pkt.length >= 20) {
                    for (i in probes.indices) {
                        if (i in answeredIdx) continue
                        val mapped = parseBindingResponse(buf, pkt.length, probes[i].second)
                        if (mapped != null) {
                            answeredIdx.add(i)
                            observed.add(mapped)
                            if (fastestServer.isEmpty()) {
                                fastestServer = formatEndpoint(probes[i].first)
                            }
                            if (observed.size == 1) {
                                secondReplyDeadline = System.currentTimeMillis() + if (isIpv6) 120L else 180L
                            }
                            break
                        }
                    }
                    if (observed.size >= 2 ||
                        ((isIpv6 || useFastSingleReply) && observed.isNotEmpty()) ||
                        answeredIdx.size >= probes.size
                    ) {
                        break
                    }
                }
            }
        } finally {
            try { boundSocket.soTimeout = prevTimeout } catch (_: Exception) {}
        }

        if (observed.isEmpty()) return StunNatProbeResult(null, null, "unknown", 0, fastestServer)
        if (observed.size == 1) {
            val resolvedNat = when {
                isIpv6 -> "cone"
                useFastSingleReply -> fastKnownNatType!!.lowercase()
                else -> "unknown"
            }
            val resolvedDelta = if (useFastSingleReply && resolvedNat == "symmetric") fastKnownPortDelta else 0
            return StunNatProbeResult(observed[0], null, resolvedNat, resolvedDelta, fastestServer)
        }

        val first = observed[0]
        val second = observed[1]
        if (first.address == second.address && first.port == second.port) {
            return StunNatProbeResult(first, second, "cone", 0, fastestServer)
        }
        val delta = second.port - first.port
        return StunNatProbeResult(second, first, "symmetric", delta, fastestServer)
    }

    fun buildBindingRequest(txId12: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        bb.putShort(0x0001)
        bb.putShort(0x0000)
        bb.putInt(STUN_MAGIC_COOKIE)
        bb.put(txId12, 0, 12)
        return bb.array()
    }

    fun parseBindingResponse(resp: ByteArray, length: Int, expectedTxId: ByteArray): InetSocketAddress? {
        if (length < 20 || expectedTxId.size < 12) return null
        val bb = ByteBuffer.wrap(resp, 0, length).order(ByteOrder.BIG_ENDIAN)
        val msgType = bb.short.toInt() and 0xFFFF
        if (msgType != 0x0101) return null
        val msgLen = bb.short.toInt() and 0xFFFF
        val cookie = bb.int
        if (cookie != STUN_MAGIC_COOKIE) return null
        for (i in 0 until 12) {
            if (resp[8 + i] != expectedTxId[i]) return null
        }

        val end = minOf(length, 20 + msgLen)
        var pos = 20
        var fallbackMapped: InetSocketAddress? = null

        while (pos + 4 <= end) {
            val attrType = ((resp[pos].toInt() and 0xFF) shl 8) or (resp[pos + 1].toInt() and 0xFF)
            val attrLen = ((resp[pos + 2].toInt() and 0xFF) shl 8) or (resp[pos + 3].toInt() and 0xFF)
            val valStart = pos + 4
            if (valStart + attrLen > end) break

            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8) {
                val isXor = attrType == 0x0020
                val family = resp[valStart + 1].toInt() and 0xFF
                var port = ((resp[valStart + 2].toInt() and 0xFF) shl 8) or (resp[valStart + 3].toInt() and 0xFF)
                if (isXor) port = port xor ((STUN_MAGIC_COOKIE ushr 16) and 0xFFFF)

                if (family == 0x01 && attrLen >= 8) {
                    val ip = ByteArray(4)
                    System.arraycopy(resp, valStart + 4, ip, 0, 4)
                    if (isXor) {
                        ip[0] = (ip[0].toInt() xor 0x21).toByte()
                        ip[1] = (ip[1].toInt() xor 0x12).toByte()
                        ip[2] = (ip[2].toInt() xor 0xA4).toByte()
                        ip[3] = (ip[3].toInt() xor 0x42).toByte()
                    }
                    val ep = InetSocketAddress(InetAddress.getByAddress(ip), port)
                    if (isXor) return ep
                    fallbackMapped = ep
                } else if (family == 0x02 && attrLen >= 20) {
                    val ip = ByteArray(16)
                    System.arraycopy(resp, valStart + 4, ip, 0, 16)
                    if (isXor) {
                        ip[0] = (ip[0].toInt() xor 0x21).toByte()
                        ip[1] = (ip[1].toInt() xor 0x12).toByte()
                        ip[2] = (ip[2].toInt() xor 0xA4).toByte()
                        ip[3] = (ip[3].toInt() xor 0x42).toByte()
                        for (i in 0 until 12) {
                            ip[4 + i] = (ip[4 + i].toInt() xor expectedTxId[i].toInt()).toByte()
                        }
                    }
                    val ep = InetSocketAddress(InetAddress.getByAddress(ip), port)
                    if (isXor) return ep
                    fallbackMapped = ep
                }
            }

            pos = valStart + ((attrLen + 3) and 3.inv())
        }

        return fallbackMapped
    }
}
