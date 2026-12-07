package com.minitv.live.player

import android.content.Context

/**
 * 按「源地址」记住上次真正用上的解码器。
 *
 * 记住隔行源可在下一次起播前接入 GPU 去隔行，省去一次重连。
 *
 * 硬解成功的源也记一条（解码器名 + 音频解码器名），下次在候选列表里排到第一位，
 * 省掉「逐个解码器试过去」的初始化耗时 —— 名字失效时自然回落到系统默认顺序。
 *
 * 存储刻意用 URL 的短哈希做键：2 万条频道也不过几十 KB，并且不会因为地址超长撑爆 prefs。
 */
class DecoderMemory(context: Context) {

    private val prefs = context.getSharedPreferences("decoders", Context.MODE_PRIVATE)

    // 旧版本的软解标记也来自已识别的隔行源。
    data class Entry(val interlaced: Boolean, val video: String?, val audio: String?)

    fun get(url: String?): Entry? {
        if (url.isNullOrEmpty()) return null
        val raw = prefs.getString(key(url), null) ?: return null
        val f = raw.split('|')
        if (f.size < 3) return null
        return Entry(f[0] == "1", f[1].ifEmpty { null }, f[2].ifEmpty { null })
    }

    fun put(url: String?, e: Entry) {
        if (url.isNullOrEmpty()) return
        // 换源换得再勤，几千条也够用了；超了整体清一次，比逐条淘汰简单且不影响正确性
        if (prefs.all.size > MAX) prefs.edit().clear().apply()
        val v = "${if (e.interlaced) 1 else 0}|${e.video ?: ""}|${e.audio ?: ""}"
        prefs.edit().putString(key(url), v).apply()
    }

    /** 这个源上次用过的、与 mime 对应的解码器名，用来在候选列表里排第一 */
    fun preferred(url: String?, mime: String?): String? {
        if (url == null || mime == null) return null
        val e = get(url) ?: return null
        val name = if (mime.startsWith("audio/")) e.audio else e.video
        // JLayer 软解（mp2-jlayer）不是系统解码器，别拿它去候选列表里找
        return name?.takeIf { !it.startsWith("mp2-") }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** URL 的短键：hash + 长度，两个不同地址撞上的概率可以忽略 */
    private fun key(url: String): String = Integer.toHexString(url.hashCode()) + "-" + url.length

    private companion object {
        const val MAX = 3000
    }
}
