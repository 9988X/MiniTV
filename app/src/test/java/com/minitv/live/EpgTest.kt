package com.minitv.live

import com.minitv.live.data.Channel
import com.minitv.live.data.ChannelLine
import com.minitv.live.data.Epg
import com.minitv.live.data.Programme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 节目单查找。真实源的坑主要在「怎么把一个频道对到节目单上」：
 * tvg-id 不写、写了但带前导零、以及完全不写只能按名字猜。
 */
class EpgTest {

    /** 2026-11-29 00:00:00 +0800 */
    private fun at(hour: Int, minute: Int = 0): Long =
        1795881600000L + (hour * 3600L + minute * 60L) * 1000L

    private var seq = 0L
    private fun ch(num: Int = 1, name: String = "CCTV1", tvgId: String? = null): Channel {
        seq++
        return Channel(seq, num, name, listOf(ChannelLine("http://example/$seq")), "央视", null, tvgId)
    }

    private fun prog(start: Long, stop: Long, title: String) =
        Programme(start, stop, title, null)

    private var preferChannelName = false
    private val epg = Epg(
        names = mapOf(
            "1" to "CCTV1",
            "7" to "CCTV7 军事",
            "16" to "CCTV16 奥林匹克"
        ),
        programmes = mapOf(
            "1" to listOf(
                prog(at(0), at(1), "午夜剧场"),
                prog(at(1), at(2), "生活圈"),
                prog(at(2), at(3), "新闻直播间"),
                prog(at(4), at(6), "纪录片")
            ),
            "7" to listOf(prog(at(0), at(0, 30), "军事报道")),
            "16" to listOf(prog(at(2), at(4), "奥运赛事"))
        ),
        fetchedAt = 1795881600000L,
        url = "http://epg.example/e.xml",
        preferChannelName = { preferChannelName }
    )

    @Test
    fun `按 tvg-id 精确匹配`() {
        val list = epg.forChannel(ch(name = "随便叫什么都行", tvgId = "7"))
        assertEquals(1, list.size)
        assertEquals("军事报道", list[0].title)
    }

    @Test
    fun `tvg-id 带前导零也能对上`() {
        assertEquals("军事报道", epg.forChannel(ch(name = "x", tvgId = "007"))[0].title)
    }

    @Test
    fun `没有 tvg-id 时按规范化频道名兜底`() {
        // 空格、连字符、清晰度后缀都不影响
        assertEquals("军事报道", epg.forChannel(ch(name = "CCTV7  军事 高清"))[0].title)
        assertEquals("奥运赛事", epg.forChannel(ch(name = "CCTV16 奥林匹克 4K"))[0].title)
    }

    @Test
    fun `CCTV1 综合能匹配节目单中的简写`() {
        preferChannelName = true
        assertEquals("午夜剧场", epg.now(ch(name = "CCTV1 综合"), at(0))?.title)
    }

    @Test
    fun `央视各台全称能匹配 XMLTV 的台号简写`() {
        val labels = listOf(
            "综合", "财经", "综艺", "中文国际", "体育", "电影", "国防军事", "电视剧", "纪录",
            "科教", "戏曲", "社会与法", "新闻", "少儿", "音乐", "奥林匹克", "农业农村"
        )
        val guide = guideWithNames(*(1..labels.size).map { "CCTV$it" }.toTypedArray())
        for ((i, label) in labels.withIndex()) {
            val number = i + 1
            val name = "CCTV$number $label 高清"
            assertEquals(name, "CCTV$number", guide.now(ch(name = name), at(0))?.title)
        }
    }

    @Test
    fun `名称简写可匹配 XMLTV 全称并区分独立频道`() {
        val guide = guideWithNames("CCTV10 科教", "CCTV5 体育", "CCTV5＋ 体育赛事", "CCTV4欧洲", "CCTV4K")
        assertNull(guide.now(ch(name = "CCTV1 综合"), at(0)))
        assertNull(guide.now(ch(name = "CCTV4 中文国际"), at(0)))
        assertEquals("CCTV10 科教", guide.now(ch(name = "CCTV-10"), at(0))?.title)
        assertEquals("CCTV5 体育", guide.now(ch(name = "CCTV5"), at(0))?.title)
        assertEquals("CCTV5＋ 体育赛事", guide.now(ch(name = "CCTV5+"), at(0))?.title)
        assertEquals("CCTV5＋ 体育赛事", guide.now(ch(name = "CCTV-5PLUS"), at(0))?.title)
        assertEquals("CCTV4K", guide.now(ch(name = "CCTV 4K 超高清"), at(0))?.title)
    }

    @Test
    fun `央视数字频道可匹配带前缀或不带前缀的节目单名称`() {
        val names = mapOf(
            "CCTV5+ 体育赛事" to "体育赛事频道",
            "CCTV 第一剧场" to "第一剧场",
            "CCTV 风云剧场" to "央视风云剧场",
            "CCTV 怀旧剧场" to "CCTV怀旧剧场",
            "CCTV 风云音乐" to "风云音乐高清",
            "CCTV 风云足球" to "中央电视台风云足球频道",
            "CCTV 世界地理" to "世界地理",
            "CCTV 兵器科技" to "央视兵器科技高清频道",
            "CCTV 央视台球" to "央视台球",
            "CCTV 央视文化精品" to "文化精品频道",
            "CCTV 女性时尚" to "女性时尚",
            "CCTV 高尔夫网球" to "高尔夫网球"
        )
        val guide = guideWithNames(*names.values.toTypedArray())
        for ((playlistName, guideName) in names) {
            assertEquals(playlistName, guideName, guide.now(ch(name = playlistName), at(0))?.title)
        }
        assertNull(guide.now(ch(name = "CCTV5 体育"), at(0)))
        assertNull(guide.now(ch(name = "风云"), at(0)))
    }

    @Test
    fun `完整名称优先于央视别名和清晰度简写`() {
        val guide = guideWithNames("CCTV1", "CCTV1 综合高清", "CCTV1 综合", "第一剧场", "CCTV 第一剧场")
        assertEquals("CCTV1 综合", guide.now(ch(name = "CCTV1 综合"), at(0))?.title)
        assertEquals("CCTV 第一剧场", guide.now(ch(name = "CCTV 第一剧场"), at(0))?.title)
    }

    private fun guideWithNames(vararg names: String): Epg {
        val channelNames = names.associateBy { it }
        val programmes = channelNames.mapValues { (_, name) -> listOf(prog(at(0), at(1), name)) }
        return Epg(channelNames, programmes, at(0), null)
    }

    @Test
    fun `切换优先级立即更新同一频道的匹配结果`() {
        val c = ch(name = "cctv-7（军事）高清", tvgId = "1")
        assertEquals("午夜剧场", epg.now(c, at(0))?.title)

        preferChannelName = true
        assertEquals("军事报道", epg.now(c, at(0))?.title)

        preferChannelName = false
        assertEquals("午夜剧场", epg.now(c, at(0))?.title)
    }

    @Test
    fun `优先按频道名称匹配时仍可用 tvg-id 兜底`() {
        preferChannelName = true
        val c = ch(name = "节目单里没有这个名称", tvgId = "007")
        assertEquals("军事报道", epg.forChannel(c).single().title)
    }

    @Test
    fun `同一播放地址有不同频道名时分别匹配`() {
        preferChannelName = true
        val first = ch(name = "CCTV1")
        val second = Channel(first.id, 2, "CCTV7 军事", first.lines, first.group, null, null)
        assertEquals("午夜剧场", epg.forChannel(first).first().title)
        assertEquals("军事报道", epg.forChannel(second).single().title)
    }

    @Test
    fun `对不上节目单时返回空列表 不抛异常`() {
        val list = epg.forChannel(ch(name = "不存在的台", tvgId = "999"))
        assertTrue(list.isEmpty())
        assertNull(epg.now(ch(name = "不存在的台", tvgId = "999"), at(1)))
        assertNull(epg.next(ch(name = "不存在的台", tvgId = "999"), at(1)))
    }

    @Test
    fun `now 落在节目区间内`() {
        val c = ch(tvgId = "1")
        assertEquals("午夜剧场", epg.now(c, at(0, 30))!!.title)
        assertEquals("生活圈", epg.now(c, at(1, 0))!!.title)
        assertEquals("新闻直播间", epg.now(c, at(2, 59))!!.title)
        // 03:00–04:00 是空档
        assertNull(epg.now(c, at(3, 10)))
    }

    @Test
    fun `next 取下一个即将开播的节目`() {
        val c = ch(tvgId = "1")
        assertEquals("生活圈", epg.next(c, at(0, 30))!!.title)
        // 整点开播时，正在播的这档不算 next
        assertEquals("新闻直播间", epg.next(c, at(1, 0))!!.title)
        assertNull(epg.next(c, at(6)))
    }

    @Test
    fun `day 只取与当天有交集的节目`() {
        val c = ch(tvgId = "1")
        assertEquals(4, epg.day(c, at(0), at(24)).size)
        assertEquals(2, epg.day(c, at(1), at(3)).size)
        assertEquals(0, epg.day(c, at(6), at(24)).size)
    }

    @Test
    fun `统计信息对得上`() {
        assertEquals(3, epg.channelCount)
        assertEquals(6, epg.programmeCount)
        assertEquals(at(0), epg.minStart)
        assertEquals(at(6), epg.maxStop)
        assertEquals("CCTV7 军事", epg.displayName("7"))
    }
}
