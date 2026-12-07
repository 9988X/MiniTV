package com.minitv.live.data

/**
 * 频道。刻意做成薄对象：2 万条列表在 2G 内存盒子上大约 6–9MB，
 * 全部字段都是不可变引用，不做多余拷贝。
 */
class Channel(
    @JvmField val id: Long,
    @JvmField val num: Int,
    @JvmField val name: String,
    @JvmField val url: String,
    @JvmField val group: String,
    @JvmField val logo: String?,
    @JvmField val tvgId: String?
) {
    override fun equals(other: Any?): Boolean = other is Channel && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "$num $name"
}

data class ParseResult(
    val channels: List<Channel>,
    val groups: List<String>,
    val tvgUrl: String?
)
