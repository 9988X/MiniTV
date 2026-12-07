package com.minitv.live.data

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory

/**
 * XMLTV 里的一档节目。
 *
 * 时间统一换算成毫秒时间戳：XMLTV 的 `20261129200000 +0800` 是带时区的墙上时间，
 * 直接按字符串比较会跨时区出错，也会在跨天时算错「正在播」。
 */
class Programme(
    @JvmField val start: Long,
    /** 结束时间；节目单缺 stop 时为 0，由下一档的开始时间补 */
    @JvmField val stop: Long,
    @JvmField val title: String,
    @JvmField val desc: String?
)

/**
 * XMLTV 节目单解析。
 *
 * 用 SAX 流式解析而不是 DOM：真实节目单是 1.4MB / 近万条 <programme>，
 * DOM 会先把整棵树建成对象再丢掉，2G 内存的盒子上一次解析就是一次 GC 尖峰。
 * SAX 只保留当前元素文本，解析完内存里只有最后要用的 [Programme]。
 *
 * 只读三样东西：`<channel id>` + `<display-name>`（用于按名字兜底匹配）、
 * `<programme start stop channel>`、`<title>` / `<desc>`。
 */
object XmltvParser {

    class Result(
        /** channel id -> 频道名（第一个 display-name） */
        @JvmField val names: Map<String, String>,
        /** channel id -> 按开始时间排好序的节目 */
        @JvmField val programmes: Map<String, List<Programme>>
    )

    /** 上限只是防坏文件把内存吃光；正常一份节目单在 1 万条量级 */
    private const val MAX_PROGRAMMES = 200_000

    fun parse(text: String): Result = parse(text.byteInputStream(Charsets.UTF_8))

    fun parse(input: InputStream): Result {
        val handler = Handler(MAX_PROGRAMMES)
        try {
            val factory = SAXParserFactory.newInstance()
            // 禁用外部实体：节目单来自互联网，不该让它顺带去读本地文件
            try { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (e: Exception) { }
            try { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (e: Exception) { }
            try { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) } catch (e: Exception) { }
            factory.isNamespaceAware = false
            factory.newSAXParser().parse(InputSource(input), handler)
        } catch (e: Exception) {
            // 截断的 gz、服务端返回的 HTML 错误页都会落到这里。
            // 已经解析出来的部分仍然有效：宁可显示半份节目单，也别一条都没有。
            if (handler.programmeCount == 0) throw e
        }
        return handler.build()
    }

    private class Handler(private val maxProgrammes: Int) : DefaultHandler() {

        private val names = HashMap<String, String>(256)
        private val map = LinkedHashMap<String, MutableList<Programme>>(256)
        private val text = StringBuilder(96)

        private var channelId: String? = null
        private var inDisplayName = false

        private var progStart = 0L
        private var progStop = 0L
        private var progChannel: String? = null
        private var progTitle: String? = null
        private var progDesc: String? = null
        private var inTitle = false
        private var inDesc = false

        var programmeCount = 0
            private set

        fun build(): Result {
            val out = HashMap<String, List<Programme>>(map.size)
            for ((k, v) in map) {
                // 保持 XML 里的顺序（大多数源本来就按时间排），只在乱序时才排
                var sorted = true
                for (i in 1 until v.size) if (v[i].start < v[i - 1].start) { sorted = false; break }
                if (!sorted) v.sortBy { it.start }
                // stop 缺失的用下一档的开始时间补，最后一档留 0（UI 只显示开始时间）
                for (i in 0 until v.size - 1) {
                    val p = v[i]
                    if (p.stop <= p.start) v[i] = Programme(p.start, v[i + 1].start, p.title, p.desc)
                }
                out[k] = v
            }
            return Result(names, out)
        }

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            when (qName) {
                "channel" -> channelId = attributes?.getValue("id")
                "display-name" -> {
                    // 只取每个频道的第一个名字（通常就是简体中文主名）
                    inDisplayName = channelId != null && !names.containsKey(channelId)
                    text.setLength(0)
                }
                "programme" -> {
                    if (programmeCount >= maxProgrammes) return
                    progStart = parseTime(attributes?.getValue("start") ?: "")
                    progStop = parseTime(attributes?.getValue("stop") ?: "")
                    progChannel = attributes?.getValue("channel")
                    progTitle = null
                    progDesc = null
                }
                "title" -> {
                    inTitle = progChannel != null
                    text.setLength(0)
                }
                "desc" -> {
                    inDesc = progChannel != null
                    text.setLength(0)
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inDisplayName || inTitle || inDesc) text.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            when (qName) {
                "channel" -> channelId = null
                "display-name" -> {
                    if (inDisplayName) {
                        val n = text.toString().trim()
                        val id = channelId
                        if (id != null && n.isNotEmpty() && !names.containsKey(id)) names[id] = n
                    }
                    inDisplayName = false
                }
                "title" -> {
                    if (inTitle) progTitle = text.toString().trim().ifEmpty { null }
                    inTitle = false
                }
                "desc" -> {
                    if (inDesc) progDesc = text.toString().trim().ifEmpty { null }
                    inDesc = false
                }
                "programme" -> {
                    if (progChannel != null) {
                        val title = progTitle
                        // 没有标题的节目行没有展示价值
                        if (progStart > 0 && !title.isNullOrEmpty()) {
                            val stop = if (progStop > progStart) progStop else 0L
                            map.getOrPut(progChannel!!) { ArrayList(48) }.add(Programme(progStart, stop, title, progDesc))
                            programmeCount++
                        }
                    }
                    progChannel = null
                    progTitle = null
                    progDesc = null
                    progStart = 0L
                    progStop = 0L
                }
            }
        }
    }

    // ------------------------------------------------------------ 时间

    private val DIGITS = Regex("""(\d{4})\D+(\d{1,2})\D+(\d{1,2})\D+(\d{1,2})\D+(\d{1,2})(?:\D+(\d{1,2}))?""")

    /** 结尾的时区：+0800 / +08:00 / -0530 / Z */
    private val TZ_AT_END = Regex("""([+-]\d{1,2}:?\d{0,2}|[Zz])\s*$""")

    /**
     * 解析 `20261129200000 +0800` / `20261129200000` / `2026-11-29 20:00:00 +08:00`。
     *
     * 不走 SimpleDateFormat（非线程安全，每条都要建一大堆内部状态），
     * 固定宽度格式直接按位取数 + 自己算天数；带分隔符的少见写法才退回正则。
     *
     * 时区先单独摘出来再解析时间：否则 `12:30 +08:00` 里的 `+08` 会被当成「秒」，
     * 整条节目往东偏 8 小时（这个坑真的踩过一次）。
     *
     * @return epoch 毫秒；格式非法返回 0（调用方据此跳过这条）
     */
    internal fun parseTime(raw: String): Long {
        val src = raw.trim()
        val tz = TZ_AT_END.find(src)
        val s = if (tz != null) src.substring(0, tz.range.first).trim() else src
        if (s.length < 10) return 0

        var year: Int
        var month: Int
        var day: Int
        var hour: Int
        var minute: Int
        var second = 0
        var pos: Int

        // 紧凑格式要求前 12 位全是数字：2026-11-29 这种带分隔符的不能按固定宽度切
        var compact = s.length >= 12
        if (compact) {
            for (k in 0 until 12) if (s[k] !in '0'..'9') { compact = false; break }
        }
        if (compact) {
            fun take(at: Int, n: Int): Int {
                if (at + n > s.length) return -1
                var v = 0
                for (k in 0 until n) {
                    val c = s[at + k]
                    if (c < '0' || c > '9') return -1
                    v = v * 10 + (c - '0')
                }
                return v
            }
            year = take(0, 4); month = take(4, 2); day = take(6, 2)
            hour = take(8, 2); minute = take(10, 2)
            pos = 12
            if (year < 0 || month < 0 || day < 0 || hour < 0 || minute < 0) return 0
            val sec = take(12, 2)
            if (sec >= 0) { second = sec; pos = 14 }
        } else {
            val m = DIGITS.find(s) ?: return 0
            year = m.groupValues[1].toInt()
            month = m.groupValues[2].toInt()
            day = m.groupValues[3].toInt()
            hour = m.groupValues[4].toInt()
            minute = m.groupValues[5].toInt()
            second = m.groupValues[6].toIntOrNull() ?: 0
            pos = m.range.last + 1
        }
        if (pos <= 0) return 0
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) return 0
        if (year < 1970 || year > 2200) return 0

        val days = daysFromCivil(year, month, day)
        val wallSeconds = days * 86400L + hour * 3600L + minute * 60L + second
        val offsetMin = tz?.let { parseOffset(it.groupValues[1]) }

        return if (offsetMin != null) {
            (wallSeconds - offsetMin * 60L) * 1000L
        } else {
            // 没写时区：按设备时区的偏移换算（国内源几乎都写 +0800，这里只兜底）
            val approx = wallSeconds * 1000L
            (wallSeconds - TimeZone.getDefault().getOffset(approx) / 1000L) * 1000L
        }
    }

    /** `+0800` / `+08:00` / `-0530` / `Z` → 分钟 */
    private fun parseOffset(v: String): Int? {
        if (v == "Z" || v == "z") return 0
        if (v.isEmpty()) return null
        val sign = if (v[0] == '-') -1 else 1
        val digits = buildString {
            for (c in v) if (c in '0'..'9') append(c)
        }
        if (digits.length < 2) return null
        val h = digits.substring(0, 2).toInt()
        val m = if (digits.length >= 4) digits.substring(2, 4).toInt() else 0
        if (h > 14 || m > 59) return null
        return sign * (h * 60 + m)
    }

    /**
     * Howard Hinnant 的 days_from_civil：公历年月日 → 1970-01-01 起的天数。
     * 纯整数运算，避开 Calendar 的时区/夏令时状态，也不受设备时区影响。
     */
    internal fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        var y = year.toLong()
        val m = month.toLong()
        val d = day.toLong()
        if (m <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }
}
