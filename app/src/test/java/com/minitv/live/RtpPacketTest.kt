package com.minitv.live

import com.minitv.live.player.rtsp.rtpHeaderLength
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * RTP 头剥离测试。
 *
 * MPEG-TS over RTP 的负载是「整数个 188 字节 TS 包」，前面挂 12 字节 RTP 头。
 * 头剥多了会吃掉 TS 同步字节，剥少了会让 188 字节错位 —— 两种情况下
 * TsExtractor 都要重新搜索 0x47，轻则起播变慢，重则判定为坏流。
 */
class RtpPacketTest {

    private fun packet(vararg head: Int, size: Int = 1400): ByteArray {
        val b = ByteArray(size)
        head.forEachIndexed { i, v -> b[i] = v.toByte() }
        return b
    }

    @Test
    fun `最普通的 RTP 头是 12 字节`() {
        val p = packet(0x80, 0x21, 0x00, 0x01)
        assertEquals(12, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `带两个 CSRC 时头是 20 字节`() {
        val p = packet(0x82, 0x21, 0x00, 0x01)
        assertEquals(20, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `带扩展头时按扩展长度跳过`() {
        // b0=0x90（有扩展，无 CSRC），扩展长度字段=2 个 32bit 字
        val p = packet(0x90, 0x21, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xbe, 0xde, 0x00, 0x02)
        assertEquals(24, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `偏移量不为零也能正确计算`() {
        val buf = ByteArray(128)
        buf[0] = 0x24 // 交错帧头
        buf[1] = 0x00
        buf[2] = 0x00
        buf[3] = 0x30
        // 4 字节帧头之后放一个带 1 个 CSRC 的 RTP 头
        val rtpHead = packet(0x81, 0x21, 0x00, 0x01, size = 16)
        System.arraycopy(rtpHead, 0, buf, 4, 16)
        buf[20] = 0x47 // 假设 TS 从这里开始
        assertEquals(16, rtpHeaderLength(buf, 4, buf.size - 4))
    }

    @Test
    fun `不是 RTP 的包一个字节都不剥`() {
        val p = packet(0x47, 0x40, 0x00, 0x10) // TS 同步字节开头
        assertEquals(0, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `包太短时整包丢掉`() {
        val p = packet(0x80, 0x21, 0x00, size = 8)
        assertEquals(8, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `头比包还长时按整包算`() {
        // 声明了扩展但实际没那么多字节
        val p = packet(0x90, 0x21, 0x00, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0xbe, 0xde, 0xff, 0xff, size = 20)
        assertEquals(20, rtpHeaderLength(p, 0, p.size))
    }

    @Test
    fun `剥完头正好落在 TS 同步字节上`() {
        // 12 字节 RTP 头 + 7 个 188 字节 TS 包 = 1328，这是最常见的形态
        val size = 12 + 188 * 7
        val p = ByteArray(size)
        p[0] = 0x80.toByte()
        for (i in 0 until 7) p[12 + i * 188] = 0x47
        val hdr = rtpHeaderLength(p, 0, size)
        assertEquals(12, hdr)
        assertEquals(0x47, p[hdr].toInt() and 0xFF)
        var ok = true
        for (i in 0 until 7) if (p[hdr + i * 188] != 0x47.toByte()) ok = false
        assertEquals(true, ok)
    }
}
