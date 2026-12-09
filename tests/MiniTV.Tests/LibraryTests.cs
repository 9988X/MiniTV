namespace MiniTV.Tests;

public class LibraryTests
{
    [Fact]
    public void RefreshKeepsFavoritesAndRecentPlaybackAcrossRestarts()
    {
        var directory = Directory.CreateTempSubdirectory("MiniTV.Tests-");
        var path = Path.Combine(directory.FullName, "library.json");
        try
        {
            var store = new LibraryStore(path);
            var channel = new Channel(1, "综合", "http://iptv.test/stream.ts", "央视", null, null);
            var source = new PlaylistSource("http://iptv.test/list.m3u", "节目", [channel], null);
            var state = store.Load().Import(source).Watch(channel) with { Favorites = [channel.Address] };
            store.Save(state);

            var revised = channel with { Name = "综合高清" };
            store.Save(store.Load().Import(source with { Channels = [revised] }, activate: false));
            var loaded = store.Load();

            Assert.Equal(revised, Assert.Single(loaded.ActiveSource!.Channels));
            Assert.Equal(channel.Address, Assert.Single(loaded.Favorites));
            Assert.Equal(channel.Address, Assert.Single(loaded.History));
        }
        finally
        {
            File.Delete(path);
            directory.Delete();
        }
    }
}
