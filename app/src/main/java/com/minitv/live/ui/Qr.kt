package com.minitv.live.ui

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 文本 → 二维码位图。用的是 zxing 的编码部分（约 500KB 的纯 Java，无反射）。
 *
 * 位图按「一个模块 = 整数个像素」生成（zxing 对目标尺寸取整数倍再放大），
 * 显示端用 fitXY 缩放时模块边缘仍然等宽，手机相机好认。
 */
internal object Qr {

    fun bitmap(text: String): Bitmap? {
        return try {
            val hints = java.util.Hashtable<EncodeHintType, Any>()
            hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.M
            hints[EncodeHintType.MARGIN] = 0
            // 目标尺寸给大一点：zxing 会取「能放下的最大整数倍」放大，不会出现半个模块
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 560, 560, hints)
            val w = m.width
            val h = m.height
            val px = IntArray(w * h)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    px[row + x] = if (m.get(x, y)) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            Bitmap.createBitmap(px, w, h, Bitmap.Config.RGB_565)
        } catch (e: Throwable) {
            null
        }
    }
}
