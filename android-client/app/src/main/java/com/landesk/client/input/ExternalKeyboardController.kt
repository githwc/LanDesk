package com.landesk.client.input

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import com.landesk.client.protocol.KeyAction

/**
 * Persistent preferences for external physical (Bluetooth / USB / Magnetic Pogo) keyboards
 * on Android tablets (e.g., Xiaomi Pad 6 Max + Xiaomi Keyboard) and phones.
 */
data class ExternalKeyboardPrefs(
    val fullKeyboardControlEnabled: Boolean = true,
    val remapRightCtrlToWin: Boolean = true,
    val remapAltCapsToAltTab: Boolean = true,
    val remapRightAltToEsc: Boolean = false
)

class ExternalKeyboardPrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("landesk_ext_kb_v53", Context.MODE_PRIVATE)

    fun load(): ExternalKeyboardPrefs = ExternalKeyboardPrefs(
        fullKeyboardControlEnabled = prefs.getBoolean("full_kb_ctrl", true),
        remapRightCtrlToWin = prefs.getBoolean("remap_rctrl_win", true),
        remapAltCapsToAltTab = prefs.getBoolean("remap_alt_caps_tab", true),
        remapRightAltToEsc = prefs.getBoolean("remap_ralt_esc", false)
    )

    fun save(p: ExternalKeyboardPrefs) {
        prefs.edit()
            .putBoolean("full_kb_ctrl", p.fullKeyboardControlEnabled)
            .putBoolean("remap_rctrl_win", p.remapRightCtrlToWin)
            .putBoolean("remap_alt_caps_tab", p.remapAltCapsToAltTab)
            .putBoolean("remap_ralt_esc", p.remapRightAltToEsc)
            .apply()
    }
}

/**
 * Result of evaluating a physical hardware KeyEvent through [ExternalKeyboardProcessor].
 */
data class ProcessedKeyCommand(
    val consume: Boolean,
    val action: Byte = 0,
    val vk: Int = 0
)

/**
 * Pure, unit-testable state machine for external physical keyboard translation:
 * - Intercepts Android/HyperOS-reserved combos (Win, Alt+Tab, Win+D/E/Tab, Alt+Esc, PrintScreen)
 *   when invoked from [LanDeskKeyboardAccessibilityService].
 * - Applies zero-permission key substitutions (`Right Ctrl -> Win`, `Alt+Caps -> Alt+Tab`, `Right Alt -> Esc`)
 *   even when the user hasn't enabled Android Accessibility permission!
 * - Tracks pressed remapped VKs cleanly so key-up always releases the exact same VK sent on key-down.
 */
class ExternalKeyboardProcessor(
    var prefs: ExternalKeyboardPrefs = ExternalKeyboardPrefs()
) {
    private var altHeld = false
    private val activeMappedVkByAndroidKey = HashMap<Int, Int>()

    fun reset() {
        altHeld = false
        activeMappedVkByAndroidKey.clear()
    }

    /**
     * Evaluate a physical hardware key event (action = ACTION_DOWN or ACTION_UP).
     * @param fromAccessibility true when called from [LanDeskKeyboardAccessibilityService.onKeyEvent].
     */
    fun processKey(
        action: Int,
        keyCode: Int,
        metaState: Int,
        fromAccessibility: Boolean
    ): ProcessedKeyCommand {
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return ProcessedKeyCommand(consume = false)
        }

        // Never hijack Android system hardware volume/power/camera/brightness buttons
        if (isAndroidMediaOrPowerKey(keyCode)) {
            return ProcessedKeyCommand(consume = false)
        }

        // Let plain Android Back button pass to Activity (Back closes drawer / exits pointer lock / confirms exit)
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return ProcessedKeyCommand(consume = false)
        }

        if (fromAccessibility && !prefs.fullKeyboardControlEnabled) {
            return ProcessedKeyCommand(consume = false)
        }

        val isDown = action == KeyEvent.ACTION_DOWN
        val isAltMeta = (metaState and KeyEvent.META_ALT_ON) != 0

        // Track physical Left Alt state (and Right Alt when not remapped to Esc)
        if (keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            (keyCode == KeyEvent.KEYCODE_ALT_RIGHT && !prefs.remapRightAltToEsc)
        ) {
            altHeld = isDown
        }

        val protoAction = if (isDown) KeyAction.DOWN else KeyAction.UP

        // On KEY_UP, always release the exact VK we sent on KEY_DOWN (even if Alt was released first!)
        if (!isDown) {
            val prevVk = activeMappedVkByAndroidKey.remove(keyCode)
            if (prevVk != null) {
                return ProcessedKeyCommand(consume = true, action = KeyAction.UP, vk = prevVk)
            }
        }

        // 1. Key substitution: 「右 Ctrl」=「Win」
        if (keyCode == KeyEvent.KEYCODE_CTRL_RIGHT && prefs.remapRightCtrlToWin) {
            if (isDown) activeMappedVkByAndroidKey[keyCode] = HardwareInputMapper.VK_LWIN
            return ProcessedKeyCommand(consume = true, action = protoAction, vk = HardwareInputMapper.VK_LWIN)
        }

        // 2. Key substitution: 「右 Alt」=「Esc」
        if (keyCode == KeyEvent.KEYCODE_ALT_RIGHT && prefs.remapRightAltToEsc) {
            if (isDown) activeMappedVkByAndroidKey[keyCode] = HardwareInputMapper.VK_ESCAPE
            return ProcessedKeyCommand(consume = true, action = protoAction, vk = HardwareInputMapper.VK_ESCAPE)
        }

        // 3. Key substitution: 「Alt + Caps」=「Alt + Tab」 (consumes CapsLock so Android doesn't toggle Caps!)
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK && prefs.remapAltCapsToAltTab && (altHeld || isAltMeta)) {
            if (isDown) activeMappedVkByAndroidKey[keyCode] = HardwareInputMapper.VK_TAB
            return ProcessedKeyCommand(consume = true, action = protoAction, vk = HardwareInputMapper.VK_TAB)
        }

        // 4. Special system keys intercepted via Accessibility (Win / AppSwitch / Search -> VK_LWIN)
        if (fromAccessibility && (keyCode == KeyEvent.KEYCODE_APP_SWITCH || keyCode == KeyEvent.KEYCODE_SEARCH)) {
            if (isDown) activeMappedVkByAndroidKey[keyCode] = HardwareInputMapper.VK_LWIN
            return ProcessedKeyCommand(consume = true, action = protoAction, vk = HardwareInputMapper.VK_LWIN)
        }

        // 5. Standard physical keyboard mapping (includes Meta/Win, Alt, Tab, Esc, F1-F12, A-Z, etc.)
        val vk = HardwareInputMapper.androidKeyCodeToVk(keyCode)
        if (vk != 0) {
            if (isDown) activeMappedVkByAndroidKey[keyCode] = vk
            return ProcessedKeyCommand(consume = true, action = protoAction, vk = vk)
        }

        return ProcessedKeyCommand(consume = false)
    }

    companion object {
        fun isAndroidMediaOrPowerKey(keyCode: Int): Boolean = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_WAKEUP,
            KeyEvent.KEYCODE_BRIGHTNESS_DOWN,
            KeyEvent.KEYCODE_BRIGHTNESS_UP,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> true
            else -> false
        }

        fun isPhysicalHardwareKeyboardEvent(event: KeyEvent): Boolean {
            if (event.deviceId <= 0) return false
            if (GamepadController.isGamepadSource(event.source)) return false
            val isKbSource = (event.source and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
            if (!isKbSource) return false
            val dev = InputDevice.getDevice(event.deviceId) ?: return true
            if (dev.isVirtual) return false
            return dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC ||
                (dev.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
        }

        /**
         * Returns names of currently connected physical keyboards (e.g., ["Xiaomi Keyboard"]).
         */
        fun detectExternalKeyboardNames(): List<String> {
            val result = mutableListOf<String>()
            try {
                for (id in InputDevice.getDeviceIds()) {
                    val dev = InputDevice.getDevice(id) ?: continue
                    if (dev.isVirtual) continue
                    val sources = dev.sources
                    val isAlphaKb = (sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                        dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                    if (isAlphaKb) {
                        val name = dev.name?.trim().orEmpty()
                        if (name.isNotEmpty() && !result.contains(name)) {
                            result.add(name)
                        }
                    }
                }
            } catch (_: Exception) {}
            return result
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            if (KeyboardInterceptBridge.isServiceConnected) return true
            return try {
                val expected = ComponentName(context, LanDeskKeyboardAccessibilityService::class.java)
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(':').any { entry ->
                    val cn = ComponentName.unflattenFromString(entry)
                    cn != null && cn.packageName == expected.packageName && cn.className == expected.className
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}

/**
 * Thread-safe bridge between [LanDeskKeyboardAccessibilityService] and the active foreground
 * [com.landesk.client.ui.RemoteDesktopActivity]. Zero-cost no-op whenever LanDesk remote desktop
 * is not in the foreground!
 */
object KeyboardInterceptBridge {
    @Volatile
    var isServiceConnected: Boolean = false

    @Volatile
    private var activeHandler: ((KeyEvent) -> Boolean)? = null

    fun registerActiveSession(handler: (KeyEvent) -> Boolean) {
        activeHandler = handler
    }

    fun unregisterActiveSession(handler: (KeyEvent) -> Boolean) {
        if (activeHandler === handler) {
            activeHandler = null
        }
    }

    fun isActiveSession(): Boolean = activeHandler != null

    fun dispatchFromAccessibility(event: KeyEvent): Boolean {
        val h = activeHandler ?: return false
        return try {
            h.invoke(event)
        } catch (_: Exception) {
            false
        }
    }
}
