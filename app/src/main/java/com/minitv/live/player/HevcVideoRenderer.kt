package com.minitv.live.player

import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.view.Display
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.minitv.live.util.DeviceCaps
import com.minitv.live.util.HevcProbe
import com.minitv.live.util.WsaHevc

@UnstableApi
internal class HevcVideoRenderer(
    private val appContext: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedVideoJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    private val allowLevelFallback: Boolean
) : MediaCodecVideoRenderer(
    appContext, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs,
    enableDecoderFallback, eventHandler, eventListener,
    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
) {
    @Suppress("DEPRECATION")
    private val wsaSdrOutput = WsaHevc.enabled &&
        appContext.getSystemService(WindowManager::class.java)?.defaultDisplay?.hdrCapabilities
            ?.supportedHdrTypes?.contains(Display.HdrCapabilities.HDR_TYPE_HLG) == false

    /**
     * 实测能解 4K、但能力表低报的设备才放宽。
     * 限定非电视（无 LEANBACK）：电视端沿用原有选轨逻辑，行为零改动；WSA 走自己的分支。
     */
    private val verified4kByProbe: Boolean
        get() {
            if (WsaHevc.enabled ||
                appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            ) return false
            // 实测通过，或能力表自己就声明到 4K（如麒麟 960 的 4096×2304），
            // 都允许真实 4K 流进入试播，避免选轨阶段误判死。
            val caps = DeviceCaps.get()
            return HevcProbe.canDecode4kMain() ||
                (caps.hevcHw && caps.hevcMaxW >= 3840 && caps.hevcMaxH >= 2160)
        }

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int {
        val support = super.supportsFormat(mediaCodecSelector, format)
        val supportLevel = RendererCapabilities.getFormatSupport(support)
        // 能力表低报时 Media3 可能给 EXCEEDS（尺寸/帧率不符）或 UNSUPPORTED_SUBTYPE（profile 未声明），
        // 两种都要给真实流一次试播机会，不能在这里直接判死。
        val canRelax = supportLevel == C.FORMAT_EXCEEDS_CAPABILITIES ||
            (verified4kByProbe && supportLevel == C.FORMAT_UNSUPPORTED_SUBTYPE)
        if (!format.isClearHevc() || !canRelax) return support
        val decoders = mediaCodecSelector.getDecoderInfos(MimeTypes.VIDEO_H265, false, false)
        val decoder = findTrialDecoder(decoders, format) ?: return support
        val isWsaDecoder = WsaHevc.isDecoder(decoder.name)
        val adaptiveSupport = when {
            !isWsaDecoder -> RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
            decoder.adaptive -> RendererCapabilities.ADAPTIVE_SEAMLESS
            else -> RendererCapabilities.ADAPTIVE_NOT_SEAMLESS
        }

        return RendererCapabilities.create(
            C.FORMAT_HANDLED,
            adaptiveSupport,
            RendererCapabilities.TUNNELING_NOT_SUPPORTED,
            RendererCapabilities.HARDWARE_ACCELERATION_SUPPORTED,
            if (isWsaDecoder && decoder === decoders.first()) RendererCapabilities.DECODER_SUPPORT_PRIMARY
            else RendererCapabilities.DECODER_SUPPORT_FALLBACK
        )
    }

    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean
    ): List<MediaCodecInfo> {
        val decoders = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
        if (decoders.size < 2 || requiresSecureDecoder || !format.isClearHevc()) {
            return decoders
        }
        if (decoders.any { it.isFormatSupported(format) }) return decoders
        val decoder = findTrialDecoder(decoders, format) ?: return decoders
        // Media3 的初始化排序不检查尺寸和帧率，放宽选轨时要让通过这两项的候选先试播。
        return if (decoder === decoders.first()) decoders else listOf(decoder) + decoders.filterNot { it === decoder }
    }

    override fun getMediaCodecConfiguration(
        codecInfo: MediaCodecInfo, format: Format, crypto: MediaCrypto?, codecOperatingRate: Float
    ): MediaCodecAdapter.Configuration {
        val config = super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
        if (Build.VERSION.SDK_INT >= 29 && crypto == null &&
            format.isClearHevc() && codecInfo.isHardwareHevc() && WsaHevc.isDecoder(codecInfo.name)) {
            // 显式提示会触发 Latte 的低报限制。保留原始 VPS/SPS/PPS，让解码器自行解析。
            config.mediaFormat.removeKey(MediaFormat.KEY_PROFILE)
            config.mediaFormat.removeKey(MediaFormat.KEY_LEVEL)
            val color = format.colorInfo
            if (wsaSdrOutput && color?.colorSpace == C.COLOR_SPACE_BT2020 && color.colorTransfer == C.COLOR_TRANSFER_HLG) {
                // WSA 的 SDR 显示器直出 HLG 偏暗。按 SDR 兼容曲线显示，保留 BT.2020 色域、范围和码流。
                config.mediaFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
        // 只有「能力表低报上限、但实测确实能解」的设备才需要去掉宽高提示（让解码器
        // 从码流 SPS 读取）。能力表本身就声明到 4K 的设备（如麒麟 960 的 4096×2304）
        // 不带这个限制，保留宽高反而更接近其它播放器的标准 configure 行为，
        // 去掉可能让 hisi 解码器在 configure 阶段拿不到期望尺寸而失败。
        val caps = DeviceCaps.get()
        val declares4k = caps.hevcHw && caps.hevcMaxW >= 3840 && caps.hevcMaxH >= 2160
        if (Build.VERSION.SDK_INT >= 29 && verified4kByProbe && !declares4k &&
            crypto == null &&
            format.isClearHevc() && codecInfo.isHardwareHevc() &&
            (format.width >= 3840 || format.height >= 2160)) {
            config.mediaFormat.removeKey(MediaFormat.KEY_WIDTH)
            config.mediaFormat.removeKey(MediaFormat.KEY_HEIGHT)
        }
        return config
    }

    private fun Format.isClearHevc() = sampleMimeType == MimeTypes.VIDEO_H265 && drmInitData == null

    private fun MediaCodecInfo.isHardwareHevc() =
        mimeType == MimeTypes.VIDEO_H265 &&
            HevcProbe.isHardwareCodec(name, hardwareAccelerated && !softwareOnly)

    private fun findTrialDecoder(decoders: List<MediaCodecInfo>, format: Format): MediaCodecInfo? {
        // 实测能解 4K 的设备（能力表低报）：去掉尺寸/帧率/码率再判断候选，
        // 让真实 4K 流能进入试播；WSA 与其他设备保持原有判断不变。
        val sizeAndRate = if (verified4kByProbe) {
            format.buildUpon()
                .setCodecs(null)
                .setWidth(Format.NO_VALUE)
                .setHeight(Format.NO_VALUE)
                .setFrameRate(Format.NO_VALUE.toFloat())
                .setPeakBitrate(Format.NO_VALUE)
                .build()
        } else {
            format.buildUpon().setCodecs(null).build()
        }
        val canRelaxLevel = allowLevelFallback && format.width > 0 && format.height > 0
        return decoders.firstOrNull { decoder ->
            decoder.isHardwareHevc() &&
                (WsaHevc.isDecoder(decoder.name) || canRelaxLevel &&
                    (verified4kByProbe || decoder.isFormatFunctionallySupported(format))) &&
                decoder.isFormatSupported(sizeAndRate)
        }
    }
}
