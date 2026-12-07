package com.minitv.live.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_DISMISS
import androidx.core.view.doOnLayout
import com.minitv.live.R
import kotlin.math.abs
import kotlin.math.roundToInt

internal class LandscapePlayerLayout(
    private val layer: View,
    private val surface: AspectSurfaceView,
    isTv: Boolean,
    closeDrawer: () -> Unit,
    closeInfo: () -> Unit,
    closeSettings: () -> Unit
) {
    private val drawer: View = layer.findViewById(R.id.drawer)
    private val info: View = layer.findViewById(R.id.infoPanel)
    private val settings: View = layer.findViewById(R.id.settingsLayer)
    private val actions: View = layer.findViewById(R.id.landscapeActions)
    private val digitHud: View = layer.findViewById(R.id.digitHud)
    private val osd: View = layer.findViewById(R.id.osdPanel)
    private val drawerWidth = layer.resources.getDimensionPixelSize(R.dimen.landscape_drawer_width)
    private val infoWidth = layer.resources.getDimensionPixelSize(R.dimen.landscape_info_width)
    private val edge = layer.resources.getDimensionPixelSize(R.dimen.landscape_edge)
    private var cutout = Insets.NONE
    private var side: View? = null
    private var progress = 0f
    private var transition: ValueAnimator? = null
    private var closingPanel = false
    var settingsDismissing = false
        private set

    init {
        // 让 SurfaceView 在侧栏滑入时重算透明区，避免视频遮住侧栏。
        surface.setWillNotDraw(false)
        val drawerHandle = drawer.findViewById<View>(R.id.landscapeHandle)
        val infoHandle = info.findViewById<View>(R.id.landscapeHandle)
        if (isTv) {
            drawerHandle.visibility = View.GONE
            infoHandle.visibility = View.GONE
            settings.findViewById<View>(R.id.landscapeSettingsHandle).visibility = View.GONE
        } else {
            bindDismiss(drawerHandle, rightward = false, closeDrawer)
            bindDismiss(infoHandle, rightward = false, closeInfo)
            bindDismiss(settings.findViewById(R.id.landscapeSettingsHeader), rightward = true, closeSettings)
        }
        ViewCompat.setOnApplyWindowInsetsListener(layer) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            if (safe != cutout) {
                cutout = safe
                drawer.setPadding(safe.left, safe.top, 0, safe.bottom)
                info.setPadding(0, safe.top, safe.right, safe.bottom)
                settings.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                osd.setPadding(edge + safe.left, dp(24), edge + safe.right, dp(16) + safe.bottom)
                resizeOverlays()
                positionDigitHud()
            }
            insets
        }
        ViewCompat.requestApplyInsets(layer)
        layer.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol) resizeOverlays()
            positionPanel()
            positionDigitHud()
        }
    }

    fun isDismissing(panel: View): Boolean = side === panel && closingPanel

    fun showPanel(panel: View, animate: Boolean) {
        side = panel
        closingPanel = false
        positionPanel()
        panel.doOnLayout {
            if (side === panel && !closingPanel) moveTo(1f, animate)
        }
    }

    fun hidePanel(panel: View, animate: Boolean, onClosed: () -> Unit) {
        if (isDismissing(panel) && animate) return
        closingPanel = true
        moveTo(0f, animate) {
            side = null
            closingPanel = false
            onClosed()
            panel.translationX = 0f
        }
    }

    private fun moveTo(target: Float, animate: Boolean, finish: () -> Unit = {}) {
        transition?.removeAllListeners()
        transition?.cancel()
        transition = null
        if (!animate || progress == target) {
            progress = target
            positionPanel()
            finish()
            return
        }
        transition = ValueAnimator.ofFloat(progress, target).apply {
            duration = TRANSITION_MS
            addUpdateListener {
                progress = it.animatedValue as Float
                positionPanel()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
            })
            start()
        }
    }

    private fun positionPanel() {
        val panel = side ?: return
        val offset = panel.layoutParams.width * (1f - progress)
        panel.translationX = if (panel === drawer) -offset else offset
    }

    fun positionDigitHud() {
        if (surface.width == 0 || surface.height == 0 || digitHud.width == 0 || digitHud.height == 0) return
        val inset = dp(12)
        val safeLeft = maxOf(surface.left, cutout.left)
        val safeRight = minOf(surface.right, layer.width - cutout.right)
        val safeTop = maxOf(surface.top, cutout.top)
        val safeBottom = minOf(surface.bottom, layer.height - cutout.bottom)
        val hudScale = minOf(1f, (safeRight - safeLeft).coerceAtLeast(0).toFloat() / (digitHud.width + 2 * inset),
            (safeBottom - safeTop).coerceAtLeast(0).toFloat() / (digitHud.height + 2 * inset))
        digitHud.pivotX = 0f
        digitHud.pivotY = 0f
        digitHud.scaleX = hudScale
        digitHud.scaleY = hudScale
        digitHud.translationX = safeLeft + inset * hudScale
        digitHud.translationY = safeTop + inset * hudScale
    }

    fun showSettings() {
        settings.animate().cancel()
        settingsDismissing = false
        settings.translationX = 0f
    }

    fun hideSettings(onClosed: () -> Unit) {
        if (settingsDismissing) return
        settingsDismissing = true
        settings.animate().translationX(layer.width.toFloat()).setDuration(TRANSITION_MS).withEndAction {
            onClosed()
            showSettings()
        }.start()
    }

    fun detach() {
        transition?.removeAllListeners()
        transition?.cancel()
        settings.animate().cancel()
        surface.setWillNotDraw(true)
    }

    private fun resizeOverlays() {
        val width = (layer.width - cutout.left - cutout.right).coerceAtLeast(0)
        val drawerContent = maxOf(width * 43 / 100, minOf(dp(320), width * 58 / 100))
        val infoContent = maxOf(width * 35 / 100, minOf(dp(250), width / 2))
        resize(drawer, minOf(drawerWidth, drawerContent) + cutout.left)
        resize(info, minOf(infoWidth, infoContent) + cutout.right)
        resize(actions, (width * 41 / 100).coerceIn(dp(184), dp(344)))
    }

    private fun bindDismiss(handle: View, rightward: Boolean, close: () -> Unit) {
        val label = if (rightward) "关闭设置" else "关闭面板"
        ViewCompat.replaceAccessibilityAction(handle, ACTION_DISMISS, label) { _, _ -> close(); true }
        val slop = ViewConfiguration.get(handle.context).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    val distance = if (rightward) dx else dy
                    val cross = if (rightward) dy else dx
                    if (distance >= maxOf(slop, dp(if (rightward) 60 else 24)) && distance > abs(cross) * 1.5f) close()
                }
            }
            true
        }
    }

    private fun resize(view: View, width: Int) {
        if (view.layoutParams.width != width) view.layoutParams = view.layoutParams.apply { this.width = width }
    }

    private fun dp(value: Int) = (value * layer.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TRANSITION_MS = 180L
    }
}
