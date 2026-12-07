package com.minitv.live.player

import android.os.SystemClock

/**
 * 从 TS 码流里读「视频流自己的」帧率。
 *
 * TsExtractor 不解析码流的 timing info，源帧率要从 H.264/H.265 SPS 的 VUI 读取：
 * `fps = time_scale / (2 × num_units_in_tick)`（H.265 无 2 倍）。
 *
 * 做法：数据源每吐一块字节就过一遍最小化的 TS 解复用（PAT → PMT → 视频 PID →
 * PES 载荷 → Annex-B NAL），找出 SPS 解析出帧率后立刻停手，之后零开销。
 * SPS 里没有 VUI 的源，退回「数一数每秒有几个首片 NAL」，同样能给出真实帧率。
 */
internal class StreamProbe(private val onInterlacedAvc: () -> Unit = {}) {

    private companion object {
        const val TS = 188
    }

    @Volatile var bytes = 0L
        private set

    /** SPS 里解析出来的帧率，0 表示还没拿到 */
    @Volatile
    var fps: Float = 0f
        private set

    /** 帧率来源，信息面板上用来区分「码流声明」和「实测」 */
    @Volatile
    var source: String = ""
        private set

    /** 码流里识别到的编码，1=H.264 2=H.265 */
    @Volatile
    var codec: Int = 0
        private set

    /** SPS 里的 profile_idc（H.264）/ general_profile_idc（H.265），-1 表示未知 */
    @Volatile
    var profile: Int = -1
        private set

    /** SPS 的 frame_mbs_only_flag = 0，说明是隔行码流 */
    @Volatile
    var interlaced: Boolean = false
        private set

    private var notifiedInterlaced = false
    private val h264 = H264()

    private var pend = ByteArray(TS * 64)
    private var pendLen = 0

    private var pmtPid = -1
    private var videoPid = -1

    /** 常见音频 ES 类型：MP3 / MP3 / AAC(ADTS) / LATM / AC-3 / E-AC-3 / MPEG-4 audio / 私有(AC3-DTS) */
    private val AUDIO_TYPES = intArrayOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87, 0x1C, 0x06)

    /** PMT 里音频 ES 的 stream_type / PID，-1 表示这路流没有音频 */
    @Volatile
    var audioType: Int = -1
        private set
    @Volatile
    var audioPid: Int = -1
        private set
    private var streamType = 0

    private var es = ByteArray(1 shl 16)
    private var esLen = 0
    private var scanPos = 0

    private var auCount = 0
    private var auStartAt = 0L
    private var counting = false
    private var finished = false

    /** 元数据就绪后只累计字节。 */
    @Synchronized
    fun feed(buffer: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        bytes += length
        if (finished) return
        try {
            doFeed(buffer, offset, length)
        } catch (e: Throwable) {
            // 码流千奇百怪，解析失败就当这一块没看见，绝不能影响播放
            pendLen = 0
        }
    }

    // ------------------------------------------------------------ TS 解复用

    private fun doFeed(buf: ByteArray, off: Int, len: Int) {
        if (pendLen + len > pend.size) {
            val need = pendLen + len
            var cap = pend.size
            while (cap < need) cap = cap shl 1
            pend = pend.copyOf(cap)
        }
        System.arraycopy(buf, off, pend, pendLen, len)
        pendLen += len

        var i = 0
        // 对齐到 188 字节包边界：找一个位置，使 i 和 i+188 都是 0x47
        while (i + TS < pendLen) {
            if (pend[i] == 0x47.toByte()) {
                if (i + TS >= pendLen || pend[i + TS] == 0x47.toByte()) break
            }
            i++
        }
        if (i + TS >= pendLen) {
            // 还没攒够一个整包，保留尾巴
            if (i > 0) {
                val remain = pendLen - i
                System.arraycopy(pend, i, pend, 0, remain)
                pendLen = remain
            }
            // 收了几百 KB 还对不上 188 包边界，说明这压根不是 TS，别再耗内存
            if (pendLen > 300000) finished = true
            return
        }

        var p = i
        while (p + TS <= pendLen) {
            if (pend[p] != 0x47.toByte()) { p++; continue }
            parsePacket(p)
            p += TS
            if (finished) break
        }
        val remain = pendLen - p
        if (remain > 0 && p > 0) System.arraycopy(pend, p, pend, 0, remain)
        pendLen = if (remain > 0) remain else 0

        scanEs()
    }

    private fun u8(i: Int): Int = pend[i].toInt() and 0xFF

    private fun parsePacket(base: Int) {
        val b1 = u8(base + 1)
        val pid = ((b1 and 0x1F) shl 8) or u8(base + 2)
        val pusi = (b1 and 0x40) != 0
        val afc = (u8(base + 3) shr 4) and 0x03
        if (afc == 0 || afc == 2) return                       // 只有适配字段，没有载荷
        var off = base + 4
        if (afc == 3) off += 1 + u8(base + 4)                  // 跳过 adaptation_field
        if (off >= base + TS) return

        when {
            pid == 0 -> parsePat(off, base + TS)
            pid == pmtPid -> parsePmt(off, base + TS)
            pid == videoPid -> pushPes(off, base + TS, pusi)
        }
    }

    private fun parsePat(off: Int, end: Int) {
        var p = off + 1 + u8(off)                              // pointer_field
        if (p + 8 > end || u8(p) != 0x00) return
        val sectionEnd = minOf(end, p + 3 + (((u8(p + 1) and 0x0F) shl 8) or u8(p + 2)))
        p += 8
        while (p + 4 <= sectionEnd - 4) {
            val program = (u8(p) shl 8) or u8(p + 1)
            val pid = ((u8(p + 2) and 0x1F) shl 8) or u8(p + 3)
            if (program != 0) { pmtPid = pid; return }
            p += 4
        }
    }

    private fun parsePmt(off: Int, end: Int) {
        var p = off + 1 + u8(off)
        if (p + 12 > end || u8(p) != 0x02) return
        val sectionEnd = minOf(end, p + 3 + (((u8(p + 1) and 0x0F) shl 8) or u8(p + 2)))
        val infoLen = ((u8(p + 10) and 0x0F) shl 8) or u8(p + 11)
        p += 12 + infoLen
        // 一遍扫完整个 PMT：既要找到视频 PID，也要记下音频是什么编码
        // （「非 4K 频道没声音」就是靠这个字段判断的，音频在视频后面也不能漏）
        while (p + 5 <= sectionEnd - 4) {
            val type = u8(p)
            val pid = ((u8(p + 1) and 0x1F) shl 8) or u8(p + 2)
            val esInfoLen = ((u8(p + 3) and 0x0F) shl 8) or u8(p + 4)
            if (type == 0x1B || type == 0x24) {                // H.264 / H.265
                if (videoPid != pid) { videoPid = pid; esLen = 0; scanPos = 0 }
                streamType = type
                codec = if (type == 0x1B) 1 else 2
            } else if (type in AUDIO_TYPES && audioType < 0) {
                audioType = type
                audioPid = pid
            }
            p += 5 + esInfoLen
        }
    }

    /** 把 PES 载荷拼进 ES 缓冲；PES 头只跳一次，之后是连续的 Annex-B 字节流。 */
    private fun pushPes(off: Int, end: Int, pusi: Boolean) {
        var p = off
        if (pusi && p + 9 <= end &&
            u8(p) == 0x00 && u8(p + 1) == 0x00 && u8(p + 2) == 0x01
        ) {
            val headerLen = u8(p + 8)
            val start = p + 9 + headerLen
            p = if (start < end) start else end
        }
        val n = end - p
        if (n <= 0) return
        if (esLen + n > es.size) {
            var cap = es.size
            while (cap < esLen + n) cap = cap shl 1
            es = es.copyOf(cap)
        }
        System.arraycopy(pend, p, es, esLen, n)
        esLen += n
    }

    // ------------------------------------------------------------ NAL 扫描

    private fun scanEs() {
        if (videoPid < 0 || esLen < 8) return
        var i = scanPos
        while (i + 4 < esLen) {
            if (es[i] != 0.toByte() || es[i + 1] != 0.toByte()) { i++; continue }
            val start = when {
                es[i + 2] == 1.toByte() -> i + 3
                es[i + 2] == 0.toByte() && es[i + 3] == 1.toByte() -> i + 4
                else -> { i++; continue }
            }
            if (start + 1 >= esLen) break
            val end = nalEnd(start, i)
            if (end >= esLen) break                           // 这个 NAL 还没收全，等下一块
            val header = es[start].toInt() and 0xFF
            try {
                if (streamType == 0x1B) {
                    when (header and 0x1F) {
                        7 -> {
                            val f = h264.fps(es, start + 1, end - start - 1)
                            if (f > 0f) { publish(f, "码流 SPS"); return }
                        }
                        1, 5 -> countAu(start + 1)
                    }
                } else if (streamType == 0x24) {
                    val type = (header shr 1) and 0x3F
                    if (type == 33) {
                        val f = H265.fps(es, start + 2, end - start - 2)
                        if (f > 0f) { publish(f, "码流 SPS"); return }
                    } else if (type in 0..31) {
                        countAu(start + 2)
                    }
                }
            } catch (e: Throwable) {
                // 某个 NAL 解析失败就跳过它，不影响后面
            }
            i = end
        }
        // 只保留最后一个不完整的 NAL，避免缓冲无限增长
        if (i > 4096) {
            val remain = esLen - i
            System.arraycopy(es, i, es, 0, remain)
            esLen = remain
            scanPos = 0
        } else {
            scanPos = i
        }
        if (esLen > (1 shl 21)) { esLen = 0; scanPos = 0 }
    }

    /** 从 start 往后找下一个起始码，返回当前 NAL 的结束位置（截断到起始码前的 0） */
    private fun nalEnd(start: Int, from: Int): Int {
        var j = start + 1
        while (j + 3 < esLen) {
            if (es[j] == 0.toByte() && es[j + 1] == 0.toByte() &&
                (es[j + 2] == 1.toByte() || (es[j + 2] == 0.toByte() && es[j + 3] == 1.toByte()))
            ) return j
            j++
        }
        return esLen
    }

    // ------------------------------------------------------------ 兜底：数首片

    private fun countAu(headerPos: Int) {
        if (finished || headerPos >= esLen) return
        if (counting && SystemClock.elapsedRealtime() - auStartAt > 2500) {
            val ms = SystemClock.elapsedRealtime() - auStartAt
            if (auCount >= 10) publish(auCount * 1000f / ms, "码流实测")
            return
        }
        val first = if (streamType == 0x1B) {
            val r = Rbsp(es, headerPos, minOf(esLen - headerPos, 32))
            r.ue() == 0
        } else {
            (es[headerPos].toInt() and 0x80) != 0
        }
        if (!first) return
        if (!counting) { counting = true; auStartAt = SystemClock.elapsedRealtime(); auCount = 0 }
        auCount++
    }

    /**
     * 只在本次码流里通知一次。SPS 可能随每个 IDR 重复出现，
     * 真重复回调会让上层反复重建播放器 —— 那正是要消灭的黑屏。
     */
    private fun notifyInterlaced() {
        if (notifiedInterlaced) return
        notifiedInterlaced = true
        try {
            onInterlacedAvc()
        } catch (e: Throwable) {
            // 上层回调里的异常不能影响解复用
        }
    }

    private fun publish(value: Float, from: String) {
        if (value < 5f || value > 240f) return
        // 归整到常见帧率，避免 29.9699 这种脏数字
        val norm = normalize(value)
        fps = norm
        source = from
        finished = true
        esLen = 0
        scanPos = 0
        pendLen = 0
    }

    private fun normalize(v: Float): Float {
        val common = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 48f, 50f, 59.94f, 60f, 100f, 119.88f, 120f)
        for (c in common) if (Math.abs(v - c) < 0.6f) return c
        return Math.round(v * 100f) / 100f
    }

    // ------------------------------------------------------------ 位读取

    /** SPS 的 RBSP：去掉防竞争字节 00 00 03 后再按位读 */
    private class Rbsp(raw: ByteArray, off: Int, len: Int) {
        private val d: ByteArray
        private val bits: Int
        private var pos = 0

        init {
            val out = ByteArray(if (len > 0) len else 1)
            var j = 0
            var zeros = 0
            var i = off
            val end = off + len
            while (i < end && i < raw.size) {
                val b = raw[i].toInt() and 0xFF
                if (zeros >= 2 && b == 0x03) { zeros = 0; i++; continue }
                out[j++] = raw[i]
                zeros = if (b == 0) zeros + 1 else 0
                i++
            }
            d = out
            bits = j * 8
        }

        private fun bit(): Int {
            if (pos >= bits) throw IndexOutOfBoundsException()
            val v = (d[pos shr 3].toInt() shr (7 - (pos and 7))) and 1
            pos++
            return v
        }

        fun u(n: Int): Int {
            var v = 0
            for (k in 0 until n) v = (v shl 1) or bit()
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros++
                if (zeros > 31) throw IndexOutOfBoundsException()
            }
            if (zeros == 0) return 0
            return (1 shl zeros) - 1 + u(zeros)
        }

        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }

        fun skip(n: Int) { pos += n }
    }

    // ------------------------------------------------------------ H.264 SPS

    private inner class H264 {
        private val HIGH = intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        fun fps(d: ByteArray, off: Int, len: Int): Float {
            val r = Rbsp(d, off, len)
            val profile = r.u(8)
            this@StreamProbe.profile = profile
            r.u(8)
            r.u(8)
            r.ue()                                            // sps_id
            if (profile in HIGH) {
                val chroma = r.ue()
                if (chroma == 3) r.u(1)
                r.ue()                                        // bit_depth_luma
                r.ue()                                        // bit_depth_chroma
                r.u(1)                                        // qpprime
                if (r.u(1) == 1) {
                    val lists = if (chroma != 3) 8 else 12
                    for (i in 0 until lists) {
                        if (r.u(1) == 1) {
                            val size = if (i < 6) 16 else 64
                            var last = 8
                            var next = 8
                            for (j in 0 until size) {
                                if (next != 0) next = (last + r.se() + 256) and 0xFF
                                last = if (next == 0) last else next
                            }
                        }
                    }
                }
            }
            r.ue()                                            // log2_max_frame_num_minus4
            when (r.ue()) {                                   // pic_order_cnt_type
                0 -> r.ue()
                1 -> {
                    r.u(1)
                    r.se()
                    r.se()
                    val n = r.ue()
                    for (i in 0 until n) r.se()
                }
            }
            r.ue()
            r.u(1)
            r.ue()
            r.ue()
            interlaced = r.u(1) == 0                          // frame_mbs_only_flag = 0 → 隔行
            if (interlaced) {
                notifyInterlaced()
                r.u(1)
            }
            r.u(1)
            if (r.u(1) == 1) { r.ue(); r.ue(); r.ue(); r.ue() }
            if (r.u(1) == 0) return 0f                        // 没有 VUI
            if (r.u(1) == 1 && r.u(8) == 255) { r.u(16); r.u(16) }
            if (r.u(1) == 1) r.u(1)
            if (r.u(1) == 1) {
                r.u(3)
                r.u(1)
                if (r.u(1) == 1) { r.u(8); r.u(8); r.u(8) }
            }
            if (r.u(1) == 1) { r.ue(); r.ue() }
            if (r.u(1) == 0) return 0f                        // 没有 timing info
            val numUnits = r.u(32).toLong() and 0xFFFFFFFFL
            val timeScale = r.u(32).toLong() and 0xFFFFFFFFL
            if (numUnits <= 0L) return 0f
            return (timeScale.toDouble() / (2.0 * numUnits)).toFloat()
        }
    }

    // ------------------------------------------------------------ H.265 SPS

    private object H265 {

        fun fps(d: ByteArray, off: Int, len: Int): Float {
            val r = Rbsp(d, off, len)
            r.u(4)                                            // sps_video_parameter_set_id
            val maxSub = r.u(3)
            r.u(1)
            profileTierLevel(r, maxSub)
            r.ue()                                            // sps id
            val chroma = r.ue()
            if (chroma == 3) r.u(1)
            r.ue()                                            // width
            r.ue()                                            // height
            if (r.u(1) == 1) { r.ue(); r.ue(); r.ue(); r.ue() }
            r.ue()                                            // bit_depth_luma
            r.ue()                                            // bit_depth_chroma
            val log2Poc = r.ue() + 4
            val ordering = r.u(1)
            for (i in (if (ordering == 1) 0 else maxSub)..maxSub) { r.ue(); r.ue(); r.ue() }
            repeat(6) { r.ue() }
            if (r.u(1) == 1 && r.u(1) == 1) scalingList(r)
            r.u(1)                                            // amp
            r.u(1)                                            // sao
            if (r.u(1) == 1) { r.u(4); r.u(4); r.ue(); r.ue(); r.u(1) }
            val sets = r.ue()
            if (sets > 0) {
                val deltas = IntArray(sets)
                for (i in 0 until sets) deltas[i] = stRefPicSet(r, i, deltas)
            }
            if (r.u(1) == 1) {
                val n = r.ue()
                for (i in 0 until n) { r.u(log2Poc); r.u(1) }
            }
            r.u(1)                                            // temporal mvp
            r.u(1)                                            // strong intra smoothing
            if (r.u(1) == 0) return 0f                        // 没有 VUI
            if (r.u(1) == 1 && r.u(8) == 255) { r.u(16); r.u(16) }
            if (r.u(1) == 1) r.u(1)
            if (r.u(1) == 1) {
                r.u(3)
                r.u(1)
                if (r.u(1) == 1) { r.u(8); r.u(8); r.u(8) }
            }
            if (r.u(1) == 1) { r.ue(); r.ue() }
            r.u(1)                                            // neutral_chroma
            r.u(1)                                            // field_seq
            r.u(1)                                            // frame_field_info
            if (r.u(1) == 1) { r.ue(); r.ue(); r.ue(); r.ue() } // default_display_window
            if (r.u(1) == 0) return 0f                        // 没有 timing info
            val numUnits = r.u(32).toLong() and 0xFFFFFFFFL
            val timeScale = r.u(32).toLong() and 0xFFFFFFFFL
            if (numUnits <= 0L) return 0f
            return (timeScale.toDouble() / numUnits).toFloat()
        }

        private fun profileTierLevel(r: Rbsp, maxSub: Int) {
            r.u(2); r.u(1); r.u(5)
            r.skip(32)
            r.skip(4)
            r.skip(44)
            r.u(8)
            if (maxSub <= 0) return
            val profilePresent = BooleanArray(maxSub)
            val levelPresent = BooleanArray(maxSub)
            for (i in 0 until maxSub) {
                profilePresent[i] = r.u(1) == 1
                levelPresent[i] = r.u(1) == 1
            }
            for (i in maxSub until 8) r.u(2)
            for (i in 0 until maxSub) {
                if (profilePresent[i]) r.skip(88)
                if (levelPresent[i]) r.skip(8)
            }
        }

        private fun scalingList(r: Rbsp) {
            for (sizeId in 0 until 4) {
                for (matrixId in 0 until 6) {
                    val pred = if (sizeId == 3) 0 else r.u(1)
                    if (pred == 1) {
                        if (sizeId > 1) r.se()                // pred_matrix_id_delta
                        else r.ue()
                    } else {
                        val coef = if (sizeId == 1 || sizeId == 2) 8 else 64
                        for (i in 0 until coef) r.se()
                    }
                }
            }
        }

        /** 返回该 RPS 的 numDeltaPocs，供后续依赖它解析 */
        private fun stRefPicSet(r: Rbsp, idx: Int, deltas: IntArray): Int {
            if (idx != 0) {
                val interPred = r.u(1) == 1
                if (interPred) {
                    if (idx == deltas.size) r.ue()
                    r.u(1)                                    // delta_rps_sign
                    r.ue()                                    // abs_delta_rps_minus1
                    for (j in 0..deltas[idx - 1]) {
                        val used = r.u(1) == 1
                        if (!used) r.u(1)
                    }
                    return 0
                }
            }
            val neg = r.ue()
            val pos = r.ue()
            for (i in 0 until neg) { r.ue(); r.u(1) }
            for (i in 0 until pos) { r.ue(); r.u(1) }
            return neg + pos
        }
    }
}
