package com.minitv.live

import com.minitv.live.data.XmltvParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * XMLTV 解析。节目单是外部数据，格式比 m3u 还松：
 * 时间有时区、有没有秒、stop 缺失、标题带 & 实体、频道重名……
 * 这些都在真实源上踩过，钉在测试里。
 */
class XmltvParserTest {

    @Test
    fun `时间带时区换算成时间戳`() {
        // 2026-11-29 00:00:00 +0800 == 2026-11-28T16:00:00Z
        assertEquals(1795881600000L, XmltvParser.parseTime("20261129000000 +0800"))
        assertEquals(1795881600000L, XmltvParser.parseTime("20261129000000+0800"))
        // 同一时刻写成 UTC
        assertEquals(1795881600000L, XmltvParser.parseTime("20261128160000 +0000"))
        assertEquals(1795881600000L, XmltvParser.parseTime("20261128160000 Z"))
    }

    @Test
    fun `时间支持带分隔符与缺秒`() {
        // 12:30 +0800 == 04:30 UTC
        assertEquals(1795926600000L, XmltvParser.parseTime("2026-11-29 12:30:00 +0800"))
        assertEquals(1795926600000L, XmltvParser.parseTime("2026-11-29 12:30 +08:00"))
        // 只到分钟
        assertEquals(1795881600000L, XmltvParser.parseTime("202611290000 +0800"))
    }

    @Test
    fun `非法时间返回 0`() {
        assertEquals(0L, XmltvParser.parseTime(""))
        assertEquals(0L, XmltvParser.parseTime("明天"))
        assertEquals(0L, XmltvParser.parseTime("20261329000000 +0800")) // 13 月
        assertEquals(0L, XmltvParser.parseTime("20261129250000 +0800")) // 25 点
    }

    @Test
    fun `无时区按设备时区换算`() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals(1795881600000L, XmltvParser.parseTime("20261129000000"))
        } finally {
            TimeZone.setDefault(old)
        }
    }

    @Test
    fun `天数是纯整数运算`() {
        assertEquals(0L, XmltvParser.daysFromCivil(1970, 1, 1))
        assertEquals(19723L, XmltvParser.daysFromCivil(2024, 1, 1))
        // 闰日：2024-03-01 紧接 2024-02-29
        assertEquals(
            XmltvParser.daysFromCivil(2024, 2, 29) + 1,
            XmltvParser.daysFromCivil(2024, 3, 1)
        )
    }

    @Test
    fun `节目按时间排序 缺 stop 用下一档补 空标题跳过`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="1"><display-name lang="zh">CCTV1</display-name></channel>
              <channel id="2">
                <display-name>CCTV2 财经</display-name>
                <display-name>CCTV2</display-name>
              </channel>
              <programme start="20261129000000 +0800" stop="20261129010000 +0800" channel="1">
                <title>早间新闻</title><desc>第一档</desc>
              </programme>
              <programme start="20261129013000 +0800" stop="20261129023000 +0800" channel="1">
                <title>生活圈</title>
              </programme>
              <programme start="20261129010000 +0800" channel="1">
                <title>第二节 &amp; 天气</title>
              </programme>
              <programme start="20261129023000 +0800" stop="20261129030000 +0800" channel="1">
                <title>纪录片</title>
              </programme>
              <programme start="20261129030000 +0800" stop="20261129040000 +0800" channel="1">
                <title></title>
              </programme>
              <programme start="20261129000000 +0800" stop="20261129010000 +0800" channel="2">
                <title>财经早班车</title>
              </programme>
            </tv>
        """.trimIndent()

        val r = XmltvParser.parse(xml)
        assertEquals(2, r.names.size)
        assertEquals("CCTV1", r.names["1"])
        assertEquals("CCTV2 财经", r.names["2"])

        val list = r.programmes["1"]!!
        assertEquals(4, list.size)                      // 空标题那条被丢掉
        assertEquals("早间新闻", list[0].title)
        assertEquals("第一档", list[0].desc)
        assertEquals(1795881600000L, list[0].start)
        // 缺 stop：用下一档的开始时间补
        assertEquals("第二节 & 天气", list[1].title)
        assertEquals(1795887000000L, list[1].stop)      // 补成下一档（01:30）的开始
        assertEquals("生活圈", list[2].title)
        // 最后一档保持自己的 stop
        assertEquals("纪录片", list[3].title)
        assertEquals(1795892400000L, list[3].stop)
        assertEquals(1, r.programmes["2"]!!.size)
    }

    @Test
    fun `截断的文档仍然返回已解析的部分`() {
        val xml = """
            <tv>
              <channel id="9"><display-name>CCTV9</display-name></channel>
              <programme start="20261129000000 +0800" stop="20261129010000 +0800" channel="9">
                <title>纪录</title>
              </programme>
              <programme start="20261129010000 +0800" channel="9">
        """.trimIndent()

        val r = XmltvParser.parse(xml)
        assertEquals(1, r.programmes["9"]!!.size)
    }

    @Test
    fun `合法但没有节目的文档返回空结果`() {
        val r = XmltvParser.parse("<html><body>404</body></html>")
        assertTrue(r.programmes.isEmpty())
        assertNull(r.programmes["1"])
    }
}
