package com.minitv.live.player

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.minitv.live.player.mp2.Mp2AudioRenderer
import com.minitv.live.util.DeviceCaps
import com.minitv.live.util.HevcProbe
import com.minitv.live.util.WsaHevc

@UnstableApi
internal class PlayerRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>
    ) {
        val isWsa = WsaHevc.enabled
        val isTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val caps = DeviceCaps.get()
        val declares4k = caps.hevcHw && caps.hevcMaxW >= 3840 && caps.hevcMaxH >= 2160
        // 移动端按硬解能力开启试播，麒麟 960 等 Android 9 设备也可能低报 HEVC Profile/Level。
        val allowLevelFallback = !isWsa && if (isTv) {
            Build.VERSION.SDK_INT >= 29
        } else {
            HevcProbe.canDecode4kMain() || declares4k
        }
        if ((isWsa || allowLevelFallback) && extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) {
            out.add(HevcVideoRenderer(
                context, getCodecAdapterFactory(), mediaCodecSelector, allowedVideoJoiningTimeMs,
                enableDecoderFallback, eventHandler, eventListener, allowLevelFallback
            ))
        } else {
            super.buildVideoRenderers(
                context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, allowedVideoJoiningTimeMs, out
            )
        }
    }

    // PCM 缓冲按本应用的直播倍速范围分配。
    override fun buildAudioSink(
        context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioTrackBufferSizeProvider { minBytes, encoding, mode, frameSize, sampleRate, bitrate, maxSpeed ->
            val speed = if (mode == DefaultAudioSink.OUTPUT_MODE_PCM) maxSpeed.coerceAtMost(1.06) else maxSpeed
            DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(
                minBytes, encoding, mode, frameSize, sampleRate, bitrate, speed
            )
        }
        .build()

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        out.add(Mp2AudioRenderer(eventHandler, eventListener, audioSink))
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out
        )
    }
}
