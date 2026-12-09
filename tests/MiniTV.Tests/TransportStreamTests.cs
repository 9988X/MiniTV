using System.Buffers.Binary;
using System.IO;

namespace MiniTV.Tests;

public class TransportStreamTests
{
    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task SendsProgramTablesBeforeTheInitialVideoWithoutDroppingBytes(bool pmtFirst)
    {
        var video = Packet(0x201, [0, 0, 1, 0xe0, 0, 0, 0x80, 0x80, 0]);
        var pat = Pat();
        var pmt = Pmt();
        var nextVideo = Packet(0x201, [0, 0, 1, 0xe0, 0, 0, 0x80, 0x80, 0], counter: 1);
        byte[] input = pmtFirst ? [.. video, .. pmt, .. pat, .. nextVideo] : [.. video, .. pat, .. pmt, .. nextVideo];
        var transport = new TransportStream();
        using var output = new MemoryStream();

        await transport.WriteAsync(output.WriteAsync, input.AsMemory(0, 203), default);
        await transport.WriteAsync(output.WriteAsync, input.AsMemory(203, 167), default);
        await transport.WriteAsync(output.WriteAsync, input.AsMemory(370), default);
        await transport.FlushAsync(output.WriteAsync, default);

        byte[] expected = [.. pat, .. pmt, .. video, .. nextVideo];
        Assert.Equal(expected, output.ToArray());
    }

    [Fact]
    public async Task MeasuresOnlyTheProgramClockAndHandlesWrapAndDiscontinuity()
    {
        var transport = new TransportStream();
        using var output = new MemoryStream();
        byte[] input = [.. Pat(), .. Pmt(), .. Pcr(0x202, 10_000), .. Pcr(0x201, (1L << 33) - 45_000)];
        await transport.WriteAsync(output.WriteAsync, input, default);
        await transport.WriteAsync(output.WriteAsync, Pcr(0x202, 12_000), default);
        var wrap = Pcr(0x201, 90_000);
        await transport.WriteAsync(output.WriteAsync, wrap.AsMemory(0, 7), default);
        await transport.WriteAsync(output.WriteAsync, wrap.AsMemory(7), default);

        Assert.Equal(TimeSpan.FromSeconds(1), transport.BufferedDuration(TimeSpan.FromMilliseconds(500)));
        Assert.Equal(TimeSpan.Zero, transport.BufferedDuration(TimeSpan.FromSeconds(2)));

        await transport.WriteAsync(output.WriteAsync, Pcr(0x201, 99_000, discontinuity: true), default);
        Assert.Null(transport.BufferedDuration(TimeSpan.Zero));
    }

    [Fact]
    public async Task PreservesInputWhenProgramTablesAreUnavailable()
    {
        var transport = new TransportStream();
        using var output = new MemoryStream();
        byte[] data = [.. Packet(0x201, [1, 2, 3]), .. Packet(0x201, [4, 5, 6], counter: 1), 0x47, 0x42];
        await transport.WriteAsync(output.WriteAsync, data, default);
        await transport.FlushAsync(output.WriteAsync, default);
        Assert.Equal(data, output.ToArray());
        Assert.Null(transport.BufferedDuration(TimeSpan.Zero));
    }

    private static byte[] Pat() => Table(0,
        [0, 0xb0, 0x0d, 0, 1, 0xc1, 0, 0, 0, 1, 0xe2, 0x00]);

    private static byte[] Pmt() => Table(0x200,
        [2, 0xb0, 0x12, 0, 1, 0xc1, 0, 0, 0xe2, 0x01, 0xf0, 0, 0x24, 0xe2, 0x01, 0xf0, 0]);

    private static byte[] Table(int pid, byte[] section)
    {
        uint crc = uint.MaxValue;
        foreach (var value in section)
        {
            crc ^= (uint)value << 24;
            for (var bit = 0; bit < 8; bit++)
                crc = (crc << 1) ^ ((crc & 0x8000_0000) != 0 ? 0x04c1_1db7u : 0);
        }
        Span<byte> sum = stackalloc byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(sum, crc);
        return Packet(pid, [0, .. section, .. sum]);
    }

    private static byte[] Packet(int pid, byte[] payload, int counter = 0)
    {
        var packet = new byte[188];
        Array.Fill(packet, (byte)0xff);
        packet[0] = 0x47;
        packet[1] = (byte)(0x40 | pid >> 8);
        packet[2] = (byte)pid;
        packet[3] = (byte)(0x10 | counter);
        payload.CopyTo(packet, 4);
        return packet;
    }

    private static byte[] Pcr(int pid, long clock, bool discontinuity = false)
    {
        var packet = Packet(pid, []);
        packet[1] &= 0x1f;
        packet[3] = 0x20;
        packet[4] = 183;
        packet[5] = (byte)(discontinuity ? 0x90 : 0x10);
        BinaryPrimitives.WriteUInt32BigEndian(packet.AsSpan(6), (uint)(clock >> 1));
        packet[10] = (byte)((clock & 1) << 7 | 0x7e);
        packet[11] = 0;
        return packet;
    }
}
