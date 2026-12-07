package com.minitv.live.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 有上限地读取输入流。超过 [maxBytes] 返回 null，且最多只会从流里读 maxBytes + 1 字节。
 * 独立成顶层函数便于用普通 JVM 单测覆盖，不需要初始化 Android Handler。
 */
internal fun readLimited(input: InputStream, maxBytes: Int): ByteArray? {
    require(maxBytes >= 0)
    val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val want = minOf(buffer.size, maxBytes - total + 1)
        if (want <= 0) return null
        val n = input.read(buffer, 0, want)
        if (n < 0) break
        total += n
        if (total > maxBytes) return null
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/**
 * 频道台标（M3U 的 tvg-logo）加载器。
 *
 * 频道列表和播放浮层共用两个后台线程、内存 LRU、磁盘缓存及失败名单。
 *
 * 缓存分三层：
 *  1. 内存 LRU（48 张）——同一个进程内换台秒显；
 *  2. 磁盘（filesDir/logos）——重启 / 重装配置后不再重复下载同一张台标；
 *  3. 失败标记（filesDir/logo-misses，6 小时）——失效 URL 不必每次启动都去撞 404。
 * 同一 URL 在多个台标位同时出现时只会发起一次加载，结果回填给所有还在等它的视图。
 */
internal object LogoLoader {

    /**
     * 限制解码后的最长边，控制台标缓存的内存占用。
     * 以常见 5:3 素材为例，48 张 × 256×154×4B ≈ 7.5 MB。
     */
    private const val MAX_SIDE = 256
    private const val MAX_FILES = 256
    private const val MAX_BYTES = 12L * 1024 * 1024
    private const val MAX_MISS_FILES = 512
    private const val MISS_TTL_MS = 6L * 60 * 60 * 1000
    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

    private val cache = LruCache<String, Bitmap>(48)
    private val failedAt: MutableMap<String, Long> = Collections.synchronizedMap(HashMap())
    private val diskLock = Any()

    /** 只在主线程读写：url -> 正在等这张图的台标位。 */
    private val pending = HashMap<String, MutableList<Ref>>()
    /** url -> 当前加载任务的 generation；用于去重和丢弃清缓存前的旧任务。 */
    private val loading = HashMap<String, Int>()

    @Volatile private var logoDir: File? = null
    @Volatile private var missDir: File? = null

    private val pool = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(16),
        { r -> Thread(r, "minitv-logo").apply { isDaemon = true } }
    )
    private val main = Handler(Looper.getMainLooper())

    /** 清理缓存时自增，早于清理发出的加载结果即使晚到也不能再写回缓存。 */
    private var generation = 0

    private class Ref(iv: ImageView, tv: TextView) {
        val iv = WeakReference(iv)
        val tv = WeakReference(tv)
    }

    /** 磁盘缓存占用，用于设置页显示。 */
    data class CacheInfo(val count: Int, val bytes: Long)

    /** 建议在 Application.onCreate 里调用；没调用时 load() 会从 View 的 Context 兜底初始化。 */
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        logoDir = File(app.filesDir, "logos").apply { mkdirs() }
        missDir = File(app.filesDir, "logo-misses").apply { mkdirs() }
    }

    fun cacheInfo(context: Context): CacheInfo {
        if (logoDir == null) init(context)
        val files = logoDir?.listFiles()?.filter { it.isFile } ?: emptyList()
        return CacheInfo(files.size, files.sumOf { it.length() })
    }

    /** 清掉内存 + 磁盘 + 失败记录；下次加载会重新联网。 */
    fun clearCache(context: Context): CacheInfo {
        if (logoDir == null) init(context)
        synchronized(diskLock) {
            synchronized(pending) {
                generation++
                pending.clear()
                loading.clear()
            }
            cache.evictAll()
            failedAt.clear()
            logoDir?.listFiles()?.forEach { if (it.isFile) it.delete() }
            missDir?.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
        return cacheInfo(context)
    }

    /**
     * 有图就盖住文字占位，没有 / 正在加载 / 加载失败就保留占位文字。
     * 同一 ImageView 反复调用是安全的：tag 里记着当前的 url，晚到的结果直接丢掉。
     */
    fun load(url: String?, iv: ImageView, tv: TextView) {
        if (logoDir == null || missDir == null) init(iv.context)
        iv.tag = url

        val cached = if (url.isNullOrBlank()) null else cache.get(url)
        if (cached != null) {
            show(iv, tv, cached)
            return
        }
        iv.setImageDrawable(null)
        iv.visibility = View.GONE
        tv.visibility = View.VISIBLE
        if (url.isNullOrBlank() || isFailed(url)) return

        val gen: Int
        synchronized(pending) {
            val waiters = pending.getOrPut(url) { ArrayList() }
            waiters.removeAll { ref ->
                val view = ref.iv.get()
                view == null || view.tag != url || !view.isAttachedToWindow || ref.tv.get() == null
            }
            waiters.add(Ref(iv, tv))
            if (loading.containsKey(url)) return // 已在加载同一张图，结束后一起回填
            gen = generation
            loading[url] = gen
        }
        try {
            pool.execute {
                val bmp = resolve(url, gen)
                main.post { publish(url, bmp, gen) }
            }
        } catch (e: RejectedExecutionException) {
            // 队列满时只放弃这次加载，绝不让主线程等待或把 Socket 留在后台。
            synchronized(pending) {
                pending.remove(url)
                loading.remove(url)
            }
        }
    }

    /** 缓存命中直接解码，只有没命中才走网络；失败标记也在后台线程判断。 */
    private fun resolve(url: String, gen: Int): Bitmap? {
        val dir = logoDir ?: return fetch(url)
        val misses = missDir ?: return fetch(url)
        val name = key(url)
        val file = File(dir, "$name.png")
        val miss = File(misses, "$name.miss")

        synchronized(diskLock) {
            if (file.exists()) {
                val bmp = try {
                    BitmapFactory.decodeFile(file.path)
                } catch (t: Throwable) {
                    null
                }
                if (bmp != null) {
                    clearMiss(miss)
                    failedAt.remove(url)
                    return bmp
                }
                file.delete() // 坏文件不要让每次加载都白解码一遍
            }
            if (miss.exists()) {
                val at = miss.readText().toLongOrNull() ?: 0L
                if (System.currentTimeMillis() - at < MISS_TTL_MS) return null
                miss.delete()
            }
        }
        if (isFailed(url)) return null

        val bmp = fetch(url)
        synchronized(diskLock) {
            if (gen != generation) return null // 下载期间清过缓存，别再写回磁盘
            if (bmp != null) {
                save(file, bmp)
                clearMiss(miss)
                failedAt.remove(url)
                trim(dir, MAX_FILES, MAX_BYTES)
            } else {
                failedAt[url] = System.currentTimeMillis()
                try {
                    miss.writeText(System.currentTimeMillis().toString())
                } catch (t: Throwable) { }
                trim(misses, MAX_MISS_FILES, Long.MAX_VALUE)
            }
        }
        return bmp
    }

    private fun publish(url: String, bmp: Bitmap?, gen: Int) {
        val waiters = synchronized(pending) {
            val activeGen = loading[url]
            if (activeGen == null || activeGen != gen || gen != generation) {
                return // 期间清过缓存或已有新一轮加载，这次结果作废
            }
            loading.remove(url)
            pending.remove(url)
        } ?: emptyList()
        if (gen != generation) return
        if (bmp != null) {
            cache.put(url, bmp)
            failedAt.remove(url)
        } else {
            failedAt[url] = System.currentTimeMillis()
        }
        for (ref in waiters) {
            val iv = ref.iv.get() ?: continue
            val tv = ref.tv.get() ?: continue
            if (iv.tag != url || !iv.isAttachedToWindow) continue // View 已被复用或页面已退出
            if (bmp != null) show(iv, tv, bmp) else {
                iv.setImageDrawable(null)
                iv.visibility = View.GONE
                tv.visibility = View.VISIBLE
            }
        }
    }

    /**
     * 页面销毁时清掉属于该页面的等待项。仍在进行中的下载可以自然结束，
     * 但不会再通过弱引用触碰已经退出的 View。
     */
    fun detach(root: View) {
        val views = HashSet<View>()
        fun collect(v: View) {
            views.add(v)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        collect(root)
        synchronized(pending) {
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                entry.value.removeAll { ref ->
                    val iv = ref.iv.get()
                    iv == null || iv !in views || ref.tv.get() == null
                }
                if (entry.value.isEmpty() && !loading.containsKey(entry.key)) iterator.remove()
            }
        }
    }

    private fun isFailed(url: String): Boolean {
        val at = failedAt[url] ?: return false
        return System.currentTimeMillis() - at < MISS_TTL_MS
    }

    private fun show(iv: ImageView, tv: TextView, bmp: Bitmap) {
        iv.setImageBitmap(bmp)
        iv.visibility = View.VISIBLE
        tv.visibility = View.GONE
    }

    private fun save(file: File, bmp: Bitmap) {
        // 先写临时文件再改名，避免进程被杀时留下半张图
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (t: Throwable) {
            tmp.delete()
        }
    }

    private fun clearMiss(miss: File) {
        if (miss.exists()) miss.delete()
    }

    /** 按修改时间淘汰最旧的缓存文件，防止台标目录无限增长。 */
    private fun trim(dir: File, maxFiles: Int, maxBytes: Long) {
        val files = (dir.listFiles() ?: return).toMutableList()
        var total = files.sumOf { it.length() }
        if (files.size <= maxFiles && total <= maxBytes) return
        files.sortBy { it.lastModified() }
        val it = files.iterator()
        while (it.hasNext() && (files.size > maxFiles || total > maxBytes)) {
            val f = it.next()
            if (f.delete()) {
                total -= f.length()
                it.remove()
            }
        }
    }

    /** URL 直接当文件名不安全（/、?、超长），用 MD5 定长命名。 */
    private fun key(url: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(url.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append(hex[v shr 4]).append(hex[v and 0x0f])
        }
        return sb.toString()
    }

    private fun fetch(url: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MiniTV/1.0")
            }
            if (conn.contentLength.toLong() > MAX_IMAGE_BYTES) return null
            // 台标一般几 KB，一次读进来：先量尺寸再按 2 的幂降采样，避免大图占内存
            val bytes = conn.inputStream.use { readLimited(it, MAX_IMAGE_BYTES) } ?: return null
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (t: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
