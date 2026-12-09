using System.Diagnostics;
using System.IO;

namespace MiniTV;

internal sealed class TransportStream
{
    internal const int PacketSize = 188;
    private const int StartupBytes = 4 * 1024 * 1024;
    private static readonly TimeSpan StartupWait = TimeSpan.FromMilliseconds(500);
    private const long PcrWrap = 1L << 33;
    private const long PcrHz = 90_000;

    private MemoryStream? startup = new();
    private long firstDataAt;
    private int inspected;
    private int patOffset = -1;
    private int pmtOffset = -1;
    private int program;
    private int pmtPid;
    private int clockPid = -1;
    private readonly byte[] partial = new byte[PacketSize];
    private int partialLength;
    private long lastClock;
    private long clockSpan = -1;

    internal byte[]? ProgramMap { get; private set; }

    internal TimeSpan? BufferedDuration(TimeSpan position)
    {
        var clocks = Interlocked.Read(ref clockSpan);
        return clocks > 0 ? TimeSpan.FromSeconds(Math.Max(0, clocks / (double)PcrHz - position.TotalSeconds)) : null;
    }

    internal async ValueTask WriteAsync(LiveInput.WritePacket write, ReadOnlyMemory<byte> data, CancellationToken token)
    {
        if (startup is { } pending)
        {
            if (firstDataAt == 0)
                firstDataAt = Stopwatch.GetTimestamp();
            var take = Math.Min(data.Length, StartupBytes - (int)pending.Length);
            pending.Write(data.Span[..take]);
            if (!FindTables(pending.GetBuffer().AsSpan(0, (int)pending.Length)) &&
                pending.Length < StartupBytes && Stopwatch.GetElapsedTime(firstDataAt) < StartupWait)
                return;

            await FlushAsync(write, token).ConfigureAwait(false);
            data = data[take..];
        }

        if (!data.IsEmpty)
        {
            await write(data, token).ConfigureAwait(false);
            ObserveClocks(data.Span);
        }
    }

    internal async Task FlushAsync(LiveInput.WritePacket write, CancellationToken token)
    {
        if (startup is not { } pending)
            return;

        startup = null;
        using (pending)
        {
            var data = pending.GetBuffer().AsMemory(0, (int)pending.Length);
            if (pmtOffset >= 0)
            {
                // The first key frame may precede the tables on the wire. Move the tables ahead of it.
                MovePacket(data.Span, patOffset, 0);
                MovePacket(data.Span, pmtOffset < patOffset ? pmtOffset + PacketSize : pmtOffset, PacketSize);
            }
            await write(data, token).ConfigureAwait(false);
            ObserveClocks(data.Span);
        }
    }

    private bool FindTables(ReadOnlySpan<byte> data)
    {
        while (inspected + PacketSize <= data.Length)
        {
            var offset = inspected;
            inspected += PacketSize;
            var packet = data.Slice(offset, PacketSize);
            if (packet[0] != 0x47)
                return true;

            var pid = Pid(packet);
            if (patOffset < 0)
            {
                if (pid != 0)
                    continue;
                var pat = Section(packet, 0, 12);
                if (pat.IsEmpty || pat[6] != 0 || pat[7] != 0 || !ReadProgram(pat[8..^4]))
                    return true;

                patOffset = offset;
                inspected = 0; // A PMT can arrive before the first PAT.
            }
            else if (pid == pmtPid)
            {
                var pmt = Section(packet, 2, 16);
                if (!pmt.IsEmpty && Number(pmt[3..]) == program && pmt[6] == 0 && pmt[7] == 0)
                {
                    pmtOffset = offset;
                    ProgramMap = pmt.ToArray();
                    var pcrPid = Number(pmt[8..]) & 0x1fff;
                    clockPid = pcrPid == 0x1fff ? -1 : pcrPid;
                }
                return true;
            }
        }
        return false;
    }

    private bool ReadProgram(ReadOnlySpan<byte> entries)
    {
        if (entries.Length % 4 != 0)
            return false;

        for (var offset = 0; offset < entries.Length; offset += 4)
        {
            var number = Number(entries[offset..]);
            if (number == 0)
                continue;
            if (program != 0)
                return false;
            program = number;
            pmtPid = Number(entries[(offset + 2)..]) & 0x1fff;
        }
        return program != 0 && pmtPid is >= 0x10 and < 0x1fff;
    }

    private static ReadOnlySpan<byte> Section(ReadOnlySpan<byte> packet, int tableId, int minimumLength)
    {
        if ((packet[1] & 0xc0) != 0x40 || (packet[3] & 0xd0) != 0x10)
            return default;
        var payload = (packet[3] & 0x20) == 0 ? 4 : 5 + packet[4];
        if (payload >= PacketSize)
            return default;
        var offset = payload + 1 + packet[payload];
        if (offset > PacketSize - minimumLength || packet[offset] != tableId ||
            (packet[offset + 1] & 0x80) == 0 || (packet[offset + 5] & 1) == 0)
            return default;

        var length = 3 + (Number(packet[(offset + 1)..]) & 0xfff);
        if (length < minimumLength || offset + length > PacketSize)
            return default;
        var section = packet.Slice(offset, length);
        uint crc = uint.MaxValue;
        foreach (var value in section)
        {
            crc ^= (uint)value << 24;
            for (var bit = 0; bit < 8; bit++)
                crc = (crc << 1) ^ ((crc & 0x8000_0000) != 0 ? 0x04c1_1db7u : 0);
        }
        return crc == 0 ? section : default;
    }

    private static void MovePacket(Span<byte> data, int from, int to)
    {
        if (from == to)
            return;

        Span<byte> packet = stackalloc byte[PacketSize];
        data.Slice(from, PacketSize).CopyTo(packet);
        data[to..from].CopyTo(data[(to + PacketSize)..]);
        packet.CopyTo(data[to..]);
    }

    private void ObserveClocks(ReadOnlySpan<byte> data)
    {
        if (clockPid < 0)
            return;

        if (partialLength > 0)
        {
            var take = Math.Min(PacketSize - partialLength, data.Length);
            data[..take].CopyTo(partial.AsSpan(partialLength));
            partialLength += take;
            if (partialLength < PacketSize)
                return;
            ObserveClock(partial);
            data = data[take..];
        }
        while (clockPid >= 0 && data.Length >= PacketSize)
        {
            ObserveClock(data[..PacketSize]);
            data = data[PacketSize..];
        }
        if (clockPid >= 0)
        {
            data.CopyTo(partial);
            partialLength = data.Length;
        }
    }

    private void ObserveClock(ReadOnlySpan<byte> packet)
    {
        if (packet[0] != 0x47)
        {
            InvalidateClock();
            return;
        }
        if (Pid(packet) != clockPid || (packet[1] & 0x80) != 0 || (packet[3] & 0x20) == 0 || packet[4] is < 1 or > 183)
            return;
        if (clockSpan >= 0 && (packet[5] & 0x80) != 0)
        {
            InvalidateClock();
            return;
        }
        if (packet[4] < 7 || (packet[5] & 0x10) == 0)
            return;

        var clock = (long)packet[6] << 25 | (long)packet[7] << 17 | (long)packet[8] << 9 |
                    (long)packet[9] << 1 | (long)packet[10] >> 7;
        var delta = clockSpan < 0 ? 0 : (clock - lastClock) & (PcrWrap - 1);
        if (delta > 10 * PcrHz)
        {
            InvalidateClock();
            return;
        }

        lastClock = clock;
        Interlocked.Exchange(ref clockSpan, Math.Max(clockSpan, 0) + delta);
    }

    private void InvalidateClock()
    {
        clockPid = -1;
        Interlocked.Exchange(ref clockSpan, -1);
    }

    private static int Number(ReadOnlySpan<byte> data) => data[0] << 8 | data[1];
    internal static int Pid(ReadOnlySpan<byte> packet) => Number(packet[1..]) & 0x1fff;
}
