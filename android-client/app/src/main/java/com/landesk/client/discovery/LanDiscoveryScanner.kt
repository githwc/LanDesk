package com.landesk.client.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.landesk.client.protocol.PacketCodec
import com.landesk.client.protocol.PacketType
import com.landesk.client.protocol.ProtocolConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DiscoveredHost(
    val deviceId: String,
    val hostName: String,
    val ip: String,
    val port: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val monitorCount: Int,
    val requiresPin: Boolean,
    val lastSeenMs: Long,
    val discoveryMethod: String = "LAN",
    val macAddress: String = ""
)

/**
 * Triple-channel LAN auto-discovery designed to work even behind Clash/VPN TUN adapters
 * and Wi-Fi routers that filter UDP broadcasts:
 *   1) UDP Broadcast (255.255.255.255 + wlan0 subnet directed broadcast)
 *   2) UDP Multicast (239.255.211.19:21119)
 *   3) Automatic fast parallel /24 TCP 21118 DiscoveryQuery sweep directly on the physical Wi-Fi Network!
 */
class LanDiscoveryScanner(
    private val context: Context,
    private val onHostsUpdated: (List<DiscoveredHost>) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val sweepInProgress = AtomicBoolean(false)
    private val hostsMap = ConcurrentHashMap<String, DiscoveredHost>()

    private var udpSocket: DatagramSocket? = null
    private var mcastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listenThread: Thread? = null
    private var mcastThread: Thread? = null
    private var probeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("LanDeskDiscoveryLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        // Channel 1: UDP Broadcast listener on 21119
        listenThread = Thread({
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(ProtocolConstants.DEFAULT_DISCOVERY_PORT))
                }
                udpSocket = sock
                receiveLoop(sock, "UDP广播")
            } catch (_: Exception) {
                try {
                    val sock = DatagramSocket().apply {
                        broadcast = true
                        soTimeout = 1000
                    }
                    udpSocket = sock
                    receiveLoop(sock, "UDP广播")
                } catch (_: Exception) {}
            }
        }, "LanDiscovery-UDP").apply { isDaemon = true; start() }

        // Channel 2: Multicast group 239.255.211.19:21119 listener
        mcastThread = Thread({
            try {
                val ms = MulticastSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1200
                    bind(InetSocketAddress(ProtocolConstants.DEFAULT_DISCOVERY_PORT))
                }
                val group = InetAddress.getByName(ProtocolConstants.DISCOVERY_MULTICAST_GROUP)
                val wifiNic = getPhysicalWifiInterface()
                if (wifiNic != null) {
                    try {
                        ms.joinGroup(InetSocketAddress(group, ProtocolConstants.DEFAULT_DISCOVERY_PORT), wifiNic)
                    } catch (_: Exception) {
                        @Suppress("DEPRECATION")
                        ms.joinGroup(group)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    ms.joinGroup(group)
                }
                mcastSocket = ms
                receiveLoop(ms, "组播发现")
            } catch (_: Exception) {}
        }, "LanDiscovery-Multicast").apply { isDaemon = true; start() }

        // Periodic UDP + Multicast probe sender
        probeThread = Thread({
            while (running.get()) {
                sendProbeOnce()
                try {
                    Thread.sleep(1600)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "LanDiscovery-Probe").apply { isDaemon = true; start() }

        // Channel 3: Immediately run automatic fast /24 TCP DiscoveryQuery sweep on Wi-Fi!
        // Guarantees discovery in ~1s even if Clash TUN or Xiaomi Router drops 100% of UDP broadcasts.
        sweepLanSubnet(silent = true) {}
    }

    private fun receiveLoop(sock: DatagramSocket, method: String) {
        val buf = ByteArray(4096)
        while (running.get()) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val str = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                if (str.contains(ProtocolConstants.DISCOVERY_HOST_MAGIC)) {
                    parseHostPacket(str, pkt.address.hostAddress, method)
                }
            } catch (_: java.net.SocketTimeoutException) {
                pruneStaleHosts()
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    fun triggerImmediateProbe() {
        Thread { sendProbeOnce() }.start()
        sweepLanSubnet(silent = true) {}
    }

    private fun sendProbeOnce() {
        val sock = udpSocket ?: return
        val probe = JSONObject().apply {
            put("magic", ProtocolConstants.DISCOVERY_PROBE_MAGIC)
            put("clientName", Build.MODEL ?: "Android")
            put("nonce", System.currentTimeMillis().toString())
        }.toString().toByteArray(Charsets.UTF_8)

        val targets = mutableSetOf<InetAddress>()
        try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        try { targets.add(InetAddress.getByName(ProtocolConstants.DISCOVERY_MULTICAST_GROUP)) } catch (_: Exception) {}
        targets.addAll(getSubnetBroadcastAddresses(context))

        for (addr in targets) {
            try {
                val pkt = DatagramPacket(probe, probe.size, addr, ProtocolConstants.DEFAULT_DISCOVERY_PORT)
                sock.send(pkt)
            } catch (_: Exception) {}
        }
    }

    private fun parseHostPacket(jsonStr: String, senderIp: String?, method: String) {
        try {
            val j = JSONObject(jsonStr)
            if (j.optString("magic") != ProtocolConstants.DISCOVERY_HOST_MAGIC) return
            val deviceId = j.optString("deviceId", senderIp ?: return)
            val hostName = j.optString("hostName", "Windows PC")
            val port = j.optInt("port", ProtocolConstants.DEFAULT_TCP_PORT)
            val ipsArr = j.optJSONArray("ips")
            val bestIp = if (!senderIp.isNullOrBlank() && senderIp != "0.0.0.0") {
                senderIp
            } else if (ipsArr != null && ipsArr.length() > 0) {
                ipsArr.optString(0)
            } else {
                return
            }

            val host = DiscoveredHost(
                deviceId = deviceId,
                hostName = hostName,
                ip = bestIp,
                port = port,
                screenWidth = j.optInt("screenWidth", 1920),
                screenHeight = j.optInt("screenHeight", 1080),
                monitorCount = j.optInt("monitorCount", 1),
                requiresPin = j.optBoolean("requiresPin", true),
                lastSeenMs = System.currentTimeMillis(),
                discoveryMethod = method,
                macAddress = j.optString("macAddress", "")
            )
            // Deduplicate by IP as well in case deviceId differed
            val existingByIp = hostsMap.entries.firstOrNull { it.value.ip == bestIp && it.key != deviceId }
            if (existingByIp != null) hostsMap.remove(existingByIp.key)

            hostsMap[deviceId] = host
            notifyUpdated()
        } catch (_: Exception) {}
    }

    private fun pruneStaleHosts() {
        val now = System.currentTimeMillis()
        var removed = false
        for ((k, v) in hostsMap) {
            // Keep TCP-discovered hosts longer (45s) since TCP sweep isn't every 1.5s
            val ttl = if (v.discoveryMethod.contains("TCP")) 45_000L else 15_000L
            if (now - v.lastSeenMs > ttl) {
                hostsMap.remove(k)
                removed = true
            }
        }
        if (removed) notifyUpdated()
    }

    private fun notifyUpdated() {
        val list = hostsMap.values.sortedBy { it.hostName.lowercase() }
        mainHandler.post { onHostsUpdated(list) }
    }

    /**
     * Lightning-fast parallel /24 LAN TCP 21118 DiscoveryQuery sweep bound to the real Wi-Fi Network.
     * Bypasses BOTH router UDP broadcast drops AND phone/PC VPN TUN adapters!
     */
    fun sweepLanSubnet(silent: Boolean = false, onComplete: (Int) -> Unit) {
        if (!sweepInProgress.compareAndSet(false, true)) {
            if (!silent) mainHandler.post { onComplete(0) }
            return
        }

        val wifiInfo = getWifiNetworkAndIp(context)
        val localIp = wifiInfo.second
        val wifiNet = wifiInfo.first

        if (localIp == null) {
            sweepInProgress.set(false)
            mainHandler.post { onComplete(0) }
            return
        }

        val prefix = localIp.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(64)
        val foundCount = AtomicInteger(0)

        Thread({
            try {
                val tasks = (1..254).map { lastOctet ->
                    pool.submit {
                        if (!running.get()) return@submit
                        val candidate = "$prefix.$lastOctet"
                        if (candidate == localIp) return@submit
                        if (probeHostOverTcp(candidate, ProtocolConstants.DEFAULT_TCP_PORT, wifiNet)) {
                            foundCount.incrementAndGet()
                        }
                    }
                }
                for (t in tasks) {
                    try { t.get() } catch (_: Exception) {}
                }
            } finally {
                pool.shutdownNow()
                sweepInProgress.set(false)
                mainHandler.post { onComplete(foundCount.get()) }
            }
        }, "LanDiscovery-TcpSweep").apply { isDaemon = true; start() }
    }

    private fun probeHostOverTcp(ip: String, port: Int, wifiNetwork: Network?): Boolean {
        val sock = try {
            wifiNetwork?.socketFactory?.createSocket() ?: Socket()
        } catch (_: Exception) {
            Socket()
        }
        return try {
            sock.use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(ip, port), 350)
                s.soTimeout = 1000
                // Send non-intrusive 12-byte DiscoveryQuery packet
                PacketCodec.writePacket(s.getOutputStream(), PacketType.DISCOVERY_QUERY)
                val dis = DataInputStream(BufferedInputStream(s.getInputStream()))
                val reply = PacketCodec.readPacket(dis)
                if (reply != null && reply.type == PacketType.DISCOVERY_QUERY && reply.payload.isNotEmpty()) {
                    val json = String(reply.payload, Charsets.UTF_8)
                    parseHostPacket(json, ip, "TCP网段快扫")
                    true
                } else {
                    // Older host version listening on 21118
                    val key = "tcp-$ip"
                    if (hostsMap.values.none { it.ip == ip }) {
                        hostsMap[key] = DiscoveredHost(
                            deviceId = key,
                            hostName = "局域网电脑 ($ip)",
                            ip = ip,
                            port = port,
                            screenWidth = 1920,
                            screenHeight = 1080,
                            monitorCount = 1,
                            requiresPin = true,
                            lastSeenMs = System.currentTimeMillis(),
                            discoveryMethod = "TCP直连发现"
                        )
                        notifyUpdated()
                    }
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        running.set(false)
        try { udpSocket?.close() } catch (_: Exception) {}
        try { mcastSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        mcastSocket = null
        listenThread?.interrupt()
        mcastThread?.interrupt()
        probeThread?.interrupt()
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        multicastLock = null
    }

    companion object {
        private val EXCLUDED_IFACE_PREFIXES = listOf("tun", "ppp", "rmnet", "ccmni", "v4-", "wg", "clash", "lo", "dummy")

        data class PhysicalInternetInfo(
            val network: Network?,
            val isWifi: Boolean,
            val lanIpv4: String?,
            val globalIpv6s: List<String>,
            val vpnActive: Boolean,
            val networkFingerprint: String = ""
        )

        /**
         * Resolves the real underlying PHYSICAL Internet network (Wi-Fi/Ethernet preferred, else 5G/4G Cellular),
         * explicitly excluding VPN/Clash TUN (`TRANSPORT_VPN`) and dormant VoLTE/IMS/MMS PDNs (`NET_CAPABILITY_IMS`).
         * Binding direct IPv6 TCP & P2P UDP sockets to this Network punches straight out the physical NIC
         * even when Clash / FlClash / v2rayNG VPN is running on Android with `ipv6: false`!
         */
        fun getPhysicalInternetInfo(context: Context): PhysicalInternetInfo {
            var vpnActive = false
            var wifiNet: Network? = null
            var wifiValidated = false
            var wifiIpv4: String? = null
            var wifiIpv6s: List<String> = emptyList()
            var wifiIface: String? = null
            var cellNet: Network? = null
            var cellValidated = false
            var cellIpv6s: List<String> = emptyList()
            var cellIface: String? = null

            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val activeNet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) cm.activeNetwork else null
                    @Suppress("DEPRECATION")
                    val networks = cm.allNetworks
                    for (net in networks) {
                        val caps = cm.getNetworkCapabilities(net) ?: continue
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            vpnActive = true
                            continue
                        }
                        // Note: Carrier 5G/4G main Internet APNs (ctnet/cmnet) often share SUPL/MMS/FOTA capabilities
                        // alongside NET_CAPABILITY_INTERNET; only require INTERNET + NOT_RESTRICTED (excludes IMS-only PDNs!).
                        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                        ) {
                            continue
                        }

                        val lp = cm.getLinkProperties(net) ?: continue
                        val g6s = mutableListOf<String>()
                        var lanV4: String? = null
                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                val ip = addr.hostAddress ?: continue
                                if (isLanPrivateIpv4(ip) && lanV4 == null) lanV4 = ip
                            } else if (addr is java.net.Inet6Address &&
                                !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                                !addr.isSiteLocalAddress && !addr.isMulticastAddress
                            ) {
                                val b = addr.address
                                if (b.size == 16 && (b[0].toInt() and 0xE0) == 0x20) {
                                    val clean = (addr.hostAddress ?: continue).substringBefore('%')
                                    if (clean !in g6s) g6s.add(clean)
                                }
                            }
                        }

                        val isValidated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        } else true
                        val isActive = (activeNet != null && net == activeNet)
                        val isWifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

                        if (isWifiOrEth) {
                            val better = wifiNet == null ||
                                isActive ||
                                (isValidated && !wifiValidated) ||
                                (isValidated == wifiValidated && wifiIpv6s.isEmpty() && g6s.isNotEmpty())
                            if (better) {
                                wifiNet = net
                                wifiValidated = isValidated
                                wifiIpv4 = lanV4 ?: wifiIpv4
                                wifiIpv6s = g6s
                                wifiIface = lp.interfaceName
                            }
                        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            val better = cellNet == null ||
                                isActive ||
                                (isValidated && !cellValidated) ||
                                (isValidated == cellValidated && cellIpv6s.isEmpty() && g6s.isNotEmpty())
                            if (better) {
                                cellNet = net
                                cellValidated = isValidated
                                cellIpv6s = g6s
                                cellIface = lp.interfaceName
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            fun safeNetHandle(n: Network?): Long = try {
                if (n != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) n.networkHandle else 0L
            } catch (_: Exception) { 0L }

            if (wifiNet != null) {
                val resolvedV4 = wifiIpv4 ?: getLocalWifiIpv4Fallback()
                val fp = com.landesk.client.protocol.NetworkRouteCacheStore.buildNetworkFingerprint(
                    transport = "WIFI",
                    networkHandle = safeNetHandle(wifiNet),
                    interfaceName = wifiIface,
                    lanIpv4 = resolvedV4,
                    globalIpv6s = wifiIpv6s,
                    vpnActive = vpnActive
                )
                return PhysicalInternetInfo(
                    network = wifiNet,
                    isWifi = true,
                    lanIpv4 = resolvedV4,
                    globalIpv6s = wifiIpv6s,
                    vpnActive = vpnActive,
                    networkFingerprint = fp
                )
            }
            if (cellNet != null) {
                val fp = com.landesk.client.protocol.NetworkRouteCacheStore.buildNetworkFingerprint(
                    transport = "CELL",
                    networkHandle = safeNetHandle(cellNet),
                    interfaceName = cellIface,
                    lanIpv4 = null,
                    globalIpv6s = cellIpv6s,
                    vpnActive = vpnActive
                )
                return PhysicalInternetInfo(
                    network = cellNet,
                    isWifi = false,
                    lanIpv4 = null,
                    globalIpv6s = cellIpv6s,
                    vpnActive = vpnActive,
                    networkFingerprint = fp
                )
            }
            val fallbackWifiIp = getLocalWifiIpv4Fallback()
            val fallbackV6s = com.landesk.client.protocol.StunClient.getLocalGlobalIpv6Addresses()
            val fp = com.landesk.client.protocol.NetworkRouteCacheStore.buildNetworkFingerprint(
                transport = if (fallbackWifiIp != null) "WIFI" else "OTHER",
                networkHandle = 0L,
                interfaceName = null,
                lanIpv4 = fallbackWifiIp,
                globalIpv6s = fallbackV6s,
                vpnActive = vpnActive
            )
            return PhysicalInternetInfo(
                network = null,
                isWifi = fallbackWifiIp != null,
                lanIpv4 = fallbackWifiIp,
                globalIpv6s = fallbackV6s,
                vpnActive = vpnActive,
                networkFingerprint = fp
            )
        }

        fun getWifiNetworkAndIp(context: Context): Pair<Network?, String?> {
            // 1. First ask Android ConnectivityManager specifically for the physical TRANSPORT_WIFI network!
            //    This returns the true 192.168.x.x Wi-Fi IP even when a VPN/Clash app is active on the phone!
            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    @Suppress("DEPRECATION")
                    val networks = cm.allNetworks
                    for (net in networks) {
                        val caps = cm.getNetworkCapabilities(net) ?: continue
                        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue

                        val lp = cm.getLinkProperties(net) ?: continue
                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                val ip = addr.hostAddress ?: continue
                                if (isLanPrivateIpv4(ip)) {
                                    return net to ip
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // 2. Fallback: scan NetworkInterfaces prioritizing wlan0 / eth0 and skipping VPN/cellular
            return null to getLocalWifiIpv4Fallback()
        }

        fun getLocalWifiIpv4(context: Context): String? = getWifiNetworkAndIp(context).second

        private fun getPhysicalWifiInterface(): NetworkInterface? {
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var fallback: NetworkInterface? = null
                while (ifaces.hasMoreElements()) {
                    val ni = ifaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name.lowercase()
                    if (EXCLUDED_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                    val hasPrivateV4 = ni.interfaceAddresses.any {
                        it.address is Inet4Address && isLanPrivateIpv4(it.address.hostAddress ?: "")
                    }
                    if (!hasPrivateV4) continue
                    if (name.startsWith("wlan") || name.startsWith("eth")) return ni
                    if (fallback == null) fallback = ni
                }
                return fallback
            } catch (_: Exception) {
                return null
            }
        }

        private fun getLocalWifiIpv4Fallback(): String? {
            try {
                val ni = getPhysicalWifiInterface() ?: return null
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isLanPrivateIpv4(ip)) return ip
                    }
                }
            } catch (_: Exception) {}
            return null
        }

        fun getSubnetBroadcastAddresses(context: Context): List<InetAddress> {
            val result = mutableListOf<InetAddress>()
            val localIp = getLocalWifiIpv4(context)
            if (localIp != null) {
                try {
                    result.add(InetAddress.getByName("${localIp.substringBeforeLast('.')}.255"))
                } catch (_: Exception) {}
            }
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
                while (interfaces.hasMoreElements()) {
                    val ni = interfaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name.lowercase()
                    if (EXCLUDED_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                    for (ia in ni.interfaceAddresses) {
                        if (ia.address is Inet4Address && ia.broadcast != null && isLanPrivateIpv4(ia.address.hostAddress ?: "")) {
                            result.add(ia.broadcast)
                        }
                    }
                }
            } catch (_: Exception) {}
            return result
        }

        private fun isLanPrivateIpv4(ip: String): Boolean {
            if (ip.startsWith("198.18.") || ip.startsWith("198.19.") || ip.startsWith("169.254.") || ip.startsWith("127.")) return false
            return ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")
        }
    }
}

data class SavedHost(
    val deviceId: String,
    val hostName: String,
    val ip: String,
    val port: Int,
    val savedPin: String,
    val isBound: Boolean = false,
    val isFavorite: Boolean = false,
    val lastConnectedMs: Long = 0L,
    val connectionType: String = "lan", // "lan" or "public"
    val macAddress: String = ""
)

data class PublicRelayPrefs(
    val serverHost: String = ProtocolConstants.BUILTIN_RELAY_HOST,
    val serverPort: Int = ProtocolConstants.BUILTIN_RELAY_PORT,
    val accessToken: String = ProtocolConstants.BUILTIN_RELAY_TOKEN
)

class SavedHostStore(context: Context) {
    private val prefs = context.getSharedPreferences("landesk_saved_hosts", Context.MODE_PRIVATE)

    fun loadAll(): List<SavedHost> {
        val raw = prefs.getString("hosts_json", "[]") ?: "[]"
        val list = mutableListOf<SavedHost>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    SavedHost(
                        deviceId = o.optString("deviceId", ""),
                        hostName = o.optString("hostName", "Windows PC"),
                        ip = o.optString("ip", ""),
                        port = o.optInt("port", ProtocolConstants.DEFAULT_TCP_PORT),
                        savedPin = o.optString("savedPin", ""),
                        isBound = o.optBoolean("isBound", false),
                        isFavorite = o.optBoolean("isFavorite", false),
                        lastConnectedMs = o.optLong("lastConnectedMs", 0L),
                        connectionType = o.optString("connectionType", "lan"),
                        macAddress = o.optString("macAddress", "")
                    )
                )
            }
        } catch (_: Exception) {}
        return list.sortedWith(compareByDescending<SavedHost> { it.isFavorite }.thenByDescending { it.isBound }.thenByDescending { it.lastConnectedMs })
    }

    private fun persist(list: List<SavedHost>) {
        val arr = JSONArray()
        for (h in list.take(25)) {
            arr.put(JSONObject().apply {
                put("deviceId", h.deviceId)
                put("hostName", h.hostName)
                put("ip", h.ip)
                put("port", h.port)
                put("savedPin", h.savedPin)
                put("isBound", h.isBound)
                put("isFavorite", h.isFavorite)
                put("lastConnectedMs", h.lastConnectedMs)
                put("connectionType", h.connectionType)
                if (h.macAddress.isNotBlank()) put("macAddress", h.macAddress)
            })
        }
        prefs.edit().putString("hosts_json", arr.toString()).apply()
    }

    fun saveOrUpdate(host: SavedHost) {
        val all = loadAll().toMutableList()
        val existing = all.firstOrNull {
            (host.deviceId.isNotEmpty() && it.deviceId == host.deviceId) || it.ip == host.ip
        }
        all.removeAll { (host.deviceId.isNotEmpty() && it.deviceId == host.deviceId) || it.ip == host.ip }
        val merged = host.copy(
            isBound = host.isBound || (existing?.isBound == true),
            isFavorite = host.isFavorite || (existing?.isFavorite == true),
            savedPin = host.savedPin.ifBlank { existing?.savedPin ?: "" },
            macAddress = host.macAddress.ifBlank { existing?.macAddress ?: "" },
            lastConnectedMs = if (host.lastConnectedMs > 0L) host.lastConnectedMs else System.currentTimeMillis()
        )
        all.add(0, merged)
        persist(all)
    }

    fun updateMacAddress(deviceId: String, hostName: String, ip: String, port: Int, mac: String) {
        val norm = WakeOnLanSender.normalizeMac(mac) ?: return
        val all = loadAll().toMutableList()
        val idx = all.indexOfFirst { (deviceId.isNotEmpty() && it.deviceId == deviceId) || it.ip == ip }
        if (idx >= 0) {
            all[idx] = all[idx].copy(macAddress = norm)
        } else {
            all.add(0, SavedHost(deviceId, hostName, ip, port, "", macAddress = norm, lastConnectedMs = System.currentTimeMillis()))
        }
        persist(all)
    }

    fun toggleBind(deviceId: String, hostName: String, ip: String, port: Int, pin: String = ""): Boolean {
        val all = loadAll().toMutableList()
        val idx = all.indexOfFirst { (deviceId.isNotEmpty() && it.deviceId == deviceId) || it.ip == ip }
        val newBound: Boolean
        if (idx >= 0) {
            val cur = all[idx]
            newBound = !cur.isBound
            all[idx] = cur.copy(isBound = newBound, hostName = hostName.ifBlank { cur.hostName }, ip = ip.ifBlank { cur.ip }, port = port)
        } else {
            newBound = true
            all.add(0, SavedHost(deviceId, hostName, ip, port, pin, isBound = true, isFavorite = false, lastConnectedMs = System.currentTimeMillis()))
        }
        persist(all)
        return newBound
    }

    fun toggleFavorite(deviceId: String, hostName: String, ip: String, port: Int): Boolean {
        val all = loadAll().toMutableList()
        val idx = all.indexOfFirst { (deviceId.isNotEmpty() && it.deviceId == deviceId) || it.ip == ip }
        val newFav: Boolean
        if (idx >= 0) {
            val cur = all[idx]
            newFav = !cur.isFavorite
            all[idx] = cur.copy(isFavorite = newFav, hostName = hostName.ifBlank { cur.hostName }, ip = ip.ifBlank { cur.ip }, port = port)
        } else {
            newFav = true
            all.add(0, SavedHost(deviceId, hostName, ip, port, "", isBound = false, isFavorite = true, lastConnectedMs = System.currentTimeMillis()))
        }
        persist(all)
        return newFav
    }

    fun findSavedPin(deviceId: String, ip: String): String? {
        return loadAll().firstOrNull {
            (deviceId.isNotEmpty() && it.deviceId == deviceId) || it.ip == ip
        }?.savedPin?.ifBlank { null }
    }

    fun removeByIp(ip: String) {
        persist(loadAll().filterNot { it.ip == ip })
    }

    fun saveRelayPrefs(r: PublicRelayPrefs) {
        prefs.edit()
            .putString("relay_host", r.serverHost)
            .putInt("relay_port", r.serverPort)
            .putString("relay_token", r.accessToken)
            .apply()
    }

    fun loadRelayPrefs(): PublicRelayPrefs {
        val host = (prefs.getString("relay_host", "") ?: "").ifBlank { ProtocolConstants.BUILTIN_RELAY_HOST }
        val rawPort = prefs.getInt("relay_port", ProtocolConstants.BUILTIN_RELAY_PORT)
        val port = if (rawPort <= 0 || rawPort == 21120) ProtocolConstants.BUILTIN_RELAY_PORT else rawPort
        val token = (prefs.getString("relay_token", "") ?: "").ifBlank { ProtocolConstants.BUILTIN_RELAY_TOKEN }
        return PublicRelayPrefs(
            serverHost = host,
            serverPort = port,
            accessToken = token
        )
    }
}
