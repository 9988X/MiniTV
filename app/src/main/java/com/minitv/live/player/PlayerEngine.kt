package com.minitv.live.player

import android.content.Context
import android.media.MediaCodec
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.minitv.live.data.ChannelLine
import com.minitv.live.data.Repo
import com.minitv.live.player.rtsp.RtspException
import com.minitv.live.util.HevcProbe
import com.minitv.live.util.ProblemFeedback
import com.minitv.live.util.StreamKind

@UnstableApi
class PlayerEngine(private val context: Context, private val repo: Repo, private val feedback: ProblemFeedback) {
    interface Callback {
        fun onFirstFrame(elapsedMs: Long)
        fun onVideoSize(size: VideoSize)
        fun onError(message: String)
        fun onVideoOutputRestart() {}
    }

    var callback: Callback? = null

    var player: ExoPlayer? = null
        private set
    private var surfaceView: SurfaceView? = null
    private val sourceFactory = SourceFactory(context, repo)
    private val memory = DecoderMemory(context)
    private val main = Handler(Looper.getMainLooper())
    private val eventWindow = Timeline.Window()

    private class Attempt(val id: String, val fast: Boolean, onInterlaced: () -> Unit) {
        val input = InputScope()
        val probe = StreamProbe(onInterlaced)
        val startedAt = SystemClock.elapsedRealtime()
        var sourceSetAt = Long.MAX_VALUE
        var restarting = false
    }

    private var nextId = 0L
    private var active: Attempt? = null
    private var lineProbe: InputScope? = null
    internal val probe: StreamProbe? get() = active?.probe
    val isTuned: Boolean get() = lineProbe != null || active?.restarting == true || active != null && player?.let {
        it.playbackState == Player.STATE_BUFFERING || it.playbackState == Player.STATE_READY
    } == true

    @Volatile private var lastLine: ChannelLine? = null
    private val lastUrl: String? get() = lastLine?.url
    private var lastKind = StreamKind.UNKNOWN
    internal val streamKind: StreamKind get() = lastKind
    private var nativeRtsp = false
    private var tsRetried = false
    private var forceRtpTcp = false
    private val tcpHosts = object : LinkedHashMap<String, Unit>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>) =
            size > MAX_TRACKED_URLS
    }
    // null 表示该地址已识别为 Media3 原生 RTSP，非空为运营商跳转后的地址。
    private val rtspHints = object : LinkedHashMap<String, String?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>) =
            size > MAX_TRACKED_URLS
    }
    private var rtspConnected = false
    val transportLabel: String? get() = when {
        lastKind != StreamKind.RTSP -> null
        nativeRtsp -> if (forceRtpTcp) "RTSP / TCP" else "RTSP"
        rtspConnected -> "RTSP / TCP MPEG-TS"
        else -> "RTSP"
    }

    private var interlaced = false
    private var deinterlaceActive = false
    private var deinterlaceUnavailable = false
    private val deinterlaceFailures = object : LinkedHashMap<String, Unit>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>) =
            size > MAX_TRACKED_URLS
    }
    var videoFailure: String? = null
        private set
    val streamInterlaced: Boolean get() = interlaced || probe?.interlaced == true
    val decodeLabel: String get() = videoFailure ?: when {
        deinterlaceActive -> "硬解 · 去隔行"
        deinterlaceUnavailable -> "硬解 · 去隔行不可用"
        else -> "硬解"
    }
    val streamFps: Float get() = probe?.fps?.takeIf { it > 0f }
        ?: player?.videoFormat?.frameRate?.coerceAtLeast(0f) ?: 0f

    var decoderName = ""
        private set
    private var audioDecoderName = ""
    var firstFrameCostMs = -1L
        private set
    var droppedFrames = 0
        private set
    var measuredFps: Float? = null
        private set
    var measuredBitrateBps = 0L
        private set
    private var lastFrames = 0
    private var lastDropped = 0
    private var lastCounters: DecoderCounters? = null
    private var lastBytes = 0L
    private var lastStatAt = 0L

    private class VideoSelector(private val preferredName: (String) -> String?) : MediaCodecSelector {
        override fun getDecoderInfos(mimeType: String, secure: Boolean, tunneling: Boolean): List<MediaCodecInfo> {
            if (tunneling) return emptyList()
            val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, false)
            // 不用 hardwareAccelerated 标志：华为/麒麟 ROM 会把硬解器误报为 soft，
            // 只按名字排除已知软解，避免 4K 源在这一步就没有硬解候选。
            val eligible = if (MimeTypes.isVideo(mimeType)) {
                all.filter { HevcProbe.isHardwareCodec(it.name, it.hardwareAccelerated && !it.softwareOnly) }
            } else all
            val preferred = preferredName(mimeType)
            return if (preferred == null) eligible else eligible.sortedBy { it.name != preferred }
        }
    }

    private class LiveLoadControl(bufferMs: Int) : DefaultLoadControl(
        DefaultAllocator(true, 128 * 1024), bufferMs, bufferMs + 4000, bufferMs, bufferMs,
        C.LENGTH_UNSET, true, 0, false
    ) {
        private val period = Timeline.Period()
        private val window = Timeline.Window()
        private var startedPeriod: MediaSource.MediaPeriodId? = null

        override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
            val timeline = parameters.timeline
            val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
            if (index != C.INDEX_UNSET) {
                val item = timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).mediaItem
                if (item.localConfiguration?.tag == true) {
                    // 同一播放器换源时，Media3 也可能把新节目标记成重缓冲。
                    val rebuffer = parameters.mediaPeriodId == startedPeriod && parameters.rebuffering
                    if (parameters.bufferedDurationUs < (if (rebuffer) 800_000L else 500_000L)) return false
                    startedPeriod = parameters.mediaPeriodId
                    return true
                }
            }
            return super.shouldStartPlayback(parameters)
        }
    }

    private var fillingBuffer = false
    private val liveRateTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (active?.fast != true) return
            if (p.isPlaying && firstFrameCostMs >= 0) {
                val bufferMs = p.totalBufferedDuration
                if (bufferMs < 667) fillingBuffer = true
                if (bufferMs >= 1000) fillingBuffer = false
                val speed = if (fillingBuffer) 0.94f else 1f
                if (p.playbackParameters.speed != speed) p.setPlaybackSpeed(speed)
            }
            main.postDelayed(this, 200)
        }
    }

    private fun createPlayer(): ExoPlayer {
        val renderers = PlayerRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(false)
            .setMediaCodecSelector(VideoSelector { mime -> memory.preferred(lastUrl, mime) })
            .setEnableAudioTrackPlaybackParams(true)
            .setEnableAudioFloatOutput(false)
        val selector = DefaultTrackSelector(context)
        val parameters = selector.buildUponParameters()
            .setAllowVideoMixedMimeTypeAdaptiveness(false)
            .setAllowVideoNonSeamlessAdaptiveness(false)
            .setExceedRendererCapabilitiesIfNecessary(false)
        parameters.setAudioOffloadPreferences(
            TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                .setIsSpeedChangeSupportRequired(true)
                .build()
        )
        selector.parameters = parameters.build()
        return ExoPlayer.Builder(context, renderers)
            .setTrackSelector(selector)
            .setLoadControl(LiveLoadControl((repo.bufferSec * 1000).toInt()))
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setHandleAudioBecomingNoisy(true)
            .build().also { p ->
                if (deinterlaceActive) p.setVideoEffects(listOf(DeinterlaceEffect))
                p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                if (Build.VERSION.SDK_INT >= 23) {
                    p.setVideoChangeFrameRateStrategy(
                        if (repo.preferFrameRateMatch) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
                        else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
                    )
                }
                p.addAnalyticsListener(analytics)
                surfaceView?.let(p::setVideoSurfaceView)
                p.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            }
    }

    fun attachSurface(view: SurfaceView) {
        surfaceView = view
        player?.setVideoSurfaceView(view)
    }

    internal fun selectLine(lines: List<ChannelLine>, onSelected: (ChannelLine) -> Unit) {
        val input = InputScope()
        fun finish(line: ChannelLine?) {
            if (lineProbe !== input) return
            cancelLineProbe()
            onSelected(line ?: lines.first())
        }

        val probing = sourceFactory.probeLines(lines, input) { line ->
            main.postAtTime({ finish(line) }, input, SystemClock.uptimeMillis())
        }
        if (!probing) {
            onSelected(lines.first())
            return
        }
        stop()
        lineProbe = input
        main.postAtTime({ finish(null) }, input, SystemClock.uptimeMillis() + LINE_PROBE_TIMEOUT_MS)
    }

    private fun cancelLineProbe() {
        val input = lineProbe ?: return
        lineProbe = null
        main.removeCallbacksAndMessages(input)
        input.cancel()
    }

    internal fun start(line: ChannelLine, kind: StreamKind) {
        cancelLineProbe()
        lastLine = line
        val url = line.url
        lastKind = kind
        interlaced = memory.get(url)?.interlaced == true
        deinterlaceUnavailable = repo.deinterlace && url in deinterlaceFailures
        val knownNative = rtspHints.containsKey(url) && rtspHints[url] == null
        nativeRtsp = kind == StreamKind.RTSP && (knownNative || Uri.parse(url).userInfo != null)
        forceRtpTcp = nativeRtsp && hostOf(url) in tcpHosts
        tsRetried = false
        playInternal()
    }

    fun recreate() {
        if (active == null) return
        lastUrl?.let { deinterlaceFailures.remove(it) }
        deinterlaceUnavailable = false
        callback?.onVideoOutputRestart()
        playInternal(rebuild = true)
    }

    private fun retry(reason: String, restartVideo: Boolean = true) {
        val old = active ?: return
        if (old.restarting) return
        old.restarting = true
        feedback.record { "重试 播放=${old.id} $reason" }
        Log.i("MinitvTune", "retry attempt=${old.id} ${reason}")
        main.post {
            if (active !== old) return@post
            if (restartVideo) callback?.onVideoOutputRestart()
            playInternal()
        }
    }

    private fun playInternal(rebuild: Boolean = false) {
        val line = lastLine ?: return
        val url = line.url
        val id = (++nextId).toString()
        val rtspTs = lastKind == StreamKind.RTSP && !nativeRtsp
        val next = Attempt(id, rtspTs || lastKind == StreamKind.UDP) {
            main.post {
                if (active?.id != id || active?.restarting == true) return@post
                interlaced = true
                if (wantDeinterlace() != deinterlaceActive) retry("启用 GPU 去隔行")
            }
        }
        val old = active
        active = next
        feedback.record { "准备换流 播放=$id 协议=$lastKind 旧播放=${old?.id}" }
        old?.input?.cancel()
        main.removeCallbacks(liveRateTick)
        resetStats()
        try {
            val useEffect = wantDeinterlace()
            val reuse = player != null && !rebuild && useEffect == deinterlaceActive
            if (!reuse) {
                releasePlayer()
                deinterlaceActive = useEffect
                player = createPlayer()
            }
            val p = checkNotNull(player)
            val source = sourceFactory.build(line, lastKind, id, next.input, next.probe,
                rtspTs, rtspHints[url], forceRtpTcp) { finalUrl ->
                main.post {
                    if (active !== next) return@post
                    rtspHints[url] = finalUrl
                    rtspConnected = true
                    Log.i("MinitvTune", "rtsp-ts connected attempt=$id ms=${SystemClock.elapsedRealtime() - next.startedAt}")
                }
            }
            feedback.record { "提交播放 播放=$id 复用播放器=$reuse 去隔行=$useEffect" }
            Log.i("MinitvTune", "start attempt=$id kind=$lastKind fast=${next.fast} reuse=$reuse")
            // Media3 接手解码器、AudioSink、Surface 的交接，常规换台不进 IDLE。
            if (p.playerError != null) p.stop()
            next.sourceSetAt = SystemClock.elapsedRealtime()
            p.setMediaSource(source)
            fillingBuffer = next.fast
            p.setPlaybackSpeed(if (next.fast) 0.94f else 1f)
            p.prepare()
            p.playWhenReady = true
            if (next.fast) main.postDelayed(liveRateTick, 200)
        } catch (e: Exception) {
            feedback.record { "起播失败 播放=$id ${e.javaClass.name}" }
            postFailure { fail(e.message ?: "起播失败") }
        }
    }

    private fun wantDeinterlace(): Boolean = Build.VERSION.SDK_INT >= 23 && repo.deinterlace &&
        streamInterlaced && !deinterlaceUnavailable

    fun stop() {
        cancelLineProbe()
        val old = active
        active = null
        if (old != null) feedback.record { "停止播放 播放=${old.id}" }
        main.removeCallbacks(liveRateTick)
        old?.input?.cancel()
        player?.stop()
        player?.clearMediaItems()
        if (old != null) Log.i("MinitvTune", "stop attempt=${old.id}")
    }

    fun release() {
        stop()
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        sourceFactory.close()
        surfaceView = null
        callback = null
    }

    private fun releasePlayer() {
        player?.let { p ->
            feedback.record { "释放播放器" }
            p.removeAnalyticsListener(analytics)
            p.release()
        }
        player = null
        decoderName = ""
        audioDecoderName = ""
    }

    private fun resetStats() {
        firstFrameCostMs = -1
        droppedFrames = 0
        measuredFps = null
        measuredBitrateBps = 0L
        lastCounters = player?.videoDecoderCounters
        lastCounters?.ensureUpdated()
        lastFrames = lastCounters?.renderedOutputBufferCount ?: 0
        lastDropped = lastCounters?.droppedBufferCount ?: 0
        lastBytes = 0L
        lastStatAt = 0L
        videoFailure = null
        rtspConnected = false
    }

    fun sampleStats() {
        val attempt = active ?: return
        val counters = player?.videoDecoderCounters
        counters?.ensureUpdated()
        if (counters != null && counters !== lastCounters) {
            lastCounters = counters
            lastFrames = 0
            lastDropped = 0
        }
        val frames = counters?.renderedOutputBufferCount ?: lastFrames
        val dropped = counters?.droppedBufferCount ?: lastDropped
        val bytes = attempt.probe.bytes
        val now = SystemClock.elapsedRealtime()
        if (lastStatAt > 0 && now > lastStatAt) {
            val dt = now - lastStatAt
            measuredFps = if (counters != null && firstFrameCostMs >= 0) {
                (frames - lastFrames).coerceAtLeast(0) * 1000f / dt
            } else {
                null
            }
            measuredBitrateBps = (bytes - lastBytes) * 8000L / dt
        }
        droppedFrames += (dropped - lastDropped).coerceAtLeast(0)
        lastFrames = frames
        lastDropped = dropped
        lastBytes = bytes
        lastStatAt = now
    }

    private fun AnalyticsListener.EventTime.isCurrent(requirePeriod: Boolean = false): Boolean {
        val attempt = active ?: return false
        return !attempt.restarting && (!requirePeriod || mediaPeriodId != null) &&
            windowIndex in 0 until timeline.windowCount &&
            timeline.getWindow(windowIndex, eventWindow).mediaItem.mediaId == attempt.id
    }

    private val analytics = object : AnalyticsListener {
        override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
            if (!eventTime.isCurrent()) return
            val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            feedback.record {
                val formats = video.take(4).joinToString { group ->
                    val format = group.getTrackFormat(0)
                    "${format.sampleMimeType} ${format.width}x${format.height} 支持=${group.isSupported}"
                }
                "发现轨道 播放=${active?.id} 视频=${formats.ifEmpty { "无" }}"
            }
            Log.i("MinitvTracks", "tracks attempt=${active?.id} " + tracks.groups.joinToString { g ->
                (0 until g.length).joinToString { i ->
                    val f = g.getTrackFormat(i)
                    "${f.sampleMimeType} ${f.width}x${f.height}${if (g.isTrackSupported(i)) "" else " (unsupported)"}"
                }
            })
            if (video.isNotEmpty() && video.none { it.isSupported }) {
                val attempt = active
                val format = video.first().getTrackFormat(0)
                main.post { if (active === attempt && attempt?.restarting == false) failVideo("本机不支持该频道的硬解", format) }
            }
        }

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            if (eventTime.isCurrent()) handleError(error)
        }

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            if (!eventTime.isCurrent()) return
            val attempt = active ?: return
            feedback.record {
                val label = when (state) {
                    Player.STATE_BUFFERING -> "缓冲"
                    Player.STATE_READY -> "就绪"
                    Player.STATE_ENDED -> "结束"
                    else -> "空闲"
                }
                "播放状态 播放=${attempt.id} $label"
            }
            if (state == Player.STATE_BUFFERING && firstFrameCostMs >= 0) {
                Log.i("MinitvTune", "buffering attempt=${attempt.id} afterFirstFrame=true")
            }
            if (state == Player.STATE_ENDED && lastKind == StreamKind.RTSP && !nativeRtsp) {
                if (!tsRetried) {
                    tsRetried = true
                    retry("RTSP 断流，重新连接")
                } else {
                    main.post { if (active === attempt) fail("RTSP 播放中断") }
                }
            }
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (!eventTime.isCurrent(requirePeriod = true) || firstFrameCostMs >= 0) return
            val attempt = active ?: return
            if (renderTimeMs < attempt.sourceSetAt) return
            firstFrameCostMs = renderTimeMs - attempt.startedAt
            lastUrl?.let { url ->
                val entry = DecoderMemory.Entry(streamInterlaced, decoderName.ifEmpty { null }, audioDecoderName.ifEmpty { null })
                if (entry.video != null && entry != memory.get(url)) memory.put(url, entry)
            }
            callback?.onFirstFrame(firstFrameCostMs)
        }

        override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) {
            if (eventTime.isCurrent(requirePeriod = true)) callback?.onVideoSize(videoSize)
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            // Media3 1.4.1 的 GPU 去隔行路径缺少输出尺寸回调，用当前输入格式更新布局。
            if (!deinterlaceActive || !eventTime.isCurrent(requirePeriod = true)) return
            if (format.width <= 0 || format.height <= 0) return
            val pixelRatio = format.pixelWidthHeightRatio.takeIf { it > 0f && it.isFinite() } ?: 1f
            val size = when (format.rotationDegrees) {
                90, 270 -> VideoSize(format.height, format.width, 0, 1f / pixelRatio)
                else -> VideoSize(format.width, format.height, 0, pixelRatio)
            }
            callback?.onVideoSize(size)
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long
        ) {
            val attempt = active ?: return
            if (!eventTime.isCurrent(requirePeriod = true) || initializedTimestampMs < attempt.sourceSetAt) return
            decoderName = name
            feedback.record { "初始化视频解码器 播放=${attempt.id} $name 耗时=${initializationDurationMs}ms" }
            Log.i("MinitvTracks", "video decoder: $name deinterlace=$deinterlaceActive attempt=${attempt.id}")
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long
        ) {
            val attempt = active ?: return
            if (!eventTime.isCurrent(requirePeriod = true) || initializedTimestampMs < attempt.sourceSetAt) return
            audioDecoderName = name
            feedback.record { "初始化音频解码器 播放=${attempt.id} $name 耗时=${initializationDurationMs}ms" }
            Log.i("MinitvTracks", "audio decoder: $name attempt=${attempt.id}")
        }

        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
            if (!eventTime.isCurrent(requirePeriod = true)) return
            Log.i("MinitvTracks", "audio position advancing attempt=${active?.id} pos=${eventTime.currentPlaybackPositionMs}ms")
        }
    }

    private fun handleError(error: PlaybackException) {
        if (lastKind == StreamKind.UNKNOWN && error.causedByHlsStream()) {
            lastKind = StreamKind.HLS
            retry("识别到 HLS 清单", restartVideo = false)
            return
        }
        feedback.record {
            val causes = generateSequence(error.cause) { it.cause }.take(5).toList()
            val codecError = causes.filterIsInstance<MediaCodec.CodecException>().firstOrNull()?.diagnosticInfo
            "播放异常 播放=${active?.id} ${error.errorCodeName} ${causes.joinToString(" ← ") { it.javaClass.name }}" +
                (codecError?.let { " $it" } ?: "")
        }
        val video = (error as? ExoPlaybackException)?.rendererFormat?.takeIf { MimeTypes.isVideo(it.sampleMimeType) }
        val code = error.errorCode
        val effectFailure = code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
        val codecFailure = code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED
        if (deinterlaceActive && (effectFailure || codecFailure && video != null)) {
            deinterlaceUnavailable = true
            lastUrl?.let { deinterlaceFailures[it] = Unit }
            retry("GPU 去隔行失败（${error.errorCodeName}），恢复普通硬解")
            return
        }
        if (video != null) {
            when (code) {
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> {
                    postFailure { failVideo("本机不支持该频道的硬解", video) }
                    return
                }
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED -> {
                    postFailure { failVideo("硬解失败", video) }
                    return
                }
            }
        }
        val rtspError = generateSequence(error.cause) { it.cause }.filterIsInstance<RtspException>().firstOrNull()
        if (lastKind == StreamKind.RTSP) {
            val url = lastUrl
            if (!nativeRtsp && rtspError?.kind == RtspException.Kind.NATIVE && url != null) {
                rtspHints[url] = null
                nativeRtsp = true
                forceRtpTcp = hostOf(url) in tcpHosts
                retry("切换 Media3 RTSP 链路")
                return
            }
            if (!nativeRtsp && !tsRetried && (rtspError?.kind == RtspException.Kind.DATA ||
                    (rtspError == null && code in TRANSPORT_ERRORS))) {
                tsRetried = true
                retry("RTSP 断流，重新连接")
                return
            }
            if (nativeRtsp && !forceRtpTcp && code in TRANSPORT_ERRORS && url != null) {
                forceRtpTcp = true
                hostOf(url)?.let { tcpHosts[it] = Unit }
                retry("RTSP 切换 TCP 传输")
                return
            }
            if (url != null) rtspHints.remove(url)
        }
        val message = rtspError?.message ?: when (code) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "连接不上该地址，检查网络或源是否失效。"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_TIMEOUT -> "播放超时，源无信号或网络不稳。"
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "服务器返回错误状态码，可能需要特定的 UA / Referer。"
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "流格式解析失败，可能不是标准的 TS / HLS。"
            else -> (if (lastKind == StreamKind.UDP) error.cause?.message else null)
                ?: "播放失败（${error.errorCodeName}）"
        }
        postFailure { fail(message) }
    }

    private fun postFailure(action: () -> Unit) {
        val attempt = active ?: return
        attempt.restarting = true
        main.post { if (active === attempt) action() }
    }

    private fun failVideo(message: String, format: Format) {
        videoFailure = message
        feedback.record { "视频解码失败 播放=${active?.id} ${format.sampleMimeType} ${format.width}x${format.height} $message" }
        val codec = when (format.sampleMimeType) {
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_AV1 -> "AV1"
            else -> format.sampleMimeType?.substringAfter('/')?.uppercase()
        }
        val size = if (format.width > 0 && format.height > 0) "${format.width} × ${format.height}" else null
        val fps = format.frameRate.takeIf { it.isFinite() && it > 0f }
            ?: streamFps.takeIf { it.isFinite() && it > 0f }
        val details = listOfNotNull(codec, size, fps?.let { "${it.toString().removeSuffix(".0")} fps" }).joinToString(" · ")
        fail(if (details.isEmpty()) message else "$message\n$details")
    }

    private fun fail(message: String) {
        Log.w("MinitvTune", "error attempt=${active?.id} ${message.lineSequence().first()}")
        stop()
        callback?.onError(message)
    }

    private fun hostOf(url: String): String? = Uri.parse(url).host

    private companion object {
        const val MAX_TRACKED_URLS = 256
        const val LINE_PROBE_TIMEOUT_MS = 1500L

        val TRANSPORT_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_TIMEOUT
        )
    }
}
