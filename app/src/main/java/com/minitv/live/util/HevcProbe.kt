package com.minitv.live.util

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface

/**
 * 用真实的 MediaCodec 实例探测 4K HEVC 硬解能力，而不是只看机型名或能力表。
 *
 * 背景：部分 ROM（华为/麒麟、HarmonyOS、WSA 等）的 MediaCodecInfo 会低报
 * supportedWidths / profile / isHardwareAccelerated，但设备实际能硬解 4K。
 * 这里直接拿 3840×2160 的 HEVC 格式去 configure + start 每个候选硬解器，
 * 谁能起来就认为谁支持——这是最接近真实播放的判据。
 *
 * 重要：华为 hisi 等硬解器 configure 时 surface 不能为 null，否则会直接抛异常，
 * 这与「能否解码 4K」无关。探测必须提供一个真实 Surface，否则会误判成不支持。
 *
 * 探测在后台线程（DeviceCaps 预热）完成一次并缓存，不占用首帧时间。
 */
internal object HevcProbe {
    private const val WIDTH = 3840
    private const val HEIGHT = 2160
    // 4K 直播常见 50/60fps。探测必须覆盖真实帧率：50fps 的 3840×2160 需要
    // Level 5.1，若只用 30fps（Level 5.0）探测，可能误判为能解却在实际播放时超限。
    private val FRAME_RATES = intArrayOf(50, 30)
    private const val BIT_RATE = 12_000_000

    @Volatile private var probed = false
    @Volatile private var main4k = false
    @Volatile private var main10_4k = false

    fun canDecode4kMain(): Boolean {
        ensureProbed()
        return main4k
    }

    fun canDecode4kMain10(): Boolean {
        ensureProbed()
        return main10_4k
    }

    /** 只按名字排除已知纯软解，避免把真正的软解当成硬解候选。 */
    fun isSoftwareCodec(name: String): Boolean =
        name.startsWith("OMX.google.", true) || name.startsWith("c2.android.", true)

    /**
     * 硬件候选判断：ROM 声称是硬件，或名字不属于已知软解，都保留进实测。
     * 最终能不能解 4K 由 [tryConfigure] 用真实格式验证，不靠名字下结论。
     */
    fun isHardwareCodec(name: String, claimedHardware: Boolean): Boolean =
        claimedHardware || !isSoftwareCodec(name)

    private fun ensureProbed() {
        if (probed) return
        synchronized(this) {
            if (probed) return
            main4k = tryConfigure(main10 = false)
            main10_4k = tryConfigure(main10 = true)
            probed = true
        }
    }

    /** 探测用的格式组合：从宽松到显式，任一能 configure+start 就算支持。
     *  每个 profile/level 组合都按真实帧率（50/30fps）展开，覆盖 4K@50 这类频道。 */
    private fun formatVariants(main10: Boolean): List<MediaFormat> {
        fun base(fps: Int) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, WIDTH, HEIGHT)
            .apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            }

        // 每个元素是一个「按帧率生成格式」的工厂，便于对每个组合展开多档帧率。
        val specs = ArrayList<(Int) -> MediaFormat>()
        if (!main10) {
            // Main 探测：先给最宽松的「只给宽高」（不指定 profile/level，绕开 ROM 的
            // profile 校验误伤），再给显式的 profile/level 组合。
            val p = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            specs.add { fps -> base(fps) }
            specs.add { fps -> base(fps).apply { setInteger(MediaFormat.KEY_PROFILE, p) } }
            for (l in intArrayOf(
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            )) {
                specs.add { fps -> base(fps).apply {
                    setInteger(MediaFormat.KEY_PROFILE, p)
                    setInteger(MediaFormat.KEY_LEVEL, l)
                } }
            }
        } else {
            // Main10 探测：必须显式带 10bit profile，否则宽松格式也可能 configure 成功，
            // 那就分不出是不是真支持 10bit。覆盖 Main10 / Main10HDR10 及两个 level。
            val profiles = listOf(
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            )
            val levels = listOf(
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5,
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            )
            for (p in profiles) {
                specs.add { fps -> base(fps).apply { setInteger(MediaFormat.KEY_PROFILE, p) } }
                for (l in levels) {
                    specs.add { fps -> base(fps).apply {
                        setInteger(MediaFormat.KEY_PROFILE, p)
                        setInteger(MediaFormat.KEY_LEVEL, l)
                    } }
                }
            }
        }
        val out = ArrayList<MediaFormat>()
        for (fps in FRAME_RATES) {
            for (spec in specs) out.add(spec(fps))
        }
        return out
    }

    private fun tryConfigure(main10: Boolean): Boolean {
        val list = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
        } catch (e: Throwable) {
            return false
        }
        val variants = formatVariants(main10)
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) continue
            val claimed = Build.VERSION.SDK_INT >= 29 &&
                (try { info.isHardwareAccelerated } catch (e: Throwable) { false })
            if (!isHardwareCodec(info.name, claimed)) continue
            if (tryConfigureOn(info, variants)) return true
        }
        return false
    }

    private fun tryConfigureOn(info: MediaCodecInfo, variants: List<MediaFormat>): Boolean {
        var texture: SurfaceTexture? = null
        var surface: Surface? = null
        try {
            // 华为 hisi / 多数硬解器要求 configure 带真实 Surface。
            // SurfaceTexture(0) 只是创建 BufferQueue 消费者，不需要 GL 上下文。
            texture = try { SurfaceTexture(0) } catch (e: Throwable) { null }
            surface = texture?.let { try { Surface(it) } catch (e: Throwable) { null } }
            for (format in variants) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(info.name)
                    codec.configure(format, surface, null, 0)
                    codec.start()
                    return true
                } catch (e: Throwable) {
                    // 这个组合不被接受，换下一个继续试
                } finally {
                    try { codec?.release() } catch (e: Throwable) { }
                }
            }
        } finally {
            try { surface?.release() } catch (e: Throwable) { }
            try { texture?.release() } catch (e: Throwable) { }
        }
        return false
    }
}
