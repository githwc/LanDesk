package com.landesk.client.discovery

import android.content.Context
import org.json.JSONObject

/**
 * Per-PC persistent profile storing quality, resolution, FPS, codec, touch mode,
 * trackpad sensitivity/acceleration, virtual cursor style/size, pointer lock,
 * clipboard preference, and gamepad deadzone/button remapping per host.
 *
 * Indexed across 3 resilient keys (canonical deviceId, lowercase hostName, and IP)
 * and persisted synchronously via commit() so exiting immediately never loses settings.
 */
data class HostProfile(
    val maxWidth: Int = 1920,
    val fps: Int = 60,
    val bitrateKbps: Int = 20000,
    val codec: String = "auto",           // "auto" | "hevc" | "h264" | "jpeg"
    val activeDisplayId: Int = 0,
    val audioEnabled: Boolean = true,
    val useCustomBitrateTab: Boolean = true,
    val scaleModeName: String = "FIT_SCREEN",
    val colorMode: String = "420",        // "420" or "444"
    val hdrEnabled: Boolean = false,
    val clipboardSyncEnabled: Boolean = true,
    val inputModeName: String = "TRACKPAD",
    val trackpadSensitivity: Float = 0.65f,      // 0.10f .. 2.00f (dp-calibrated calm default!)
    val trackpadAcceleration: Boolean = true,    // Density-independent precision S-curve acceleration
    val naturalScroll: Boolean = false,          // false = 2-finger down scrolls PC wheel down; true = macOS natural
    val virtualCursorStyle: String = "FOLLOW_PC",// "FOLLOW_PC" | "WINDOWS" | "MAC" | "DOT"
    val virtualCursorSize: Float = 1.0f,         // 0.6f .. 2.2f
    val showMouseButtons: Boolean = false,
    val showLeftHud: Boolean = true,
    val autoHideRail: Boolean = false,
    val autoHideRailExplicitlySet: Boolean = false,
    val autoHideRailOnZoom: Boolean = true,
    val railAutoHideSeconds: Int = 3,            // 2 | 3 | 5 | 8 | 15 seconds
    val hidePcCursorInVirtualMouse: Boolean = true,
    val liftScreenForKeyboard: Boolean = true,
    val keyboardHapticEnabled: Boolean = true,   // Default ON: tactile key-press vibration feedback!
    val pointerLockEnabled: Boolean = false,
    val leftDeadzone: Float = 0.12f,
    val rightDeadzone: Float = 0.12f,
    val rightStickMouseLook: Boolean = false,
    val swapAB: Boolean = false,
    val swapXY: Boolean = false,
    val buttonRemap: Map<Int, Int> = emptyMap(),
    val privacyScreenEnabled: Boolean = false,
    val muteHostAudio: Boolean = false,
    val matchClientResolution: Boolean = false,
    val virtualGamepadEnabled: Boolean = false,
    val virtualGamepadAlpha: Float = 0.65f,
    // v6.0.0: Quality vs FPS Priority + Adjustable Target FPS Floor
    val streamPriority: String = "quality",         // "quality" | "fps"
    val fpsPriorityFloor: Int = 60,                 // 24..144 target FPS floor when streamPriority == "fps"
    // v6.0.0: Smart Fullscreen/Borderless 3D Game Mouse Auto-Adaptation
    val gameMouseMode: String = "AUTO",             // "AUTO" | "RELATIVE" | "CURSOR"
    val gameMouseSensitivity: Float = 1.0f,         // 0.30f .. 3.00f
    // v6.0.0: Custom On-Screen Touch Key Mapping
    val touchKeymapEnabled: Boolean = false,
    val touchKeymapProfileId: String = "fps_default",
    val touchKeymapAlpha: Float = 0.72f,
    // v6.0.0: Boot / Lock Screen Auto-Unlock Password (saved locally per PC)
    val autoUnlockEnabled: Boolean = false,
    val autoUnlockPassword: String = ""
)

class PerHostProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("landesk_host_profiles_v3", Context.MODE_PRIVATE)

    private fun normalizeId(deviceId: String): String {
        val clean = deviceId.trim()
        if (clean.isEmpty() || clean.startsWith("tcp-", ignoreCase = true)) return ""
        return clean.replace("-", "").replace(" ", "").uppercase()
    }

    private fun normalizeName(hostName: String): String {
        val clean = hostName.trim().lowercase()
        if (clean.isEmpty() || clean == "windows pc" || clean.startsWith("pc (") || clean.startsWith("临时协助")) return ""
        return clean
    }

    fun hasSavedProfile(deviceId: String, ip: String, hostName: String = ""): Boolean {
        return findRawJson(deviceId, ip, hostName) != null
    }

    private fun findRawJson(deviceId: String, ip: String, hostName: String): String? {
        val normId = normalizeId(deviceId)
        val rawId = deviceId.trim()
        val normName = normalizeName(hostName)
        val cleanIp = ip.trim()

        if (normId.isNotEmpty()) {
            prefs.getString("nid_$normId", null)?.let { return it }
            prefs.getString("id_$rawId", null)?.let { return it }
        }
        if (normName.isNotEmpty()) {
            prefs.getString("name_$normName", null)?.let { return it }
        }
        if (cleanIp.isNotEmpty()) {
            prefs.getString("ip_$cleanIp", null)?.let { return it }
        }
        return null
    }

    fun load(deviceId: String, ip: String, hostName: String = ""): HostProfile {
        val raw = findRawJson(deviceId, ip, hostName) ?: return HostProfile()
        return try {
            val j = JSONObject(raw)
            val remap = mutableMapOf<Int, Int>()
            j.optJSONObject("buttonRemap")?.let { rm ->
                val it = rm.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val ki = k.toIntOrNull()
                    if (ki != null) remap[ki] = rm.optInt(k, ki)
                }
            }
            HostProfile(
                maxWidth = j.optInt("maxWidth", 1920).coerceIn(480, 3840),
                fps = j.optInt("fps", 60).coerceIn(30, 144),
                bitrateKbps = j.optInt("bitrateKbps", 20000).coerceIn(1000, 500_000),
                codec = j.optString("codec", "auto"),
                activeDisplayId = j.optInt("activeDisplayId", 0).coerceAtLeast(0),
                audioEnabled = j.optBoolean("audioEnabled", true),
                useCustomBitrateTab = j.optBoolean("useCustomBitrateTab", true),
                scaleModeName = j.optString("scaleModeName", "FIT_SCREEN"),
                colorMode = j.optString("colorMode", "420"),
                hdrEnabled = j.optBoolean("hdrEnabled", false),
                clipboardSyncEnabled = j.optBoolean("clipboardSyncEnabled", true),
                inputModeName = j.optString("inputModeName", "TRACKPAD"),
                trackpadSensitivity = j.optDouble("trackpadSensitivity", 0.65).toFloat().coerceIn(0.10f, 2.00f),
                trackpadAcceleration = j.optBoolean("trackpadAcceleration", true),
                naturalScroll = j.optBoolean("naturalScroll", false),
                virtualCursorStyle = j.optString("virtualCursorStyle", "FOLLOW_PC"),
                virtualCursorSize = j.optDouble("virtualCursorSize", 1.0).toFloat().coerceIn(0.6f, 2.2f),
                showMouseButtons = j.optBoolean("showMouseButtons", false),
                showLeftHud = j.optBoolean("showLeftHud", true),
                autoHideRail = j.optBoolean("autoHideRail", false),
                autoHideRailExplicitlySet = j.optBoolean("autoHideRailExplicitlySet", false),
                autoHideRailOnZoom = j.optBoolean("autoHideRailOnZoom", true),
                railAutoHideSeconds = j.optInt("railAutoHideSeconds", 3).coerceIn(2, 15),
                hidePcCursorInVirtualMouse = j.optBoolean("hidePcCursorInVirtualMouse", true),
                liftScreenForKeyboard = j.optBoolean("liftScreenForKeyboard", true),
                keyboardHapticEnabled = j.optBoolean("keyboardHapticEnabled", true),
                pointerLockEnabled = j.optBoolean("pointerLockEnabled", false),
                leftDeadzone = j.optDouble("leftDeadzone", 0.12).toFloat().coerceIn(0f, 0.35f),
                rightDeadzone = j.optDouble("rightDeadzone", 0.12).toFloat().coerceIn(0f, 0.35f),
                rightStickMouseLook = j.optBoolean("rightStickMouseLook", false),
                swapAB = j.optBoolean("swapAB", false),
                swapXY = j.optBoolean("swapXY", false),
                buttonRemap = remap,
                privacyScreenEnabled = j.optBoolean("privacyScreenEnabled", false),
                muteHostAudio = j.optBoolean("muteHostAudio", false),
                matchClientResolution = j.optBoolean("matchClientResolution", false),
                virtualGamepadEnabled = j.optBoolean("virtualGamepadEnabled", false),
                virtualGamepadAlpha = j.optDouble("virtualGamepadAlpha", 0.65).toFloat().coerceIn(0.25f, 0.95f),
                streamPriority = if (j.optString("streamPriority", "quality").equals("fps", ignoreCase = true)) "fps" else "quality",
                fpsPriorityFloor = j.optInt("fpsPriorityFloor", 60).coerceIn(24, 144),
                gameMouseMode = j.optString("gameMouseMode", "AUTO").uppercase().let {
                    if (it in setOf("AUTO", "RELATIVE", "CURSOR")) it else "AUTO"
                },
                gameMouseSensitivity = j.optDouble("gameMouseSensitivity", 1.0).toFloat().coerceIn(0.30f, 3.00f),
                touchKeymapEnabled = j.optBoolean("touchKeymapEnabled", false),
                touchKeymapProfileId = j.optString("touchKeymapProfileId", "fps_default").ifBlank { "fps_default" },
                touchKeymapAlpha = j.optDouble("touchKeymapAlpha", 0.72).toFloat().coerceIn(0.25f, 0.95f),
                autoUnlockEnabled = j.optBoolean("autoUnlockEnabled", false),
                autoUnlockPassword = j.optString("autoUnlockPassword", "")
            )
        } catch (_: Exception) {
            HostProfile()
        }
    }

    fun save(deviceId: String, ip: String, profile: HostProfile, hostName: String = "") {
        val rm = JSONObject()
        for ((k, v) in profile.buttonRemap) {
            if (k != v) rm.put(k.toString(), v)
        }
        val j = JSONObject().apply {
            put("maxWidth", profile.maxWidth)
            put("fps", profile.fps)
            put("bitrateKbps", profile.bitrateKbps)
            put("codec", profile.codec)
            put("activeDisplayId", profile.activeDisplayId)
            put("audioEnabled", profile.audioEnabled)
            put("useCustomBitrateTab", profile.useCustomBitrateTab)
            put("scaleModeName", profile.scaleModeName)
            put("colorMode", profile.colorMode)
            put("hdrEnabled", profile.hdrEnabled)
            put("clipboardSyncEnabled", profile.clipboardSyncEnabled)
            put("inputModeName", profile.inputModeName)
            put("trackpadSensitivity", profile.trackpadSensitivity.toDouble())
            put("trackpadAcceleration", profile.trackpadAcceleration)
            put("naturalScroll", profile.naturalScroll)
            put("virtualCursorStyle", profile.virtualCursorStyle)
            put("virtualCursorSize", profile.virtualCursorSize.toDouble())
            put("showMouseButtons", profile.showMouseButtons)
            put("showLeftHud", profile.showLeftHud)
            put("autoHideRail", profile.autoHideRail)
            put("autoHideRailExplicitlySet", profile.autoHideRailExplicitlySet)
            put("autoHideRailOnZoom", profile.autoHideRailOnZoom)
            put("railAutoHideSeconds", profile.railAutoHideSeconds)
            put("hidePcCursorInVirtualMouse", profile.hidePcCursorInVirtualMouse)
            put("liftScreenForKeyboard", profile.liftScreenForKeyboard)
            put("keyboardHapticEnabled", profile.keyboardHapticEnabled)
            put("pointerLockEnabled", profile.pointerLockEnabled)
            put("leftDeadzone", profile.leftDeadzone.toDouble())
            put("rightDeadzone", profile.rightDeadzone.toDouble())
            put("rightStickMouseLook", profile.rightStickMouseLook)
            put("swapAB", profile.swapAB)
            put("swapXY", profile.swapXY)
            put("buttonRemap", rm)
            put("privacyScreenEnabled", profile.privacyScreenEnabled)
            put("muteHostAudio", profile.muteHostAudio)
            put("matchClientResolution", profile.matchClientResolution)
            put("virtualGamepadEnabled", profile.virtualGamepadEnabled)
            put("virtualGamepadAlpha", profile.virtualGamepadAlpha.toDouble())
            put("streamPriority", profile.streamPriority)
            put("fpsPriorityFloor", profile.fpsPriorityFloor)
            put("gameMouseMode", profile.gameMouseMode)
            put("gameMouseSensitivity", profile.gameMouseSensitivity.toDouble())
            put("touchKeymapEnabled", profile.touchKeymapEnabled)
            put("touchKeymapProfileId", profile.touchKeymapProfileId)
            put("touchKeymapAlpha", profile.touchKeymapAlpha.toDouble())
            put("autoUnlockEnabled", profile.autoUnlockEnabled)
            put("autoUnlockPassword", profile.autoUnlockPassword)
        }
        val raw = j.toString()
        val normId = normalizeId(deviceId)
        val rawId = deviceId.trim()
        val normName = normalizeName(hostName)
        val cleanIp = ip.trim()

        val editor = prefs.edit()
        if (normId.isNotEmpty()) {
            editor.putString("nid_$normId", raw)
            editor.putString("id_$rawId", raw)
        }
        if (normName.isNotEmpty()) {
            editor.putString("name_$normName", raw)
        }
        if (cleanIp.isNotEmpty()) {
            editor.putString("ip_$cleanIp", raw)
        }
        // Synchronous commit guarantees immediate flush to disk even if user exits right away!
        editor.commit()
    }
}
