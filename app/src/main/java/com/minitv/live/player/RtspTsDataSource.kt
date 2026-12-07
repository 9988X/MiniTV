package com.minitv.live.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.minitv.live.player.rtsp.RtspLiveSession
import java.io.IOException

/**
 * RTSP + MPEG-TS 数据源。
 *
 * 把「RTP 里装 TS 包」的运营商 IPTV 源，变成一条**普通的 TS 字节流**交给
 * `ProgressiveMediaSource` + `TsExtractor` —— 于是硬解、帧率匹配、
 * 丢帧统计这些现有能力全部照旧可用，不需要引入任何 native 库。
 *
 * SDP 没有 MP2T 时，由 PlayerEngine 切到 Media3 的 RtspMediaSource。
 */
@UnstableApi
internal class RtspTsDataSource(
    private val url: String,
    /** 上一次成功建流的地址，可跳过重定向。 */
    private val hintUrl: String?,
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val inputScope: InputScope,
    private val probe: StreamProbe,
    private val onConnected: (String) -> Unit
) : BaseDataSource(/* isNetwork = */ true) {

    private var session: RtspLiveSession? = null
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val s = RtspLiveSession(url, hintUrl, connectTimeoutMs, readTimeoutMs, inputScope)
        try {
            s.open()
            inputScope.checkOpen()
        } catch (e: Exception) {
            runCatching { s.close() }
            throw if (e is IOException) e else IOException(e)
        }
        session = s
        transferStarted(dataSpec)
        onConnected(s.finalUrl)
        // 直播：长度未知
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val s = session ?: return C.RESULT_END_OF_INPUT
        val n = s.read(buffer, offset, length)
        inputScope.checkOpen()
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (n > 0) {
            bytesTransferred(n)
            probe.feed(buffer, offset, n)
        }
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val s = session
        session = null
        uri = null
        // Media3 也会关闭未成功 open() 的数据源，此时没有已开始的传输可结束。
        if (s == null) return
        try {
            s.close()
        } finally {
            transferEnded()
        }
    }
}
