using System.Buffers.Binary;
using System.IO;

namespace MiniTV;

internal readonly record struct LiveSample(byte[] Data, long Pts, long Dts, long Duration, bool KeyFrame, bool Discontinuous);

internal readonly record struct LiveAudioFormat(bool Adts, uint SampleRate, uint Channels, uint Bitrate, int FrameBytes, int Mode)
{
    private static readonly int[] AacRates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];
    private static readonly int[] Mp2Rates = [44100, 48000, 32000];
    private static readonly int[] Mp2Bitrates = [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384];

    internal long Duration => (Adts ? 1024 : 1152) * 90_000L / SampleRate;

    internal static LiveAudioFormat Read(ReadOnlySpan<byte> data, bool adts)
    {
        if (adts && data.Length >= 7 && data[0] == 0xff && (data[1] & 0xf6) == 0xf0 && (data[6] & 3) == 0)
        {
            var rate = (data[2] >> 2) & 15;
            var channels = ((data[2] & 1) << 2) | (data[3] >> 6);
            var size = ((data[3] & 3) << 11) | (data[4] << 3) | (data[5] >> 5);
            if (rate < AacRates.Length && channels > 0 && size > ((data[1] & 1) == 0 ? 9 : 7) && size <= data.Length)
                return new LiveAudioFormat(true, (uint)AacRates[rate], channels == 7 ? 8u : (uint)channels, 0, size, 0);
        }
        if (!adts && data.Length >= 4 && data[0] == 0xff && (data[1] & 0xfe) == 0xfc)
        {
            var rate = (data[2] >> 2) & 3;
            var bitrate = data[2] >> 4;
            var mode = data[3] >> 6;
            if (rate < Mp2Rates.Length && bitrate > 0 && bitrate < Mp2Bitrates.Length)
            {
                var hz = (uint)Mp2Rates[rate];
                var bps = (uint)Mp2Bitrates[bitrate] * 1000;
                var size = (int)(144 * bps / hz) + ((data[2] >> 1) & 1);
                if (size <= data.Length)
                    return new LiveAudioFormat(false, hz, mode == 3 ? 1u : 2u, bps, size, mode);
            }
        }
        throw new InvalidDataException("直播音频需要由系统 MPEG-TS 媒体源处理。");
    }
}

// Extracts timestamped access units from the single-program TS formats used by the low-latency source.
internal sealed class LiveTsReader(Action<LiveSample> video, Action<LiveSample> audio)
{
    private const int PacketSize = TransportStream.PacketSize;
    private const long TimestampWrap = 1L << 33;
    private readonly byte[] partial = new byte[PacketSize];
    private readonly Queue<LiveSample> leadingAudio = new();
    private Pes? videoPes;
    private Pes? audioPes;
    private int partialLength;
    private bool hevc;
    private bool adts;
    private bool needsKey = true;
    private long? origin;
    private long firstVideoPts;
    private long videoDuration = 3600;

    internal bool IsHevc => hevc;
    internal LiveVideoFormat? VideoFormat { get; private set; }
    internal LiveAudioFormat? AudioFormat { get; private set; }
    internal bool HasAudio => audioPes is not null;
    internal long VideoDuration => videoDuration;

    internal void Push(ReadOnlySpan<byte> data, byte[]? programMap)
    {
        if (data.IsEmpty)
            return;
        if (videoPes is null)
            SetTracks(programMap);
        if (partialLength > 0)
        {
            var take = Math.Min(PacketSize - partialLength, data.Length);
            data[..take].CopyTo(partial.AsSpan(partialLength));
            partialLength += take;
            if (partialLength < PacketSize)
                return;
            PushPacket(partial);
            data = data[take..];
        }
        while (data.Length >= PacketSize)
        {
            PushPacket(data[..PacketSize]);
            data = data[PacketSize..];
        }
        data.CopyTo(partial);
        partialLength = data.Length;
    }

    private void SetTracks(byte[]? programMap)
    {
        if (programMap is not { Length: >= 16 })
            throw new InvalidDataException("直播需要由系统 MPEG-TS 媒体源识别节目表。");

        var descriptors = 12 + (BinaryPrimitives.ReadUInt16BigEndian(programMap.AsSpan(10)) & 0xfff);
        var entries = programMap.AsSpan(0, programMap.Length - 4);
        while (descriptors < entries.Length)
        {
            var entry = entries[descriptors..];
            if (entry.Length < 5)
                break;
            var pid = BinaryPrimitives.ReadUInt16BigEndian(entry[1..]) & 0x1fff;
            descriptors += 5 + (BinaryPrimitives.ReadUInt16BigEndian(entry[3..]) & 0xfff);
            if ((entry[0] is 0x1b or 0x24) && videoPes is null)
            {
                hevc = entry[0] == 0x24;
                videoPes = new Pes(pid, 8 * 1024 * 1024);
            }
            else if ((entry[0] is 0x03 or 0x04 or 0x0f) && audioPes is null)
            {
                adts = entry[0] == 0x0f;
                audioPes = new Pes(pid, 64 * 1024);
            }
            else
                throw new InvalidDataException("直播轨道需要由系统 MPEG-TS 媒体源处理。");
        }
        if (videoPes is null || descriptors != entries.Length || videoPes.Pid == audioPes?.Pid)
            throw new InvalidDataException("无法从 MPEG-TS 节目表读取低延迟播放轨道。");
    }

    private void PushPacket(ReadOnlySpan<byte> packet)
    {
        if (packet[0] != 0x47)
            throw new InvalidDataException("MPEG-TS 数据包未对齐。");
        var pid = TransportStream.Pid(packet);
        var isVideo = pid == videoPes!.Pid;
        var pes = isVideo ? videoPes : pid == audioPes?.Pid ? audioPes : null;
        if (pes is null)
            return;
        if ((packet[3] & 0xc0) != 0)
            throw new InvalidDataException("低延迟播放需要未加扰的直播数据。");

        var adaptation = (packet[3] & 0x20) != 0;
        var offset = adaptation ? 5 + packet[4] : 4;
        var carriesPayload = (packet[3] & 0x10) != 0;
        var counter = packet[3] & 15;
        var gap = (packet[1] & 0x80) != 0 || offset > PacketSize ||
            (adaptation && packet[4] > 0 && (packet[5] & 0x80) != 0);
        if (carriesPayload && pes.Counter == counter && !gap)
            return; // Repeated TS packet.
        if (gap || carriesPayload && pes.Counter >= 0 && counter != ((pes.Counter + 1) & 15))
        {
            pes.Discard();
            if (isVideo)
                needsKey = true;
        }
        if (!carriesPayload || offset >= PacketSize || (packet[1] & 0x80) != 0)
            return;

        pes.Counter = counter;
        var payload = packet[offset..];
        if ((packet[1] & 0x40) != 0)
        {
            if (isVideo && pes.Packet is { Length: > 0 } previous)
                PushVideo(pes, previous, payload);
            pes.Start();
        }
        pes.Append(payload);
        if (!isVideo && pes.Packet is { } current && current.Length >= 6)
        {
            var expected = 6 + BinaryPrimitives.ReadUInt16BigEndian(current[4..]);
            if (expected > 6 && current.Length >= expected)
            {
                PushAudio(pes, current[..expected]);
                pes.ResetPacket();
            }
        }
    }

    private void PushVideo(Pes track, ReadOnlySpan<byte> previous, ReadOnlySpan<byte> next)
    {
        var payload = Elementary(previous, out var rawPts, out var rawDts);
        if (payload.IsEmpty)
        {
            needsKey = true;
            return;
        }

        var nal = payload.IndexOf("\0\0\u0001"u8);
        var key = false;
        var hasConfig = false;
        var hasPps = false;
        var hasVps = !hevc;
        var pictures = 0;
        LiveVideoFormat? candidate = null;
        while (nal >= 0 && nal + (hevc ? 5 : 4) <= payload.Length)
        {
            var remaining = payload[(nal + 3)..];
            var header = hevc ? 2 : 1;
            var type = hevc ? (remaining[0] >> 1) & 63 : remaining[0] & 31;
            var nextNal = remaining.IndexOf("\0\0\u0001"u8);
            var end = nextNal < 0 ? remaining.Length : nextNal;
            if (type == (hevc ? 33 : 7))
            {
                hasConfig = true;
                if (end > header)
                    candidate = LiveVideoFormat.Read(remaining[header..end], hevc);
            }
            hasPps |= type == (hevc ? 34 : 8);
            hasVps |= hevc && type == 32;
            // AVC first_mb_in_slice equal to zero and HEVC first_slice_segment_in_pic_flag both start with a one bit.
            if ((hevc ? type < 32 : type is 1 or 2 or 5) && end > header && (remaining[header] & 0x80) != 0)
            {
                pictures++;
                // Some AVC broadcasts put both fields of an interlaced frame in the same PES packet.
                if (pictures > ((candidate ?? VideoFormat)?.MayBeInterlaced == true ? 2 : 1))
                    throw new InvalidDataException("同一 MPEG-TS 媒体包中的多个画面需要由系统解封装。");
                if (pictures == 1)
                    key = hevc ? type is >= 16 and <= 21 : type == 5;
            }
            nal = nextNal < 0 ? -1 : nal + 3 + nextNal;
        }
        if (pictures == 0)
            return;
        if (needsKey && (!key || !hasConfig || !hasPps || !hasVps || candidate is null))
            return;
        if (candidate is not null && VideoFormat is not null && VideoFormat != candidate)
            throw new InvalidDataException("直播视频参数在播放中发生变化。");
        VideoFormat ??= candidate;
        if (VideoFormat is null)
            return;

        var discontinuous = needsKey;
        needsKey = false;
        if (origin is null)
        {
            origin = rawDts;
            firstVideoPts = Difference(rawPts, rawDts);
            while (leadingAudio.TryDequeue(out var sample))
                EmitAudio(sample, audioPes!);
        }
        var dts = track.Unwrap(rawDts, origin.Value);
        var pts = dts + Difference(rawPts, rawDts);
        if (Timestamp(next, out _, out var nextDts))
        {
            var duration = Difference(nextDts, rawDts);
            if (duration is >= 450 and <= 18_000)
                videoDuration = duration;
        }
        if (pts >= firstVideoPts && dts >= 0)
            video(new LiveSample(payload.ToArray(), pts, dts, videoDuration, key, discontinuous));
    }

    private void PushAudio(Pes track, ReadOnlySpan<byte> packet)
    {
        var payload = Elementary(packet, out var pts, out _);
        if (payload.IsEmpty)
            return;

        var discontinuous = track.Discontinuous;
        track.Discontinuous = false;
        var samples = 0;
        while (!payload.IsEmpty)
        {
            var format = LiveAudioFormat.Read(payload, adts);
            if (AudioFormat is { } established && (established.SampleRate != format.SampleRate || established.Channels != format.Channels))
                throw new InvalidDataException("直播音频参数在播放中发生变化。");
            AudioFormat ??= format;

            var stamp = (pts + samples * (adts ? 1024 : 1152) * 90_000L / format.SampleRate) & (TimestampWrap - 1);
            var sample = new LiveSample(payload[..format.FrameBytes].ToArray(), stamp, stamp, format.Duration, true, discontinuous);
            if (origin is null)
            {
                if (leadingAudio.Count == 32)
                    leadingAudio.Dequeue();
                leadingAudio.Enqueue(sample);
            }
            else
                EmitAudio(sample, track);

            payload = payload[format.FrameBytes..];
            discontinuous = false;
            samples++;
        }
    }

    private void EmitAudio(LiveSample sample, Pes track)
    {
        var pts = track.Unwrap(sample.Pts, origin!.Value);
        if (pts >= firstVideoPts)
            audio(sample with { Pts = pts, Dts = pts });
    }

    private static ReadOnlySpan<byte> Elementary(ReadOnlySpan<byte> data, out long pts, out long dts)
    {
        if (!Timestamp(data, out pts, out dts))
            return default;
        var start = 9 + data[8];
        var length = BinaryPrimitives.ReadUInt16BigEndian(data[4..]);
        var end = length > 0 ? length + 6 : data.Length;
        return start < end && end <= data.Length ? data[start..end] : default;
    }

    private static bool Timestamp(ReadOnlySpan<byte> data, out long pts, out long dts)
    {
        pts = dts = 0;
        if (data.Length < 14 || !data.StartsWith("\0\0\u0001"u8) || (data[6] & 0xc0) != 0x80 ||
            (data[7] & 0x80) == 0 || data[8] < 5)
            return false;
        if (!ReadTimestamp(data[9..], out pts))
            return false;
        dts = pts;
        return (data[7] & 0x40) == 0 || (data.Length >= 19 && data[8] >= 10 && ReadTimestamp(data[14..], out dts));
    }

    private static bool ReadTimestamp(ReadOnlySpan<byte> data, out long stamp)
    {
        stamp = ((long)data[0] & 14) << 29 | (long)data[1] << 22 | ((long)data[2] & 254) << 14 |
            (long)data[3] << 7 | (long)data[4] >> 1;
        return (data[0] & data[2] & data[4] & 1) == 1;
    }

    private static long Difference(long then, long start) =>
        ((then - start + TimestampWrap / 2) & (TimestampWrap - 1)) - TimestampWrap / 2;

    private sealed class Pes(int pid, int maximum)
    {
        private readonly MemoryStream buffer = new();
        private bool started;
        private long? previous;
        private long time;

        internal int Pid { get; } = pid;
        internal int Counter = -1;
        internal bool Discontinuous = true;
        internal ReadOnlySpan<byte> Packet => buffer.GetBuffer().AsSpan(0, (int)buffer.Length);

        internal void Append(ReadOnlySpan<byte> data)
        {
            if (!started)
                return;
            if (buffer.Length + data.Length > maximum)
                throw new InvalidDataException("MPEG-TS 媒体包过大。");
            buffer.Write(data);
        }

        internal void Start()
        {
            ResetPacket();
            started = true;
        }

        internal void ResetPacket()
        {
            started = false;
            buffer.SetLength(0);
        }

        internal void Discard()
        {
            ResetPacket();
            Counter = -1;
            Discontinuous = true;
        }

        internal long Unwrap(long raw, long origin)
        {
            var delta = Difference(raw, previous ?? origin);
            if (previous.HasValue && (delta < -90_000 || delta > 450_000))
                throw new InvalidDataException("直播时间戳发生跳变。");
            previous = raw;
            return time += delta;
        }
    }
}
