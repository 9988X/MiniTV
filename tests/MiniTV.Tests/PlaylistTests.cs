using System.Text;

namespace MiniTV.Tests;

public class PlaylistTests
{
    [Fact]
    public void ParsesMetadataAndRelativeAddresses()
    {
        var channels = Playlist.Parse("""
            #EXTM3U x-tvg-url="guides/tv.xml.gz"
            #EXTINF:-1 tvg-id="007" group-title="新闻,直播" tvg-logo="logos/1.png",新闻直播
            stream/main.m3u8
            #EXTINF:-1,综合
            #EXTGRP:央视
            http://streams.test/live?options=a,b
            """, new Uri("https://iptv.test/list/channels.m3u"), "channels.m3u", out var guideUrl);

        Assert.Equal("https://iptv.test/list/guides/tv.xml.gz", guideUrl);
        Assert.Collection(channels,
            news => Assert.Equal(new Channel(1, "新闻直播", "https://iptv.test/list/stream/main.m3u8", "新闻,直播",
                "https://iptv.test/list/logos/1.png", "007"), news),
            general => Assert.Equal(new Channel(2, "综合", "http://streams.test/live?options=a,b", "央视", null, null), general));
    }

    [Fact]
    public void ParsesGroupedGbkPlaylistWithAlternateStreams()
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        var bytes = Encoding.GetEncoding("GBK").GetBytes("央视,#genre#\r\nCCTV1 综合,udp://239.1.1.1:8000#rtp://@239.1.1.2:8000");
        var channels = Playlist.Parse(Playlist.Decode(bytes, null), new Uri("file:///C:/live.txt"), "live.txt", out _);

        Assert.Collection(channels,
            primary => Assert.Equal(new Channel(1, "CCTV1 综合", "udp://@239.1.1.1:8000", "央视", null, null), primary),
            alternate => Assert.Equal(new Channel(2, "CCTV1 综合·线路2", "rtp://@239.1.1.2:8000", "央视", null, null), alternate));
    }

    [Fact]
    public void AdaptiveHlsIsOneChannel()
    {
        var address = new Uri("http://iptv.test/hd.m3u8");
        var channels = Playlist.Parse("""
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4,
            video-001.ts
            #EXTINF:3,
            video-002.ts
            #EXT-X-ENDLIST
            """, address, "hd.m3u8", out _);

        Assert.Equal(address.AbsoluteUri, Assert.Single(channels).Address);
    }

    [Fact]
    public void LocalListsResolveMediaNextToThePlaylist()
    {
        var channels = Playlist.Parse("#EXTINF:-1,样片\n录制.ts", new Uri("file:///C:/TV/列表.m3u"), "列表.m3u", out _);

        Assert.Equal(@"C:\TV\录制.ts", new Uri(Assert.Single(channels).Address).LocalPath);
    }

    [Theory]
    [InlineData("UDP://@:7000", "udp://@:7000")]
    [InlineData("rtp://192.0.2.1@239.1.1.1:8000", "rtp://192.0.2.1@239.1.1.1:8000")]
    [InlineData("udp://[ff15::1]:7000", "udp://@[ff15::1]:7000")]
    [InlineData("udp://@:65536", null)]
    public void NormalizesDatagramAddresses(string input, string? expected) =>
        Assert.Equal(expected, Playlist.NormalizeDatagram(input));
}
