package com.landesk.client.input

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Privacy-first AccessibilityService used strictly to intercept Android/HyperOS-reserved
 * external physical keyboard shortcuts (`Win`, `Alt+Tab`, `Win+D`, `Win+E`, `Alt+Esc`)
 * ONLY while LanDesk RemoteDesktopActivity is actively streaming in the foreground.
 *
 * - `canRetrieveWindowContent="false"`: NEVER reads or accesses any screen text or UI tree.
 * - Immediately returns `false` (zero interference) when outside LanDesk remote control.
 */
class LanDeskKeyboardAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        KeyboardInterceptBridge.isServiceConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally unused: accessibilityEventTypes="0"
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!KeyboardInterceptBridge.isActiveSession()) return false
        if (!ExternalKeyboardProcessor.isPhysicalHardwareKeyboardEvent(event)) return false
        return KeyboardInterceptBridge.dispatchFromAccessibility(event)
    }

    override fun onDestroy() {
        KeyboardInterceptBridge.isServiceConnected = false
        super.onDestroy()
    }
}
