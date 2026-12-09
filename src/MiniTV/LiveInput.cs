using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace MiniTV;

internal sealed class LiveInput
{
    internal delegate ValueTask WritePacket(ReadOnlyMemory<byte> data, CancellationToken token);
    internal delegate Task Pump(WritePacket write, CancellationToken token);

    private readonly TcpListener listener = new(IPAddress.Loopback, 0);
    private readonly string path = $"/{Guid.NewGuid():N}/live.ts";
    private readonly CancellationTokenSource stop;
    private readonly TransportStream transport = new();
    private long bytes;

    public LiveInput(Pump pump, CancellationToken owner)
    {
        stop = CancellationTokenSource.CreateLinkedTokenSource(owner);
        listener.Start();
        Address = new Uri($"http://127.0.0.1:{((IPEndPoint)listener.LocalEndpoint).Port}{path}");
        Completion = Task.Run(() => ServeAsync(pump, stop.Token));
    }

    public Uri Address { get; }
    public Task Completion { get; }
    public long Bytes => Interlocked.Read(ref bytes);

    public TimeSpan? BufferedDuration(TimeSpan position) => transport.BufferedDuration(position);

    public async Task CloseAsync()
    {
        stop.Cancel();
        listener.Stop();
        try { await Completion.ConfigureAwait(false); }
        catch (Exception error) when (error is OperationCanceledException or IOException or SocketException or
                                      ObjectDisposedException or FormatException or System.Net.Http.HttpRequestException or
                                      System.Security.Authentication.AuthenticationException) { }
        finally { stop.Dispose(); }
    }

    // Media Foundation accepts a streaming MPEG-TS HTTP response on an unseekable input.
    private async Task ServeAsync(Pump pump, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            using var connection = await listener.AcceptTcpClientAsync(token);
            connection.NoDelay = true;
            using var stream = connection.GetStream();
            using var request = CancellationTokenSource.CreateLinkedTokenSource(token);
            request.CancelAfter(TimeSpan.FromSeconds(3));
            string? header;
            try { header = await ReadHeaderAsync(stream, request.Token); }
            catch (OperationCanceledException) when (!token.IsCancellationRequested) { continue; }

            var requestLine = header?.Split("\r\n", 2)[0].Split(' ', 3);
            if (requestLine is not ["GET" or "HEAD", _, _] || requestLine[1] != path)
                continue;

            await stream.WriteAsync("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n"u8.ToArray(), token);
            if (requestLine[0] == "HEAD")
                continue;

            WritePacket write = stream.WriteAsync;
            await pump(async (data, cancellation) =>
            {
                await transport.WriteAsync(write, data, cancellation);
                Interlocked.Add(ref bytes, data.Length);
            }, token);
            await transport.FlushAsync(write, token);
            return;
        }
    }

    private static async Task<string?> ReadHeaderAsync(Stream stream, CancellationToken token)
    {
        var buffer = new byte[8192];
        var length = 0;
        while (length < buffer.Length)
        {
            var count = await stream.ReadAsync(buffer.AsMemory(length), token);
            if (count == 0)
                return null;

            length += count;
            if (buffer.AsSpan(0, length).IndexOf("\r\n\r\n"u8) >= 0)
                return Encoding.ASCII.GetString(buffer, 0, length);
        }
        return null;
    }

    public static async Task FromHttpAsync(Uri address, PlaybackOptions options, WritePacket write, CancellationToken token)
    {
        using var response = await SourceHttp.GetAsync(address, options, token);
        await using var input = await response.Content.ReadAsStreamAsync(token);
        var buffer = new byte[32 * 1024];
        int length;
        while ((length = await input.ReadAsync(buffer, token)) != 0)
            await write(buffer.AsMemory(0, length), token);
    }

    public static async Task FromDatagramsAsync(string address, WritePacket write, CancellationToken token)
    {
        var transport = address.Split("://", 2);
        var endpoint = transport[1].Split('@', 2);
        var separator = endpoint[1].LastIndexOf(':');
        var destination = endpoint[1][..separator];
        var port = int.Parse(endpoint[1][(separator + 1)..], System.Globalization.CultureInfo.InvariantCulture);
        var group = destination.Length == 0 ? IPAddress.Any : IPAddress.Parse(destination);
        var ipv6 = group.AddressFamily == AddressFamily.InterNetworkV6;
        var multicast = ipv6 ? group.IsIPv6Multicast : group.GetAddressBytes()[0] is >= 224 and <= 239;
        var sender = endpoint[0].Length == 0 ? null : (await Dns.GetHostAddressesAsync(endpoint[0].Trim('[', ']'), group.AddressFamily, token)).FirstOrDefault()
            ?? throw new IOException("无法解析组播源地址。");

        using var socket = new Socket(group.AddressFamily, SocketType.Dgram, ProtocolType.Udp) { ReceiveBufferSize = 2 * 1024 * 1024 };
        var binding = new IPEndPoint(ipv6 ? IPAddress.IPv6Any : IPAddress.Any, port);
        if (multicast)
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        socket.Bind(binding);

        if (multicast && ipv6)
            socket.SetSocketOption(SocketOptionLevel.IPv6, SocketOptionName.AddMembership, new IPv6MulticastOption(group, group.ScopeId));
        else if (multicast && sender is not null)
        {
            byte[] membership = [.. group.GetAddressBytes(), .. sender.GetAddressBytes(), 0, 0, 0, 0];
            socket.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.AddSourceMembership, membership);
        }
        else if (multicast)
            socket.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.AddMembership, new MulticastOption(group));

        var buffer = new byte[ushort.MaxValue];
        var rtp = transport[0] == "rtp";
        while (!token.IsCancellationRequested)
        {
            var packet = await socket.ReceiveFromAsync(buffer.AsMemory(), SocketFlags.None, binding, token);
            if (sender is not null && !sender.Equals(((IPEndPoint)packet.RemoteEndPoint).Address))
                continue;

            var data = buffer.AsMemory(0, packet.ReceivedBytes);
            if (rtp)
                data = RtpPayload(data, 33);
            if (!data.IsEmpty)
                await write(data, token);
        }
    }

    internal static Memory<byte> RtpPayload(Memory<byte> packet, int payloadType)
    {
        var bytes = packet.Span;
        if (bytes.Length < 12 || bytes[0] >> 6 != 2 || (bytes[1] & 0x7f) != payloadType)
            return Memory<byte>.Empty;

        var offset = 12 + (bytes[0] & 0x0f) * 4;
        if ((bytes[0] & 0x10) != 0)
        {
            if (offset > bytes.Length - 4)
                return Memory<byte>.Empty;
            offset += 4 + 4 * BinaryPrimitives.ReadUInt16BigEndian(bytes[(offset + 2)..]);
        }

        var end = bytes.Length;
        if ((bytes[0] & 0x20) != 0)
        {
            if (bytes[^1] == 0)
                return Memory<byte>.Empty;
            end -= bytes[^1];
        }
        return offset < end ? packet[offset..end] : Memory<byte>.Empty;
    }
}
