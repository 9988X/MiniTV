namespace MiniTV.Tests;

public class LivePlaybackRateTests
{
    [Theory]
    [InlineData(1.00, 666, 0.94)]
    [InlineData(1.00, 667, 1.00)]
    [InlineData(0.94, 667, 0.94)]
    [InlineData(0.94, 999, 0.94)]
    [InlineData(0.94, 1000, 1.00)]
    [InlineData(0.94, null, 1.00)]
    public void UsesSeparateThresholdsForRefillingAndResuming(double current, int? milliseconds, double expected) =>
        Assert.Equal(expected, LivePlaybackRate.Next(current, milliseconds is { } ms ? TimeSpan.FromMilliseconds(ms) : null));
}
