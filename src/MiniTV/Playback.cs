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

internal sealed record Tune(Channel Channel, PlaybackOptions Options);

internal sealed record PlaybackDetails(string Resolution, string Codec, string FrameRate, string Bitrate, string Audio,
    string Duration, string Startup, string Buffer);

internal sealed record PlaybackUpdate(Tune Tune, string Transport, string? Status = null, bool CanRetry = false,
    PlaybackDetails? Details = null);

internal sealed class Playback
{
    private readonly Dispatcher dispatcher;
    private readonly Action<PlaybackUpdate> publish;
    private readonly DispatcherTimer timer;
    private Attempt? active;
    private Task closingInput = Task.CompletedTask;
    private bool closing;

    public Playback(Dispatcher dispatcher, Action<PlaybackUpdate> publish)
    {
        this.dispatcher = dispatcher;
        this.publish = publish;
        Player = new MediaPlayer { AutoPlay = false, RealTimePlayback = true };
        timer = new DispatcherTimer(DispatcherPriority.Background, dispatcher) { Interval = TimeSpan.FromMilliseconds(200) };
        timer.Tick += (_, _) => Sample();
    }

    public MediaPlayer Player { get; }

    public void Change(Tune? tune)
    {
        Clear();
        if (tune is not null && !closing)
            Start(tune, retry: false);
    }

    public async Task StopAsync()
    {
        closing = true;
        Clear();
        await closingInput;
    }

    public void Dispose() => Player.Dispose();

    private void Start(Tune tune, bool retry)
    {
        var attempt = new Attempt(tune, TransportLabel(tune.Channel.Address), retry);
        active = attempt;
        publish(new PlaybackUpdate(tune, attempt.Transport, retry ? "正在重新连接…" : "正在连接直播…"));
        timer.Start();
        _ = OpenAsync(attempt, closingInput);
    }

    private async Task OpenAsync(Attempt attempt, Task previousInput)
    {
        var token = attempt.Cancellation.Token;
        try
        {
            await previousInput;
            token.ThrowIfCancellationRequested();
            var location = attempt.Tune.Channel.Address;
            var options = attempt.Tune.Options;
            var scheme = Scheme(location);
            if (scheme is "rtp" or "udp")
            {
                attempt.Input = new LiveInput((write, ct) => LiveInput.FromDatagramsAsync(location, write, ct), token);
                attempt.Source = MediaSource.CreateFromUri(attempt.Input.Address);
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
                else if (scheme is "rtsp" or "rtsps")
                {
                    attempt.Input = new LiveInput((write, ct) => RtspInput.PumpAsync(address, options, write, ct), token);
                    attempt.Source = MediaSource.CreateFromUri(attempt.Input.Address);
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
                    Fail(attempt, attempt.Input?.Completion.Exception?.GetBaseException().Message ??
                        $"Windows 无法播放此频道（{args.Error}）。");
            });
            attempt.Ended = (_, _) => dispatcher.BeginInvoke(() =>
            {
                if (!ReferenceEquals(active, attempt))
                    return;

                var duration = Player.PlaybackSession.NaturalDuration;
                if (attempt.Finite || attempt.Input is null && duration > TimeSpan.Zero &&
                    Player.PlaybackSession.Position >= duration - TimeSpan.FromSeconds(1))
                {
                    Clear();
                    publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, "播放结束。", CanRetry: true));
                }
                else
                {
                    Fail(attempt, attempt.Input?.Completion.Exception?.GetBaseException().Message ?? "直播连接已断开。");
                }
            });
            Player.MediaFailed += attempt.Failed;
            Player.MediaEnded += attempt.Ended;
            Player.Source = attempt.Item;
            Player.Play();
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception error) when (error is COMException or IOException or HttpRequestException or SocketException or ArgumentException)
        {
            if (ReferenceEquals(active, attempt))
                Fail(attempt, error.Message);
        }
    }

    private void Sample()
    {
        if (active is not { } attempt)
            return;

        var session = Player.PlaybackSession;
        var now = Stopwatch.GetTimestamp();
        if (attempt.Item is not null && session.PlaybackState == MediaPlaybackState.Playing)
        {
            var position = session.Position;
            if (position != attempt.PreviousPosition)
            {
                attempt.LastProgress = now;
                attempt.PreviousPosition = position;
            }
            if (position > TimeSpan.Zero && (attempt.FirstFrame == 0 || Stopwatch.GetElapsedTime(attempt.LastReport, now).TotalSeconds >= 1))
            {
                if (attempt.FirstFrame == 0)
                    attempt.FirstFrame = now;
                var details = Describe(attempt, session, now);
                publish(new PlaybackUpdate(attempt.Tune, attempt.Transport, Details: details));
            }
        }
        if (attempt.Input?.Completion.IsFaulted == true && attempt.FirstFrame == 0)
            Fail(attempt, attempt.Input.Completion.Exception!.GetBaseException().Message);
        else if (Stopwatch.GetElapsedTime(attempt.LastProgress, now) > TimeSpan.FromSeconds(18))
            Fail(attempt, attempt.Input?.Completion.Exception?.GetBaseException().Message ?? "连接超时，未收到可播放的数据。");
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
        if (attempt.Input is { } input)
        {
            var bytes = input.Bytes;
            if (attempt.LastReport != 0)
                bitrate = (bytes - attempt.ReportBytes) * 8d / Stopwatch.GetElapsedTime(attempt.LastReport, now).TotalSeconds;
            attempt.ReportBytes = bytes;
        }
        attempt.LastReport = now;
        var duration = Stopwatch.GetElapsedTime(attempt.FirstFrame, now);
        var startup = Stopwatch.GetElapsedTime(attempt.Started, attempt.FirstFrame);
        var position = session.Position;
        var buffer = session.GetBufferedRanges().FirstOrDefault(range => range.Start <= position && range.End > position);
        var buffered = buffer.End > position ? $"{(buffer.End - position).TotalSeconds:0.0} 秒" : unavailable;
        return new PlaybackDetails(resolution, CodecName(video?.Subtype), frameRate,
            bitrate > 0 ? $"{bitrate / 1_000_000:0.00} Mbps" : unavailable, audioInfo,
            duration.ToString(duration.TotalHours >= 1 ? @"h\:mm\:ss" : @"mm\:ss"), $"{startup.TotalMilliseconds:0} ms", buffered);
    }

    private void Fail(Attempt attempt, string message)
    {
        var retry = !attempt.Retry && !attempt.Finite && Scheme(attempt.Tune.Channel.Address) != "file";
        Clear();
        if (retry)
            Start(attempt.Tune, retry: true);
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
        if (attempt.Item is not null)
        {
            Player.Pause();
            Player.Source = null;
        }
        attempt.Source?.Dispose();
        attempt.HttpClient?.Dispose();
        if (attempt.Input is not null)
            closingInput = attempt.Input.CloseAsync();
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

    private sealed class Attempt(Tune tune, string transport, bool retry)
    {
        public readonly Tune Tune = tune;
        public readonly string Transport = transport;
        public readonly bool Retry = retry;
        public readonly long Started = Stopwatch.GetTimestamp();
        public readonly CancellationTokenSource Cancellation = new();
        public LiveInput? Input;
        public WinHttpClient? HttpClient;
        public AdaptiveMediaSource? Adaptive;
        public MediaSource? Source;
        public MediaPlaybackItem? Item;
        public TypedEventHandler<MediaPlayer, MediaPlayerFailedEventArgs>? Failed;
        public TypedEventHandler<MediaPlayer, object>? Ended;
        public bool Finite;
        public long FirstFrame;
        public long LastProgress = Stopwatch.GetTimestamp();
        public long LastReport;
        public long ReportBytes;
        public TimeSpan PreviousPosition;
    }
}
