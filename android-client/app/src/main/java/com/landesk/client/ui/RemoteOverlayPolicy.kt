package com.landesk.client.ui

/**
 * Pure, unit-testable state policy governing floating Liquid Glass control rail visibility
 * across Phone (20:9 left/right pillarbox) and Tablet (16:10 Xiaomi Pad 6 Max top/bottom letterbox):
 *
 * - TABLET (`isTablet = true`):
 *   - Collapses cleanly to the TOP-RIGHT corner (`CollapseAnchor.TOP_RIGHT`) after idle timeout
 *     so zero controls obstruct the 16:9 PC desktop.
 * - PHONE (`isTablet = false`):
 *   - Default visible on both left-bottom and right pillarboxes while `zoomScale <= 1.03f`.
 *   - When zoomed in (`zoomScale > 1.03f` or `ORIGINAL_1_1`), schedules a 2.0s auto-collapse into
 *     discreet edge arrows (`CollapseAnchor.SIDE_EDGES`).
 *   - Automatically expands BOTH Liquid Glass rails the instant zoom returns to normal (`<= 1.03f`)!
 */
enum class CollapseAnchor {
    TOP_RIGHT,   // Tablet: sits cleanly in upper-right black letterbox band
    SIDE_EDGES   // Phone: discreet translucent arrows on left & right edges
}

enum class OverlayTransitionAction {
    NONE,
    EXPAND_NOW,
    COLLAPSE_NOW,
    SCHEDULE_AUTO_COLLAPSE
}

data class OverlayDecision(
    val action: OverlayTransitionAction,
    val delayMs: Long = 0L
)

class RemoteOverlayPolicy(
    val isTablet: Boolean
) {
    var railsExpanded: Boolean = true
        private set

    var manuallyCollapsedAtNormalZoom: Boolean = false
        private set

    var collapsedBecauseZoomed: Boolean = false
        private set

    var currentlyZoomed: Boolean = false
        private set

    /** User-customizable controls (defaults preserve v5.3 out-of-the-box phone & tablet ergonomics!). */
    var tabletAutoHideEnabled: Boolean = true
    var autoHideOnZoomEnabled: Boolean = true
    var customAutoHideDelayMs: Long = 0L // 0 = use built-in defaults; otherwise 2000..15000ms

    val collapseAnchor: CollapseAnchor
        get() = if (isTablet) CollapseAnchor.TOP_RIGHT else CollapseAnchor.SIDE_EDGES

    private fun resolveDelayMs(defaultMs: Long): Long =
        if (customAutoHideDelayMs >= 1000L) customAutoHideDelayMs else defaultMs

    fun onInitialSessionReady(userAutoHideSetting: Boolean): OverlayDecision {
        return if (isTablet) {
            if (tabletAutoHideEnabled) {
                OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(TABLET_IDLE_AUTO_HIDE_MS))
            } else {
                OverlayDecision(OverlayTransitionAction.NONE)
            }
        } else if (userAutoHideSetting) {
            OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_MANUAL_AUTO_HIDE_MS))
        } else {
            OverlayDecision(OverlayTransitionAction.NONE)
        }
    }

    fun onZoomStateChanged(
        zoomScale: Float,
        scaleMode: DisplayScaleMode,
        overlayUiOpen: Boolean,
        userAutoHideSetting: Boolean
    ): OverlayDecision {
        val nowZoomed = isZoomedViewport(zoomScale, scaleMode)
        val prevZoomed = currentlyZoomed
        currentlyZoomed = nowZoomed

        if (isTablet) {
            // Tablet auto-collapses to top-right when enabled (or on zoom if autoHideOnZoomEnabled)
            val shouldHide = tabletAutoHideEnabled || (nowZoomed && autoHideOnZoomEnabled)
            return if (shouldHide && railsExpanded && !overlayUiOpen) {
                OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(TABLET_IDLE_AUTO_HIDE_MS))
            } else {
                OverlayDecision(OverlayTransitionAction.NONE)
            }
        }

        // PHONE BEHAVIOR:
        // 1. Entering zoomed state -> auto-collapse after custom delay (default 2.0s) if enabled!
        if (nowZoomed && !prevZoomed) {
            if (autoHideOnZoomEnabled && railsExpanded && !overlayUiOpen) {
                return OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_ZOOM_AUTO_HIDE_MS))
            }
            return OverlayDecision(OverlayTransitionAction.NONE)
        }

        // 2. Staying zoomed while rails are expanded -> keep/reset auto-collapse timer if enabled
        if (nowZoomed && autoHideOnZoomEnabled && railsExpanded && !overlayUiOpen) {
            return OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_ZOOM_AUTO_HIDE_MS))
        }

        // 3. Returning to 1.0x normal scale -> auto-expand rails unless user explicitly collapsed at 1.0x!
        if (!nowZoomed && prevZoomed) {
            if (!railsExpanded && (collapsedBecauseZoomed || !manuallyCollapsedAtNormalZoom)) {
                railsExpanded = true
                collapsedBecauseZoomed = false
                return OverlayDecision(OverlayTransitionAction.EXPAND_NOW)
            }
            collapsedBecauseZoomed = false
            return if (userAutoHideSetting && railsExpanded && !overlayUiOpen) {
                OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_MANUAL_AUTO_HIDE_MS))
            } else {
                OverlayDecision(OverlayTransitionAction.NONE)
            }
        }

        return OverlayDecision(OverlayTransitionAction.NONE)
    }

    fun onManualToggle(expand: Boolean, overlayUiOpen: Boolean, userAutoHideSetting: Boolean): OverlayDecision {
        railsExpanded = expand
        if (expand) {
            collapsedBecauseZoomed = false
            manuallyCollapsedAtNormalZoom = false
            return when {
                overlayUiOpen -> OverlayDecision(OverlayTransitionAction.EXPAND_NOW)
                isTablet -> if (tabletAutoHideEnabled) {
                    OverlayDecision(OverlayTransitionAction.EXPAND_NOW, resolveDelayMs(TABLET_IDLE_AUTO_HIDE_MS))
                } else {
                    OverlayDecision(OverlayTransitionAction.EXPAND_NOW)
                }
                currentlyZoomed && autoHideOnZoomEnabled -> OverlayDecision(OverlayTransitionAction.EXPAND_NOW, resolveDelayMs(PHONE_ZOOM_PEEK_HIDE_MS))
                userAutoHideSetting -> OverlayDecision(OverlayTransitionAction.EXPAND_NOW, resolveDelayMs(PHONE_MANUAL_AUTO_HIDE_MS))
                else -> OverlayDecision(OverlayTransitionAction.EXPAND_NOW)
            }
        } else {
            if (!isTablet && !currentlyZoomed) {
                manuallyCollapsedAtNormalZoom = true
            }
            collapsedBecauseZoomed = !isTablet && currentlyZoomed
            return OverlayDecision(OverlayTransitionAction.COLLAPSE_NOW)
        }
    }

    fun onAutoCollapseTimerFired(overlayUiOpen: Boolean): OverlayDecision {
        if (overlayUiOpen || !railsExpanded) return OverlayDecision(OverlayTransitionAction.NONE)
        railsExpanded = false
        if (!isTablet && currentlyZoomed) {
            collapsedBecauseZoomed = true
        }
        return OverlayDecision(OverlayTransitionAction.COLLAPSE_NOW)
    }

    fun onUserInteractedWithGlassRail(overlayUiOpen: Boolean, userAutoHideSetting: Boolean): OverlayDecision {
        if (overlayUiOpen || !railsExpanded) return OverlayDecision(OverlayTransitionAction.NONE)
        return when {
            isTablet -> if (tabletAutoHideEnabled) {
                OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(TABLET_IDLE_AUTO_HIDE_MS))
            } else {
                OverlayDecision(OverlayTransitionAction.NONE)
            }
            currentlyZoomed && autoHideOnZoomEnabled -> OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_ZOOM_PEEK_HIDE_MS))
            userAutoHideSetting -> OverlayDecision(OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, resolveDelayMs(PHONE_MANUAL_AUTO_HIDE_MS))
            else -> OverlayDecision(OverlayTransitionAction.NONE)
        }
    }

    companion object {
        const val ZOOM_THRESHOLD = 1.03f
        const val PHONE_ZOOM_AUTO_HIDE_MS = 2000L
        const val PHONE_ZOOM_PEEK_HIDE_MS = 3500L
        const val PHONE_MANUAL_AUTO_HIDE_MS = 5000L
        const val TABLET_IDLE_AUTO_HIDE_MS = 4500L

        fun isZoomedViewport(zoomScale: Float, scaleMode: DisplayScaleMode): Boolean {
            return zoomScale > ZOOM_THRESHOLD || scaleMode == DisplayScaleMode.ORIGINAL_1_1
        }
    }
}
