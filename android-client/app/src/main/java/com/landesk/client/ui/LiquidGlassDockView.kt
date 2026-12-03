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

/**
 * kubai087/glasswork Liquid Glass Bottom Navigation Dock for HomeActivity:
 * - Real GPU AGSL RuntimeShader refracting live scrolling PC wallpaper cards directly beneath the dock
 *   (thick curved rim inward bend + ±15% RGB chromatic prism split + 2dp crystal micro-blur + 180% vibrancy!)
 * - Jetpack Physics SpringAnimation gliding raised glass droplet lens behind the active tab
 * - Tactile spring icon pop on tab selection
 */
class LiquidGlassDockView(
    context: Context,
    private val items: List<Pair<FlatIcon, String>>,
    private val onTabSelected: (Int) -> Unit
) : FrameLayout(context) {

    private val activeColor = Color.parseColor("#007AFF")
    private val inactiveColor = Color.parseColor("#475569")

    private val radiusPx = context.dp(32).toFloat()
    private val glassBackdropView: DockGlassSurfaceView
    private val lensView: LiquidLensView
    private val tabsRow: LinearLayout

    private val tabContainers = mutableListOf<LinearLayout>()
    private val iconViews = mutableListOf<FlatIconView>()
    private val labelViews = mutableListOf<TextView>()

    private var selectedIndex = 0
    private var isLaidOutOnce = false
    private var liveBackdrop: LiveGlassBackdropSnapshot? = null
    private var opticalState: GlassworkOpticalState = GlassworkToneAdapter.defaultLightState()

    private val lensSpringX: SpringAnimation
    private val lensStretchX: SpringAnimation
    private val lensSquashY: SpringAnimation

    init {
        clipChildren = false
        clipToPadding = false
        elevation = context.dp(12).toFloat()

        val pillContainer = FrameLayout(context).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            clipToOutline = true
        }
        addView(pillContainer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Layer 1: Live Glasswork AGSL Optical Refracting Glass Shell
        glassBackdropView = DockGlassSurfaceView(context)
        pillContainer.addView(glassBackdropView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Layer 2: Gliding Refractive Glass Droplet Lens behind active tab
        lensView = LiquidLensView(context)
        val padH = context.dp(6)
        val padV = context.dp(5)
        pillContainer.addView(lensView, LayoutParams(context.dp(96), ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = padV
            bottomMargin = padV
            leftMargin = padH
        })

        lensSpringX = SpringAnimation(lensView, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring = SpringForce(0f).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
            }
            addUpdateListener { _, _, _ -> lensView.invalidate() }
        }
        lensStretchX = SpringAnimation(lensView, DynamicAnimation.SCALE_X, 1f).apply {
            spring = SpringForce(1f).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
            }
        }
        lensSquashY = SpringAnimation(lensView, DynamicAnimation.SCALE_Y, 1f).apply {
            spring = SpringForce(1f).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
            }
        }

        // Layer 3: Foreground tab buttons
        tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        items.forEachIndexed { idx, (icon, label) ->
            val tabBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(idx, animate = true, notify = true) }
                LiquidGlassCapsuleView.attachLiquidPressEffect(this, 0.91f)
            }
            val iconView = FlatIconView(context, icon, inactiveColor, 1.85f)
            val labelTv = TextView(context).apply {
                text = label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(3), 0, 0)
            }
            tabBox.addView(iconView, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
            tabBox.addView(labelTv)
            tabContainers.add(tabBox)
            iconViews.add(iconView)
            labelViews.add(labelTv)
            tabsRow.addView(tabBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        pillContainer.addView(tabsRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        applyTabVisualColors(animatePop = false)
    }

    fun updateLiveBackdrop(snapshot: LiveGlassBackdropSnapshot) {
        liveBackdrop = snapshot
        if (width > 0 && height > 0) {
            val dockRect = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            val patch = GlassworkToneAdapter.sampleBackdropPatch(snapshot.bitmap, dockRect, snapshot.videoRectInRoot)
            opticalState = GlassworkToneAdapter.computeOpticalState(patch, previousLightInk = false, forceLightGlass = true)
            glassBackdropView.invalidate()
            lensView.invalidate()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val innerW = (right - left) - context.dp(12)
        if (innerW > 0 && items.isNotEmpty()) {
            val slotW = innerW / items.size
            val lp = lensView.layoutParams as LayoutParams
            if (lp.width != slotW) {
                lp.width = slotW
                lensView.layoutParams = lp
            }
            if (!isLaidOutOnce) {
                isLaidOutOnce = true
                lensView.translationX = (selectedIndex * slotW).toFloat()
            } else if (!lensSpringX.isRunning) {
                lensView.translationX = (selectedIndex * slotW).toFloat()
            }
        }
    }

    fun selectTab(index: Int, animate: Boolean = true, notify: Boolean = false) {
        if (index !in items.indices) return
        val changed = index != selectedIndex
        selectedIndex = index
        applyTabVisualColors(animatePop = animate && changed)
        moveLensTo(index, animate && isLaidOutOnce)
        if (notify) onTabSelected(index)
    }

    private fun applyTabVisualColors(animatePop: Boolean) {
        for (i in items.indices) {
            val active = i == selectedIndex
            val col = if (active) activeColor else inactiveColor
            iconViews[i].setTint(col)
            labelViews[i].setTextColor(col)
            iconViews[i].alpha = if (active) 1f else 0.78f
            labelViews[i].alpha = if (active) 1f else 0.82f
            if (active && animatePop) {
                iconViews[i].scaleX = 0.82f
                iconViews[i].scaleY = 0.82f
                SpringAnimation(iconViews[i], DynamicAnimation.SCALE_X, 1f).apply {
                    spring = SpringForce(1f).apply {
                        stiffness = SpringForce.STIFFNESS_MEDIUM
                        dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
                    }
                    start()
                }
                SpringAnimation(iconViews[i], DynamicAnimation.SCALE_Y, 1f).apply {
                    spring = SpringForce(1f).apply {
                        stiffness = SpringForce.STIFFNESS_MEDIUM
                        dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
                    }
                    start()
                }
            }
        }
    }

    private fun moveLensTo(index: Int, animate: Boolean) {
        val innerW = width - context.dp(12)
        if (innerW <= 0 || items.isEmpty()) return
        val slotW = innerW.toFloat() / items.size
        val targetX = index * slotW

        if (!animate) {
            lensSpringX.cancel()
            lensView.translationX = targetX
            lensView.scaleX = 1f
            lensView.scaleY = 1f
            return
        }

        // Physical liquid-droplet glide + organic momentary horizontal stretch
        lensView.scaleX = 1.12f
        lensView.scaleY = 0.92f
        lensStretchX.animateToFinalPosition(1f)
        lensSquashY.animateToFinalPosition(1f)
        lensSpringX.animateToFinalPosition(targetX)
    }

    private inner class DockGlassSurfaceView(context: Context) : View(context) {
        private val agslRenderer: GlassworkAgslRenderer? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try { GlassworkAgslRenderer() } catch (_: Throwable) { null }
            } else null

        private val rectInRoot = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 1f || h <= 1f) return
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            rectInRoot.set(
                this@LiquidGlassDockView.left.toFloat(),
                this@LiquidGlassDockView.top.toFloat(),
                this@LiquidGlassDockView.right.toFloat(),
                this@LiquidGlassDockView.bottom.toFloat()
            )
            val snap = liveBackdrop
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslRenderer != null && snap != null && !snap.bitmap.isRecycled) {
                agslRenderer.drawGlass(
                    canvas = canvas,
                    viewW = w,
                    viewH = h,
                    radiusPx = radiusPx.coerceAtMost(h * 0.5f),
                    density = density,
                    viewRectInRoot = rectInRoot,
                    backdrop = snap,
                    optical = opticalState,
                    depthRatio = GlisseOpticsPreset.DOCK_DEPTH_RATIO,
                    bendStrength = GlisseOpticsPreset.DOCK_BEND,
                    dispersion = GlisseOpticsPreset.DOCK_DISPERSION,
                    zoomFactor = GlisseOpticsPreset.DOCK_ZOOM,
                    rimShineOverride = GlisseOpticsPreset.LIGHT_RIM_SHINE
                )
            } else {
                GlassworkLegacyCanvasRenderer.drawGlass(
                    canvas = canvas,
                    viewW = w,
                    viewH = h,
                    radiusPx = radiusPx.coerceAtMost(h * 0.5f),
                    density = density,
                    viewRectInRoot = rectInRoot,
                    backdrop = snap,
                    optical = opticalState
                )
            }
        }
    }

    private inner class LiquidLensView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = RectF()
        private val sheenRect = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val dp1 = context.dp(1).toFloat()
            val r = h * 0.5f

            // Glisse TabBar active selection droplet pill: crystal translucent dome + crisp dual specular rim!
            rect.set(dp1 * 0.8f, dp1 * 0.8f, w - dp1 * 0.8f, h - dp1 * 0.8f)
            fillPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.parseColor("#B5FFFFFF"),
                    Color.parseColor("#320091FF"),
                    Color.parseColor("#24FFFFFF")
                ),
                floatArrayOf(0f, 0.54f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, r, r, fillPaint)

            // Glisse curved upper optical meniscus sheen
            sheenRect.set(dp1 * 4f, dp1 * 1.2f, w - dp1 * 4f, h * 0.42f)
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h * 0.42f,
                intArrayOf(Color.parseColor("#E6FFFFFF"), Color.TRANSPARENT),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(sheenRect, r, r, sheenPaint)

            // Glisse signature top-left bright + bottom-right balanced specular rim catch
            strokePaint.strokeWidth = dp1 * 1.25f
            strokePaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(Color.parseColor("#FCFFFFFF"), Color.parseColor("#3D0091FF"), Color.parseColor("#B8FFFFFF")),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }
    }
}
