using System.Buffers.Binary;
using System.IO;

namespace MiniTV.Tests;

public class LiveTsReaderTests
{
    private const int VideoPid = 0x101;
    private const int AudioPid = 0x102;
    private const long Wrap = 1L << 33;
    private static readonly byte[] Avc = Convert.FromHexString("000000016742C01EDA0280BFE5C044000003000400000300C83C58BA800000000168CE3C80");
    private static readonly byte[] AvcFields = Convert.FromHexString("0000000167640028ACD94078044FDE0220000003002000000643E2C5B2C00000000168FBA3CB22C0");
    private static readonly byte[] Idr = [0, 0, 1, 0x65, 0x80, 2];
    private static readonly byte[] Predicted = [0, 0, 1, 0x41, 0x80, 3];

    [Fact]
    public void StartsFromTheFirstDecodableFrameAndKeepsAudioInSyncAcrossTimestampWrap()
    {
        var video = new List<LiveSample>();
        var audio = new List<LiveSample>();
        var reader = new LiveTsReader(video.Add, audio.Add);
        var v = 0;
        var a = 0;
        byte[] mp2 = new byte[384];
        new byte[] { 0xff, 0xfd, 0x84, 0 }.CopyTo(mp2, 0);
        byte[] key = [.. Avc, .. Idr];
        byte[] transport = [
            .. Packets(Pes(0xe0, Wrap - 4500, Wrap - 4500, Predicted), VideoPid, ref v),
            .. Packets(Pes(0xc0, Wrap - 1800, Wrap - 1800, [.. mp2, .. mp2]), AudioPid, ref a),
            .. Packets(Pes(0xe0, Wrap - 900, Wrap - 900, key), VideoPid, ref v),
            .. Packets(Pes(0xe0, 6300, 2700, Predicted), VideoPid, ref v),
            .. Packets(Pes(0xe0, 2700, 6300, Predicted), VideoPid, ref v)
        ];

        reader.Push(transport.AsSpan(0, 213), Map(audioType: 0x03));
        reader.Push(transport.AsSpan(213), null);

        Assert.Equal(new LiveVideoFormat(640, 360, false), reader.VideoFormat);
        Assert.Equal(2, video.Count);
        Assert.Equal(key, video[0].Data);
        Assert.Equal((0, 0, 3600, true, true), (video[0].Pts, video[0].Dts, video[0].Duration, video[0].KeyFrame, video[0].Discontinuous));
        Assert.Equal((7200, 3600), (video[1].Pts, video[1].Dts));
        Assert.Equal((1260, 2160, 48_000u, 2u), (Assert.Single(audio).Pts, audio[0].Duration,
            reader.AudioFormat!.Value.SampleRate, reader.AudioFormat.Value.Channels));
    }

    [Fact]
    public void KeepsBothAvcFieldsInTheSameDecodedFrame()
    {
        var output = new List<LiveSample>();
        var reader = new LiveTsReader(output.Add, _ => { });
        var counter = 0;
        byte[] fields = [.. AvcFields, .. Idr, .. Predicted];
        reader.Push(Packets(Pes(0xe0, 9000, 9000, fields), VideoPid, ref counter), Map());
        reader.Push(Packets(Pes(0xe0, 12600, 12600, Predicted), VideoPid, ref counter), null);

        Assert.Equal(new LiveVideoFormat(1920, 1080, true), reader.VideoFormat);
        Assert.True(Assert.Single(output).KeyFrame);
        Assert.Equal(fields, output[0].Data);
    }

    [Fact]
    public void WaitsForACompleteKeyFrameAfterLosingPartOfAVideoPacket()
    {
        var output = new List<LiveSample>();
        var reader = new LiveTsReader(output.Add, _ => { });
        var counter = 0;
        byte[] key = [.. Avc, .. Idr];
        byte[] broken = [.. key, .. new byte[300]];
        var packets = Packets(Pes(0xe0, 9000, 9000, broken), VideoPid, ref counter);
        reader.Push(packets.AsSpan(0, 188), Map());
        reader.Push(Packets(Pes(0xe0, 12600, 12600, key), VideoPid, ref counter), null);
        reader.Push(Packets(Pes(0xe0, 16200, 16200, Predicted), VideoPid, ref counter), null);

        Assert.Equal(key, Assert.Single(output).Data);
        Assert.True(output[0].Discontinuous);
    }

    [Fact]
    public void RoutesUnsupportedTrackLayoutsToTheSystemTransportStreamSource()
    {
        var reader = new LiveTsReader(_ => { }, _ => { });
        var counter = 0;
        var packet = Packets(Pes(0xe0, 9000, 9000, Idr), VideoPid, ref counter);
        Assert.Throws<InvalidDataException>(() => reader.Push(packet, Map(videoType: 0x02)));
    }

    [Fact]
    public void ReadsCroppedHevcSizeWithoutChangingCodecMetadata()
    {
        var sps = Convert.FromHexString("0102200000030090000003000003005AA0078200887DB6595952930BC05A848904820000030002000003003210");
        var supplied = sps.ToArray();
        Assert.Equal(new LiveVideoFormat(960, 540, false), LiveVideoFormat.Read(supplied, hevc: true));
        Assert.Equal(sps, supplied);
        Assert.Null(LiveVideoFormat.Read(supplied.AsSpan(0, 4), hevc: true));
    }

    [Fact]
    public void SplitsAacAdtsFramesAndKeepsTheirHeaders()
    {
        var audio = new List<LiveSample>();
        var reader = new LiveTsReader(_ => { }, audio.Add);
        var v = 0;
        var a = 0;
        byte[] frame = [0xff, 0xf1, 0x4c, 0x80, 0x01, 0x3f, 0xfc, 1, 2];
        reader.Push(Packets(Pes(0xe0, 9000, 9000, [.. Avc, .. Idr]), VideoPid, ref v), Map(audioType: 0x0f));
        reader.Push(Packets(Pes(0xe0, 12600, 12600, Predicted), VideoPid, ref v), null);
        reader.Push(Packets(Pes(0xc0, 9000, 9000, [.. frame, .. frame]), AudioPid, ref a), null);

        Assert.Equal(new LiveAudioFormat(true, 48_000, 2, 0, 9, 0), reader.AudioFormat);
        Assert.Equal(new long[] { 0, 1920 }, audio.Select(sample => sample.Pts));
        Assert.All(audio, sample => Assert.Equal(frame, sample.Data));
    }

    private static byte[] Map(byte videoType = 0x1b, byte? audioType = null) => [
        2, 0xb0, 0, 0, 1, 0xc1, 0, 0, 0xe1, 1, 0xf0, 0,
        videoType, 0xe1, 1, 0xf0, 0, .. (audioType is { } type ? new byte[] { type, 0xe1, 2, 0xf0, 0 } : []), 0, 0, 0, 0
    ];

    private static byte[] Pes(byte stream, long pts, long dts, byte[] data)
    {
        var packet = new byte[19 + data.Length];
        packet[2] = 1;
        packet[3] = stream;
        BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(4), (ushort)(packet.Length - 6));
        packet[6] = 0x80;
        packet[7] = 0xc0;
        packet[8] = 10;
        WriteClock(packet.AsSpan(9), pts, 0x30);
        WriteClock(packet.AsSpan(14), dts, 0x10);
        data.CopyTo(packet, 19);
        return packet;
    }

    private static void WriteClock(Span<byte> bytes, long value, byte kind)
    {
        bytes[0] = (byte)(kind | ((value >> 29) & 14) | 1);
        bytes[1] = (byte)(value >> 22);
        bytes[2] = (byte)(((value >> 14) & 254) | 1);
        bytes[3] = (byte)(value >> 7);
        bytes[4] = (byte)((value << 1) | 1);
    }

    private static byte[] Packets(byte[] pes, int pid, ref int counter)
    {
        var stream = new byte[(pes.Length + 183) / 184 * 188];
        for (var read = 0; read < pes.Length; read += 184)
        {
            var size = Math.Min(pes.Length - read, 184);
            var packet = stream.AsSpan(read / 184 * 188, 188);
            packet[0] = 0x47;
            packet[1] = (byte)((read == 0 ? 0x40 : 0) | (pid >> 8));
            packet[2] = (byte)pid;
            packet[3] = (byte)((size == 184 ? 0x10 : 0x30) | (counter++ & 15));
            if (size < 184)
                packet[4] = (byte)(183 - size);
            pes.AsSpan(read, size).CopyTo(packet[^size..]);
        }
        return stream;
    }
}
