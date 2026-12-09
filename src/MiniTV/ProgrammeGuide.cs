using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Text;
using System.Text.RegularExpressions;
using System.Xml;
using System.Xml.Linq;

namespace MiniTV;

internal sealed record Programme(DateTimeOffset Start, DateTimeOffset? Stop, string Title)
{
    public string DisplayStart => Start.ToLocalTime().ToString("HH:mm");
    public string DisplayRange => Stop is { } stop ? $"{DisplayStart}–{stop.ToLocalTime():HH:mm}" : DisplayStart;
}

internal sealed partial class ProgrammeGuide
{
    private static readonly string[] DateFormats = ["yyyyMMddHHmmss", "yyyyMMddHHmm", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"];
    private static readonly string[] QualitySuffixes = ["超高清", "高清", "标清", "uhd", "hd", "sd", "4k"];
    private static readonly string[] CctvLabels = ["综合", "财经", "综艺", "中文国际", "体育", "电影", "国防军事", "电视剧",
        "纪录", "科教", "戏曲", "社会与法", "新闻", "少儿", "音乐", "奥林匹克", "农业农村"];

    private readonly Dictionary<string, Programme[]> byId;
    private readonly Dictionary<string, Programme[]> byName = new(StringComparer.Ordinal);

    private ProgrammeGuide(Dictionary<string, List<Programme>> programmes, List<(string Id, string Name)> names)
    {
        byId = programmes.ToDictionary(pair => pair.Key, pair => pair.Value.OrderBy(p => p.Start).ToArray());
        var aliases = new List<(string Key, Programme[] Schedule)>();
        foreach (var (id, name) in names)
        {
            var key = NormalizeName(name);
            if (key.Length == 0 || !byId.TryGetValue(id, out var schedule))
                continue;

            byName.TryAdd(key, schedule);
            aliases.Add((CanonicalName(key), schedule));
        }
        foreach (var (key, schedule) in aliases)
            byName.TryAdd(key, schedule);
    }

    public int ChannelCount => byId.Count;

    public static async Task<ProgrammeGuide> LoadAsync(string address, PlaybackOptions options, CancellationToken token)
    {
        using var response = await SourceHttp.GetAsync(new Uri(address), options, token);
        await using var body = await response.Content.ReadAsStreamAsync(token);
        var bytes = await SourceHttp.ReadAsync(body, 48 * 1024 * 1024, token);
        using var input = new MemoryStream(bytes);
        if (bytes.Length >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b)
        {
            using var gzip = new GZipStream(input, CompressionMode.Decompress);
            return Parse(gzip, token);
        }

        return Parse(input, token);
    }

    internal static ProgrammeGuide Parse(Stream input, CancellationToken token = default)
    {
        using var reader = XmlReader.Create(input, new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Ignore,
            XmlResolver = null,
            MaxCharactersInDocument = 120L * 1024 * 1024
        });
        if (reader.MoveToContent() != XmlNodeType.Element || reader.LocalName != "tv")
            throw new InvalidDataException("文件不是 XMLTV 节目单。");

        var names = new List<(string Id, string Name)>();
        var programmes = new Dictionary<string, List<Programme>>(StringComparer.Ordinal);
        while (reader.Read())
        {
            token.ThrowIfCancellationRequested();
            if (reader.NodeType != XmlNodeType.Element || reader.Depth != 1)
                continue;

            if (reader.LocalName == "channel" && reader.GetAttribute("id") is { Length: > 0 } id)
            {
                using var content = reader.ReadSubtree();
                foreach (var name in XElement.Load(content).Elements().Where(node => node.Name.LocalName == "display-name"))
                    names.Add((id, name.Value));
            }
            else if (reader.LocalName == "programme" && reader.GetAttribute("channel") is { Length: > 0 } channel &&
                     ParseTime(reader.GetAttribute("start")) is { } start)
            {
                var stop = ParseTime(reader.GetAttribute("stop"));
                using var content = reader.ReadSubtree();
                var title = XElement.Load(content).Elements().FirstOrDefault(node => node.Name.LocalName == "title")?.Value.Trim();
                if (string.IsNullOrEmpty(title) || stop <= start)
                    continue;

                if (!programmes.TryGetValue(channel, out var schedule))
                    programmes[channel] = schedule = [];
                schedule.Add(new Programme(start, stop, title));
            }
        }
        return new ProgrammeGuide(programmes, names);
    }

    public (Programme? Current, Programme? Next, Programme? Later) At(Channel channel, DateTimeOffset time, bool preferName)
    {
        var schedule = preferName ? FindByName(channel.Name) ?? FindById(channel.GuideId)
            : FindById(channel.GuideId) ?? FindByName(channel.Name);
        if (schedule is null)
            return default;

        var low = 0;
        var high = schedule.Length;
        while (low < high)
        {
            var middle = low + (high - low) / 2;
            if (schedule[middle].Start <= time)
                low = middle + 1;
            else
                high = middle;
        }

        var current = low == 0 ? null : schedule[low - 1];
        if (current?.Stop <= time)
            current = null;

        return (current, low < schedule.Length ? schedule[low] : null, low + 1 < schedule.Length ? schedule[low + 1] : null);
    }

    internal static DateTimeOffset? ParseTime(string? input)
    {
        if (string.IsNullOrWhiteSpace(input))
            return null;

        var time = input.Trim();
        var offset = TimeZoneSuffix().Match(time);
        if (!offset.Success)
            return DateTimeOffset.TryParseExact(time, DateFormats, CultureInfo.InvariantCulture, DateTimeStyles.AssumeLocal, out var local)
                ? local : null;

        var zone = offset.Value;
        if (zone.Equals("Z", StringComparison.OrdinalIgnoreCase))
            zone = "+00:00";
        else if (zone.Length == 5)
            zone = zone.Insert(3, ":");

        if (!DateTime.TryParseExact(time[..offset.Index].TrimEnd(), DateFormats, CultureInfo.InvariantCulture, DateTimeStyles.None,
                out var clock) || !TimeSpan.TryParseExact(zone[1..], @"hh\:mm", CultureInfo.InvariantCulture, out var duration) ||
            duration > TimeSpan.FromHours(14))
            return null;

        return new DateTimeOffset(clock, zone[0] == '-' ? -duration : duration);
    }

    private Programme[]? FindById(string? id)
    {
        if (string.IsNullOrWhiteSpace(id))
            return null;

        return byId.GetValueOrDefault(id) ?? byId.GetValueOrDefault(id.TrimStart('0'));
    }

    private Programme[]? FindByName(string name)
    {
        var key = NormalizeName(name);
        return byName.GetValueOrDefault(key) ?? byName.GetValueOrDefault(CanonicalName(key));
    }

    private static string NormalizeName(string name) => string.Concat(name.Normalize(NormalizationForm.FormKC)
        .Where(character => char.IsLetterOrDigit(character) || character == '+')).ToLowerInvariant();

    private static string CanonicalName(string name)
    {
        if (name.StartsWith("中央电视台"))
            name = "cctv" + name[5..];
        else if (name.StartsWith("央视"))
            name = "cctv" + name[2..];

        if (name.EndsWith("频道"))
            name = name[..^2];
        foreach (var suffix in QualitySuffixes)
        {
            if (name != "cctv4k" && name.Length > suffix.Length && name.EndsWith(suffix, StringComparison.Ordinal))
            {
                name = name[..^suffix.Length];
                break;
            }
        }

        var match = CctvNumber().Match(name);
        if (match.Success && int.TryParse(match.Groups[1].Value, out var number) && number <= CctvLabels.Length)
        {
            var plus = match.Groups[2].Success;
            var label = match.Groups[3].Value;
            if (label.Length == 0 || (plus && number == 5 && label is "体育赛事" or "赛事") ||
                (!plus && label == CctvLabels[number - 1]))
                return $"cctv{number}{(plus ? "+" : "")}";
        }
        return name == "cctv体育赛事" ? "cctv5+" : name;
    }

    [GeneratedRegex(@"(?:[+-][0-9]{2}:?[0-9]{2}|[Zz])$")]
    private static partial Regex TimeZoneSuffix();

    [GeneratedRegex(@"^cctv0*([1-9][0-9]*)(\+|plus)?(.*)$")]
    private static partial Regex CctvNumber();
}
