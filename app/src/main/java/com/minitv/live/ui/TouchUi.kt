package com.minitv.live.ui

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

internal fun channelSwipeDelta(dx: Float, dy: Float, verticalOnly: Boolean): Int {
    val horizontal = abs(dx) > abs(dy)
    if (horizontal && verticalOnly) return 0
    return when (val distance = if (horizontal) dx else dy) {
        in -60f..60f -> 0
        else -> if (distance < 0) 1 else -1
    }
}

/**
 * 手机 / 平板的触摸手势，把电视上遥控器的几个动作映射到触屏：
 *
 *   轻触画面        → 显示 / 隐藏 OSD
 *   双击            → 打开 / 关闭频道抽屉
 *   上下滑动        → 上一个 / 下一个频道（对应遥控器的 ↑ ↓）
 *   左右滑动        → 竖屏时也可换台
 *   长按            → 显示 / 隐藏播放信息
 *
 * 只给移动端用，电视端依旧走 dispatchKeyEvent，互不干扰。
 * 面板（抽屉 / 设置 / 播放信息）打开时不吞事件——那些面板自己有可点击的
 * 子控件，手势交给它们，否则点列表会失效。
 */
class TouchUi(
    context: Context,
    private val callbacks: Callback,
    private val blocked: () -> Boolean,
    private val shortcuts: Boolean,
    private val verticalOnly: Boolean
) {

    interface Callback {
        fun onTapToggleOsd()
        fun onDoubleTapToggleDrawer()
        fun onSwipeNext()
        fun onSwipePrev()
        fun onLongPressToggleInfo()
    }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {

        // 面板打开时不在这一层处理，返回 false 让事件继续传给面板里的列表 / 按钮
        private fun passthrough(): Boolean = blocked()

        override fun onDown(e: MotionEvent): Boolean = !passthrough()

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (passthrough()) return false
            if (!shortcuts) callbacks.onTapToggleOsd()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (passthrough()) return false
            callbacks.onTapToggleOsd()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (passthrough()) return false
            callbacks.onDoubleTapToggleDrawer()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (passthrough()) return
            callbacks.onLongPressToggleInfo()
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            if (passthrough() || e1 == null) return false
            val delta = channelSwipeDelta(e2.x - e1.x, e2.y - e1.y, verticalOnly)
            if (delta == 0) return false
            if (delta > 0) callbacks.onSwipeNext() else callbacks.onSwipePrev()
            return true
        }
    }).apply {
        if (!shortcuts) {
            setOnDoubleTapListener(null)
            setIsLongpressEnabled(false)
        }
    }

    /** 挂到视频根布局上。设为 clickable/longClickable 才能稳定收到触摸。 */
    fun attach(view: View) {
        view.setOnClickListener { if (!blocked()) callbacks.onTapToggleOsd() }
        view.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

}
