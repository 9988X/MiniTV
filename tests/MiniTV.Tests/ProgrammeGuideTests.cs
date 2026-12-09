using System.Text;

namespace MiniTV.Tests;

public class ProgrammeGuideTests
{
    [Fact]
    public void MatchesChannelIdAndAlternateNamesAcrossTimeZones()
    {
        using var input = new MemoryStream(Encoding.UTF8.GetBytes("""
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE tv SYSTEM "xmltv.dtd">
            <tv>
              <channel id="1"><display-name>CCTV-1</display-name></channel>
              <programme channel="1" start="20261209170000 +0800" stop="20261209180000 +0800"><title>新闻</title></programme>
              <programme channel="1" start="20261209100000 Z" stop="20261209110000Z"><title>纪录片</title></programme>
            </tv>
            """));
        var guide = ProgrammeGuide.Parse(input);
        var at = new DateTimeOffset(2026, 12, 9, 9, 30, 0, TimeSpan.Zero);
        var byId = new Channel(1, "频道一", "http://iptv.test/1.ts", "央视", null, "001");
        var byName = byId with { Name = "央视1综合高清", GuideId = null };

        var schedule = guide.At(byId, at, preferName: false);
        Assert.Equal("新闻", schedule.Current?.Title);
        Assert.Equal("纪录片", schedule.Next?.Title);
        Assert.Equal(schedule, guide.At(byName, at, preferName: true));
        Assert.Equal("纪录片", guide.At(byName, at.AddMinutes(30), preferName: true).Current?.Title);
    }

    [Theory]
    [InlineData("2026-12-09 12:30 +08:00", 4, 30)]
    [InlineData("20261209020000-0530", 7, 30)]
    public void PreservesExplicitOffsets(string input, int utcHour, int utcMinute)
    {
        Assert.Equal(new DateTime(2026, 12, 9, utcHour, utcMinute, 0, DateTimeKind.Utc),
            ProgrammeGuide.ParseTime(input)?.UtcDateTime);
    }
}
