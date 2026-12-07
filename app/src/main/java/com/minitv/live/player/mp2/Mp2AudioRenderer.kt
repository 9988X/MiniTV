package com.minitv.live.player.mp2

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer

/**
 * MP2 音频渲染器：只在 MPEG Layer I/II 上接管，其它音频格式（AAC / MP3 / AC-3 …）
 * 仍然交给默认的 MediaCodecAudioRenderer，走系统解码器。
 *
 * 轨道怎么分：轨道选择器会让每个轨道落到「支持度最高」的渲染器上 ——
 * MP2 在这里返回 FORMAT_HANDLED，在 MediaCodec 渲染器那里是不支持，于是归这里；
 * 其它格式这里返回 FORMAT_UNSUPPORTED_TYPE（最差），自然归 MediaCodec 渲染器。
 */
@UnstableApi
class Mp2AudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink
) : DecoderAudioRenderer<Mp2Decoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "Mp2AudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        val mime = format.sampleMimeType
        val layer = when {
            MimeTypes.AUDIO_MPEG_L2.equals(mime, ignoreCase = true) -> 2
            MimeTypes.AUDIO_MPEG_L1.equals(mime, ignoreCase = true) -> 1
            // 没写明层的 audio/mpeg：看首帧头。Layer III 交给系统（硬解更省电）
            MimeTypes.AUDIO_MPEG.equals(mime, ignoreCase = true) -> layerFromInitData(format)
            else -> return C.FORMAT_UNSUPPORTED_TYPE
        }
        if (layer != 1 && layer != 2) return C.FORMAT_UNSUPPORTED_TYPE
        val pcm = Util.getPcmFormat(
            C.ENCODING_PCM_16BIT,
            format.channelCount.coerceAtLeast(1),
            format.sampleRate.coerceAtLeast(8000)
        )
        return if (sinkSupportsFormat(pcm)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mp2Decoder =
        Mp2Decoder()

    /** 输出格式以实际解出来的 PCM 为准（渲染器在拿到第一块 PCM 之后才调这里）。 */
    override fun getOutputFormat(decoder: Mp2Decoder): Format =
        Util.getPcmFormat(
            C.ENCODING_PCM_16BIT,
            decoder.pcmChannels,
            decoder.pcmSampleRate
        )

    private fun layerFromInitData(format: Format): Int {
        val h = format.initializationData.firstOrNull() ?: return -1
        if (h.size < 2) return -1
        return ((h[1].toInt() and 0xFF) shr 1) and 3
    }
}
