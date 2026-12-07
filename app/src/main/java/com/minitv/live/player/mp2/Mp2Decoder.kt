package com.minitv.live.player.mp2

import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import java.io.InputStream
import java.nio.ByteOrder

/**
 * MPEG-1/2 Layer I/II（MP2）解码器。
 *
 * 为什么需要它：国内 IPTV 的音频几乎全是 MP2（PMT 里 stream_type=0x03，
 * 帧头 layer=II）。Android 系统只带 Layer III（MP3）解码器，media3 也只带
 * MP3，于是这类流会被判成「audio/mpeg-L2 unsupported」——画面正常、没有声音。
 *
 * 这里用 JLayer（纯 Java，约 100KB）把 MP2 解成 16bit PCM，再交给 ExoPlayer
 * 原来的 AudioSink：音量、音频焦点、音画同步全部沿用，不改播放链路。
 *
 * 用 JLayer 有两个坑，都踩过：
 *  1. 层解码器在**第一帧时记下当时的 Bitstream 对象**，之后一直从它读数据。
 *     所以不能每帧 new 一个 Bitstream —— 必须一个解码器配一个贯穿生命周期的
 *     Bitstream，逐帧往里喂（见 [FrameInput]）。
 *  2. 直播流里偶有坏帧。原则是**绝不因坏帧报错**：解不出来的帧直接跳过，
 *     最多听到一个极短的杂音，不能让整个频道停掉。
 */
@UnstableApi
class Mp2Decoder :
    SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(
        inputBufferArray(),
        outputBufferArray()
    ) {

    /** JLayer 解码器 + 它专属的码流对象，二者同生共死（见类注释第 1 条）。 */
    private var jl = Decoder()
    private val input = FrameInput()
    private var jlStream = newStream()

    /** 当前解码器是按哪组参数初始化的，变了就要重建。 */
    private var jlKey = 0

    /** 待解码的码流（输入 buffer 里可能是半帧或几帧拼在一起）。 */
    private val pending = Pending()

    /** 一帧的原始字节，循环复用。 */
    private val frameBytes = ByteArray(MAX_FRAME)

    /** 解出来的 PCM（交织的 16bit 样本），循环复用。 */
    private var pcm = ShortArray(1152 * 4)

    /** 最近一帧实际解出的 PCM 规格，渲染器用它声明输出格式。 */
    @Volatile
    var pcmSampleRate: Int = 48000
        private set

    @Volatile
    var pcmChannels: Int = 2
        private set

    private var firstLogged = false

    /** 运行统计，每 500 次解码打一行，排查「断音 / 重缓冲」用。 */
    private var statCalls = 0
    private var statFramesOk = 0
    private var statFramesFail = 0

    init {
        setInitialInputBufferSize(2048)
    }

    override fun getName(): String = "mp2-jlayer"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL, 2048)

    /** 用完的输出缓冲还回解码器池（注意：回调里不能再调 release()，那会无限递归）。 */
    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer { this@Mp2Decoder.releaseOutputBuffer(it) }

    override fun createUnexpectedDecodeException(error: Throwable): DecoderException =
        DecoderException("MP2 decode failed", error)

    /**
     * 把一个输入 buffer 解成 PCM。SimpleDecoder 要求这个方法**总要**给出结果：
     * 要么 `output.init()` 填好数据，要么标 `shouldBeSkipped`，否则播放线程会 NPE。
     */
    override fun decode(
        inputBuffer: DecoderInputBuffer,
        output: SimpleDecoderOutputBuffer,
        reset: Boolean
    ): DecoderException? {
        statCalls++
        if (reset) {
            // seek / 换台：丢掉攒着的半帧，等下一个完整帧头
            pending.clear()
        }
        val data = inputBuffer.data
        if (data != null && data.hasRemaining()) {
            val n = data.remaining()
            val bytes = ByteArray(n)
            data.get(bytes)
            pending.write(bytes, n, inputBuffer.timeUs)
        }

        var pcmTotal = 0
        var frameTimeUs = inputBuffer.timeUs
        try {
            while (true) {
                val pos = syncPosition()
                if (pos < 0) break
                val len = pending.frameLengthAt(pos)
                if (len < 0 || pending.size() - pos < len) {
                    // 假同步头 + 超长帧长会一直等数据，同样要设上限
                    if (pending.size() > MAX_PENDING) pending.clear()
                    break
                }
                if (pos > 0) pending.skip(pos)
                frameTimeUs = pending.timeUs
                if (len > frameBytes.size) {
                    pending.skip(len)
                    continue
                }
                pending.readInto(frameBytes, len)

                val key = keyOf(frameBytes)
                if (key != jlKey) {
                    // 层 / 版本 / 采样率 / 声道模式变了：JLayer 内部按「首帧的头」同步，必须重建
                    resetDecoder()
                    jlKey = key
                }
                val sample = decodeFrame(len)
                if (sample == null) {
                    statFramesFail++
                    continue
                }
                statFramesOk++
                val count = sample.bufferLength
                if (count > 0) {
                    pcmChannels = sample.channelCount.coerceAtLeast(1)
                    pcmSampleRate = sample.sampleFrequency.coerceAtLeast(8000)
                    if (pcmTotal + count > pcm.size) pcm = pcm.copyOf(pcmTotal + count)
                    System.arraycopy(sample.buffer, 0, pcm, pcmTotal, count)
                    pcmTotal += count
                }
            }
        } catch (t: Throwable) {
            // 里面每一层都已经 try/catch 过了，这里只是兜底：绝不让坏帧打断播放
            Log.w(TAG, "decode loop", t)
            resetDecoder()
            jlKey = 0
            pending.clear()
        }

        if (statCalls % 500 == 0) {
            Log.i(TAG, "stats calls=$statCalls ok=$statFramesOk fail=$statFramesFail pending=${pending.size()}")
        }
        if (pcmTotal == 0) {
            // 还没有完整帧 / 全是坏帧：跳过，不报错
            output.shouldBeSkipped = true
            output.timeUs = inputBuffer.timeUs
            return null
        }

        // init() 给的是 native order 的 direct buffer，position=0、limit=字节数，
        // 用 short 视图直接写。注意不能再动 position：short 视图的 position 变了，
        // ByteBuffer 自己的 position 仍是 0 —— 如果拨到末尾，AudioSink 会把这块当成空数据。
        val buffer = output.init(frameTimeUs, pcmTotal * 2)
        buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, pcmTotal)
        if (!firstLogged) {
            firstLogged = true
            Log.i(TAG, "first pcm ${pcmSampleRate}Hz ${pcmChannels}ch, ${pcmTotal} samples")
        }
        return null
    }

    private fun newStream(): Bitstream {
        // 构造时 Bitstream 会探测 ID3v2，要求输入此刻是空的
        input.clear()
        return Bitstream(input)
    }

    /** 解码器 + 码流一起重建（下一帧作为新实例的首帧）。 */
    private fun resetDecoder() {
        jl = Decoder()
        jlStream = newStream()
    }

    /** 解一帧。失败返回 null 并重置解码器（下一帧从干净状态重新同步）。 */
    private fun decodeFrame(len: Int): SampleBuffer? {
        return try {
            input.set(frameBytes, len)
            val header = jlStream.readFrame() ?: throw IllegalStateException("no header")
            val out = jl.decodeFrame(header, jlStream)
            jlStream.closeFrame()
            out as? SampleBuffer
        } catch (t: Throwable) {
            resetDecoder()
            null
        }
    }

    override fun release() {
        resetDecoder()
        pending.clear()
        super.release()
    }

    // ------------------------------------------------------------ 帧同步

    /**
     * 找到第一处「看起来像帧头」的位置。返回 -1 表示还没有（数据不够或全是垃圾）。
     * 如果这帧后面已经跟着下一帧的头，就用下一帧来验证这次同步是否可信 ——
     * MP2 没有强校验，码流里随便两个字节也可能凑出 0xFFE。
     */
    private fun syncPosition(): Int {
        var i = 0
        val size = pending.size()
        while (i + 4 <= size) {
            val h0 = pending.u8(i)
            val h1 = pending.u8(i + 1)
            if (h0 == 0xFF && (h1 and 0xE0) == 0xE0) {
                val len = pending.frameLengthAt(i)
                if (len < 0) {
                    i++
                    continue
                }
                // 读得下一帧的头才算验证（4 字节）
                if (size - i >= len + 4) {
                    val n1 = pending.u8(i + len)
                    val n2 = pending.u8(i + len + 1)
                    if (n1 != 0xFF || (n2 and 0xE0) != 0xE0 || pending.frameLengthAt(i + len) < 0) {
                        i++
                        continue
                    }
                }
                return i
            }
            i++
        }
        // 一直同步不上：别让垃圾无限堆积
        if (size > MAX_PENDING) pending.clear()
        return -1
    }

    companion object {
        private const val TAG = "MinitvMp2"
        private const val INPUT_BUFFERS = 16
        private const val OUTPUT_BUFFERS = 16
        private const val MAX_FRAME = 8192

        /** 同步不上时最多攒这么多字节。 */
        private const val MAX_PENDING = 16 * 1024

        /** SimpleDecoder 要的是定长池数组（非空类型），arrayOfNulls 出来的是可空数组，转一下。 */
        @Suppress("UNCHECKED_CAST")
        private fun inputBufferArray(): Array<DecoderInputBuffer> =
            arrayOfNulls<DecoderInputBuffer>(INPUT_BUFFERS) as Array<DecoderInputBuffer>

        @Suppress("UNCHECKED_CAST")
        private fun outputBufferArray(): Array<SimpleDecoderOutputBuffer> =
            arrayOfNulls<SimpleDecoderOutputBuffer>(OUTPUT_BUFFERS) as Array<SimpleDecoderOutputBuffer>

        /** 版本（下标 = 帧头 2bit）：0=MPEG2.5 1=保留 2=MPEG2 3=MPEG1 */
        private val SAMPLE_RATES = arrayOf(
            intArrayOf(11025, 12000, 8000),
            intArrayOf(0, 0, 0),
            intArrayOf(22050, 24000, 16000),
            intArrayOf(44100, 48000, 32000)
        )

        /** 码率表（kbps），下标是帧头里的 4bit bitrate_index。 */
        private val BITRATES_L1 = arrayOf(
            intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
            intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
            intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
        )

        private val BITRATES_L2 = arrayOf(
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
            intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
            intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
        )

        /**
         * 按帧头算帧长（字节）。算不出来返回 -1（保留位 / free format）。
         * Layer I：     (12 * bitrate / sampleRate + padding) * 4
         * Layer II/III： 144 * bitrate / sampleRate + padding
         *
         * @param b1 帧头第 2 字节（版本 / 层 / 保护位）
         * @param b2 帧头第 3 字节（码率索引 / 采样率索引 / 填充位）
         */
        internal fun frameLength(b1: Int, b2: Int): Int {
            val version = (b1 shr 3) and 3
            val layer = (b1 shr 1) and 3
            if (version == 1 || layer == 0) return -1
            val bitrateIndex = (b2 shr 4) and 0xF
            val sampleRateIndex = (b2 shr 2) and 3
            if (bitrateIndex == 0 || bitrateIndex == 0xF || sampleRateIndex == 3) return -1
            val sampleRate = SAMPLE_RATES[version][sampleRateIndex]
            val kbps = if (layer == 3) BITRATES_L1[version][bitrateIndex] else BITRATES_L2[version][bitrateIndex]
            if (sampleRate == 0 || kbps == 0) return -1
            val padding = (b2 shr 1) and 1
            return if (layer == 3) (12 * kbps * 1000 / sampleRate + padding) * 4
            else 144 * kbps * 1000 / sampleRate + padding
        }

        /** 解码器状态的关键字：版本 / 层 / 采样率 / 声道模式（不含码率与保护位）。 */
        internal fun keyOf(b: ByteArray): Int {
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            return ((b1 and 0xFE) shl 16) or ((b2 and 0x0C) shl 8) or (b3 and 0xC0)
        }
    }

    /**
     * 喂给 JLayer 的输入流：同一时刻只装着一帧。
     *
     * JLayer 的 [Bitstream] 在 `readFrame()` 时会把整帧读进自己的缓冲，之后解码
     * 只读那个缓冲、不碰输入流 —— 所以每帧前把这里的内容换掉即可，Bitstream
     * 对象本身保持不变（层解码器持有它的引用）。
     */
    private class FrameInput : InputStream() {
        private var buf = ByteArray(4096)
        private var count = 0
        private var pos = 0
        private var mark = 0

        fun clear() {
            count = 0
            pos = 0
            mark = 0
        }

        fun set(src: ByteArray, len: Int) {
            if (buf.size < len) buf = ByteArray(len)
            System.arraycopy(src, 0, buf, 0, len)
            count = len
            pos = 0
            mark = 0
        }

        override fun read(): Int = if (pos < count) buf[pos++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= count) return -1
            val n = minOf(len, count - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = count - pos

        override fun markSupported(): Boolean = true

        override fun mark(readlimit: Int) {
            mark = pos
        }

        override fun reset() {
            pos = mark
        }
    }

    /** 攒码流的小缓冲：顺序写、按帧读，支持从中间窥视帧头。 */
    private class Pending {
        private var buf = ByteArray(4096)
        private var head = 0
        private var tail = 0

        /** head 处的字节属于哪个时间的输入 */
        private var headTimeUs = 0L

        /** 最近一次写入的时间，以及它相对 head 的起始偏移 */
        private var lastTimeUs = 0L
        private var lastMark = 0

        val timeUs: Long get() = headTimeUs

        fun clear() {
            head = 0
            tail = 0
            lastMark = 0
        }

        fun size(): Int = tail - head

        fun u8(i: Int): Int = buf[head + i].toInt() and 0xFF

        fun frameLengthAt(pos: Int): Int = frameLength(u8(pos + 1), u8(pos + 2))

        fun write(src: ByteArray, len: Int, timeUs: Long) {
            if (len <= 0) return
            if (tail + len > buf.size) {
                compact()
                if (tail + len > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, tail + len))
            }
            System.arraycopy(src, 0, buf, tail, len)
            lastMark = size()
            if (lastMark == 0) headTimeUs = timeUs
            tail += len
            lastTimeUs = timeUs
        }

        fun skip(n: Int) = advance(n)

        fun readInto(dst: ByteArray, n: Int) {
            System.arraycopy(buf, head, dst, 0, n)
            advance(n)
        }

        private fun advance(n: Int) {
            head += n
            if (lastMark <= n) {
                // 已经读到最近一次写入的范围
                headTimeUs = lastTimeUs
                lastMark = 0
            } else {
                lastMark -= n
            }
        }

        private fun compact() {
            val n = size()
            if (n > 0 && head > 0) System.arraycopy(buf, head, buf, 0, n)
            head = 0
            tail = n
        }
    }
}
