package com.minitv.live.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView

/**
 * 按视频宽高比自适应的 SurfaceView。
 *
 * 为什么不用 TextureView：TextureView 需要把每一帧从 SurfaceTexture 拷到
 * GPU 纹理再合成，4K 下多一次全幅拷贝，弱 SoC 上容易掉帧。SurfaceView 的 buffer
 * 由硬件合成器直接上屏。这里只负责算 letterbox 后的显示矩形。
 */
class AspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs) {

    var videoAspect: Float = 16f / 9f
        set(value) {
            if (value > 0.1f && value != field) {
                field = value
                requestLayout()
            }
        }

    private var fixedOnce = false

    /**
     * 屏幕足够大时，把 surface buffer 拉成源分辨率，
     * 避免解码器先降到 1080p 再被合成器放大（画质损失）。
     * 只做一次，避免播放中重建 surface 造成闪黑。
     *
     * 只有屏幕本身够大才值得这么做：在 720p/1080p 屏上把 buffer 拉到 4K，
     * 等于让合成器每帧多缩放一次，既没有画质收益，部分 GPU 还会因此把
     * 上层 UI（抽屉、OSD）合成错位。
     */
    fun applySourceSize(width: Int, height: Int) {
        if (fixedOnce) return
        if (width < 1920 || height < 1000) return
        val screenW = resources.displayMetrics.widthPixels
        if (screenW < width) return
        try {
            holder.setFixedSize(width, height)
            fixedOnce = true
        } catch (e: Throwable) {
            // 个别 ROM 不支持该尺寸，保持默认
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (w <= 0 || h <= 0) {
            setMeasuredDimension(w, h)
            return
        }
        var outW = w
        var outH = (w / videoAspect).toInt()
        if (outH > h) {
            outH = h
            outW = (h * videoAspect).toInt()
        }
        setMeasuredDimension(outW, outH)
    }
}
