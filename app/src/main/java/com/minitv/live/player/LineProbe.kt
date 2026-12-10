package com.minitv.live.player

import com.minitv.live.data.ChannelLine
import com.minitv.live.data.Net
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 只读到首批响应数据即可选出最快线路，无需为每条线路启动播放器。 */
internal fun probeHttpLines(
    http: Call.Factory,
    lines: List<ChannelLine>,
    input: InputScope,
    onDone: (ChannelLine?) -> Unit
): Boolean {
    val calls = lines.mapNotNull { line ->
        val url = line.url.toHttpUrlOrNull() ?: return@mapNotNull null
        val request = try {
            Request.Builder().url(url)
                .header("User-Agent", Net.userAgent)
                .header("Accept", "*/*")
                .apply { Net.referer?.let { header("Referer", it) } }
                .build()
        } catch (_: IllegalArgumentException) {
            return@mapNotNull null
        }
        line to http.newCall(request)
    }
    if (calls.size < 2) return false

    val remaining = AtomicInteger(calls.size)
    val reported = AtomicBoolean(false)
    fun complete(line: ChannelLine?) {
        if (line == null && remaining.decrementAndGet() != 0) return
        if (!input.cancelled && reported.compareAndSet(false, true)) onDone(line)
    }

    for ((line, call) in calls) {
        input.track(call, call::cancel)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(null)

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val hasData = try {
                        it.isSuccessful && it.body?.source()?.request(1) == true
                    } catch (_: IOException) {
                        false
                    }
                    complete(line.takeIf { hasData })
                }
            }
        })
    }
    return true
}
