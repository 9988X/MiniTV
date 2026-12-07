package com.minitv.live.ui

import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.widget.TextViewCompat

/**
 * 台标位使用透明背景，等比显示 tvg-logo 图片，缺图时以白色文字占位。
 */

internal fun applyChannelLogo(tv: TextView, iv: ImageView?, name: String?, logoUrl: String?, maxTextSizeSp: Int = 64) {
    if (name.isNullOrBlank()) {
        tv.text = ""
        tv.visibility = View.GONE
        iv?.setImageDrawable(null)
        iv?.visibility = View.GONE
        // 清掉 tag，否则之前那张台的加载结果回来时会盖到空占位上
        iv?.tag = null
        return
    }
    tv.text = logoLetter(name)
    // 白字直接浮在播放器面板上，避免缺失台标时出现突兀的色块。
    tv.background = null
    tv.setTextColor(0xFFFFFFFF.toInt())
    tv.setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
    // 占位文字按各处台标容器的大小自动调整字号。
    TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
        tv, 14, maxTextSizeSp, 2, TypedValue.COMPLEX_UNIT_SP
    )
    tv.visibility = View.VISIBLE
    // 网络图到位就盖住文字占位；超时 / 404 就一直显示这个字母
    if (iv != null) LogoLoader.load(logoUrl, iv, tv)
}

/**
 * 挑一个字做台标占位：
 *   CCTV5 体育 → 5        （数字前面没有中文，取号码）
 *   广东卫视 4K → 广       （数字前有中文，取中文首字，免得所有卫视都显示「4」）
 *   4K 超高清 → 4
 */
private fun logoLetter(name: String): String {
    val firstDigit = name.indexOfFirst { it in '0'..'9' }
    if (firstDigit >= 0) {
        val cjkBefore = name.substring(0, firstDigit).any { it.code in 0x4E00..0x9FFF }
        if (!cjkBefore) {
            var end = firstDigit
            while (end < name.length && name[end] in '0'..'9') end++
            return name.substring(firstDigit, end)
        }
    }
    name.firstOrNull { it.code in 0x4E00..0x9FFF }?.let { return it.toString() }
    return name.take(1)
}
