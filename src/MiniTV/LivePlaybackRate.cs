namespace MiniTV;

internal static class LivePlaybackRate
{
    internal const double Refill = 0.94;
    internal const double Normal = 1;

    internal static double Next(double current, TimeSpan? buffered)
    {
        if (buffered is null || buffered.Value.TotalMilliseconds >= 1000)
            return Normal;
        if (buffered.Value.TotalMilliseconds < 667)
            return Refill;
        return current;
    }
}
