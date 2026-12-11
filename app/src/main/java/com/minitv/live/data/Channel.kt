package com.minitv.live.data

data class ChannelLine(
    val url: String,
    val responseTimeMs: Int? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val isHls: Boolean = false
) {
    internal val playbackUserAgent: String get() = userAgent ?: Net.userAgent
    internal val playbackReferer: String? get() = referer ?: Net.referer
}

/** 频道与它在列表中的所有线路。 */
class Channel(
    @JvmField val id: Long,
    @JvmField val num: Int,
    @JvmField val name: String,
    @JvmField val lines: List<ChannelLine>,
    @JvmField val group: String,
    @JvmField val logo: String?,
    @JvmField val tvgId: String?
) {
    val url: String get() = lines.first().url

    override fun equals(other: Any?): Boolean = other is Channel && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "$num $name"
}

data class ParseResult(
    val channels: List<Channel>,
    val groups: List<String>,
    val tvgUrl: String?
)
