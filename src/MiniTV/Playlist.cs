using System.IO;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.RegularExpressions;

namespace MiniTV;

internal static partial class Playlist
{
    private const int MaxBytes = 24 * 1024 * 1024;
    private static readonly UTF8Encoding Utf8 = new(false, true);

    public static async Task<PlaylistSource> LoadAsync(string address, PlaybackOptions options, CancellationToken token)
    {
        var origin = new Uri(address);
        byte[] bytes;
        string? charset = null;
        if (origin.IsFile)
        {
            await using var file = File.OpenRead(origin.LocalPath);
            bytes = await SourceHttp.ReadAsync(file, MaxBytes, token);
        }
        else
        {
            using var response = await SourceHttp.GetAsync(origin, options, token);
            await using var body = await response.Content.ReadAsStreamAsync(token);
            bytes = await SourceHttp.ReadAsync(body, MaxBytes, token);
            origin = response.RequestMessage?.RequestUri ?? origin;
            charset = response.Content.Headers.ContentType?.CharSet;
        }

        var name = Uri.UnescapeDataString(origin.Segments.LastOrDefault()?.Trim('/') ?? "");
        if (name.Length == 0)
            name = origin.Host;
        var channels = Parse(Decode(bytes, charset), origin, name, out var guideUrl);
        if (channels.Length == 0)
            throw new InvalidDataException("列表里没有可播放的频道。");

        return new PlaylistSource(address, name, channels, guideUrl);
    }

    internal static Channel[] Parse(string text, Uri origin, string sourceName, out string? guideUrl)
    {
        const string defaultGroup = "未分组";
        guideUrl = null;
        var channels = new List<Channel>();
        string? title = null;
        string? logo = null;
        string? guideId = null;
        string? pendingGroup = null;
        var group = defaultGroup;
        var hasMetadata = false;

        using var lines = new StringReader(text.TrimStart('\uFEFF'));
        while (lines.ReadLine() is { } raw)
        {
            var line = raw.Trim();
            if (line.Length == 0)
                continue;

            if (line.StartsWith('#'))
            {
                if (line.StartsWith("#EXT-X-", StringComparison.OrdinalIgnoreCase))
                    return [new Channel(1, Path.GetFileNameWithoutExtension(sourceName), origin.AbsoluteUri,
                        defaultGroup, null, null)];

                if (line.StartsWith("#EXTM3U", StringComparison.OrdinalIgnoreCase))
                {
                    var attributes = ReadAttributes(line);
                    guideUrl = ResolveWeb(origin, attributes.GetValueOrDefault("x-tvg-url"))
                        ?? ResolveWeb(origin, attributes.GetValueOrDefault("url-tvg"));
                }
                else if (line.StartsWith("#EXTINF:", StringComparison.OrdinalIgnoreCase))
                {
                    var comma = UnquotedComma(line);
                    var attributes = ReadAttributes(comma < 0 ? line : line[..comma]);
                    title = comma < 0 ? null : NonEmpty(line[(comma + 1)..].Trim());
                    title ??= attributes.GetValueOrDefault("tvg-name");
                    logo = ResolveWeb(origin, attributes.GetValueOrDefault("tvg-logo"));
                    guideId = attributes.GetValueOrDefault("tvg-id");
                    pendingGroup = attributes.GetValueOrDefault("group-title");
                    hasMetadata = true;
                }
                else if (line.StartsWith("#EXTGRP:", StringComparison.OrdinalIgnoreCase))
                {
                    pendingGroup = NonEmpty(line[8..].Trim());
                    hasMetadata = true;
                }
                continue;
            }

            var separator = line.IndexOf(',');
            var scheme = line.IndexOf("://", StringComparison.Ordinal);
            var hasTitle = separator >= 0 && (scheme < 0 || separator < scheme);
            var address = hasTitle ? line[(separator + 1)..].Trim() : line;
            if (hasTitle && address.Equals("#genre#", StringComparison.OrdinalIgnoreCase))
            {
                group = NonEmpty(line[..separator].Trim()) ?? defaultGroup;
                continue;
            }

            var displayName = title ?? (hasTitle ? NonEmpty(line[..separator].Trim()) : null);
            var lineNumber = 1;
            foreach (var alternate in AlternateLines().Split(address))
            {
                var location = ResolveMedia(origin, alternate.Trim(), hasMetadata || hasTitle);
                if (location is null)
                    continue;

                var name = displayName ?? FallbackName(location);
                if (lineNumber > 1)
                    name += $"·线路{lineNumber}";
                channels.Add(new Channel(channels.Count + 1, name, location,
                    pendingGroup ?? group, logo, guideId));
                lineNumber++;
            }

            (title, logo, guideId, pendingGroup, hasMetadata) = (null, null, null, null, false);
        }
        return [.. channels];
    }

    internal static string Decode(byte[] bytes, string? charset)
    {
        if (bytes.AsSpan().StartsWith(Encoding.UTF8.Preamble) ||
            bytes.AsSpan().StartsWith(new byte[] { 0xff, 0xfe }) ||
            bytes.AsSpan().StartsWith(new byte[] { 0xfe, 0xff }))
        {
            using var reader = new StreamReader(new MemoryStream(bytes), detectEncodingFromByteOrderMarks: true);
            return reader.ReadToEnd();
        }

        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        if (!string.IsNullOrWhiteSpace(charset))
        {
            try { return Encoding.GetEncoding(charset.Trim('"', '\'')).GetString(bytes); }
            catch (ArgumentException) { }
        }

        try { return Utf8.GetString(bytes); }
        catch (DecoderFallbackException) { return Encoding.GetEncoding(54936).GetString(bytes); }
    }

    internal static string? ResolveWeb(Uri? origin, string? value)
    {
        if (string.IsNullOrWhiteSpace(value))
            return null;

        if (!Uri.TryCreate(value, UriKind.Absolute, out var uri) &&
            (origin is null || !Uri.TryCreate(origin, value, out uri)))
            return null;

        return uri.Scheme is "http" or "https" && uri.Host.Length > 0 ? uri.AbsoluteUri : null;
    }

    private static string? ResolveMedia(Uri origin, string value, bool allowRelative)
    {
        if (value.Length is 0 or > 4096 || value.Any(char.IsControl))
            return null;

        if (value.StartsWith("udp://", StringComparison.OrdinalIgnoreCase) ||
            value.StartsWith("rtp://", StringComparison.OrdinalIgnoreCase))
            return NormalizeDatagram(value);

        if (!Uri.TryCreate(value, UriKind.Absolute, out var uri) &&
            (!allowRelative || !Uri.TryCreate(origin, value, out uri)))
            return null;

        if (uri.IsFile)
            return origin.IsFile ? uri.AbsoluteUri : null;

        return uri.Host.Length > 0 && uri.Scheme is "http" or "https" or "rtsp" or "rtsps"
            ? uri.AbsoluteUri : null;
    }

    // The part after @ is the receiving address, while the part before it denotes an optional sender.
    internal static string? NormalizeDatagram(string value)
    {
        var input = DatagramAddress().Match(value);
        if (!input.Success || !ushort.TryParse(input.Groups["port"].Value, out var port) || port == 0)
            return null;

        var host = input.Groups["host"].Value;
        var source = input.Groups["source"].Value;
        if (host.Length > 0 && !IPAddress.TryParse(host, out _))
            return null;

        return $"{input.Groups["scheme"].Value.ToLowerInvariant()}://{source}@{host}:{port}";
    }

    private static int UnquotedComma(string line)
    {
        char quote = '\0';
        for (var i = 0; i < line.Length; i++)
        {
            var character = line[i];
            if (quote != '\0')
            {
                if (character == quote)
                    quote = '\0';
            }
            else if (character is '"' or '\'')
                quote = character;
            else if (character == ',')
                return i;
        }
        return -1;
    }

    private static Dictionary<string, string> ReadAttributes(string line)
    {
        var attributes = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (Match match in Attribute().Matches(line))
        {
            var value = match.Groups["value"].Value.Trim();
            if (value.Length > 0)
                attributes.TryAdd(match.Groups["key"].Value, value);
        }
        return attributes;
    }

    private static string FallbackName(string location)
    {
        if (Uri.TryCreate(location, UriKind.Absolute, out var uri))
        {
            var tail = Uri.UnescapeDataString(uri.Segments.LastOrDefault()?.Trim('/') ?? "");
            if (tail.Length > 0)
                return tail;
        }
        return "频道";
    }

    private static string? NonEmpty(string value) => value.Length == 0 ? null : value;

    [GeneratedRegex("""(?<key>[\w-]+)\s*=\s*(?:"(?<value>[^"]*)"|'(?<value>[^']*)'|(?<value>\S+))""")]
    private static partial Regex Attribute();

    [GeneratedRegex(@"#\s*(?=[a-z][\w+.-]*://)", RegexOptions.IgnoreCase)]
    private static partial Regex AlternateLines();

    [GeneratedRegex(@"^(?<scheme>udp|rtp)://(?:(?<source>[a-z0-9.\-]+|\[[0-9a-f:%]+\])?@)?(?<host>[0-9.]*|\[[0-9a-f:%]+\]):(?<port>[0-9]+)$",
        RegexOptions.IgnoreCase)]
    private static partial Regex DatagramAddress();
}

internal static class SourceHttp
{
    private static readonly HttpClient Client = new(new HttpClientHandler
    {
        AutomaticDecompression = DecompressionMethods.All
    }) { Timeout = Timeout.InfiniteTimeSpan };

    public static async Task<HttpResponseMessage> GetAsync(Uri address, PlaybackOptions options, CancellationToken token)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, address);
        request.Headers.TryAddWithoutValidation("User-Agent", options.UserAgent.Length == 0 ? "MiniTV/1.0 (Windows)" : options.UserAgent);
        if (options.Referer.Length > 0)
            request.Headers.TryAddWithoutValidation("Referer", options.Referer);

        var response = await Client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token);
        if (response.IsSuccessStatusCode)
            return response;

        using (response)
            throw new HttpRequestException($"服务器返回 HTTP {(int)response.StatusCode}。", null, response.StatusCode);
    }

    public static async Task<byte[]> ReadAsync(Stream stream, int limit, CancellationToken token)
    {
        using var result = new MemoryStream();
        var buffer = new byte[64 * 1024];
        int count;
        while ((count = await stream.ReadAsync(buffer, token)) > 0)
        {
            if (result.Length + count > limit)
                throw new InvalidDataException("文件过大。");
            result.Write(buffer, 0, count);
        }
        return result.ToArray();
    }
}
