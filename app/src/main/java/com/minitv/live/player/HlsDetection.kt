package com.minitv.live.player

import com.minitv.live.util.Sniffer
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal class HlsStreamDetected : IOException()

internal fun Throwable.causedByHlsStream(): Boolean =
    generateSequence(this) { it.cause }.any { it is HlsStreamDetected }

/** 检查 OkHttp 跟随跳转后的响应，再让播放器用原地址打开 HLS。 */
internal object HlsDetection : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (!response.isSuccessful || response.code == 204 || response.code == 205) return response
        try {
            val contentType = response.body?.contentType()?.subtype
            val path = response.request.url.encodedPath
            if (contentType?.endsWith("mpegurl", ignoreCase = true) == true ||
                path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".m3u", ignoreCase = true) ||
                Sniffer.isHlsHeader(response.peekBody(10).bytes())) {
                throw HlsStreamDetected()
            }
            return response
        } catch (e: IOException) {
            response.close()
            throw e
        }
    }
}
