package com.landesk.client.input

import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.landesk.client.protocol.PacketCodec
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Captures physical Bluetooth / USB gamepads (Xbox, PlayStation DualSense/DS4, Nintendo Switch, etc.),
 * applies radial stick deadzone + per-button remapping + right-stick relative mouse look,
 * and packs exact 16-byte INPUT_GAMEPAD packets mapped to PC virtual Xbox 360 Controller (ViGEmBus).
 */
class GamepadController(
    private val onSendGamepadPayload: (ByteArray) -> Unit
) {
    companion object {
        // Exact bit indices matching PC VirtualGamepadInjector.cs
        const val BIT_A = 0
        const val BIT_B = 1
        const val BIT_X = 2
        const val BIT_Y = 3
        const val BIT_LB = 4
        const val BIT_RB = 5
        const val BIT_BACK = 6
        const val BIT_START = 7
        const val BIT_GUIDE = 8
        const val BIT_L3 = 9
        const val BIT_R3 = 10
        const val BIT_DPAD_UP = 11
        const val BIT_DPAD_DOWN = 12
        const val BIT_DPAD_LEFT = 13
        const val BIT_DPAD_RIGHT = 14

        val BUTTON_LABELS: List<Pair<Int, String>> = listOf(
            BIT_A to "A (确认)",
            BIT_B to "B (返回)",
            BIT_X to "X",
            BIT_Y to "Y",
            BIT_LB to "LB (L1)",
            BIT_RB to "RB (R1)",
            BIT_BACK to "Back / View",
            BIT_START to "Start / Menu",
            BIT_GUIDE to "Xbox / Guide",
            BIT_L3 to "左摇杆按下 (L3)",
            BIT_R3 to "右摇杆按下 (R3)",
            BIT_DPAD_UP to "十字键 ↑",
            BIT_DPAD_DOWN to "十字键 ↓",
            BIT_DPAD_LEFT to "十字键 ←",
            BIT_DPAD_RIGHT to "十字键 →"
        )

        fun buttonName(bit: Int): String = BUTTON_LABELS.firstOrNull { it.first == bit }?.second ?: "Btn$bit"

        private val INTERNAL_DEVICE_NAME_BLACKLIST = listOf(
            "fingerprint", "fpc", "goodix", "silead", "egistec", "qbt",
            "touch", "fts", "focaltech", "synaptics", "novatek", "gt9", "ilitek", "himax",
            "gpio", "pmic", "pon", "pwrkey", "headset", "button jack", "snd-card", "earphone",
            "sensor", "accel", "gyro", "hall", "lid", "uinput", "virtual", "hbtp",
            "xiaomi", "qti", "qualcomm", "stylus", "pen", "at translated", "qwerty", "kpd"
        )

        private val GAMEPAD_REQUIRED_KEYCODES = intArrayOf(
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_BUTTON_L1,
            KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_THUMBL
        )

        /**
         * Strictly verifies whether an Android InputDevice is a genuine physical Bluetooth/USB gamepad,
         * filtering out Xiaomi/Qualcomm HyperOS built-in fingerprint, touch, GPIO, audio-jack & sensor devices!
         */
        fun isRealPhysicalGamepad(dev: InputDevice?): Boolean {
            if (dev == null || dev.id <= 0 || dev.isVirtual) return false
            val src = dev.sources
            val hasGamepadSrc = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            val hasJoystickSrc = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (!hasGamepadSrc && !hasJoystickSrc) return false

            val lowerName = (dev.name ?: "").lowercase()
            if (lowerName.isBlank() || INTERNAL_DEVICE_NAME_BLACKLIST.any { lowerName.contains(it) }) {
                return false
            }

            // Genuine physical gamepads MUST expose at least 2 standard gamepad buttons (A/B/X/Y/L1/R1/START/L3)
            val keyPresence = try {
                dev.hasKeys(*GAMEPAD_REQUIRED_KEYCODES)
            } catch (_: Exception) {
                return false
            }
            val buttonCount = keyPresence.count { it }
            if (buttonCount < 2) return false

            // If device only advertises SOURCE_JOYSTICK (not SOURCE_GAMEPAD), also require real X/Y analog stick axes
            if (!hasGamepadSrc) {
                val hasX = dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_JOYSTICK) != null
                val hasY = dev.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_JOYSTICK) != null
                if (!hasX || !hasY) return false
            }
            return true
        }

        fun isRealExternalKeyboard(dev: InputDevice?): Boolean {
            if (dev == null || dev.id <= 0 || dev.isVirtual) return false
            if ((dev.sources and InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) return false
            if (dev.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return false
            val lowerName = (dev.name ?: "").lowercase()
            if (lowerName.isBlank() || INTERNAL_DEVICE_NAME_BLACKLIST.any { lowerName.contains(it) }) return false
            return true
        }

        fun isRealExternalMouse(dev: InputDevice?): Boolean {
            if (dev == null || dev.id <= 0 || dev.isVirtual) return false
            if ((dev.sources and InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE) return false
            val lowerName = (dev.name ?: "").lowercase()
            if (lowerName.isBlank() || INTERNAL_DEVICE_NAME_BLACKLIST.any { lowerName.contains(it) }) return false
            return true
        }

        fun listConnectedGamepads(): List<String> {
            val result = mutableListOf<String>()
            try {
                for (id in InputDevice.getDeviceIds()) {
                    val dev = InputDevice.getDevice(id) ?: continue
                    if (isRealPhysicalGamepad(dev)) {
                        result.add(dev.name ?: "实体手柄 #$id")
                    }
                }
            } catch (_: Exception) {}
            return result
        }

        fun isGamepadSource(source: Int): Boolean {
            return ((source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) ||
                ((source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
        }
    }

    var enabled: Boolean = true
    var leftDeadzone: Float = 0.12f
    var rightDeadzone: Float = 0.12f
    var rightStickMouseLook: Boolean = false
    var swapAB: Boolean = false
    var swapXY: Boolean = false
    var customRemap: Map<Int, Int> = emptyMap()

    // Live raw controller state
    private var rawButtonsMask: Int = 0
    private var hatMask: Int = 0
    private var digitalL2: Boolean = false
    private var digitalR2: Boolean = false
    private var analogL2: Float = 0f
    private var analogR2: Float = 0f
    private var rawLx: Float = 0f
    private var rawLy: Float = 0f
    private var rawRx: Float = 0f
    private var rawRy: Float = 0f

    private var lastSentPayload: ByteArray? = null
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var mouseLookTickerActive = false

    private val mouseLookTicker = object : Runnable {
        override fun run() {
            if (!enabled || !rightStickMouseLook) {
                mouseLookTickerActive = false
                return
            }
            val (rx, ry) = applyRadialDeadzone(rawRx, -rawRy, rightDeadzone)
            if (rx != 0f || ry != 0f) {
                emitState(force = true)
                mainHandler.postDelayed(this, 16)
            } else {
                mouseLookTickerActive = false
            }
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!enabled) return false
        if (!isGamepadSource(event.source)) return false
        val dev = event.device
        if (dev != null && !isRealPhysicalGamepad(dev)) return false

        val isDown = event.action == KeyEvent.ACTION_DOWN
        val isUp = event.action == KeyEvent.ACTION_UP
        if (!isDown && !isUp) return false
        if (isDown && event.repeatCount > 0) return true

        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 -> {
                digitalL2 = isDown
                emitState()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                digitalR2 = isDown
                emitState()
                return true
            }
        }

        val bit = keyCodeToBit(event.keyCode) ?: return false
        rawButtonsMask = if (isDown) {
            rawButtonsMask or (1 shl bit)
        } else {
            rawButtonsMask and (1 shl bit).inv()
        }
        emitState()
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!enabled) return false
        val isJoy = ((event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) ||
            ((event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD)
        if (!isJoy || event.action != MotionEvent.ACTION_MOVE) return false
        val dev = event.device
        if (dev != null && !isRealPhysicalGamepad(dev)) return false

        rawLx = event.getAxisValue(MotionEvent.AXIS_X)
        rawLy = event.getAxisValue(MotionEvent.AXIS_Y)

        // Most controllers report Right Stick on AXIS_Z/AXIS_RZ; some use AXIS_RX/AXIS_RY
        val z = event.getAxisValue(MotionEvent.AXIS_Z)
        val rz = event.getAxisValue(MotionEvent.AXIS_RZ)
        val rxAlt = event.getAxisValue(MotionEvent.AXIS_RX)
        val ryAlt = event.getAxisValue(MotionEvent.AXIS_RY)
        rawRx = if (abs(z) >= abs(rxAlt)) z else rxAlt
        rawRy = if (abs(rz) >= abs(ryAlt)) rz else ryAlt

        analogL2 = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        ).coerceIn(0f, 1f)
        analogR2 = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        ).coerceIn(0f, 1f)

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var hm = 0
        if (hatX < -0.5f) hm = hm or (1 shl BIT_DPAD_LEFT)
        if (hatX > 0.5f) hm = hm or (1 shl BIT_DPAD_RIGHT)
        if (hatY < -0.5f) hm = hm or (1 shl BIT_DPAD_UP)
        if (hatY > 0.5f) hm = hm or (1 shl BIT_DPAD_DOWN)
        hatMask = hm

        emitState()

        if (rightStickMouseLook) {
            val (rx, ry) = applyRadialDeadzone(rawRx, -rawRy, rightDeadzone)
            if ((rx != 0f || ry != 0f) && !mouseLookTickerActive) {
                mouseLookTickerActive = true
                mainHandler.postDelayed(mouseLookTicker, 16)
            }
        }
        return true
    }

    fun releaseAll() {
        if (mouseLookTickerActive) {
            mainHandler.removeCallbacks(mouseLookTicker)
            mouseLookTickerActive = false
        }
        rawButtonsMask = 0
        hatMask = 0
        digitalL2 = false
        digitalR2 = false
        analogL2 = 0f
        analogR2 = 0f
        rawLx = 0f; rawLy = 0f; rawRx = 0f; rawRy = 0f
        if (lastSentPayload != null) {
            emitState(force = true)
            lastSentPayload = null
        }
    }

    private fun emitState(force: Boolean = false) {
        val mappedButtons = applyButtonRemapping(rawButtonsMask or hatMask)
        val l2Byte = ((if (digitalL2) 1f else analogL2) * 255f).toInt().coerceIn(0, 255)
        val r2Byte = ((if (digitalR2) 1f else analogR2) * 255f).toInt().coerceIn(0, 255)

        // Android Y axis: UP = -1, DOWN = +1; Xbox XInput Y axis: UP = +32767, DOWN = -32768
        val (lxF, lyF) = applyRadialDeadzone(rawLx, -rawLy, leftDeadzone)
        val (rxF, ryF) = applyRadialDeadzone(rawRx, -rawRy, rightDeadzone)

        val lx = (lxF * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        val ly = (lyF * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        val rx = (rxF * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        val ry = (ryF * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        val flags = if (rightStickMouseLook) 0x01 else 0x00

        val payload = PacketCodec.buildGamepadPayload(mappedButtons, l2Byte, r2Byte, lx, ly, rx, ry, flags)
        if (!force && lastSentPayload != null && lastSentPayload!!.contentEquals(payload)) {
            return
        }
        lastSentPayload = payload
        onSendGamepadPayload(payload)
    }

    internal fun applyRadialDeadzone(x: Float, y: Float, deadzone: Float): Pair<Float, Float> {
        val dz = deadzone.coerceIn(0f, 0.45f)
        val mag = hypot(x.toDouble(), y.toDouble()).toFloat()
        if (mag <= dz || mag <= 1e-4f) return 0f to 0f
        val clampedMag = mag.coerceAtMost(1f)
        val rescaled = ((clampedMag - dz) / (1f - dz)).coerceIn(0f, 1f)
        return (x / mag * rescaled) to (y / mag * rescaled)
    }

    internal fun applyButtonRemapping(mask: Int): Int {
        var out = 0
        for (bit in 0..14) {
            if ((mask and (1 shl bit)) == 0) continue
            var target = customRemap[bit] ?: bit
            if (customRemap.isEmpty()) {
                if (swapAB) {
                    if (target == BIT_A) target = BIT_B
                    else if (target == BIT_B) target = BIT_A
                }
                if (swapXY) {
                    if (target == BIT_X) target = BIT_Y
                    else if (target == BIT_Y) target = BIT_X
                }
            }
            out = out or (1 shl target)
        }
        return out
    }

    private fun keyCodeToBit(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> BIT_A
        KeyEvent.KEYCODE_BUTTON_B -> BIT_B
        KeyEvent.KEYCODE_BUTTON_X -> BIT_X
        KeyEvent.KEYCODE_BUTTON_Y -> BIT_Y
        KeyEvent.KEYCODE_BUTTON_L1 -> BIT_LB
        KeyEvent.KEYCODE_BUTTON_R1 -> BIT_RB
        KeyEvent.KEYCODE_BUTTON_SELECT -> BIT_BACK
        KeyEvent.KEYCODE_BUTTON_START -> BIT_START
        KeyEvent.KEYCODE_BUTTON_MODE -> BIT_GUIDE
        KeyEvent.KEYCODE_BUTTON_THUMBL -> BIT_L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> BIT_R3
        KeyEvent.KEYCODE_DPAD_UP -> BIT_DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> BIT_DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> BIT_DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> BIT_DPAD_RIGHT
        else -> null
    }
}
