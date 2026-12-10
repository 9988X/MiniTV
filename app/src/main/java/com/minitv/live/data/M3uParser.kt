package com.minitv.live.data

/**
 * m3u / m3u8 / txt 播放列表解析。
 *
 * 手写逐行扫描，不用正则、不用 split：2 万行列表实测 ~20ms（中端盒子），
 * 正则版本要 300ms 以上，且会在解析期产生大量临时对象触发 GC 卡顿。
 */
object M3uParser {

    private const val DEFAULT_GROUP = "未分组"

    fun parse(text: String, startNum: Int = 1): ParseResult {
        val entries = ArrayList<ChannelEntry>(256)
        val namedChannels = HashMap<String, ChannelEntry>()
        val groupSet = LinkedHashSet<String>()
        var tvgUrl: String? = null

        var pending: ExtInf? = null
        var pendingGroup: String? = null

        var txtGroup: String? = null
        val n = text.length
        var pos = 0

        while (pos < n) {
            var end = text.indexOf('\n', pos)
            if (end < 0) end = n
            var lineEnd = end
            if (lineEnd > pos && text[lineEnd - 1] == '\r') lineEnd--

            val len = lineEnd - pos
            if (len > 0) {
                val c0 = text[pos]
                if (c0 == '#') {
                    // 注释 / 指令行
                    if (len > 8 && text.startsWith("#EXTINF:", pos)) {
                        pending = parseExtInf(text, pos + 8, lineEnd)
                        pendingGroup = pending.group
                    } else if (len > 9 && text.startsWith("#EXTGRP:", pos)) {
                        pendingGroup = text.substring(pos + 8, lineEnd).trim().ifEmpty { null }
                    } else if (len > 7 && text.startsWith("#EXTM3U", pos)) {
                        tvgUrl = attrValue(text, pos, lineEnd, "x-tvg-url")
                            ?: attrValue(text, pos, lineEnd, "url-tvg")
                    } else if (len > 12 && text.startsWith("#EXT-X-", pos)) {
                        // HLS 播放列表被误当频道列表：整体忽略
                    }
                    // 其它 # 开头（#EXTVLCOPT、#KODIPROP、#EXT-X-*）直接跳过
                } else if (containsGenre(text, pos, lineEnd)) {
                    // txt 格式的分组头：`央视,#genre#`
                    val comma = text.indexOf(',', pos)
                    if (comma in pos until lineEnd) {
                        txtGroup = text.substring(pos, comma).trim().ifEmpty { null }
                    }
                } else {
                    // 数据行：可能是 url，也可能是 txt 的 "名称,url"
                    var name: String? = null
                    var urlStart = pos
                    val comma = indexOfCommaBeforeUrl(text, pos, lineEnd)
                    if (comma >= 0) {
                        name = text.substring(pos, comma).trim()
                        urlStart = comma + 1
                        while (urlStart < lineEnd && text[urlStart] == ' ') urlStart++
                    }
                    if (urlStart < lineEnd) {
                        val group = pendingGroup ?: txtGroup ?: DEFAULT_GROUP
                        val display = pending?.name
                            ?: name?.ifEmpty { null }
                            ?: fallbackName(text, urlStart, lineEnd)
                        val tvgName = pending?.tvgName
                        val responseTimeMs = pending?.responseTimeMs
                        var entry = tvgName?.let(namedChannels::get)

                        // 多线路：TXT 常见 "url1#url2#url3"。
                        // 先判断行内是否有 '#'，避免 String.indexOf 扫到文件尾（O(n^2)）。
                        var segStart = urlStart
                        while (segStart < lineEnd) {
                            var segEnd = segStart
                            while (segEnd < lineEnd && text[segEnd] != '#') segEnd++
                            var s0 = segStart
                            var e0 = segEnd
                            while (s0 < e0 && text[s0] == ' ') s0++
                            while (e0 > s0 && text[e0 - 1] == ' ') e0--
                            if (e0 > s0) {
                                val url = text.substring(s0, e0)
                                if (isPlayableUrl(url)) {
                                    if (entry == null) {
                                        entry = ChannelEntry(display, group, pending?.logo, pending?.tvgId)
                                        entries.add(entry)
                                        if (tvgName != null) namedChannels[tvgName] = entry
                                        groupSet.add(group)
                                    }
                                    val previous = entry.lines[url]
                                    if (previous == null || responseTimeMs != null &&
                                        (previous.responseTimeMs == null || responseTimeMs < previous.responseTimeMs)
                                    ) {
                                        entry.lines[url] = ChannelLine(url, responseTimeMs)
                                    }
                                }
                            }
                            if (segEnd >= lineEnd) break
                            segStart = segEnd + 1
                        }
                    }
                    pending = null
                    pendingGroup = null
                }
            }
            pos = end + 1
        }

        val groups = ArrayList<String>(groupSet.size + 2)
        // 「全部频道」永远排第一
        groups.add(ALL)
        groups.addAll(groupSet)
        val channels = entries.mapIndexed { i, entry ->
            val lines = entry.lines.values.toList()
            Channel(stableId(lines.first().url), startNum + i, entry.name, lines, entry.group, entry.logo, entry.tvgId)
        }
        return ParseResult(channels, groups, tvgUrl)
    }

    const val ALL = "全部频道"

    /** 频道 id 沿用第一条线路的 URL 散列。 */
    fun stableId(url: String): Long {
        var h = 1125899906842597L
        for (i in url.indices) h = 31 * h + url[i].code.toLong()
        return h and 0x7FFFFFFFFFFFFFFFL
    }

    private class ChannelEntry(
        val name: String,
        val group: String,
        val logo: String?,
        val tvgId: String?
    ) {
        val lines = LinkedHashMap<String, ChannelLine>()
    }

    private class ExtInf(
        val name: String?,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val tvgName: String?,
        val responseTimeMs: Int?
    )

    /** 解析 `#EXTINF:-1 tvg-id="x" group-title="y",频道名`，正确处理引号内的逗号。 */
    private fun parseExtInf(text: String, start: Int, end: Int): ExtInf {
        var name: String? = null
        var logo: String? = null
        var group: String? = null
        var tvgId: String? = null
        var tvgName: String? = null
        var responseTimeMs: Int? = null

        var i = start
        var inQuote = false
        var titleStart = -1
        while (i < end) {
            val c = text[i]
            if (c == '"') {
                inQuote = !inQuote
            } else if (c == ',' && !inQuote) {
                titleStart = i + 1
                break
            }
            i++
        }
        val attrEnd = if (titleStart > 0) titleStart - 1 else end
        if (titleStart in 0 until end) {
            name = text.substring(titleStart, end).trim().ifEmpty { null }
        }

        var j = start
        while (j < attrEnd) {
            while (j < attrEnd && text[j] == ' ') j++
            if (j >= attrEnd) break
            // 读 key：到 '=' 或空格为止（`-1` 这种没有值的时间长度 token 直接跳过）
            var k = j
            while (k < attrEnd && text[k] != '=' && text[k] != ' ') k++
            if (k >= attrEnd) break
            if (text[k] == ' ') { j = k + 1; continue }
            val key = text.substring(j, k)
            var v = k + 1
            val value: String
            if (v < attrEnd && text[v] == '"') {
                v++
                val close = text.indexOf('"', v)
                val stop = if (close in v until attrEnd) close else attrEnd
                value = text.substring(v, stop)
                j = stop + 1
            } else {
                var stop = v
                while (stop < attrEnd && text[stop] != ' ') stop++
                value = text.substring(v, stop)
                j = stop
            }
            when (key) {
                "tvg-logo" -> logo = value.ifEmpty { null }
                "group-title" -> group = value.ifEmpty { null }
                "tvg-id" -> tvgId = value.ifEmpty { null }
                "tvg-name" -> tvgName = value.trim().ifEmpty { null }
                "response-time" -> responseTimeMs = value.trim().removeSuffix("ms").trim().toIntOrNull()?.takeIf { it >= 0 }
            }
        }
        // group 为空时退回 tvg-id 前缀太玄学，这里直接留空由上层归入「未分组」
        return ExtInf(name ?: tvgName, logo, group, tvgId, tvgName, responseTimeMs)
    }

    private fun attrValue(text: String, start: Int, end: Int, key: String): String? {
        val k = "$key="
        val idx = text.indexOf(k, start)
        if (idx < 0 || idx > end) return null
        var v = idx + k.length
        if (v >= end) return null
        if (text[v] == '"') {
            val close = text.indexOf('"', v + 1)
            if (close in (v + 1) until end) return text.substring(v + 1, close).ifEmpty { null }
            return null
        }
        var stop = v
        while (stop < end && text[stop] != ' ') stop++
        return text.substring(v, stop).ifEmpty { null }
    }

    private fun containsGenre(text: String, start: Int, end: Int): Boolean {
        val last = end - GENRE.length
        var i = start
        while (i <= last) {
            if (text[i] == '#' && text.startsWith(GENRE, i)) return true
            i++
        }
        return false
    }

    private const val GENRE = "#genre#"

    /** 找「名称,url」里的逗号：逗号必须在 :// 之前，避免误切带逗号的 url 参数。 */
    private fun indexOfCommaBeforeUrl(text: String, start: Int, end: Int): Int {
        var i = start
        while (i < end) {
            val c = text[i]
            if (c == ',') return i
            if (c == ':' && i + 2 < end && text[i + 1] == '/' && text[i + 2] == '/') return -1
            i++
        }
        return -1
    }

    private fun fallbackName(text: String, start: Int, end: Int): String {
        val url = text.substring(start, end)
        val q = url.indexOf('?')
        val path = if (q > 0) url.substring(0, q) else url
        val slash = path.lastIndexOf('/')
        val tail = if (slash >= 0 && slash < path.length - 1) path.substring(slash + 1) else path
        return tail.ifEmpty { "频道" }
    }

    private fun isPlayableUrl(u: String): Boolean {
        if (u.isEmpty() || u.length > 2048) return false
        return u.startsWith("http://") || u.startsWith("https://") ||
            u.startsWith("rtsp://") || u.startsWith("rtsps://") ||
            u.startsWith("rtmp://") || u.startsWith("rtmps://") ||
            u.startsWith("udp://") || u.startsWith("rtp://") ||
            u.startsWith("file://") || u.startsWith("content://")
    }
}
