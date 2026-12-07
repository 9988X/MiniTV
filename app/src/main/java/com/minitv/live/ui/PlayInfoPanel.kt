package com.minitv.live.ui

import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.minitv.live.R
import com.minitv.live.data.Channel
import com.minitv.live.player.PlayerEngine

internal fun codecLabel(codecs: String?): String {
    if (codecs == null) return "—"
    val c = codecs.lowercase()
    return when {
        c.startsWith("hvc1") || c.startsWith("hev1") -> "HEVC"
        c.startsWith("avc1") || c.startsWith("avc3") -> "H.264"
        c.startsWith("av01") -> "AV1"
        c.startsWith("mp4v") -> "MPEG-4"
        else -> codecs.substringBefore('.')
    }
}

/**
 * 音频编码的短名。
 *
 * 系统的 sampleMimeType 是 audio/mp4a-latm、audio/mpeg-L2 这种，放进格子里会被
 * 截成「MP4A-LATM… 48 kHz」，光看这个判断不了是 AAC 还是 MP2（IPTV 里两者天上地下：
 * MP2 必须走 JLayer，走不到就是有画无声）。这里换成一眼能认的写法。
 */
internal fun audioLabel(mime: String?): String {
    if (mime == null) return "?"
    val m = mime.lowercase()
    return when {
        m.contains("eac3") -> "E-AC3"
        m.contains("ac-3") || m.endsWith("/ac3") -> "AC-3"
        m.contains("mp4a") -> "AAC"
        m.contains("mpeg-l1") || m.contains("mpeg-l2") -> "MP2"
        m == "audio/mpeg" || m.contains("mpeg-l3") -> "MP3"
        m.contains("opus") -> "Opus"
        m.contains("flac") -> "FLAC"
        m.contains("raw") || m.contains("pcm") -> "PCM"
        m.contains("dts") -> "DTS"
        else -> mime.substringAfterLast('/').uppercase()
    }
}

/**
 * 解码器名的短写。
 *
 * 系统给的是 `OMX.qcom.video.decoder.hevc` / `c2.android.avc.decoder` 这种样板词堆出来的长串，
 * 一格宽度（约 18 个等宽字符）放不下，于是把 `OMX.` 前缀、`.video.decoder`、`.decoder`
 * 这些只表示「这是个解码器」的部分去掉，真正有信息量的「厂商 + 编码」留下。
 * 去过样板词后仍超长的（个别厂商会再挂 `.awesome` 之类后缀），交给 ellipsize=middle 兜底。
 */
internal fun decoderLabel(name: String?): String {
    if (name.isNullOrEmpty()) return "—"
    var s = name
    s = s.replaceFirst(Regex("(?i)^omx\\."), "")
    s = s.replaceFirst(Regex("(?i)\\.video\\.decoder"), "")
    s = s.replaceFirst(Regex("(?i)\\.decoder"), "")
    return s.ifEmpty { name }
}

/** 播放时长：一小时以内 mm:ss，超过一小时 h:mm:ss */
internal fun clockLabel(sec: Long): String {
    val s = if (sec < 0) 0L else sec
    return if (s >= 3600) {
        "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
    } else {
        "%02d:%02d".format(s / 60, s % 60)
    }
}

/** 播放信息浮层，显示当前频道和实时播放指标。 */
class PlayInfoPanel(root: View) {

    private val panel: View = root.findViewById(R.id.infoPanel)
    private val logo: TextView = root.findViewById(R.id.piLogo)
    private val logoImg: ImageView = root.findViewById(R.id.ivPiLogo)
    private val name: TextView = root.findViewById(R.id.piName)
    private val warning: TextView? = root.findViewById(R.id.portraitInfoWarning)
    private val landscapeScroll: ScrollView? = root.findViewById(R.id.landscapeInfoScroll)

    private val vRes = valueOf(root, R.id.cellRes)
    private val vFps = valueOf(root, R.id.cellFps)
    private val vBitrate = valueOf(root, R.id.cellBitrate)
    private val vCodec = valueOf(root, R.id.cellCodec)
    private val vTransport = valueOf(root, R.id.cellTransport)
    private val vDecode = valueOf(root, R.id.cellDecode)
    private val vStart = valueOf(root, R.id.cellStart)
    private val vPlayed = valueOf(root, R.id.cellPlayed)
    private val vDecoder = valueOf(root, R.id.cellDecoder)
    private val vAudio = valueOf(root, R.id.cellAudio)
    private val vBuffer = valueOf(root, R.id.cellBuffer)
    private val vDropped = valueOf(root, R.id.cellDropped)

    val visible: Boolean get() = panel.visibility == View.VISIBLE

    fun show() {
        landscapeScroll?.scrollTo(0, 0)
        panel.visibility = View.VISIBLE
    }

    fun scrollPage(forward: Boolean) {
        val scroll = landscapeScroll ?: return
        scroll.smoothScrollBy(0, if (forward) scroll.height else -scroll.height)
    }

    fun hide() {
        panel.visibility = View.GONE
    }

    fun bind(channel: Channel?, engine: PlayerEngine, transport: String, playbackError: String? = null) {
        val p = engine.player
        val v = p?.videoFormat
        val a = p?.audioFormat

        applyChannelLogo(logo, logoImg, channel?.name, channel?.logo)
        name.text = channel?.name ?: "—"
        warning?.let {
            val message = playbackError.takeIf { engine.videoFailure != null }
            it.text = message
            it.visibility = if (message == null) View.GONE else View.VISIBLE
        }

        val posSec = (p?.currentPosition ?: 0L) / 1000
        vPlayed.text = clockLabel(posSec)

        // 隔行台在分辨率后面加 i（1080i / 576i），和广播里的写法一致；
        // 判定来源是码流 SPS 的 frame_mbs_only_flag，不是猜的
        vRes.text = if (v != null && v.width > 0) {
            "${v.width} × ${v.height}" + if (engine.streamInterlaced) "i" else ""
        } else {
            "—"
        }
        val sourceFps = engine.streamFps.takeIf { it > 0.5f }?.let { "%.1f".format(it) }
        val renderedFps = engine.measuredFps?.let { "%.1f".format(it) }
        vFps.text = if (sourceFps == null && renderedFps == null) "—"
            else "${sourceFps ?: "—"} / ${renderedFps ?: "—"} fps"
        val bps = if ((v?.bitrate ?: 0) > 0) v!!.bitrate.toLong() else engine.measuredBitrateBps
        vBitrate.text = if (bps > 0) "%.1f Mbps".format(bps / 1_000_000f) else "—"
        vCodec.text = codecLabel(v?.codecs)
        vDecoder.text = decoderLabel(engine.decoderName)
        vTransport.text = transport
        vDecode.text = engine.decodeLabel
        vStart.text = if (engine.firstFrameCostMs > 0) "${engine.firstFrameCostMs} ms" else "—"
        vAudio.text = if (a != null) {
            // 系统 mime 太长（mp4a-latm / mpeg-L2 这种），格子里放不下，换成台标上的短名
            val label = audioLabel(a.sampleMimeType)
            val ch = if (a.channelCount > 0) " ${a.channelCount}ch" else ""
            val khz = if (a.sampleRate > 0) " · ${a.sampleRate / 1000} kHz" else ""
            "$label$ch$khz"
        } else {
            "—"
        }

        val bufSec = (((p?.bufferedPosition ?: 0L) - (p?.currentPosition ?: 0L)).coerceAtLeast(0L)) / 1000f
        // 不同直播协议使用不同的起播阈值，这里统一显示实测余量。
        vBuffer.text = "%.1f s".format(bufSec)
        val hasFrameStats = engine.firstFrameCostMs >= 0 && p?.videoDecoderCounters != null
        val dropped = engine.droppedFrames.takeIf { hasFrameStats }
        vDropped.text = dropped?.toString() ?: "—"
    }

    private companion object {
        fun valueOf(root: View, id: Int): TextView =
            (root.findViewById<LinearLayout>(id)).getChildAt(1) as TextView
    }
}
