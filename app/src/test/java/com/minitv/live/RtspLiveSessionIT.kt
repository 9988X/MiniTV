package com.minitv.live

import com.minitv.live.player.rtsp.RtspLiveSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * 真实源上的联调测试（默认跳过）。
 *
 * 用环境变量给一条真实频道地址再跑：
 *   MINITV_RTSP_URL='rtsp://...' gradle :app:testDebugUnitTest --tests '*RtspLiveSessionIT*'
 *
 * 它验证的是「自建 TS 通道」最关键的三件事：
 *   1. DESCRIBE 能跟完 302 链并认出 MP2T；
 *   2. SETUP(TCP 交错) / PLAY 能拿到 200；
 *   3. 剥掉交错帧头与 RTP 头之后，出来的是 188 字节对齐、0x47 打头的 TS 流。
 * 这三点任何一条不成立，真机上就是黑屏，所以值得留一条能手动跑的用例。
 */
class RtspLiveSessionIT {

    @Test
    fun `真实源上跑通 RTSP-TS 通道`() {
        val url = System.getenv("MINITV_RTSP_URL")
        Assume.assumeTrue("没有设置 MINITV_RTSP_URL，跳过联调测试", !url.isNullOrBlank())

        val session = RtspLiveSession(url!!, null, 5000, 8000)
        try {
            val sdp = session.open()
            println("SDP：${sdp.codecSummary} / 聚合地址 ${sdp.aggregateUrl.take(80)}")
            assertTrue("这个源不是 MP2T，不该走 TS 通道", sdp.isMpegTs)

            val buf = ByteArray(64 * 1024)
            var total = 0
            var syncOk = 0
            var syncChecked = 0
            val deadline = System.currentTimeMillis() + 6000
            while (System.currentTimeMillis() < deadline && total < 3 * 1024 * 1024) {
                val n = session.read(buf, 0, buf.size)
                if (n <= 0) break
                // 整条流从第 0 字节起就应该对齐：每 188 字节一个 0x47
                var i = (188 - total % 188) % 188
                while (i < n) {
                    syncChecked++
                    if (buf[i] == 0x47.toByte()) syncOk++
                    i += 188
                }
                total += n
            }
            println("6 秒读到 $total 字节，0x47 命中 $syncOk/$syncChecked")
            assertTrue("数据量太少，链路没真正跑起来：$total", total > 300 * 1024)
            assertEquals("TS 同步字节没对齐，说明 RTP 头剥错了", syncChecked, syncOk)
        } finally {
            session.close()
        }
    }
}
