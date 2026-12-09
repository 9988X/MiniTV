using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Windows.Threading;
using Windows.Foundation;
using Windows.Media.Core;
using Windows.Media.Playback;
using Windows.Media.Streaming.Adaptive;
using Windows.Storage;
using WinHttpClient = Windows.Web.Http.HttpClient;

namespace MiniTV;

internal sealed record Tune(Channel Channel, PlaybackOptions Options)
{
    public long RequestedAt { get; init; } = Stopwatch.GetTimestamp();
}

internal sealed record PlaybackDetails(string Resolution, string Codec, string FrameRate, string Bitrate, string Audio,
    string Duration, string Startup, string Buffer, double Rate);

internal sealed record PlaybackUpdate(Tune Tune, string Transport, string? Status = null, bool CanRetry = false,
    PlaybackDetails? Details = null);

internal sealed class Playback
{
    private readonly Dispatcher dispatcher;
    private readonly VideoView view;
    private readonly Action<PlaybackUpdate> publish;
    private readonly DispatcherTimer timer;
    private Attempt? active;
    private Task closingInput = Task.CompletedTask;
    private bool closing;

    public Playback(Dispatcher dispatcher, VideoView view, Action<PlaybackUpdate> publish)
    {
        this.dispatcher = dispatcher;
        this.view = view;
        this.publish = publish;
        Player = new MediaPlayer { AutoPlay = false, RealTimePlayback = true, IsVideoFrameServerEnabled = true };
        try { view.Attach(); }
        catch
        {
            view.Detach();
            Player.Dispose();
            throw;
        }
        timer = new DispatcherTimer(DispatcherPriority.Background, dispatcher) { Interval = TimeSpan.FromMilliseconds(200) };
        timer.Tick += (_, _) => Sample();
    }

    public MediaPlayer Player { get; }

    public void Change(Tune? tune)
    {
        Clear();
        if (tune is not null && !closing)
            Start(tune, retry: false);
        else
            view.ClearFrame();
    }

    public async Task StopAsync()
    {
        closing = true;
        Clear();
        await closingInput;
    }

    public void Dispose() => Player.Dispose();

    private void Start(Tune tune, bool retry, bool preferSamples = true)
    {
        var attempt = new Attempt(tune, TransportLabel(tune.Channel.Address), retry,
            Scheme(tune.Channel.Address) is "rtsp" or "rtsps" or "udp" or "rtp");
        active = attempt;
        publish(new PlaybackUpdate(tune, attempt.Transport, retry ? "正在重新连接…" : "正在连接直播…"));
        timer.Start();
        _ = OpenAsync(attempt, closingInput, preferSamples);
    }

    private async Task OpenAsync(Attempt attempt, Task previousInput, bool preferSamples)
    {
        var token = attempt.Cancellation.Token;
        try
        {
            await previousInput;
            token.ThrowIfCancellationRequested();
            var location = attempt.Tune.Channel.Address;
            var options = attempt.Tune.Options;
            var scheme = Scheme(location);
            if (attempt.Fast)
            {
                LiveInput.Pump pump = scheme is "rtsp" or "rtsps"
                    ? (write, ct) => RtspInput.PumpAsync(new Uri(location), options, write, ct)
                    : (write, ct) => LiveInput.FromDatagramsAsync(location, write, ct);
                if (preferSamples)
                {
                    attempt.SampleInput = new LiveSampleInput(pump, token);
                    attempt.Source = await attempt.SampleInput.OpenAsync();
                }
                else
                {
                    attempt.Input = new LiveInput(pump, token);
                    attempt.Source = MediaSource.CreateFromUri(attempt.Input.Address);
                }
            }
            else
            {
                var address = new Uri(location);
                if (address.IsFile)
                {
                    var file = await StorageFile.GetFileFromPathAsync(address.LocalPath).AsTask(token);
                    token.ThrowIfCancellationRequested();
                    attempt.Source = MediaSource.CreateFromStorageFile(file);
                    attempt.Finite = true;
                }
                else if (IsHls(address))
                {
                    var client = new WinHttpClient();
                    attempt.HttpClient = client;
                    client.DefaultRequestHeaders.TryAppendWithoutValidation("User-Agent",
                        options.UserAgent.Length > 0 ? options.UserAgent : "MiniTV/1.0 (Windows)");
                    if (options.Referer.Length > 0)
                        client.DefaultRequestHeaders.TryAppendWithoutValidation("Referer", options.Referer);

                    var result = await AdaptiveMediaSource.CreateFromUriAsync(address, client).AsTask(token);
                    token.ThrowIfCancellationRequested();
                    if (result.Status != AdaptiveMediaSourceCreationStatus.Success)
                        throw new IOException($"Windows 无法打开 HLS 列表（{result.Status}）。");

                    attempt.Adaptive = result.MediaSource;
                    attempt.Finite = !attempt.Adaptive.IsLive;
                    attempt.Source = MediaSource.CreateFromAdaptiveMediaSource(attempt.Adaptive);
                }
                else if (IsTransportStream(address))
                {
                    attempt.Input = new LiveInput((write, ct) => LiveInput.FromHttpAsync(address, options, write, ct), token);
                    attempt.Source = MediaSource.CreateFromUri(attempt.Input.Address);
                }
                else
                {
                    attempt.Source = MediaSource.CreateFromUri(address);
                }
            }

            token.ThrowIfCancellationRequested();
            attempt.Item = new MediaPlaybackItem(attempt.Source);
            attempt.Failed = (_, args) => dispatcher.BeginInvoke(() =>
            {
                if (ReferenceEquals(active, attempt))
                    Fail(attempt, attempt.InputError?.Message ??
                        $"Windows 无法播放此频道（{args.Error}）。");
            });
            attempt.Ended = (_, _) => dispatcher.BeginInvoke(() =>
            {
                if (!ReferenceEquals(active, attempt))
                    return;

                var duration = Player.PlaybackSession.NaturalDuration;
                if (attempt.Finite || attempt.Input is null && attempt.SampleInput is null && duration > TimeSpan.Zero &&
                    Player.PlaybackSession.Position >= duration - TimeSpan.FromSeconds(1))
                {
                    Clear();
                    publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, "播放结束。", CanRetry: true));
                }
                else
                {
                    Fail(attempt, attempt.InputError?.Message ?? "直播连接已断开。");
                }
            });
            Player.MediaFailed += attempt.Failed;
            Player.MediaEnded += attempt.Ended;
            Player.Source = attempt.Item;
            attempt.VideoFrame = (_, _) => QueuePresentation(attempt);
            Player.VideoFrameAvailable += attempt.VideoFrame;
            ApplyRate(attempt, Player.PlaybackSession, attempt.Rate);
            Player.Play();
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception error) when (error is COMException or IOException or InvalidDataException or TimeoutException or
            HttpRequestException or SocketException or ArgumentException or System.Security.Authentication.AuthenticationException)
        {
            if (ReferenceEquals(active, attempt))
                Fail(attempt, error.Message);
        }
    }

    private void QueuePresentation(Attempt attempt)
    {
        if (Interlocked.Exchange(ref attempt.PresentationPending, 1) != 0)
            return;
        dispatcher.BeginInvoke(DispatcherPriority.Render, () =>
        {
            Interlocked.Exchange(ref attempt.PresentationPending, 0);
            if (!ReferenceEquals(active, attempt) || attempt.Item is null)
                return;

            var session = Player.PlaybackSession;
            try
            {
                if (!view.Present(Player, session.NaturalVideoWidth, session.NaturalVideoHeight))
                    return;

                var now = Stopwatch.GetTimestamp();
                attempt.LastProgress = now;
                if (attempt.FirstFrame == 0)
                {
                    attempt.FirstFrame = now;
                    publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, Details: Describe(attempt, session, now)));
                }
            }
            catch (Exception error) when (error is COMException or InvalidOperationException or ArgumentException)
            {
                // A frame callback can outlive a source transition. A sustained stall is handled by the playback timer.
            }
        });
    }

    private void Sample()
    {
        if (active is not { } attempt)
            return;

        var session = Player.PlaybackSession;
        var now = Stopwatch.GetTimestamp();
        var playing = attempt.Item is not null && session.PlaybackState == MediaPlaybackState.Playing;
        if (playing && attempt.Item is { } item)
        {
            var position = session.Position;
            var audioOnly = item.VideoTracks.Count == 0 && item.AudioTracks.Count > 0;
            if (position != attempt.PreviousPosition && (attempt.FirstFrame != 0 || audioOnly || view.IsMinimized))
                attempt.LastProgress = now;
            attempt.PreviousPosition = position;
            if (position > TimeSpan.Zero && audioOnly && attempt.FirstFrame == 0)
            {
                view.ClearFrame();
                attempt.FirstFrame = now;
            }
        }
        if (playing && !attempt.RateUnsupported)
        {
            var rate = attempt.Fast && attempt.FirstFrame != 0
                ? LivePlaybackRate.Next(attempt.Rate, BufferedDuration(attempt, session, out _)) : attempt.Rate;
            ApplyRate(attempt, session, rate);
        }

        if (attempt.FirstFrame != 0 && Stopwatch.GetElapsedTime(attempt.LastReport, now).TotalSeconds >= 1)
            publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, Details: Describe(attempt, session, now)));

        if (attempt.InputError is { } inputError && attempt.FirstFrame == 0)
            Fail(attempt, inputError.Message);
        else if (Stopwatch.GetElapsedTime(attempt.LastProgress, now) > TimeSpan.FromSeconds(18))
            Fail(attempt, attempt.InputError?.Message ?? "连接超时，未收到可播放的数据。");
    }

    private static void ApplyRate(Attempt attempt, MediaPlaybackSession session, double rate)
    {
        if (Math.Abs(session.PlaybackRate - rate) < 0.001)
        {
            attempt.Rate = rate;
            return;
        }
        try
        {
            session.PlaybackRate = rate;
            attempt.Rate = rate;
        }
        catch (Exception error) when (error is COMException or ArgumentException or InvalidOperationException)
        {
            // A session in Opening can reject a rate before its first play state. Retry once it is playing.
            if (session.PlaybackState == MediaPlaybackState.Playing)
            {
                attempt.RateUnsupported = true;
                attempt.Rate = session.PlaybackRate;
            }
        }
    }

    private static TimeSpan? BufferedDuration(Attempt attempt, MediaPlaybackSession session, out bool estimated)
    {
        var position = session.Position;
        var range = session.GetBufferedRanges().FirstOrDefault(range => range.Start <= position && range.End > position);
        estimated = range.End <= position;
        return estimated ? attempt.SampleInput?.BufferedDuration(position) ?? attempt.Input?.BufferedDuration(position)
            : range.End - position;
    }

    private static PlaybackDetails Describe(Attempt attempt, MediaPlaybackSession session, long now)
    {
        const string unavailable = "—";
        var videoTracks = attempt.Item!.VideoTracks;
        var audioTracks = attempt.Item.AudioTracks;
        var video = videoTracks.SelectedIndex >= 0 ? videoTracks[videoTracks.SelectedIndex].GetEncodingProperties() : null;
        var audio = audioTracks.SelectedIndex >= 0 ? audioTracks[audioTracks.SelectedIndex].GetEncodingProperties() : null;
        var resolution = session.NaturalVideoWidth > 0 ? $"{session.NaturalVideoWidth} × {session.NaturalVideoHeight}" : unavailable;
        var frameRate = video?.FrameRate.Denominator > 0 && video.FrameRate.Numerator > 0
            ? $"{video.FrameRate.Numerator / (double)video.FrameRate.Denominator:0.##} fps" : unavailable;
        var audioInfo = audio is not null ? $"{CodecName(audio.Subtype)} · {audio.ChannelCount} 声道 · {audio.SampleRate / 1000d:0.#} kHz" : unavailable;

        var bitrate = (double)(attempt.Adaptive?.CurrentDownloadBitrate ?? video?.Bitrate ?? 0);
        if ((attempt.SampleInput?.Bytes ?? attempt.Input?.Bytes) is { } bytes)
        {
            if (attempt.LastReport != 0)
                bitrate = (bytes - attempt.ReportBytes) * 8d / Stopwatch.GetElapsedTime(attempt.LastReport, now).TotalSeconds;
            attempt.ReportBytes = bytes;
        }
        attempt.LastReport = now;
        var duration = Stopwatch.GetElapsedTime(attempt.FirstFrame, now);
        var startup = Stopwatch.GetElapsedTime(attempt.Tune.RequestedAt, attempt.FirstFrame);
        var buffer = BufferedDuration(attempt, session, out var estimated);
        var buffered = buffer is { } time ? $"{(estimated ? "约 " : "")}{time.TotalSeconds:0.0} 秒"
            : $"填充 {session.BufferingProgress:P0}";
        return new PlaybackDetails(resolution, CodecName(video?.Subtype), frameRate,
            bitrate > 0 ? $"{bitrate / 1_000_000:0.00} Mbps" : unavailable, audioInfo,
            duration.ToString(duration.TotalHours >= 1 ? @"h\:mm\:ss" : @"mm\:ss"), $"{startup.TotalMilliseconds:0} ms", buffered, session.PlaybackRate);
    }

    private void Fail(Attempt attempt, string message)
    {
        var retry = !attempt.Retry && !attempt.Finite && Scheme(attempt.Tune.Channel.Address) != "file";
        Clear();
        if (retry)
            Start(attempt.Tune, retry: true, preferSamples: false);
        else
            publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, message, CanRetry: true));
    }

    private void Clear()
    {
        timer.Stop();
        if (active is not { } attempt)
            return;

        active = null;
        attempt.Cancellation.Cancel();
        if (attempt.Failed is not null)
            Player.MediaFailed -= attempt.Failed;
        if (attempt.Ended is not null)
            Player.MediaEnded -= attempt.Ended;
        if (attempt.VideoFrame is not null)
            Player.VideoFrameAvailable -= attempt.VideoFrame;
        if (attempt.Item is not null)
            Player.Source = null;
        attempt.Source?.Dispose();
        attempt.HttpClient?.Dispose();
        if (attempt.Input is not null)
            closingInput = attempt.Input.CloseAsync();
        if (attempt.SampleInput is not null)
            closingInput = attempt.SampleInput.CloseAsync();
        attempt.Cancellation.Dispose();
    }

    private static string Scheme(string address) => address[..address.IndexOf(':')].ToLowerInvariant();
    private static bool IsHls(Uri address) => address.AbsolutePath.EndsWith(".m3u8", StringComparison.OrdinalIgnoreCase);
    private static bool IsTransportStream(Uri address) => address.AbsolutePath.EndsWith(".ts", StringComparison.OrdinalIgnoreCase) ||
                                                           address.AbsolutePath.EndsWith(".mpegts", StringComparison.OrdinalIgnoreCase);

    private static string CodecName(string? subtype) => subtype?.ToUpperInvariant() switch
    {
        null or "" => "—",
        "H264" or "H264ES" or "AVC1" => "H.264",
        "H265" or "HEVC" or "HEVCES" or "HEV1" or "HVC1" => "HEVC",
        "MPEG2" => "MPEG-2",
        "MPEG" or "MP2" => "MPEG 音频",
        _ => subtype!
    };

    public static string TransportLabel(string address)
    {
        var scheme = Scheme(address).ToUpperInvariant();
        return scheme switch
        {
            "FILE" => "本地文件",
            "RTSP" or "RTSPS" => $"{scheme} / TCP MPEG-TS",
            "RTP" => "RTP / UDP MPEG-TS",
            "UDP" => "UDP MPEG-TS",
            "HTTP" or "HTTPS" when IsHls(new Uri(address)) => $"HLS / {scheme}",
            "HTTP" or "HTTPS" when IsTransportStream(new Uri(address)) => $"{scheme} MPEG-TS",
            _ => scheme
        };
    }

    private sealed class Attempt(Tune tune, string transport, bool retry, bool fast)
    {
        public readonly Tune Tune = tune;
        public readonly string Transport = transport;
        public readonly bool Retry = retry;
        public readonly bool Fast = fast;
        public readonly CancellationTokenSource Cancellation = new();
        public LiveInput? Input;
        public LiveSampleInput? SampleInput;
        public Exception? InputError => (SampleInput?.Completion.Exception ?? Input?.Completion.Exception)?.GetBaseException();
        public WinHttpClient? HttpClient;
        public AdaptiveMediaSource? Adaptive;
        public MediaSource? Source;
        public MediaPlaybackItem? Item;
        public TypedEventHandler<MediaPlayer, MediaPlayerFailedEventArgs>? Failed;
        public TypedEventHandler<MediaPlayer, object>? Ended;
        public TypedEventHandler<MediaPlayer, object>? VideoFrame;
        public int PresentationPending;
        public bool Finite;
        public bool RateUnsupported;
        public double Rate = fast ? LivePlaybackRate.Refill : LivePlaybackRate.Normal;
        public TimeSpan PreviousPosition;
        public long FirstFrame;
        public long LastProgress = Stopwatch.GetTimestamp();
        public long LastReport;
        public long ReportBytes;
    }
}
