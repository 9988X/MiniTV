package com.minitv.live.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 一份解析好的节目单。
 *
 * 默认先匹配 `tvg-id`，也可优先按规范化后的频道名称匹配（CCTV1 / CCTV-1 / CCTV1高清）。
 * 名称匹配结果按原始频道名缓存，播放列表里的同一地址可能有不同的频道名。
 */
class Epg(
    @JvmField val names: Map<String, String>,
    @JvmField val programmes: Map<String, List<Programme>>,
    /** 拉取完成时间，用来判断缓存是否过期 */
    @JvmField val fetchedAt: Long,
    /** 这份数据对应的 EPG 地址，换源后不能混用 */
    @JvmField val url: String?,
    private val preferChannelName: () -> Boolean = { false }
) {

    private val byName = ConcurrentHashMap<String, List<Programme>>(64)

    /** 规范化频道名和别名 -> 节目表 */
    private val nameIndex = buildNameIndex()

    val channelCount: Int get() = programmes.size

    val programmeCount: Int by lazy { programmes.values.sumOf { it.size } }

    val minStart: Long by lazy {
        var v = Long.MAX_VALUE
        for (list in programmes.values) if (list.isNotEmpty() && list[0].start < v) v = list[0].start
        if (v == Long.MAX_VALUE) 0L else v
    }

    val maxStop: Long by lazy {
        var v = 0L
        for (list in programmes.values) {
            if (list.isEmpty()) continue
            val last = list[list.size - 1]
            val end = if (last.stop > 0) last.stop else last.start + 3600_000L
            if (end > v) v = end
        }
        v
    }

    val isEmpty: Boolean get() = programmes.isEmpty()

    /** 该频道整份节目表（按开始时间升序），没有节目单返回空列表 */
    fun forChannel(channel: Channel): List<Programme> {
        if (preferChannelName()) {
            return matchByName(channel.name).ifEmpty { matchById(channel.tvgId).orEmpty() }
        }
        return matchById(channel.tvgId) ?: matchByName(channel.name)
    }

    /** 此刻正在播的节目；节目单有空档、或已经跑完时返回 null */
    fun now(channel: Channel, at: Long = System.currentTimeMillis()): Programme? {
        val list = forChannel(channel)
        if (list.isEmpty()) return null
        var lo = 0
        var hi = list.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].start <= at) { found = mid; lo = mid + 1 } else hi = mid - 1
        }
        if (found < 0) return null
        val p = list[found]
        if (p.stop > 0 && p.stop <= at) return null
        return p
    }

    /** 下一个即将开播的节目；没有则 null */
    fun next(channel: Channel, at: Long = System.currentTimeMillis()): Programme? {
        val list = forChannel(channel)
        var lo = 0
        var hi = list.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].start > at) { found = mid; hi = mid - 1 } else lo = mid + 1
        }
        return if (found >= 0) list[found] else null
    }

    /** 落在 [from, to) 里的节目（跨天节目只要与本日有交集就算） */
    fun day(channel: Channel, from: Long, to: Long): List<Programme> {
        val list = forChannel(channel)
        if (list.isEmpty()) return emptyList()
        val out = ArrayList<Programme>(24)
        for (p in list) {
            if (p.start >= to) break
            val end = if (p.stop > 0) p.stop else p.start
            if (end <= from) continue
            out.add(p)
        }
        return out
    }

    fun displayName(id: String): String? = names[id]

    // ------------------------------------------------------------ 匹配

    private fun matchById(tvgId: String?): List<Programme>? {
        val id = tvgId?.trim().orEmpty()
        if (id.isEmpty()) return null
        programmes[id]?.let { return it }
        // 有的源写 007，XMLTV 里是 7
        val stripped = id.trimStart('0')
        return if (stripped.isNotEmpty() && stripped != id) programmes[stripped] else null
    }

    private fun matchByName(name: String): List<Programme> = byName.getOrPut(name) {
        val key = normalizeName(name)
        nameIndex[key]?.let { return@getOrPut it }
        val withoutQuality = stripQuality(key)
        (nameIndex[withoutQuality] ?: cctvKey(key)?.let { nameIndex[it] }).orEmpty()
    }

    private fun buildNameIndex(): Map<String, List<Programme>> {
        val exact = LinkedHashMap<String, List<Programme>>(names.size)
        for ((id, name) in names) {
            val schedule = programmes[id].orEmpty()
            if (schedule.isEmpty()) continue
            val key = normalizeName(name)
            if (key.isNotEmpty()) exact.getOrPut(key) { schedule }
        }

        // 先登记完整名称，避免简写或清晰度别名覆盖它。
        val index = HashMap(exact)
        for ((key, schedule) in exact) index.getOrPut(stripQuality(key)) { schedule }
        for ((key, schedule) in exact) {
            val alias = cctvKey(key) ?: continue
            index.getOrPut(alias) { schedule }
        }
        return index
    }

    private companion object {

        /** 清晰度 / 载体后缀：CCTV1高清 与 CCTV1 是同一个台 */
        private val QUALITY = arrayOf("超高清", "高清", "标清", "4k", "uhd", "hd", "sd")

        private val CCTV_NUMBER = Regex("""0*(\d+)(\+|plus)?(.*)""")
        private val CCTV_LABELS = mapOf(
            "1" to setOf("综合"),
            "2" to setOf("财经"),
            "3" to setOf("综艺"),
            "4" to setOf("中文国际"),
            "5" to setOf("体育"),
            "5+" to setOf("体育赛事", "赛事"),
            "6" to setOf("电影"),
            "7" to setOf("国防军事", "军事"),
            "8" to setOf("电视剧"),
            "9" to setOf("纪录", "记录", "纪录片"),
            "10" to setOf("科教"),
            "11" to setOf("戏曲"),
            "12" to setOf("社会与法"),
            "13" to setOf("新闻"),
            "14" to setOf("少儿"),
            "15" to setOf("音乐"),
            "16" to setOf("奥林匹克"),
            "17" to setOf("农业农村")
        )
        private val CCTV_DIGITAL_NAMES = setOf(
            "第一剧场", "风云剧场", "怀旧剧场", "风云音乐", "风云足球", "世界地理", "兵器科技",
            "台球", "文化精品", "女性时尚", "高尔夫网球"
        )

        fun normalizeName(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (c in raw) {
                when {
                    c.isLetterOrDigit() -> sb.append(c.lowercaseChar())
                    c == '+' || c == '＋' -> sb.append('+') // 区分 CCTV5 和 CCTV5+
                }
            }
            return sb.toString()
        }

        fun stripQuality(key: String): String {
            var name = key
            while (name != "cctv4k") { // CCTV4K 是独立频道
                val suffix = QUALITY.firstOrNull { name.length > it.length && name.endsWith(it) } ?: break
                name = name.dropLast(suffix.length)
            }
            return name
        }

        fun cctvKey(key: String): String? {
            val withoutBrand = key.removePrefix("cctv").removePrefix("中央电视台").removePrefix("央视")
            val name = stripQuality(withoutBrand.removeSuffix("频道")).removeSuffix("频道")
            if (name == "体育赛事") return "cctv5+"
            if (name in CCTV_DIGITAL_NAMES) return "cctv$name"
            if (withoutBrand == key) return null
            if (name == "4k") return "cctv4k"

            val match = CCTV_NUMBER.matchEntire(name) ?: return null
            val (number, plus, label) = match.destructured
            val channel = if (plus.isEmpty()) number else "$number+"
            val labels = CCTV_LABELS[channel] ?: return null
            val shortLabel = label.removePrefix("套")
            return if (shortLabel.isEmpty() || shortLabel in labels) "cctv$channel" else null
        }
    }
}
