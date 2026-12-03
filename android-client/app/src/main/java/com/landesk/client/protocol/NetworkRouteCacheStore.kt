package com.landesk.client.protocol

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Winning connection tier remembered per (deviceId, networkFingerprint) so subsequent connections
 * on the EXACT SAME Wi-Fi / 5G network skip redundant probing and connect in ~30-400ms.
 * Any network switch (Wi-Fi <-> 5G, different router/IP/prefix, VPN toggle) immediately changes
 * the networkFingerprint and triggers a fresh full-waterfall negotiation.
 */
enum class CachedRouteTier {
    LAN_TCP,
    IPV6_TCP,
    P2P_IPV6,
    P2P_IPV4,
    CLOUD_RELAY
}

data class CachedRouteEntry(
    val deviceId: String,
    val networkFingerprint: String,
    val tier: CachedRouteTier,
    val directEndpoint: String = "",
    val peerP2pEndpoint: String = "",
    val fastestStunV4: String = "",
    val fastestStunV6: String = "",
    val localNatType: String = "unknown",
    val localPortDelta: Int = 0,
    val hostNatType: String = "unknown",
    val hostPortDelta: Int = 0,
    val savedAtMs: Long = System.currentTimeMillis()
) {
    fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean {
        val age = nowMs - savedAtMs
        if (age < 0L) return false
        val ttl = when (tier) {
            CachedRouteTier.CLOUD_RELAY -> RELAY_CACHE_TTL_MS
            else -> DIRECT_CACHE_TTL_MS
        }
        return age <= ttl
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("networkFingerprint", networkFingerprint)
        put("tier", tier.name)
        put("directEndpoint", directEndpoint)
        put("peerP2pEndpoint", peerP2pEndpoint)
        put("fastestStunV4", fastestStunV4)
        put("fastestStunV6", fastestStunV6)
        put("localNatType", localNatType)
        put("localPortDelta", localPortDelta)
        put("hostNatType", hostNatType)
        put("hostPortDelta", hostPortDelta)
        put("savedAtMs", savedAtMs)
    }

    companion object {
        const val DIRECT_CACHE_TTL_MS = 2L * 60L * 60L * 1000L  // 2 hours on unchanged network
        const val RELAY_CACHE_TTL_MS = 10L * 60L * 1000L        // 10 minutes on strict relay-only network

        fun fromJson(j: JSONObject): CachedRouteEntry? {
            val dev = j.optString("deviceId", "").trim()
            val fp = j.optString("networkFingerprint", "").trim()
            val tierName = j.optString("tier", "").trim()
            if (dev.isEmpty() || fp.isEmpty() || tierName.isEmpty()) return null
            val tier = try { CachedRouteTier.valueOf(tierName) } catch (_: Exception) { return null }
            return CachedRouteEntry(
                deviceId = dev,
                networkFingerprint = fp,
                tier = tier,
                directEndpoint = j.optString("directEndpoint", ""),
                peerP2pEndpoint = j.optString("peerP2pEndpoint", ""),
                fastestStunV4 = j.optString("fastestStunV4", ""),
                fastestStunV6 = j.optString("fastestStunV6", ""),
                localNatType = j.optString("localNatType", "unknown"),
                localPortDelta = j.optInt("localPortDelta", 0),
                hostNatType = j.optString("hostNatType", "unknown"),
                hostPortDelta = j.optInt("hostPortDelta", 0),
                savedAtMs = j.optLong("savedAtMs", 0L)
            )
        }
    }
}

/**
 * Pure-Kotlin testable route cache with optional Android SharedPreferences persistence.
 */
class NetworkRouteCacheStore(context: Context? = null) {
    private val prefs = context?.applicationContext?.getSharedPreferences("landesk_route_cache_v1", Context.MODE_PRIVATE)
    private val memory = ConcurrentHashMap<String, CachedRouteEntry>()

    private fun keyFor(deviceId: String): String = "route_${deviceId.trim().lowercase()}"

    fun lookup(deviceId: String, currentFingerprint: String, nowMs: Long = System.currentTimeMillis()): CachedRouteEntry? {
        val dev = deviceId.trim()
        val fp = currentFingerprint.trim()
        if (dev.isEmpty() || fp.isEmpty()) return null
        val key = keyFor(dev)
        val entry = memory[key] ?: loadFromPrefs(key)?.also { memory[key] = it } ?: return null
        if (entry.tier == CachedRouteTier.CLOUD_RELAY) {
            // Purge any legacy persisted CLOUD_RELAY entry so reconnects never get stuck on relay!
            invalidate(dev)
            return null
        }
        if (entry.networkFingerprint != fp) return null
        if (!entry.isFresh(nowMs)) return null
        return entry
    }

    fun record(entry: CachedRouteEntry) {
        if (entry.deviceId.isBlank() || entry.networkFingerprint.isBlank()) return
        if (entry.tier == CachedRouteTier.CLOUD_RELAY) {
            // Never cache fallback relay as a persistent fast-path
            return
        }
        val key = keyFor(entry.deviceId)
        memory[key] = entry
        try {
            prefs?.edit()?.putString(key, entry.toJson().toString())?.apply()
        } catch (_: Exception) {}
    }

    fun invalidate(deviceId: String) {
        val dev = deviceId.trim()
        if (dev.isEmpty()) return
        val key = keyFor(dev)
        memory.remove(key)
        try {
            prefs?.edit()?.remove(key)?.apply()
        } catch (_: Exception) {}
    }

    private fun loadFromPrefs(key: String): CachedRouteEntry? {
        val raw = prefs?.getString(key, null) ?: return null
        return try {
            CachedRouteEntry.fromJson(JSONObject(raw))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        /**
         * Builds a deterministic environment fingerprint so identical Wi-Fi / 5G sessions hit fast-path
         * while any router change, Wi-Fi <-> 5G switch, IPv6 prefix rotation, or VPN toggle invalidates cleanly.
         */
        fun buildNetworkFingerprint(
            transport: String,
            networkHandle: Long,
            interfaceName: String?,
            lanIpv4: String?,
            globalIpv6s: List<String>,
            vpnActive: Boolean
        ): String {
            val v6Prefix = globalIpv6s.firstOrNull()?.let { ipv6Prefix64(it) } ?: ""
            val iface = interfaceName?.trim()?.lowercase() ?: ""
            val v4 = lanIpv4?.trim() ?: ""
            return "${transport.uppercase()}|h=$networkHandle|if=$iface|v4=$v4|v6=$v6Prefix|vpn=${if (vpnActive) 1 else 0}"
        }

        fun ipv6Prefix64(ipv6: String): String {
            val clean = ipv6.substringBefore('%').trim().lowercase()
            if (clean.isEmpty()) return ""
            return try {
                val addr = java.net.InetAddress.getByName(clean)
                val b = addr.address
                if (b.size != 16) return clean
                String.format(
                    "%02x%02x:%02x%02x:%02x%02x:%02x%02x",
                    b[0].toInt() and 0xFF, b[1].toInt() and 0xFF,
                    b[2].toInt() and 0xFF, b[3].toInt() and 0xFF,
                    b[4].toInt() and 0xFF, b[5].toInt() and 0xFF,
                    b[6].toInt() and 0xFF, b[7].toInt() and 0xFF
                )
            } catch (_: Exception) {
                clean.split(':').take(4).joinToString(":")
            }
        }
    }
}
