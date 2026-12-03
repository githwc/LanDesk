package com.landesk.client.input

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class TwoFingerIntent {
    UNDECIDED,
    PINCH_ZOOM,
    SCROLL,
    PAN
}

/**
 * Apple Precision-Trackpad / Vector-Kinematics Two-Finger Gesture Disambiguator:
 * Solves BOTH classic remote-desktop mis-trigger bugs at the mathematical root:
 *   1) Pinch-Zoom accidentally turning into Scroll (especially one-thumb-anchored pinching on phones,
 *      where thumb stays still and index finger moves outward -> midpoint moves L/2 while span moves L!).
 *   2) Two-Finger Scroll accidentally turning into Pinch-Zoom (when two parallel fingers naturally
 *      drift 4-6dp apart or rotate slightly during a fast vertical/horizontal page scroll).
 *
 * Uses per-finger displacement vectors (v0, v1 tracked by stable pointer IDs), cosine similarity
 * cos(theta), radial span projection along the inter-finger axis, and symmetric hysteresis locking.
 */
class TwoFingerGestureClassifier {
    private var pointerId0: Int = -1
    private var pointerId1: Int = -1
    private var startX0: Float = 0f
    private var startY0: Float = 0f
    private var startX1: Float = 0f
    private var startY1: Float = 0f
    private var startSpanPx: Float = 0f
    private var startMidX: Float = 0f
    private var startMidY: Float = 0f
    private var density: Float = 1f

    var mode: TwoFingerIntent = TwoFingerIntent.UNDECIDED
        private set

    fun begin(
        id0: Int, x0: Float, y0: Float,
        id1: Int, x1: Float, y1: Float,
        screenDensity: Float
    ) {
        pointerId0 = id0
        pointerId1 = id1
        startX0 = x0
        startY0 = y0
        startX1 = x1
        startY1 = y1
        density = screenDensity.coerceAtLeast(1f)
        startSpanPx = hypot(x1 - x0, y1 - y0)
        startMidX = (x0 + x1) * 0.5f
        startMidY = (y0 + y1) * 0.5f
        mode = TwoFingerIntent.UNDECIDED
    }

    fun reset() {
        pointerId0 = -1
        pointerId1 = -1
        mode = TwoFingerIntent.UNDECIDED
    }

    fun getPointerIds(): Pair<Int, Int> = pointerId0 to pointerId1

    /**
     * Feeds current coordinates of the two tracked pointers (matched by pointerId0 & pointerId1).
     * Once locked into PINCH_ZOOM, SCROLL, or PAN, stays cleanly locked until fingers lift (zero mid-gesture flip!).
     */
    fun update(curX0: Float, curY0: Float, curX1: Float, curY1: Float, viewOnlyMode: Boolean): TwoFingerIntent {
        if (mode != TwoFingerIntent.UNDECIDED) return mode

        val invD = 1f / density
        val v0x = (curX0 - startX0) * invD
        val v0y = (curY0 - startY0) * invD
        val v1x = (curX1 - startX1) * invD
        val v1y = (curY1 - startY1) * invD

        val m0 = hypot(v0x, v0y)
        val m1 = hypot(v1x, v1y)
        val mMin = min(m0, m1)
        val mMax = max(m0, m1)

        val curSpanDp = hypot(curX1 - curX0, curY1 - curY0) * invD
        val startSpanDp = startSpanPx * invD
        val deltaSpanDp = abs(curSpanDp - startSpanDp)

        val midX = (curX0 + curX1) * 0.5f
        val midY = (curY0 + curY1) * 0.5f
        val deltaMidDp = hypot(midX - startMidX, midY - startMidY) * invD

        // Rule 0: Noise floor — preserve crisp 2-finger tap (Right-Click) and wait for real intent!
        if (mMax < 5.0f && deltaSpanDp < 6.0f && deltaMidDp < 5.0f) {
            return TwoFingerIntent.UNDECIDED
        }

        // Cosine similarity of individual finger displacement vectors:
        //   +1.0 -> perfectly parallel (scroll/pan)
        //   -1.0 -> directly opposing (pinch/spread zoom)
        val hasBothVectors = m0 >= 2.0f && m1 >= 2.0f
        val cosSim = if (hasBothVectors) {
            ((v0x * v1x + v0y * v1y) / (m0 * m1)).coerceIn(-1f, 1f)
        } else {
            0f
        }

        // Relative displacement & projection onto the inter-finger axis (distinguishes pinch from 2-finger twist!)
        val relX = v1x - v0x
        val relY = v1y - v0y
        val relMag = hypot(relX, relY)
        val radialComponent = if (startSpanDp > 1f) {
            val sx = ((startX1 - startX0) * invD) / startSpanDp
            val sy = ((startY1 - startY0) * invD) / startSpanDp
            abs(relX * sx + relY * sy)
        } else {
            deltaSpanDp
        }

        val scrollTarget = if (viewOnlyMode) TwoFingerIntent.PAN else TwoFingerIntent.SCROLL

        // Rule 1: Unmistakable Parallel Two-Finger Scroll
        // REQUIRES BOTH fingers to move in roughly the same direction (mMin >= 3.6dp & cosSim >= 0.56),
        // which 100% eliminates one-thumb-anchored pinch false triggers while keeping micro-scroll instant at 5.5dp!
        if (mMin >= 3.6f &&
            cosSim >= 0.56f &&
            deltaMidDp >= 5.5f &&
            deltaSpanDp <= max(5.2f, deltaMidDp * 0.44f)
        ) {
            mode = scrollTarget
            return mode
        }

        // Rule 2A: Symmetric Opposing Pinch / Spread (both fingers move apart or together along span axis)
        if (mMin >= 3.0f &&
            cosSim <= -0.18f &&
            deltaSpanDp >= 7.0f &&
            (relMag < 0.1f || radialComponent >= relMag * 0.50f)
        ) {
            mode = TwoFingerIntent.PINCH_ZOOM
            return mode
        }

        // Rule 2B: One-Thumb-Anchored Pinch / Spread (super common on phones: thumb holds still, index stretches!)
        // When 1 finger is stationary and the other moves radially by L: deltaSpan ≈ L while deltaMid ≈ L/2 -> ratio ≈ 2.0!
        // When 1 finger rotates sideways instead of pinching: deltaSpan ≈ 0 -> rejected!
        if (mMin <= max(3.5f, mMax * 0.30f) &&
            mMax >= 8.5f &&
            deltaSpanDp >= 8.0f &&
            deltaSpanDp >= deltaMidDp * 1.32f &&
            (relMag < 0.1f || radialComponent >= relMag * 0.52f)
        ) {
            mode = TwoFingerIntent.PINCH_ZOOM
            return mode
        }

        // Rule 3: Extended Hysteresis Tie-Breaker for slanted/mixed gestures (>= 13dp travel)
        if (max(deltaSpanDp, deltaMidDp) >= 13.0f) {
            val positiveParallel = max(0f, cosSim)
            val zoomEvidence = deltaSpanDp * (1.0f - positiveParallel * 0.65f)
            val scrollEvidence = deltaMidDp * (0.55f + positiveParallel * 0.75f)

            if (deltaSpanDp >= 11.5f && zoomEvidence > scrollEvidence * 1.12f && cosSim < 0.35f) {
                mode = TwoFingerIntent.PINCH_ZOOM
                return mode
            }
            if (deltaMidDp >= 12.0f && scrollEvidence > zoomEvidence * 1.15f && mMin >= 4.0f) {
                mode = scrollTarget
                return mode
            }

            // Hard decision ceiling at 20dp so no gesture can ever stall in UNDECIDED
            if (max(deltaSpanDp, deltaMidDp) >= 20.0f) {
                mode = if (zoomEvidence >= scrollEvidence) TwoFingerIntent.PINCH_ZOOM else scrollTarget
                return mode
            }
        }

        return TwoFingerIntent.UNDECIDED
    }

    companion object {
        /**
         * Monotonic anchor-based pinch scale calculation (immune to 120Hz/240Hz tiny-frame-delta snap-back!):
         * Previously multiplying frame-by-frame (dist/prevDist) and resetting <= 1.03x back to 1.0x trapped
         * every slow/normal spread at 1.0x on 120Hz touchscreens because each 8ms frame moved < 3%!
         */
        fun computeAnchoredZoom(
            anchorZoom: Float,
            anchorDistPx: Float,
            currentDistPx: Float,
            minZoom: Float = 1.0f,
            maxZoom: Float = 5.0f
        ): Float {
            if (anchorDistPx <= 12f || currentDistPx <= 1f) return anchorZoom.coerceIn(minZoom, maxZoom)
            return (anchorZoom * (currentDistPx / anchorDistPx)).coerceIn(minZoom, maxZoom)
        }
    }
}
