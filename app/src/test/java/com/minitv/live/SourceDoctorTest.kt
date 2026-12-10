package com.minitv.live

import com.minitv.live.data.Channel
import com.minitv.live.data.ChannelLine
import com.minitv.live.util.SourceDoctor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源体检的纯逻辑测试。
 *
 * 重点是「不要误报」：把正常地址判成占位符，会让用户去改一个本来没问题的源，
 * 比不报更糟。所以每条规则都要有反向用例。
 */
class SourceDoctorTest {

    private fun ch(url: String, i: Int = 1) =
        Channel(i.toLong(), i, "ch$i", listOf(ChannelLine(url)), "g", null, null)

    // ------------------------------------------------------------ 占位符

    @Test
    fun `识别 AuthInfo 被抹成 xxx`() {
        val list = listOf(
            ch("rtsp://123.147.112.17:8089/04000001/01000000004000000000000000000448?AuthInfo=xxx&userid=", 1),
            ch("rtsp://123.147.112.17:8089/04000001/01000000004000000000000000000447?AuthInfo=xxx&userid=", 2)
        )
        val hits = SourceDoctor.findPlaceholders(list)
        assertTrue("应当命中占位符，实际：$hits", hits.isNotEmpty())
        assertTrue(hits.joinToString().contains("2 个频道"))
    }

    @Test
    fun `识别空 userid 与大写变体`() {
        val a = listOf(ch("rtsp://1.2.3.4:554/live?authinfo=XXXX&userid="))
        val b = listOf(ch("rtsp://1.2.3.4:554/live?token=********"))
        val c = listOf(ch("http://1.2.3.4/live.m3u8?password=your_password"))
        assertTrue(SourceDoctor.findPlaceholders(a).isNotEmpty())
        assertTrue(SourceDoctor.findPlaceholders(b).isNotEmpty())
        assertTrue(SourceDoctor.findPlaceholders(c).isNotEmpty())
    }

    @Test
    fun `未替换的模板变量算占位符`() {
        val list = listOf(ch("http://cdn.example.com/live.m3u8?token=\${TOKEN}"))
        assertTrue(SourceDoctor.findPlaceholders(list).isNotEmpty())
    }

    @Test
    fun `正常地址不能误报`() {
        val ok = listOf(
            ch("http://example.com/live.m3u8", 1),
            ch("https://iptv.example.cn:8443/ts/CCTV1.m3u8?token=ab12cd34ef56", 2),
            ch("rtsp://192.168.1.10:554/live/ch1?userid=10086&AuthInfo=9f8e7d6c5b4a3210", 3),
            ch("udp://239.1.1.1:5000", 4),
            ch("http://a.b.c/d/e.ts", 5)
        )
        val hits = SourceDoctor.findPlaceholders(ok)
        assertTrue("正常地址被误报为占位符：$hits", hits.isEmpty())
    }

    @Test
    fun `全零参数算占位符`() {
        val list = listOf(ch("http://1.1.1.1/live.ts?key=000000"))
        assertTrue(SourceDoctor.findPlaceholders(list).isNotEmpty())
    }

    // ------------------------------------------------------------ 端点解析

    @Test
    fun `解析 rtsp 自定义端口`() {
        val ep = SourceDoctor.endpointOf("rtsp://123.147.112.17:8089/04000001/x?AuthInfo=xxx")
        assertNotNull(ep)
        assertEquals("123.147.112.17", ep!!.first)
        assertEquals(8089, ep.second)
        assertEquals("rtsp", ep.third)
    }

    @Test
    fun `http 缺省端口补 80 与 443`() {
        assertEquals(80, SourceDoctor.endpointOf("http://example.com/a.m3u8")!!.second)
        assertEquals(443, SourceDoctor.endpointOf("https://example.com/a.m3u8")!!.second)
        assertEquals(554, SourceDoctor.endpointOf("rtsp://1.2.3.4/live")!!.second)
    }

    @Test
    fun `组播地址不做探测`() {
        assertNull(SourceDoctor.endpointOf("udp://239.1.1.1:5000"))
        assertNull(SourceDoctor.endpointOf("rtp://239.2.2.2:6000"))
    }

    @Test
    fun `带空格与中文的脏地址也能解析`() {
        val ep = SourceDoctor.endpointOf("http://example.com/my live/ch 1.ts")
        assertNotNull(ep)
        assertEquals("example.com", ep!!.first)
    }

    @Test
    fun `空地址不崩`() {
        assertNull(SourceDoctor.endpointOf(""))
        assertNull(SourceDoctor.endpointOf("notaurl"))
    }

    // ------------------------------------------------------------ 报告

    @Test
    fun `空列表给明确结论`() {
        var report: SourceDoctor.Report? = null
        SourceDoctor.inspect(emptyList()) { report = it }
        // inspect 是异步的，等它把结果写回来
        val deadline = System.currentTimeMillis() + 2000
        while (report == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertNotNull(report)
        assertFalse(report!!.playableLikely)
        assertTrue(report!!.verdict.contains("没有可用频道"))
    }

    @Test
    fun `报告文本包含主机与协议统计`() {
        val list = listOf(
            ch("http://127.0.0.1:9/a.m3u8", 1),
            ch("http://127.0.0.1:9/b.m3u8", 2)
        )
        var report: SourceDoctor.Report? = null
        SourceDoctor.inspect(list) { report = it }
        val deadline = System.currentTimeMillis() + 6000
        while (report == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertNotNull(report)
        val text = report!!.text
        assertTrue(text.contains("共 2 个频道"))
        assertTrue(text.contains("HTTP 2"))
        assertTrue(text.contains("127.0.0.1:9"))
    }
}
