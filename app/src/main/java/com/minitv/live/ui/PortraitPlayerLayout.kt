package com.minitv.live.ui

import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_DISMISS
import com.minitv.live.R
import kotlin.math.abs
import kotlin.math.roundToInt

internal class PortraitPlayerLayout(
    private val layer: View,
    private val video: FrameLayout,
    private val surface: AspectSurfaceView,
    closeOsd: () -> Unit,
    private val closeDrawer: () -> Unit,
    private val closeInfo: () -> Unit,
    closeSettings: () -> Unit
) {
    private val videoUi: View = layer.findViewById(R.id.portraitVideoUi)
    private val osd: View = layer.findViewById(R.id.osdPanel)
    private val toast: View = layer.findViewById(R.id.tvToast)
    private val digitHud: View = layer.findViewById(R.id.digitHud)
    private val settings: View = layer.findViewById(R.id.settingsLayer)
    private val drawer: View = layer.findViewById(R.id.drawer)
    private val info: View = layer.findViewById(R.id.infoPanel)
    private var insets = Insets.NONE
    private var osdOpen = false
    private var sheet: View? = null
    private var closingSettings = false
    private var closingSheet: View? = null
    private var centerOffset = 0f
    private var sheetDistance = 0f

    val settingsDismissing: Boolean get() = closingSettings
    fun isDismissing(panel: View): Boolean = closingSheet === panel

    init {
        for (panel in listOf(osd, drawer, info)) {
            panel.background.mutate().alpha = PANEL_BACKGROUND_ALPHA
        }
        digitHud.background = rounded(0xEB0D1117.toInt(), 10)
        toast.background = rounded(0xED1C222B.toInt(), 4)
        layer.findViewById<View>(R.id.portraitSettingsGrip).background = rounded(0xFF4A4A4A.toInt(), 2)
        bindHandle(osd, closeOsd) { osdOpen }
        bindHandle(drawer, closeDrawer)
        bindHandle(info, closeInfo)

        val header = settings.findViewById<View>(R.id.portraitSettingsHeader)
        ViewCompat.replaceAccessibilityAction(header, ACTION_DISMISS, "关闭设置") { _, _ -> closeSettings(); true }
        var startX = 0f
        var startY = 0f
        header.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                }
                MotionEvent.ACTION_UP -> {
                    val dx = abs(event.rawX - startX)
                    val dy = abs(event.rawY - startY)
                    if (dy >= dp(60) && dy > dx * 1.5f) closeSettings()
                }
            }
            true
        }
        layer.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) position()
        }
        ViewCompat.setOnApplyWindowInsetsListener(layer) { _, windowInsets ->
            val safe = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            if (insets != safe) {
                insets = safe
                position()
            }
            windowInsets
        }
        ViewCompat.requestApplyInsets(layer)
    }

    /** 视频槽保持 16:9，移动槽的位置不改变解码输出尺寸。 */
    private fun position() {
        if (layer.width == 0 || layer.height == 0) return
        val left = insets.left
        val top = insets.top
        val right = insets.right
        val bottom = insets.bottom
        val width = (layer.width - left - right).coerceAtLeast(0)
        val videoHeight = (width * 9 / 16).coerceAtMost((layer.height - top - bottom).coerceAtLeast(0))
        val sheetTop = top + videoHeight
        centerOffset = ((layer.height - videoHeight) / 2 - top).coerceAtLeast(0).toFloat()
        sheetDistance = (layer.height - sheetTop).toFloat()

        for (view in listOf<View>(video, videoUi)) {
            view.frameLayout { height = videoHeight; setMargins(left, top, right, 0) }
        }
        for (panel in listOf(drawer, info)) {
            panel.frameLayout { topMargin = sheetTop }
            panel.setPadding(left, 0, right, bottom)
        }
        settings.setPadding(left, top, right, bottom)
        osd.setPadding(left, 0, right, bottom)
        positionOsd()
        toast.frameLayout { bottomMargin = bottom + dp(64) }
        if (closingSheet == null) moveVideo(animate = false)
    }

    fun positionOsd() {
        if (layer.height == 0) return
        val slotHeight = video.layoutParams.height
        val pictureBottom = if (video.height == slotHeight && surface.height > 0) surface.bottom else slotHeight
        // OSD 接在居中画面的下沿，独立于会移动视频的频道列表和信息卡。
        val top = (insets.top + centerOffset.roundToInt() + pictureBottom).coerceIn(0, layer.height)
        if ((osd.layoutParams as FrameLayout.LayoutParams).topMargin != top) {
            osd.frameLayout { topMargin = top }
        }
    }

    fun setOsd(show: Boolean, animate: Boolean) {
        if (show == osdOpen && animate) return
        osdOpen = show
        osd.animate().cancel()
        osd.importantForAccessibility = if (show) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val distance = (layer.height - (osd.layoutParams as FrameLayout.LayoutParams).topMargin).coerceAtLeast(0)
        if (!animate || distance == 0) {
            osd.translationY = 0f
            osd.visibility = if (show) View.VISIBLE else View.GONE
        } else if (show) {
            if (osd.visibility != View.VISIBLE) osd.translationY = distance.toFloat()
            osd.visibility = View.VISIBLE
            osd.animate().translationY(0f).setDuration(TRANSITION_MS).start()
        } else {
            osd.animate().translationY(distance.toFloat()).setDuration(TRANSITION_MS).withEndAction {
                osd.visibility = View.GONE
                osd.translationY = 0f
            }.start()
        }
    }

    fun showSheet(panel: View, animate: Boolean) {
        if (sheet === panel) return
        sheet = panel
        moveVideo(animate)
        panel.animate().cancel()
        if (closingSheet === panel) closingSheet = null
        panel.translationY = if (animate) sheetDistance else 0f
        if (animate) panel.animate().translationY(0f).setDuration(TRANSITION_MS).start()
    }

    fun hideSheet(panel: View, animate: Boolean, onClosed: () -> Unit) {
        if (closingSheet === panel && animate) return
        panel.animate().cancel()
        if (sheet === panel) sheet = null
        moveVideo(animate)
        val finish = {
            closingSheet = null
            onClosed()
            panel.translationY = 0f
        }
        if (animate && sheetDistance > 0f) {
            closingSheet = panel
            panel.animate().translationY(sheetDistance).setDuration(TRANSITION_MS)
                .withEndAction(finish).start()
        } else {
            finish()
        }
    }

    fun showSettings() {
        resetSettingsAnimation()
        videoUi.visibility = View.INVISIBLE
    }

    fun resetSettingsAnimation() {
        settings.animate().cancel()
        closingSettings = false
        settings.translationY = 0f
        videoUi.visibility = View.VISIBLE
    }

    fun hideSettings(onClosed: () -> Unit) {
        if (closingSettings) return
        closingSettings = true
        settings.animate().translationY(layer.height.toFloat()).setDuration(TRANSITION_MS)
            .withEndAction {
                onClosed()
                resetSettingsAnimation()
            }.start()
    }

    fun detach() {
        for (view in listOf(video, videoUi, osd, drawer, info, settings)) {
            view.animate().cancel()
            view.translationY = 0f
        }
        video.frameLayout { height = FrameLayout.LayoutParams.MATCH_PARENT; setMargins(0, 0, 0, 0) }
    }

    private fun moveVideo(animate: Boolean) {
        val target = if (sheet == null) centerOffset else 0f
        for (view in listOf(video, videoUi)) {
            view.animate().cancel()
            if (animate) view.animate().translationY(target).setDuration(TRANSITION_MS).start()
            else view.translationY = target
        }
    }

    private fun bindHandle(panel: View, close: () -> Unit, isOpen: () -> Boolean = { sheet === panel }) {
        val handle = panel.findViewById<View>(R.id.portraitSheetHandle)
        val slop = ViewConfiguration.get(handle.context).scaledTouchSlop
        ViewCompat.replaceAccessibilityAction(handle, ACTION_DISMISS, "关闭面板") { _, _ -> close(); true }
        var startX = 0f
        var startY = 0f
        var tracker: VelocityTracker? = null
        handle.setOnTouchListener { _, event ->
            if (!isOpen()) {
                tracker?.recycle()
                tracker = null
                handle.isPressed = false
                return@setOnTouchListener false
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                tracker?.recycle()
                tracker = VelocityTracker.obtain()
                panel.animate().cancel()
                handle.isPressed = true
                startX = event.rawX
                startY = event.rawY - panel.translationY
            }
            val velocity = tracker ?: return@setOnTouchListener true
            val sample = MotionEvent.obtain(event)
            sample.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            velocity.addMovement(sample)
            sample.recycle()

            val dy = event.rawY - startY
            val dx = abs(event.rawX - startX)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> panel.translationY = dy.coerceIn(0f, panel.height.toFloat())
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    velocity.computeCurrentVelocity(1000)
                    val dismiss = event.actionMasked == MotionEvent.ACTION_UP && dy > slop && dy > dx &&
                        (dy > dp(60) || velocity.yVelocity > dp(150))
                    tracker = null
                    velocity.recycle()
                    handle.isPressed = false
                    if (dismiss) close()
                    else panel.animate().translationY(0f).setDuration(TRANSITION_MS).start()
                }
            }
            true
        }
    }

    private fun View.frameLayout(change: FrameLayout.LayoutParams.() -> Unit) {
        layoutParams = (layoutParams as FrameLayout.LayoutParams).apply(change)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int) = (value * layer.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val PANEL_BACKGROUND_ALPHA = 102 // 60% 透明度
        const val TRANSITION_MS = 180L
    }
}
