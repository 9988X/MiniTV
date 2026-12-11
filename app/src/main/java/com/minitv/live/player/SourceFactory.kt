package com.minitv.live.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import com.minitv.live.data.ChannelLine
import com.minitv.live.data.Net
import com.minitv.live.data.Repo
import com.minitv.live.util.StreamKind
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

@UnstableApi
internal class SourceFactory(context: Context, private val repo: Repo) : Closeable {
    private val appContext = context.applicationContext
    @Volatile private var closed = false

    // HTTP 与 HLS 共用连接池，单独取消当前频道持有的请求，包括尚未返回响应头的请求。
    private val http = OkHttpClient.Builder()
        .connectTimeout(Net.CONNECT_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(Net.READ_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
        .dispatcher(Dispatcher().apply {
            // 同一主机的线路也应一起比较，避免排队时间影响结果。
            maxRequests = 24
            maxRequestsPerHost = maxRequests
        })
        .build()
    private val httpDetectingHls = http.newBuilder().addInterceptor(HlsDetection).build()

    /**
     * PlayerEngine.release() 之后不会再有新请求。取消在途 Call、停掉 OkHttp 的调度线程，
     * 并清空连接池，避免 Activity 销毁后 OkHttp 线程和 keep-alive 连接继续驻留。
     */
    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        http.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdownNow()
        http.connectionPool.evictAll()
    }

    private fun httpFactory(line: ChannelLine, input: InputScope, detectHls: Boolean = false) = DataSource.Factory {
        var active: Call? = null
        val client = if (detectHls) httpDetectingHls else http
        val factory = OkHttpDataSource.Factory { request ->
            client.newCall(request).also { call ->
                input.track(call, call::cancel)
                active = call
            }
        }
            .setUserAgent(line.playbackUserAgent)
            .setDefaultRequestProperties(buildMap {
                put("Accept", "*/*")
                line.playbackReferer?.let { put("Referer", it) }
            })
        val delegate = factory.createDataSource()
        object : DataSource by delegate {
            override fun close() {
                try {
                    delegate.close()
                } finally {
                    active?.let(input::forget)
                    active = null
                }
            }
        }
    }

    fun probeLines(lines: List<ChannelLine>, input: InputScope, onDone: (ChannelLine?) -> Unit): Boolean =
        probeHttpLines(http, lines, input, onDone)

    fun build(
        line: ChannelLine,
        kind: StreamKind,
        id: String,
        input: InputScope,
        probe: StreamProbe,
        rtspTs: Boolean,
        hintUrl: String?,
        forceRtpTcp: Boolean,
        onRtspConnected: (String) -> Unit
    ): MediaSource {
        val url = line.url
        val fast = rtspTs || kind == StreamKind.UDP
        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaId(id)
            .setTag(fast)
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs((repo.bufferSec * 1000).toLong())
                    .setMinPlaybackSpeed(0.94f)
                    .setMaxPlaybackSpeed(1.06f)
                    .build()
            ).build()
        return when (kind) {
            StreamKind.HLS -> HlsMediaSource.Factory(httpFactory(line, input))
                .setAllowChunklessPreparation(true)
                .setUseSessionKeys(false)
                .createMediaSource(item)

            StreamKind.RTSP -> if (rtspTs) {
                progressive(DataSource.Factory {
                    RtspTsDataSource(url, hintUrl, RTSP_CONNECT_TIMEOUT, RTSP_READ_TIMEOUT, input, probe, onRtspConnected)
                }, socketLive = true).createMediaSource(item)
            } else {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(forceRtpTcp)
                    .setSocketFactory(RtspSocketFactory(input))
                    .setTimeoutMs(RTSP_READ_TIMEOUT.toLong())
                    .createMediaSource(item)
            }

            StreamKind.UDP -> progressive(DataSource.Factory {
                UdpDataSource(appContext, input, probe)
            }, socketLive = true).createMediaSource(item)

            StreamKind.TS, StreamKind.FLV, StreamKind.MP4, StreamKind.UNKNOWN ->
                progressive(
                    DefaultDataSource.Factory(appContext, httpFactory(line, input, kind == StreamKind.UNKNOWN)),
                    detectHls = kind == StreamKind.UNKNOWN
                ).createMediaSource(item)

            StreamKind.RTMP -> throw IllegalArgumentException("暂不支持 RTMP 直播源")
        }
    }

    private fun progressive(
        factory: DataSource.Factory, socketLive: Boolean = false, detectHls: Boolean = false
    ): ProgressiveMediaSource.Factory {
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorMode(TsExtractor.MODE_MULTI_PMT)
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(false)
            .setTsExtractorTimestampSearchBytes(128 * 1024)
        return ProgressiveMediaSource.Factory(factory, extractors).apply {
            if (socketLive) setLoadErrorHandlingPolicy(SocketLiveErrors)
            else if (detectHls) setLoadErrorHandlingPolicy(ProgressiveErrors)
        }
    }

    private object ProgressiveErrors : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
            if (loadErrorInfo.exception.causedByHlsStream()) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    }

    /** RTSP 的兼容链路和断流重连由 PlayerEngine 统一接管。 */
    private object SocketLiveErrors : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
    }

    private class RtspSocketFactory(private val input: InputScope) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun close() {
                try { super.close() } finally { input.forget(this) }
            }
        }.also { input.track(it, it::close) }

        private fun connect(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket =
            createSocket().also { socket ->
                try {
                    if (local != null) socket.bind(local)
                    socket.connect(remote, RTSP_CONNECT_TIMEOUT)
                } catch (e: Exception) {
                    socket.close()
                    throw e
                }
            }

        override fun createSocket(host: String, port: Int) = connect(InetSocketAddress(host, port))
        override fun createSocket(host: InetAddress, port: Int) = connect(InetSocketAddress(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
            connect(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int) =
            connect(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))
    }

    private companion object {
        const val RTSP_CONNECT_TIMEOUT = 5000
        const val RTSP_READ_TIMEOUT = 8000
    }
}
