package com.minitv.live.util

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * 开机探测一次硬件解码能力。
 *
 * 只检查硬件解码器，供设备自检和 HEVC 选轨使用。
 */
object DeviceCaps {

    class Caps(
        val hevcHw: Boolean,
        val hevc10bitHw: Boolean,
        val hevcMaxW: Int,
        val hevcMaxH: Int,
        val hevcDecoderName: String?,
        val avcHw: Boolean,
        val soc: String,
        val hasWsaHevcDecoder: Boolean,
        /** 能力表低报、按实测能力兜底的设备（如麒麟 960），自检文案以实际播放为准 */
        val verifiedByProbe: Boolean = false
    ) {
        val hevc10bitLabel: String get() = when {
            hevc10bitHw -> "支持（Main10）"
            hasWsaHevcDecoder -> "可尝试硬解（WSA 能力表未声明）"
            verifiedByProbe -> "可尝试硬解（能力表低报，实测支持）"
            else -> "不支持"
        }

        fun summary(): String =
            "SoC ${soc}\nHEVC 硬解 ${if (hevcHw) "支持 ${hevcMaxW}x${hevcMaxH}" else "不支持"}" +
                "${if (verifiedByProbe) "（按实测 4K 能力）" else ""}" +
                "${if (hevc10bitHw) "（10bit）" else if (hasWsaHevcDecoder || verifiedByProbe) "\nHEVC 10bit $hevc10bitLabel" else ""}\n" +
                "AVC 硬解 ${if (avcHw) "支持" else "不支持"}\n" +
                "解码器 ${hevcDecoderName ?: "-"}"
    }

    @Volatile
    private var cached: Caps? = null

    fun get(): Caps {
        cached?.let { return it }
        val c = probe()
        cached = c
        return c
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        // 华为/麒麟 ROM 会把硬解器误报为 software，只用标志会把 HEVC 硬解判死；
        // 统一走 HevcProbe：非已知软解名一律按硬解保留。
        val claimed = Build.VERSION.SDK_INT >= 29 &&
            (try { info.isHardwareAccelerated } catch (e: Exception) { false })
        return HevcProbe.isHardwareCodec(info.name, claimed)
    }

    private fun probe(): Caps {
        var hevcHw = false
        var hevc10 = false
        var avcHw = false
        var maxW = 0
        var maxH = 0
        var name: String? = null
        var hasWsaHevcDecoder = false

        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                if (!isHardware(info)) continue
                for (type in info.supportedTypes) {
                    if (type != MediaFormat.MIMETYPE_VIDEO_HEVC && type != MediaFormat.MIMETYPE_VIDEO_AVC) continue
                    val caps = try { info.getCapabilitiesForType(type) } catch (e: Exception) { continue }

                    if (type == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                        hevcHw = true
                        if (Build.VERSION.SDK_INT >= 29 && WsaHevc.isDecoder(info.name) &&
                            info.isHardwareAccelerated && !info.isSoftwareOnly) {
                            hasWsaHevcDecoder = true
                        }
                        if (caps.profileLevels.any {
                                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                            }) hevc10 = true
                        try {
                            val vc = caps.videoCapabilities
                            val w = vc.supportedWidths.upper
                            val h = vc.supportedHeights.upper
                            if (w > maxW) { maxW = w; maxH = h }
                            if (name == null) name = info.name
                        } catch (e: Exception) { }
                    } else {
                        avcHw = true
                    }
                }
            }
        } catch (e: Throwable) {
            // 个别盒子 MediaCodecList 会抛异常，降级为「能力未知」，播放时再按错误提示
        }

        // 用真实 4K 格式探测结果兜底能力表：ROM 低报上限/位深但实测能解时，
        // 修正声明，避免自检误报「4K 可能超限」，也避免选轨把 4K 源直接判死。
        // 判据是「解码器能否 configure + start 3840×2160 的 HEVC」，不看机型名。
        var verifiedByProbe = false
        val can4kMain = HevcProbe.canDecode4kMain()
        // 能力表自己就声明到 4K（如本机的 4096×2304）时，上限可信，不必等探测也通过。
        val declares4k = maxW >= 3840 && maxH >= 2160
        if (can4kMain && !hevcHw) {
            hevcHw = true
            verifiedByProbe = true
        }
        if (hevcHw && can4kMain && (maxW < 3840 || maxH < 2160)) {
            maxW = maxOf(maxW, 3840)
            maxH = maxOf(maxH, 2160)
            verifiedByProbe = true
        }
        // 10bit 以实测为准：能力表不声明 Main10 的 ROM 很常见，但实测能 configure 即支持。
        if (hevcHw && !hevc10 && HevcProbe.canDecode4kMain10()) {
            hevc10 = true
            verifiedByProbe = true
        }
        // 8bit 4K 上限由能力表直接声明时，也算验证过，自检不再提示「可能超限」。
        if (hevcHw && declares4k) verifiedByProbe = true

        // 这台 TCL 没写 ro.product.manufacturer，Build 会填字面量 "unknown"，
        // 于是面板上出现「unknown tcl_mt5879_cn」。空值/unknown 一律回退到 BRAND。
        fun clean(v: String?): String =
            v.orEmpty().trim().takeUnless { it.isEmpty() || it.equals("unknown", true) }.orEmpty()

        val soc = listOf(
            clean(Build.MANUFACTURER).ifEmpty { clean(Build.BRAND) },
            clean(Build.MODEL).ifEmpty { clean(Build.DEVICE) }
        ).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "未知机型" }

        return Caps(hevcHw, hevc10, maxW, maxH, name, avcHw, soc, hasWsaHevcDecoder, verifiedByProbe)
    }
}
