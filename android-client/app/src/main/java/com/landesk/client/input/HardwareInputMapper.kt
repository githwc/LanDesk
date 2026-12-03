package com.landesk.client.input

import android.view.KeyEvent

/**
 * Maps Android KeyEvent keycodes (for physical Bluetooth keyboards and on-screen PC keyboard)
 * to Windows Virtual-Key (VK_*) codes.
 */
object HardwareInputMapper {
    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_RETURN = 0x0D
    const val VK_SHIFT = 0x10
    const val VK_CONTROL = 0x11
    const val VK_MENU = 0x12 // Alt
    const val VK_LSHIFT = 0xA0
    const val VK_LCONTROL = 0xA2
    const val VK_LMENU = 0xA4
    const val VK_PAUSE = 0x13
    const val VK_CAPITAL = 0x14
    const val VK_ESCAPE = 0x1B
    const val VK_SPACE = 0x20
    const val VK_PRIOR = 0x21 // PgUp
    const val VK_NEXT = 0x22  // PgDn
    const val VK_END = 0x23
    const val VK_HOME = 0x24
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_SNAPSHOT = 0x2C // PrintScreen
    const val VK_INSERT = 0x2D
    const val VK_DELETE = 0x2E
    const val VK_LWIN = 0x5B
    const val VK_SCROLL = 0x91 // Scroll Lock

    const val VK_F1 = 0x70
    const val VK_F2 = 0x71
    const val VK_F3 = 0x72
    const val VK_F4 = 0x73
    const val VK_F5 = 0x74
    const val VK_F6 = 0x75
    const val VK_F7 = 0x76
    const val VK_F8 = 0x77
    const val VK_F9 = 0x78
    const val VK_F10 = 0x79
    const val VK_F11 = 0x7A
    const val VK_F12 = 0x7B

    const val VK_OEM_1 = 0xBA      // ;:
    const val VK_OEM_PLUS = 0xBB   // =+
    const val VK_OEM_COMMA = 0xBC  // ,<
    const val VK_OEM_MINUS = 0xBD  // -_
    const val VK_OEM_PERIOD = 0xBE // .>
    const val VK_OEM_2 = 0xBF      // /?
    const val VK_OEM_3 = 0xC0      // `~
    const val VK_OEM_4 = 0xDB      // [{
    const val VK_OEM_5 = 0xDC      // \|
    const val VK_OEM_6 = 0xDD      // ]}
    const val VK_OEM_7 = 0xDE      // '"

    fun androidKeyCodeToVk(keyCode: Int): Int {
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return 0x41 + (keyCode - KeyEvent.KEYCODE_A)
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return 0x30 + (keyCode - KeyEvent.KEYCODE_0)
        }
        if (keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) {
            return VK_F1 + (keyCode - KeyEvent.KEYCODE_F1)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DEL -> VK_BACK
            KeyEvent.KEYCODE_FORWARD_DEL -> VK_DELETE
            KeyEvent.KEYCODE_TAB -> VK_TAB
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> VK_RETURN
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> VK_SHIFT
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> VK_CONTROL
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> VK_MENU
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> VK_LWIN
            KeyEvent.KEYCODE_CAPS_LOCK -> VK_CAPITAL
            KeyEvent.KEYCODE_ESCAPE -> VK_ESCAPE
            KeyEvent.KEYCODE_SPACE -> VK_SPACE
            KeyEvent.KEYCODE_PAGE_UP -> VK_PRIOR
            KeyEvent.KEYCODE_PAGE_DOWN -> VK_NEXT
            KeyEvent.KEYCODE_MOVE_HOME -> VK_HOME
            KeyEvent.KEYCODE_MOVE_END -> VK_END
            KeyEvent.KEYCODE_INSERT -> VK_INSERT
            KeyEvent.KEYCODE_SYSRQ -> VK_SNAPSHOT
            KeyEvent.KEYCODE_DPAD_LEFT -> VK_LEFT
            KeyEvent.KEYCODE_DPAD_UP -> VK_UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> VK_RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> VK_DOWN
            KeyEvent.KEYCODE_SEMICOLON -> VK_OEM_1
            KeyEvent.KEYCODE_EQUALS -> VK_OEM_PLUS
            KeyEvent.KEYCODE_COMMA -> VK_OEM_COMMA
            KeyEvent.KEYCODE_MINUS -> VK_OEM_MINUS
            KeyEvent.KEYCODE_PERIOD -> VK_OEM_PERIOD
            KeyEvent.KEYCODE_SLASH -> VK_OEM_2
            KeyEvent.KEYCODE_GRAVE -> VK_OEM_3
            KeyEvent.KEYCODE_LEFT_BRACKET -> VK_OEM_4
            KeyEvent.KEYCODE_BACKSLASH -> VK_OEM_5
            KeyEvent.KEYCODE_RIGHT_BRACKET -> VK_OEM_6
            KeyEvent.KEYCODE_APOSTROPHE -> VK_OEM_7
            else -> 0
        }
    }
}
