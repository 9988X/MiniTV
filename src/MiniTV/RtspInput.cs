using System.Globalization;
using System.IO;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace MiniTV;

internal static partial class RtspInput
{
    public static async Task PumpAsync(Uri origin, PlaybackOptions options, LiveInput.WritePacket write, CancellationToken token)
    {
        var address = origin;
        for (var hops = 0; hops <= 5; hops++)
        {
            using var client = new TcpClient { NoDelay = true };
            var tls = address.Scheme == "rtsps";
            await client.ConnectAsync(address.DnsSafeHost, address.Port < 0 ? (tls ? 322 : 554) : address.Port, token);
            await using var network = client.GetStream();
            await using var secure = tls ? new SslStream(network, leaveInnerStreamOpen: true) : null;
            if (secure is not null)
                await secure.AuthenticateAsClientAsync(new SslClientAuthenticationOptions { TargetHost = address.DnsSafeHost }, token);

            var credentials = address.UserInfo.Length > 0 ? address.UserInfo : address.DnsSafeHost == origin.DnsSafeHost ? origin.UserInfo : "";
            var wire = new Wire((Stream?)secure ?? network, options.UserAgent, credentials);
            var description = await wire.RequestAsync("DESCRIBE", address, "Accept: application/sdp\r\n", token);
            if (description.Code is 301 or 302 or 307 or 308 &&
                Uri.TryCreate(address, description.Header("Location"), out var next) && next.Scheme is "rtsp" or "rtsps")
            {
                address = next;
                continue;
            }

            description.RequireSuccess("DESCRIBE");
            await ReceiveAsync(wire, address, description, write, token);
            return;
        }
        throw new IOException("RTSP 重定向次数过多。");
    }

    private static async Task ReceiveAsync(Wire wire, Uri address, Response description, LiveInput.WritePacket write, CancellationToken token)
    {
        var sdp = ParseSdp(description.Body);
        var descriptionBase = Uri.TryCreate(address, description.Header("Content-Base") ?? description.Header("Content-Location"), out var supplied)
            ? supplied : address;
        var aggregate = ControlAddress(descriptionBase, sdp.Aggregate);
        var track = ControlAddress(descriptionBase, sdp.Control);
        const string transport = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n";
        var setup = await wire.RequestAsync("SETUP", track, transport, token);
        if (setup.Code is >= 400 and < 500 && sdp.Control.Length > 0 && sdp.Control != "*" &&
            !Uri.TryCreate(sdp.Control, UriKind.Absolute, out _))
        {
            var appended = new Uri(descriptionBase.GetLeftPart(UriPartial.Path).TrimEnd('/') + "/" + sdp.Control.TrimStart('/'));
            if (track != appended)
                setup = await wire.RequestAsync("SETUP", appended, transport, token);
        }
        setup.RequireSuccess("SETUP");
        var session = setup.Header("Session")?.Split(';', 2)[0].Trim();
        if (string.IsNullOrEmpty(session))
            throw new IOException("RTSP 响应缺少会话编号。");

        var interleaved = Interleaved().Match(setup.Header("Transport") ?? "");
        var channel = interleaved.Success && byte.TryParse(interleaved.Groups[1].Value, out var found) ? found : 0;
        var sessionHeader = $"Session: {session}\r\n";
        using var keepAlive = CancellationTokenSource.CreateLinkedTokenSource(token);
        Task? keepAliveTask = null;
        try
        {
            var play = await wire.RequestAsync("PLAY", aggregate, sessionHeader + "Range: npt=0.000-\r\n", token);
            if (play.Code is 404 or 454 or 459 or 460 && aggregate != address)
            {
                aggregate = address;
                play = await wire.RequestAsync("PLAY", aggregate, sessionHeader + "Range: npt=0.000-\r\n", token);
            }
            if (play.Code == 457)
                play = await wire.RequestAsync("PLAY", aggregate, sessionHeader, token);
            play.RequireSuccess("PLAY");

            keepAliveTask = wire.KeepAliveAsync(aggregate, sessionHeader, keepAlive.Token);
            await wire.ReadPacketsAsync(channel, sdp.Payload, write, token);
        }
        finally
        {
            await keepAlive.CancelAsync();
            if (keepAliveTask is not null)
            {
                try { await keepAliveTask.ConfigureAwait(false); }
                catch (Exception error) when (error is OperationCanceledException or IOException or SocketException) { }
            }
            using var deadline = new CancellationTokenSource(TimeSpan.FromMilliseconds(180));
            try { await wire.SendAsync("TEARDOWN", aggregate, sessionHeader, deadline.Token).ConfigureAwait(false); }
            catch (Exception error) when (error is OperationCanceledException or IOException or SocketException) { }
        }
    }

    private static Uri ControlAddress(Uri address, string control) => control is "" or "*" ? address : new Uri(address, control);

    internal static (int Payload, string Control, string Aggregate) ParseSdp(string body)
    {
        var aggregate = "";
        var tracks = new List<SdpTrack>();
        SdpTrack? current = null;
        foreach (var raw in body.Split('\n'))
        {
            var line = raw.Trim();
            if (line.StartsWith("m=", StringComparison.OrdinalIgnoreCase))
            {
                var parts = line[2..].Split(' ', StringSplitOptions.RemoveEmptyEntries);
                current = new SdpTrack();
                foreach (var part in parts.Skip(3))
                {
                    if (int.TryParse(part, out var number))
                        current.Payloads.Add(number);
                }
                tracks.Add(current);
            }
            else if (line.StartsWith("a=control:", StringComparison.OrdinalIgnoreCase))
            {
                if (current is null)
                    aggregate = line[10..].Trim();
                else
                    current.Control = line[10..].Trim();
            }
            else if (current is not null && line.StartsWith("a=rtpmap:", StringComparison.OrdinalIgnoreCase))
            {
                var parts = line[9..].Split(' ', 2, StringSplitOptions.TrimEntries);
                if (parts.Length == 2 && int.TryParse(parts[0], out var number))
                    current.Codecs[number] = parts[1].Split('/', 2)[0].ToUpperInvariant();
            }
        }
        foreach (var track in tracks)
        {
            foreach (var number in track.Payloads)
            {
                var codec = track.Codecs.GetValueOrDefault(number);
                if ((number == 33 && codec is null) || codec is "MP2T" or "MPEG-TS" or "MPEG2-TS")
                    return (number, track.Control, aggregate);
            }
        }
        throw new IOException("RTSP 节目没有 MPEG-TS（MP2T）轨道。");
    }

    private sealed class SdpTrack
    {
        public readonly List<int> Payloads = [];
        public readonly Dictionary<int, string> Codecs = [];
        public string Control = "";
    }

    private sealed record Response(int Code, Dictionary<string, string> Headers, string Body)
    {
        public string? Header(string name) => Headers.GetValueOrDefault(name);

        public void RequireSuccess(string method)
        {
            if (Code is < 200 or >= 300)
                throw new IOException($"RTSP {method} 返回 {Code}。");
        }
    }

    private sealed class Wire(Stream stream, string userAgent, string credentials)
    {
        private readonly byte[] buffer = new byte[16 * 1024];
        private readonly byte[] packet = new byte[ushort.MaxValue];
        private int start;
        private int end;
        private int cseq;
        private string? challenge;
        private int nonceCount;

        public async Task<Response> RequestAsync(string method, Uri address, string headers, CancellationToken token)
        {
            await SendAsync(method, address, headers, token);
            var response = await ReadResponseAsync(token);
            if (response.Code == 401 && credentials.Length > 0 && response.Header("WWW-Authenticate") is { } auth)
            {
                challenge = auth;
                nonceCount = 0;
                await SendAsync(method, address, headers, token);
                response = await ReadResponseAsync(token);
            }
            return response;
        }

        public async ValueTask SendAsync(string method, Uri address, string headers, CancellationToken token)
        {
            var target = address.GetComponents(UriComponents.SchemeAndServer | UriComponents.PathAndQuery, UriFormat.UriEscaped);
            var agent = string.IsNullOrEmpty(userAgent) ? "MiniTV/1.0 (Windows)" : userAgent;
            var authorization = challenge is not null ? Authorization(challenge, credentials, method, target, ++nonceCount) : "";
            var request = $"{method} {target} RTSP/1.0\r\nCSeq: {++cseq}\r\nUser-Agent: {agent}\r\n{headers}{authorization}\r\n";
            await stream.WriteAsync(Encoding.UTF8.GetBytes(request), token);
        }

        public async Task KeepAliveAsync(Uri uri, string headers, CancellationToken token)
        {
            using var timer = new PeriodicTimer(TimeSpan.FromSeconds(15));
            while (await timer.WaitForNextTickAsync(token))
                await SendAsync("OPTIONS", uri, headers, token);
        }

        public async Task ReadPacketsAsync(int channel, int payloadType, LiveInput.WritePacket write, CancellationToken token)
        {
            while (!token.IsCancellationRequested)
            {
                var first = await ReadByteAsync(token);
                if (first != '$')
                {
                    await ReadResponseAsync(first, token);
                    continue;
                }

                var frame = await ReadFrameAsync(token);
                var data = frame.Channel == channel ? LiveInput.RtpPayload(frame.Packet, payloadType) : Memory<byte>.Empty;
                if (!data.IsEmpty)
                    await write(data, token);
            }
        }

        private async Task<(int Channel, Memory<byte> Packet)> ReadFrameAsync(CancellationToken token)
        {
            var channel = await ReadByteAsync(token);
            var high = await ReadByteAsync(token);
            var low = await ReadByteAsync(token);
            var frame = packet.AsMemory(0, (high << 8) | low);
            await ReadExactlyAsync(frame, token);
            return (channel, frame);
        }

        private async Task<Response> ReadResponseAsync(CancellationToken token)
        {
            var first = await ReadByteAsync(token);
            while (first == '$')
            {
                await ReadFrameAsync(token);
                first = await ReadByteAsync(token);
            }
            return await ReadResponseAsync(first, token);
        }

        private async Task<Response> ReadResponseAsync(byte first, CancellationToken token)
        {
            if (first == '\r')
                first = await ReadByteAsync(token);
            if (first == '\n')
                first = await ReadByteAsync(token);
            var status = await ReadLineAsync(first, token);
            var parts = status.Split(' ', 3, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 2 || !parts[0].StartsWith("RTSP/", StringComparison.OrdinalIgnoreCase) || !int.TryParse(parts[1], out var code))
                throw new IOException("RTSP 响应格式无效。");

            var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            for (var i = 0; i < 64; i++)
            {
                var line = await ReadLineAsync(await ReadByteAsync(token), token);
                if (line.Length == 0)
                {
                    if (!headers.TryGetValue("Content-Length", out var size))
                        return new Response(code, headers, "");
                    if (!int.TryParse(size, out var length) || length is < 0 or > 65_536)
                        throw new IOException("RTSP 响应正文长度无效。");
                    var body = new byte[length];
                    await ReadExactlyAsync(body, token);
                    return new Response(code, headers, Encoding.UTF8.GetString(body));
                }

                var colon = line.IndexOf(':');
                if (colon > 0 && !line.Any(character => character != '\t' && char.IsControl(character)))
                    headers.TryAdd(line[..colon], line[(colon + 1)..].Trim());
            }
            throw new IOException("RTSP 响应头过长。");
        }

        private async ValueTask<string> ReadLineAsync(byte first, CancellationToken token)
        {
            var text = new StringBuilder();
            var next = first;
            while (next != '\n' && text.Length < 8192)
            {
                text.Append((char)next);
                next = await ReadByteAsync(token);
            }
            if (next != '\n')
                throw new IOException("RTSP 响应行过长。");
            return text.ToString().TrimEnd('\r');
        }

        private async ValueTask<byte> ReadByteAsync(CancellationToken token)
        {
            if (start == end)
                await FillAsync(token);
            return buffer[start++];
        }

        private async ValueTask ReadExactlyAsync(Memory<byte> output, CancellationToken token)
        {
            while (!output.IsEmpty)
            {
                if (start == end)
                    await FillAsync(token);
                var length = Math.Min(end - start, output.Length);
                buffer.AsMemory(start, length).CopyTo(output);
                start += length;
                output = output[length..];
            }
        }

        private async ValueTask FillAsync(CancellationToken token)
        {
            start = 0;
            end = await stream.ReadAsync(buffer, token);
            if (end == 0)
                throw new EndOfStreamException("RTSP 服务器断开了连接。");
        }
    }

    private static string Authorization(string challenge, string credentials, string method, string uri, int count)
    {
        var pair = credentials.Split(':', 2);
        var user = Uri.UnescapeDataString(pair[0]);
        var password = pair.Length > 1 ? Uri.UnescapeDataString(pair[1]) : "";
        if (challenge.StartsWith("Basic ", StringComparison.OrdinalIgnoreCase))
            return $"Authorization: Basic {Convert.ToBase64String(Encoding.UTF8.GetBytes($"{user}:{password}"))}\r\n";
        if (!challenge.StartsWith("Digest ", StringComparison.OrdinalIgnoreCase) || user.Any(char.IsControl))
            return "";

        var values = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (Match match in DigestFields().Matches(challenge[7..]))
            values.TryAdd(match.Groups[1].Value, match.Groups[2].Success ? match.Groups[2].Value : match.Groups[3].Value);
        if (!values.TryGetValue("nonce", out var nonce) || !values.TryGetValue("realm", out var realm))
            return "";

        var algorithm = values.GetValueOrDefault("algorithm", "MD5").ToUpperInvariant();
        if (algorithm is not ("MD5" or "MD5-SESS" or "SHA-256" or "SHA-256-SESS"))
            return "";

        var qop = values.GetValueOrDefault("qop");
        if (qop is not null && !qop.Split(',', StringSplitOptions.TrimEntries).Contains("auth", StringComparer.OrdinalIgnoreCase))
            return "";

        string Hash(string text)
        {
            var data = Encoding.UTF8.GetBytes(text);
            return Convert.ToHexStringLower(algorithm.StartsWith("MD5", StringComparison.Ordinal) ? MD5.HashData(data) : SHA256.HashData(data));
        }

        static string Quote(string text) => text.Replace("\\", "\\\\").Replace("\"", "\\\"");
        var cnonce = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(12));
        var nc = count.ToString("x8", CultureInfo.InvariantCulture);
        var a1 = Hash($"{user}:{realm}:{password}");
        if (algorithm.EndsWith("-SESS", StringComparison.Ordinal))
            a1 = Hash($"{a1}:{nonce}:{cnonce}");
        var a2 = Hash($"{method}:{uri}");
        var digest = Hash(qop is null ? $"{a1}:{nonce}:{a2}" : $"{a1}:{nonce}:{nc}:{cnonce}:auth:{a2}");
        var fields = $"username=\"{Quote(user)}\", realm=\"{Quote(realm)}\", nonce=\"{Quote(nonce)}\", uri=\"{Quote(uri)}\", algorithm={algorithm}, response=\"{digest}\"";
        if (qop is not null)
            fields += $", qop=auth, nc={nc}, cnonce=\"{cnonce}\"";
        else if (algorithm.EndsWith("-SESS", StringComparison.Ordinal))
            fields += $", cnonce=\"{cnonce}\"";
        if (values.TryGetValue("opaque", out var opaque))
            fields += $", opaque=\"{Quote(opaque)}\"";
        return $"Authorization: Digest {fields}\r\n";
    }

    [GeneratedRegex(@"\binterleaved=([0-9]+)", RegexOptions.IgnoreCase)]
    private static partial Regex Interleaved();

    [GeneratedRegex("""([\w-]+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""")]
    private static partial Regex DigestFields();
}
