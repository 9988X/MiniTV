package com.minitv.live.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Xml
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

internal class GitHubUpdates {
    data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int =
            compareValuesBy(this, other, Version::major, Version::minor, Version::patch)

        override fun toString() = "$major.$minor.$patch"

        companion object {
            private val pattern = Regex("""([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})""")

            fun parse(value: String): Version? {
                val (major, minor, patch) = pattern.matchEntire(value)?.destructured ?: return null
                return Version(major.toInt(), minor.toInt(), patch.toInt()).takeIf { it.toString() == value }
            }

            fun fromTag(tag: String): Version? =
                if (tag.startsWith(ANDROID_TAG_PREFIX)) parse(tag.removePrefix(ANDROID_TAG_PREFIX)) else null
        }
    }

    data class Release(val version: Version, val size: Long? = null) {
        val fileName: String get() = "MiniTV-$version.apk"
        val downloadUrl: String get() = "$RELEASES/download/$ANDROID_TAG_PREFIX$version/$fileName"
    }

    @Volatile private var activeCall: Call? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    fun latest(): Release? = try {
        latestFromApi()
    } catch (error: Exception) {
        checkActive()
        latestFromFeed() ?: throw error
    }

    private fun latestFromApi(): Release? {
        var latest: Release? = null
        var page = 1
        do {
            val hasNext = request("$API?per_page=30&page=$page") { response ->
                val releases = JSONArray(requireBody(response).string())
                for (i in 0 until releases.length()) {
                    val entry = releases.getJSONObject(i)
                    if (entry.optBoolean("draft") || entry.optBoolean("prerelease")) continue
                    val version = Version.fromTag(entry.optString("tag_name")) ?: continue
                    if (latest?.version?.let { version <= it } == true) continue
                    val assets = entry.getJSONArray("assets")
                    val release = Release(version)
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        val size = asset.optLong("size")
                        if (asset.optString("name") == release.fileName && size > 0) {
                            latest = release.copy(size = size)
                            break
                        }
                    }
                }
                response.header("Link").orEmpty().contains("rel=\"next\"")
            }
            page++
        } while (hasNext)
        return latest
    }

    private fun latestFromFeed(): Release? {
        val versions = request("$RELEASES.atom") { response ->
            requireBody(response).byteStream().use { input ->
                val parser = Xml.newPullParser().apply { setInput(input, null) }
                val prefix = "$RELEASES/tag/"
                val found = mutableSetOf<Version>()
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType != XmlPullParser.START_TAG || parser.name != "link") continue
                    val href = parser.getAttributeValue(null, "href") ?: continue
                    if (!href.startsWith(prefix)) continue
                    Version.fromTag(href.removePrefix(prefix))?.let(found::add)
                }
                found
            }
        }
        return versions.sortedDescending().map(::Release).firstOrNull { release ->
            request(release.downloadUrl, head = true) { response ->
                if (response.code == 404) false else { requireBody(response); true }
            }
        }
    }

    fun download(context: Context, release: Release): File {
        val directory = File(context.cacheDir, "updates")
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("无法创建下载目录")
        val partial = File.createTempFile("downloading-", ".apk", directory)
        try {
            request(release.downloadUrl, timeoutSeconds = 120) { response ->
                val body = requireBody(response)
                val length = body.contentLength()
                val expected = release.size ?: length.takeIf { it >= 0 }
                val limit = minOf(expected ?: MAX_APK_BYTES, MAX_APK_BYTES)
                var written = 0L
                body.byteStream().use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            written += count
                            if (written > limit) throw IOException("安装包大小异常")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (written == 0L || (expected != null && written != expected)) {
                    throw IOException("安装包下载不完整")
                }
            }
            verify(context, partial, release)
            checkActive()
            val apk = File(directory, release.fileName)
            if (!partial.renameTo(apk)) throw IOException("无法保存安装包")
            return apk
        } finally {
            partial.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verify(context: Context, apk: File, release: Release) {
        val manager = context.packageManager
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = manager.getPackageInfo(context.packageName, flags)
        val candidate = manager.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw IOException("无法读取 APK 安装包")
        if (candidate.packageName != installed.packageName || candidate.versionName != release.version.toString() ||
            PackageInfoCompat.getLongVersionCode(candidate) <= PackageInfoCompat.getLongVersionCode(installed)
        ) {
            throw IOException("安装包的包名或版本与更新信息不符")
        }
        fun signers(info: PackageInfo) = (if (modern) info.signingInfo?.apkContentsSigners else info.signatures)
            ?.toSet().orEmpty()
        val installedSigners = signers(installed)
        if (installedSigners.isEmpty() || signers(candidate) != installedSigners) {
            throw IOException("新版签名与当前应用不同，无法覆盖安装。请保存直播源后，手动安装 GitHub 正式版。")
        }
    }

    private fun checkActive() {
        if (cancelled) throw InterruptedIOException("操作已取消")
    }

    private inline fun <T> request(
        url: String,
        head: Boolean = false,
        timeoutSeconds: Long = 20,
        read: (Response) -> T
    ): T {
        val request = Request.Builder().url(url).header("User-Agent", "MiniTV-Android")
        if (head) request.head()
        val call = http.newCall(request.build())
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        activeCall = call
        try {
            checkActive()
            return call.execute().use(read)
        } finally {
            activeCall = null
        }
    }

    private fun requireBody(response: Response) = response.run {
        if (!isSuccessful) throw IOException("GitHub 请求失败（HTTP $code）")
        body ?: throw IOException("GitHub 返回空内容")
    }

    private companion object {
        const val ANDROID_TAG_PREFIX = "android-v"
        const val RELEASES = "https://github.com/9988X/MiniTV/releases"
        const val API = "https://api.github.com/repos/9988X/MiniTV/releases"
        const val MAX_APK_BYTES = 64 * 1024 * 1024L

        val http = OkHttpClient.Builder()
            .connectTimeout(Net.CONNECT_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(Net.READ_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .followSslRedirects(false)
            .build()
    }
}
