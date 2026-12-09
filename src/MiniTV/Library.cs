using System.Globalization;
using System.IO;
using System.Text.Json;

namespace MiniTV;

internal sealed record Channel(int Number, string Name, string Address, string Group, string? Logo, string? GuideId)
{
    public string DisplayNumber => Number.ToString("D3", CultureInfo.InvariantCulture);

    public string LogoText
    {
        get
        {
            var name = new StringInfo(Name);
            return name.SubstringByTextElements(0, Math.Min(3, name.LengthInTextElements));
        }
    }
}

internal sealed record PlaylistSource(string Address, string Name, Channel[] Channels, string? GuideUrl);

internal sealed record PlaybackOptions(string UserAgent = "", string Referer = "");

internal sealed record Library
{
    public PlaylistSource[] Sources { get; init; } = [];
    public string? ActiveAddress { get; init; }
    public string[] Favorites { get; init; } = [];
    public string[] History { get; init; } = [];
    public string GuideUrl { get; init; } = "";
    public bool PreferGuideName { get; init; }
    public PlaybackOptions Playback { get; init; } = new();

    public PlaylistSource? ActiveSource => Sources.FirstOrDefault(source => source.Address == ActiveAddress);

    public Library Import(PlaylistSource source, bool activate = true) => this with
    {
        Sources = Sources.Any(item => item.Address == source.Address)
            ? Sources.Select(item => item.Address == source.Address ? source : item).ToArray()
            : [.. Sources, source],
        ActiveAddress = activate ? source.Address : ActiveAddress
    };

    public Library Remove(PlaylistSource source)
    {
        var remaining = Sources.Where(item => item.Address != source.Address).ToArray();
        return this with
        {
            Sources = remaining,
            ActiveAddress = ActiveAddress == source.Address ? remaining.FirstOrDefault()?.Address : ActiveAddress
        };
    }

    public Library Watch(Channel channel) => this with
    {
        History = [channel.Address, .. History.Where(address => address != channel.Address).Take(59)]
    };
}

internal sealed class LibraryStore(string path)
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        IgnoreReadOnlyProperties = true
    };

    public Library Load()
    {
        if (!File.Exists(path))
            return new Library();

        using var file = File.OpenRead(path);
        return JsonSerializer.Deserialize<Library>(file, JsonOptions) ?? new Library();
    }

    public void Save(Library library)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        var temporary = $"{path}.{Guid.NewGuid():N}.tmp";
        try
        {
            using (var file = File.Create(temporary))
                JsonSerializer.Serialize(file, library, JsonOptions);

            File.Move(temporary, path, overwrite: true);
        }
        finally
        {
            File.Delete(temporary);
        }
    }
}
