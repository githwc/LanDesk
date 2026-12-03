package com.landesk.client.ui

import android.content.Context
import android.graphics.*
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs

/**
 * True kubai087/glasswork Liquid Glass Panel / Droplet Capsule for Android:
 * - Real GPU AGSL RuntimeShader (API 33+) sampling the LIVE desktop/wallpaper backdrop underneath:
 *   thick curved rim SDF inward refraction + ±16% RGB chromatic dispersion + 2dp crystal micro-blur
 *   + 160-180% vibrancy boost + dual top-left/bottom-right specular catch lights + 6dp optical bevel!
 * - Real-time 5x3 grid wallpaper-adaptive ink (GlassworkToneAdapter): automatically switches between
 *   crystal light glass (dark ink over bright white PC pages) and smoked dark glass (white ink over
 *   dark wallpapers/letterboxes) with smooth hysteresis and WCAG 4.5:1 legibility!
 * - Supports full-height right rail (100%), exact lower-half left rail (50%), and circular top-right droplet!
 */
class LiquidGlassCapsuleView(
    context: Context,
    cornerRadiusDp: Float = 26f,
    private val fillHeight: Boolean = false,
    private val forceLightGlass: Boolean? = null,
    private val depthRatio: Float = GlisseOpticsPreset.RAIL_DEPTH_RATIO,
    private val bendStrength: Float = GlisseOpticsPreset.RAIL_BEND,
    private val dispersion: Float = GlisseOpticsPreset.RAIL_DISPERSION,
    private val zoomFactor: Float = GlisseOpticsPreset.RAIL_ZOOM,
    private val rimShineOverride: Float? = null
) : FrameLayout(context) {

    val radiusPx: Float = cornerRadiusDp * context.resources.displayMetrics.density
    val contentContainer: LinearLayout
    private val glassSurface: GlassworkSurfaceView

    private var liveBackdrop: LiveGlassBackdropSnapshot? = null
    private var opticalState: GlassworkOpticalState = if (forceLightGlass == true) {
        GlassworkToneAdapter.defaultLightState()
    } else {
        GlassworkToneAdapter.defaultDarkState()
    }
    private var lastLightInkChoice: Boolean? = if (forceLightGlass == true) false else true
    private var lastToneSampleMs: Long = 0L
    private var lastAppliedPrimaryInk: Int = opticalState.primaryInkColor
    private val tempRect = RectF()

    var onAdaptiveInkChanged: ((primaryInk: Int, secondaryInk: Int, isDarkGlass: Boolean) -> Unit)? = null

    init {
        clipChildren = false
        clipToPadding = false
        elevation = context.dp(10).toFloat()

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = radiusPx.coerceAtMost(minOf(view.width, view.height) * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        clipToOutline = true

        val heightLp = if (fillHeight) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT

        // Layer 1: Live GPU AGSL Glasswork Optical Refraction + Rim Light + Bevel
        glassSurface = GlassworkSurfaceView(context)
        addView(glassSurface, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Layer 2: Foreground crisp icon/label content column
        contentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        addView(contentContainer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightLp))
    }

    /**
     * Feeds a fresh live backdrop snapshot into the AGSL refraction shader and updates
     * wallpaper-adaptive ink/tint smoothly (~5 Hz tone check, ~17 Hz live refraction).
     */
    fun updateLiveBackdrop(snapshot: LiveGlassBackdropSnapshot) {
        liveBackdrop = snapshot
        if (visibility != View.VISIBLE || width <= 0 || height <= 0) return

        val nowMs = System.currentTimeMillis()
        if (nowMs - lastToneSampleMs >= 220L) {
            lastToneSampleMs = nowMs
            computeRectInParent(tempRect)
            val patch = GlassworkToneAdapter.sampleBackdropPatch(snapshot.toneBitmap, tempRect, snapshot.videoRectInRoot)
            val target = GlassworkToneAdapter.computeOpticalState(patch, lastLightInkChoice, forceLightGlass)
            lastLightInkChoice = target.isDarkGlass
            // Smooth exponential blend of tintAlpha/luminance so light/dark transitions glide like glass.css 620ms ease!
            opticalState = if (target.isDarkGlass == opticalState.isDarkGlass) {
                target.copy(
                    tintAlpha = opticalState.tintAlpha * 0.65f + target.tintAlpha * 0.35f,
                    keepSat = opticalState.keepSat * 0.65f + target.keepSat * 0.35f,
                    backdropLuminance = opticalState.backdropLuminance * 0.65f + target.backdropLuminance * 0.35f
                )
            } else {
                target
            }
            if (opticalState.primaryInkColor != lastAppliedPrimaryInk) {
                lastAppliedPrimaryInk = opticalState.primaryInkColor
                applyInkToChildren(contentContainer, opticalState.primaryInkColor, opticalState.secondaryInkColor)
                onAdaptiveInkChanged?.invoke(
                    opticalState.primaryInkColor,
                    opticalState.secondaryInkColor,
                    opticalState.isDarkGlass
                )
            }
        }
        glassSurface.invalidate()
    }

    fun invalidateGlassOptics() {
        glassSurface.invalidate()
    }

    fun currentPrimaryInk(): Int = opticalState.primaryInkColor

    private fun computeRectInParent(out: RectF) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sx = scaleX
        val sy = scaleY
        val px = pivotX
        val py = pivotY
        val leftEdge = left + translationX + px * (1f - sx)
        val topEdge = top + translationY + py * (1f - sy)
        out.set(leftEdge, topEdge, leftEdge + w * sx, topEdge + h * sy)
    }

    private fun applyInkToChildren(group: ViewGroup, primaryInk: Int, secondaryInk: Int) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            when (child) {
                is FlatIconView -> {
                    if (child.tag != "preserveTint") {
                        child.setTint(primaryInk)
                    }
                }
                is TextView -> {
                    if (child.tag != "preserveTint") {
                        child.setTextColor(if (child.tag == "secondaryInk") secondaryInk else primaryInk)
                    }
                }
                is ViewGroup -> applyInkToChildren(child, primaryInk, secondaryInk)
            }
        }
    }

    private inner class GlassworkSurfaceView(context: Context) : View(context) {
        private val agslRenderer: GlassworkAgslRenderer? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try { GlassworkAgslRenderer() } catch (_: Throwable) { null }
            } else null

        private val drawRectInRoot = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 1f || h <= 1f) return
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val effectiveRadius = radiusPx.coerceAtMost(minOf(w, h) * 0.5f)
            computeRectInParent(drawRectInRoot)

            val snap = liveBackdrop
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslRenderer != null && snap != null && !snap.bitmap.isRecycled) {
                agslRenderer.drawGlass(
                    canvas = canvas,
                    viewW = w,
                    viewH = h,
                    radiusPx = effectiveRadius,
                    density = density,
                    viewRectInRoot = drawRectInRoot,
                    backdrop = snap,
                    optical = opticalState,
                    depthRatio = depthRatio,
                    bendStrength = bendStrength,
                    dispersion = dispersion,
                    zoomFactor = zoomFactor,
                    rimShineOverride = rimShineOverride
                )
            } else {
                GlassworkLegacyCanvasRenderer.drawGlass(
                    canvas = canvas,
                    viewW = w,
                    viewH = h,
                    radiusPx = effectiveRadius,
                    density = density,
                    viewRectInRoot = drawRectInRoot,
                    backdrop = snap,
                    optical = opticalState
                )
            }
        }
    }

    companion object {
        /**
         * Physical Jetpack Spring press interaction (no stiff linear easing!).
         */
        fun attachLiquidPressEffect(target: View, pressedScale: Float = 0.87f) {
            val springX = SpringAnimation(target, DynamicAnimation.SCALE_X, 1f).apply {
                spring = SpringForce(1f).apply {
                    stiffness = SpringForce.STIFFNESS_MEDIUM
                    dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
                }
            }
            val springY = SpringAnimation(target, DynamicAnimation.SCALE_Y, 1f).apply {
                spring = SpringForce(1f).apply {
                    stiffness = SpringForce.STIFFNESS_MEDIUM
                    dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
                }
            }
            target.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        springX.animateToFinalPosition(pressedScale)
                        springY.animateToFinalPosition(pressedScale)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        springX.animateToFinalPosition(1f)
                        springY.animateToFinalPosition(1f)
                    }
                }
                false
            }
        }

        /**
         * Helper to calculate exact Left-50% & Right-100% Liquid Glass panel heights (unit-testable!).
         */
        fun computeAsymmetricRailHeights(rootHeightPx: Int, verticalMarginPx: Int): Pair<Int, Int> {
            val rightFullH = (rootHeightPx - verticalMarginPx * 2).coerceAtLeast(160)
            val leftBottomHalfH = ((rootHeightPx * 0.50f).toInt() - verticalMarginPx).coerceIn(140, rightFullH)
            return leftBottomHalfH to rightFullH
        }

        data class LeftShortcutLayoutSpec(
            val widthPx: Int,
            val heightPx: Int,
            val leftMarginPx: Int,
            val bottomMarginPx: Int,
            val isCompactMode: Boolean
        )

        /**
         * Computes the ideal symmetric side margin so both left & right Liquid Glass rails sit
         * centered inside phone landscape pillarboxes (with exact mirror symmetry!) and cleanly inset on tablets.
         */
        fun computeSymmetricSideMarginPx(
            rootWidthPx: Int,
            rootHeightPx: Int,
            railWidthPx: Int,
            isTablet: Boolean,
            density: Float
        ): Int {
            val d = density.coerceAtLeast(1f)
            val minMargin = (12f * d).toInt()
            if (isTablet || rootWidthPx <= 0 || rootHeightPx <= 0) return minMargin
            // Reference 16:9 PC desktop width fitted into landscape phone screen
            val desktop16x9W = (rootHeightPx * (16f / 9f)).toInt()
            val sideBarW = ((rootWidthPx - desktop16x9W) / 2).coerceAtLeast(0)
            if (sideBarW <= railWidthPx + minMargin * 2) return minMargin
            val maxMargin = (20f * d).toInt()
            return ((sideBarW - railWidthPx) / 2).coerceIn(minMargin, maxMargin)
        }

        /**
         * Adaptive Left Liquid Glass Shortcut Panel Geometry:
         * - 3 or 4 shortcuts: keeps lower-50% height and camera-cutout-clearing horizontal offset.
         * - 1 or 2 shortcuts: keeps the EXACT SAME width, bottom margin, and symmetric side margin as
         *   the right Liquid Glass rail (centered in the side strip, NOT hugging the phone edge!), while
         *   sizing its top edge right outside the bottom of the camera punch-hole for the most natural fit!
         */
        fun computeLeftShortcutLayout(
            rootHeightPx: Int,
            shortcutCount: Int,
            isTablet: Boolean,
            density: Float,
            cutoutLeftInsetPx: Int,
            cutoutLeftRectBottomPx: Int,
            symmetricEdgeMarginPx: Int = (12f * density.coerceAtLeast(1f)).toInt()
        ): LeftShortcutLayoutSpec {
            val d = density.coerceAtLeast(1f)
            fun dpInt(v: Float): Int = (v * d).toInt()
            val normalMarginV = dpInt(12f)
            val (leftHalfH, _) = computeAsymmetricRailHeights(rootHeightPx, normalMarginV)
            val standardW = dpInt(if (isTablet) 60f else 56f)
            val baseMargin = symmetricEdgeMarginPx.coerceAtLeast(dpInt(10f))

            if (shortcutCount >= 3) {
                return LeftShortcutLayoutSpec(
                    widthPx = standardW,
                    heightPx = leftHalfH,
                    leftMarginPx = maxOf(baseMargin, dpInt(10f) + cutoutLeftInsetPx / 2),
                    bottomMarginPx = normalMarginV,
                    isCompactMode = false
                )
            }

            // 1 or 2 shortcuts: top edge sits right OUTSIDE the bottom of the camera punch-hole!
            val cameraClearTop = if (cutoutLeftRectBottomPx > 0) {
                cutoutLeftRectBottomPx + dpInt(4f)
            } else {
                (rootHeightPx * 0.55f).toInt() + dpInt(4f)
            }
            val naturalHeightBelowCamera = (rootHeightPx - normalMarginV - cameraClearTop)
                .coerceIn(dpInt(124f), leftHalfH)
            val finalH = if (shortcutCount <= 1) {
                minOf(naturalHeightBelowCamera, dpInt(136f))
            } else {
                naturalHeightBelowCamera
            }

            return LeftShortcutLayoutSpec(
                widthPx = standardW,
                heightPx = finalH,
                leftMarginPx = baseMargin,
                bottomMarginPx = normalMarginV,
                isCompactMode = true
            )
        }
    }
}
