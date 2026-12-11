package com.minitv.live.util

/** 流的封装类型。判定越准，起播越快 —— 判错会导致 ExoPlayer 走错链路再回退。 */
enum class StreamKind { HLS, TS, FLV, MP4, RTSP, UDP, RTMP, UNKNOWN }

object Sniffer {

    /** 纯字符串判断，零成本，用于列表展示与预判。 */
    fun guessFromUrl(url: String): StreamKind {
        val u = url.lowercase()
        return when {
            u.startsWith("rtsp://") || u.startsWith("rtsps://") -> StreamKind.RTSP
            u.startsWith("udp://") || u.startsWith("rtp://") -> StreamKind.UDP
            u.startsWith("rtmp://") || u.startsWith("rtmps://") -> StreamKind.RTMP
            u.contains(".m3u8") -> StreamKind.HLS
            u.contains(".m3u") -> StreamKind.HLS
            u.contains(".flv") -> StreamKind.FLV
            u.contains(".ts?") || u.endsWith(".ts") || u.contains(".mts") -> StreamKind.TS
            u.contains(".mp4") || u.contains(".mkv") || u.contains(".mov") -> StreamKind.MP4
            else -> StreamKind.UNKNOWN
        }
    }

    /**
     * 用开头若干字节兜底判断。对应 RustMedia 的「看地址和开头字节判断格式」。
     * 只在 URL 看不出类型时调用，且结果按 url 缓存，避免反复探测拖慢换台。
     */
    fun sniffBytes(bytes: ByteArray?): StreamKind {
        if (bytes == null || bytes.size < 4) return StreamKind.UNKNOWN
        if (isHlsHeader(bytes)) return StreamKind.HLS
        // TS: 同步字节 0x47 每 188 字节一次
        if (bytes.size >= 377 &&
            bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte() && bytes[376] == 0x47.toByte()
        ) return StreamKind.TS
        if (bytes[0] == 0x47.toByte()) return StreamKind.TS
        // FLV
        if (bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'V'.code.toByte()) {
            return StreamKind.FLV
        }
        // MP4 / fMP4: 第 4..7 字节为 'ftyp'
        if (bytes.size >= 12 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) return StreamKind.MP4
        // 伪装成图片的 TS（部分运营商切片）
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            for (i in 2 until bytes.size - 1) {
                if (bytes[i] == 0x47.toByte() && i + 188 < bytes.size && bytes[i + 188] == 0x47.toByte()) {
                    return StreamKind.TS
                }
            }
        }
        return StreamKind.UNKNOWN
    }

    internal fun isHlsHeader(bytes: ByteArray): Boolean {
        val offset = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()) 3 else 0
        val tag = "#EXTM3U"
        return bytes.size >= offset + tag.length && tag.indices.all { bytes[offset + it] == tag[it].code.toByte() }
    }
}
