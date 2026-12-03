package com.landesk.client.discovery

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Standard Wake-on-LAN (WOL 局域网远程开机) Magic Packet builder & multi-broadcast sender:
 * - Builds IEEE 802.3 standard 102-byte Magic Packet (6×0xFF + 16×6-byte target MAC)
 * - Broadcasts bursts to UDP ports 9 & 7 over both 255.255.255.255 and subnet directed broadcasts
 *   (e.g. 192.168.31.255) so routers & physical NICs wake sleeping/shutdown PCs reliably.
 */
object WakeOnLanSender {

    fun normalizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val hex = raw.replace(":", "").replace("-", "").replace(" ", "").trim().uppercase()
        if (hex.length != 12) return null
        if (!hex.all { it in '0'..'9' || it in 'A'..'F' }) return null
        if (hex == "000000000000" || hex == "FFFFFFFFFFFF") return null
        return hex.chunked(2).joinToString(":")
    }

    fun buildMagicPacket(rawMac: String?): ByteArray? {
        val norm = normalizeMac(rawMac) ?: return null
        val parts = norm.split(":")
        val macBytes = ByteArray(6) { idx -> parts[idx].toInt(16).toByte() }
        val pkt = ByteArray(102)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, pkt, 6 + rep * 6, 6)
        }
        return pkt
    }

    fun sendWakeOnLan(
        context: Context,
        macAddress: String?,
        lastKnownIp: String? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val normalized = normalizeMac(macAddress)
        val payload = buildMagicPacket(normalized)
        if (normalized == null || payload == null) {
            mainHandler.post { onResult(false, "未保存该电脑的物理网卡 MAC 地址，请先局域网连接一次或在「⋮」菜单中手动填写") }
            return
        }

        Thread({
            try {
                val targets = LinkedHashSet<InetAddress>()
                try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
                targets.addAll(LanDiscoveryScanner.getSubnetBroadcastAddresses(context))
                if (!lastKnownIp.isNullOrBlank() && lastKnownIp.count { it == '.' } == 3) {
                    val bcast = "${lastKnownIp.substringBeforeLast('.')}.255"
                    try { targets.add(InetAddress.getByName(bcast)) } catch (_: Exception) {}
                }

                val wifiNetwork = LanDiscoveryScanner.getWifiNetworkAndIp(context).first
                val ports = intArrayOf(9, 7)
                var sentPackets = 0

                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    try { wifiNetwork?.bindSocket(sock) } catch (_: Exception) {}

                    // Send 3 spaced bursts to survive Wi-Fi multicast/broadcast jitter
                    for (burst in 0 until 3) {
                        for (addr in targets) {
                            for (port in ports) {
                                try {
                                    sock.send(DatagramPacket(payload, payload.size, addr, port))
                                    sentPackets++
                                } catch (_: Exception) {}
                            }
                        }
                        if (burst < 2) Thread.sleep(110)
                    }
                }

                if (sentPackets > 0) {
                    mainHandler.post {
                        onResult(true, "已向 $normalized 发送 WOL 唤醒魔术包（请确认电脑主板与网卡已开启 Wake-on-LAN）")
                    }
                } else {
                    mainHandler.post {
                        onResult(false, "发送失败：请先连接与电脑同一局域网的 Wi-Fi")
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    onResult(false, "远程开机发送失败: ${e.message ?: "网络异常"}")
                }
            }
        }, "LanDesk-WOL").apply { isDaemon = true; start() }
    }
}
