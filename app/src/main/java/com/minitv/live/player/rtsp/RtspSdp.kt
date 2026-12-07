package com.minitv.live.player.rtsp

/**
 * SDP 解析。
 *
 * 为什么要自己解析：运营商 IPTV 的 RTSP 绝大多数是「RTP 里装 MPEG-TS」，
 * 判据在 SDP 的 `m=video 0 RTP/AVP 33` 或 `a=rtpmap:33 MP2T/90000`。
 * 只有先看清这一行，才知道该用哪条播放链路 —— 这个判断错了，
 * 表现就是「握手全成功、解码器不启动、一帧都不出」。
 *
 * 纯 Kotlin、不依赖 Android，可以直接在 JVM 上单测（真机上最容易翻车的正是这类逻辑）。
 */
data class SdpTrack(
    /** video / audio / application */
    val media: String,
    val payloadType: Int,
    /** a=rtpmap 的编码名，例如 `MP2T/90000`、`H265/90000`；没有该行时为 null */
    val rtpmap: String?,
    /** a=control 的原始值，可能是 `trackID=2` 或完整地址 */
    val control: String,
    /** 已按 Content-Base 拼好的 SETUP 地址 */
    val setupUrl: String
) {
    /** RTP 里装的是不是 MPEG-TS（MP2T）。这就是「能不能用 TS 链路」的唯一判据。 */
    val isMpegTs: Boolean
        get() {
            val r = rtpmap?.uppercase()
            if (r != null) {
                return r.startsWith("MP2T") || r.startsWith("MPEG-TS") || r.startsWith("MPEG2-TS")
            }
            // 有的老服务器只写 m=video 0 RTP/AVP 33，不给 rtpmap
            return payloadType == PT_MP2T
        }

    /** 给信息面板 / 报错用的一句话。 */
    val codecLabel: String
        get() = when {
            isMpegTs -> "MPEG-TS over RTP"
            rtpmap != null -> rtpmap.substringBefore('/')
            else -> "PT $payloadType"
        }

    companion object {
        const val PT_MP2T = 33
    }
}

class Sdp(
    /** SDP 里所有相对地址的基准：优先 Content-Base，其次 DESCRIBE 的最终地址 */
    val baseUrl: String,
    /** 会话级 a=control，可能是 `*`、`trackID=0` 或完整地址 */
    val sessionControl: String?,
    val tracks: List<SdpTrack>
) {
    /** PLAY 用的聚合地址。460 Only Aggregate Option Allowed 就是 PLAY 错了地址。 */
    val aggregateUrl: String get() = SdpParser.resolveUrl(baseUrl, sessionControl)

    /** 装 MP2T 的视频轨道；没有则为 null。 */
    val mpegTsTrack: SdpTrack?
        get() = tracks.firstOrNull { it.media == "video" && it.isMpegTs }
            ?: tracks.firstOrNull { it.isMpegTs }

    val isMpegTs: Boolean get() = mpegTsTrack != null

    /** 例：MP2T/90000 或 H265/90000。 */
    val codecSummary: String
        get() = tracks.joinToString(" + ") { "${it.media}:${it.rtpmap ?: "PT" + it.payloadType}" }
}

object SdpParser {

    /**
     * 解析 SDP 文本。
     *
     * @param baseUrl 相对地址基准（Content-Base 或最终 RTSP 地址）
     */
    fun parse(text: String, baseUrl: String): Sdp {
        var sessionControl: String? = null
        var inSession = true
        val tracks = ArrayList<SdpTrack>(2)

        var media = ""
        var pt = -1
        var rtpmap: String? = null
        var control: String? = null

        fun flush() {
            if (media.isEmpty()) return
            val c = control ?: ""
            tracks.add(SdpTrack(media, pt, rtpmap, c, resolveUrl(baseUrl, c)))
        }

        for (rawLine in text.split('\n')) {
            val line = rawLine.trimEnd('\r').trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("m=") -> {
                    flush()
                    inSession = false
                    rtpmap = null
                    control = null
                    val p = line.substring(2).split(' ')
                    media = p.getOrNull(0)?.lowercase() ?: ""
                    pt = p.getOrNull(3)?.toIntOrNull() ?: -1
                }
                line.startsWith("a=control:") -> {
                    val v = line.substring("a=control:".length).trim()
                    if (inSession) sessionControl = v else control = v
                }
                line.startsWith("a=rtpmap:") -> {
                    // a=rtpmap:<payload type> <encoding name>/<clock rate>[/<params>]
                    val v = line.substring("a=rtpmap:".length).trim()
                    val sp = v.indexOf(' ')
                    if (sp > 0 && v.substring(0, sp).toIntOrNull() == pt) {
                        rtpmap = v.substring(sp + 1).trim()
                    }
                }
            }
        }
        flush()
        return Sdp(baseUrl, sessionControl, tracks)
    }

    /**
     * 把 SDP 里的相对 control 地址拼成绝对地址。
     *
     * 注意基准地址可能以 `/` 结尾（ZMSS 的 Content-Base 就是这样），
     * 此时 `trackID=2` 必须拼成 `<base>trackID=2`，而不是替换掉最后一段。
     */
    fun resolveUrl(base: String, control: String?): String {
        if (control.isNullOrBlank() || control == "*") return base
        if (control.startsWith("rtsp://", true) || control.startsWith("rtsps://", true)) return control
        val noQuery = base.substringBefore('?')
        val cut = noQuery.lastIndexOf('/')
        val dir = if (cut >= SCHEME_LEN) noQuery.substring(0, cut + 1) else base
        return dir + control.trimStart('/')
    }

    /**
     * 另一种拼接方式：把基准地址整体当成前缀（`<base>/<control>`）。
     * 少数服务器只认这种形式，SETUP 返回 4xx 时用它重试一次。
     */
    fun appendUrl(base: String, control: String): String =
        base.trimEnd('/') + "/" + control.trimStart('/')

    private const val SCHEME_LEN = "rtsp://".length
}
