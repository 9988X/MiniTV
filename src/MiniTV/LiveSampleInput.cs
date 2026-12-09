using System.Buffers.Binary;
using System.IO;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Threading.Channels;
using Windows.Media.Core;
using Windows.Media.MediaProperties;
using SampleChannel = System.Threading.Channels.Channel;

namespace MiniTV;

internal sealed class LiveSampleInput
{
    private static readonly Guid InterlaceMode = new("e2724bb8-e676-4806-b4b2-a8d6efb44ccd");
    private static readonly Guid AudioBlockAlignment = new("322de230-9eeb-43bd-ab7a-ff412251541d");
    private static readonly Guid PreferWaveFormat = new("a901aaba-e037-458a-bdf6-545be2074042");
    private static readonly Guid UserData = new("b6bc765f-4c3b-40a4-bd51-2535b66fe09d");

    private readonly CancellationToken token;
    private readonly TransportStream transport = new();
    private readonly LiveTsReader reader;
    private readonly Channel<LiveSample> video = SampleChannel.CreateBounded<LiveSample>(256);
    private readonly Channel<LiveSample> audio = SampleChannel.CreateBounded<LiveSample>(256);
    private readonly TaskCompletionSource<Format> ready = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private int queueBytes;
    private long bytes;
    private long videoEnd;
    private long audioEnd;

    public LiveSampleInput(LiveInput.Pump pump, CancellationToken token)
    {
        this.token = token;
        reader = new LiveTsReader(sample => Queue(video.Writer, sample, ref videoEnd),
            sample => Queue(audio.Writer, sample, ref audioEnd));
        Completion = Task.Run(() => RunAsync(pump));
    }

    public Task Completion { get; }
    public long Bytes => Interlocked.Read(ref bytes);

    internal async Task<MediaSource> OpenAsync()
    {
        var format = await ready.Task.WaitAsync(TimeSpan.FromSeconds(4), token);
        token.ThrowIfCancellationRequested();
        var videoProperties = format.Hevc ? VideoEncodingProperties.CreateHevc() : VideoEncodingProperties.CreateH264();
        videoProperties.Width = format.Video.Width;
        videoProperties.Height = format.Video.Height;
        videoProperties.FrameRate.Numerator = 90_000;
        videoProperties.FrameRate.Denominator = (uint)(format.Video.MayBeInterlaced && format.Duration <= 1800
            ? format.Duration * 2 : format.Duration);
        if (format.Video.MayBeInterlaced)
            videoProperties.Properties.Add(InterlaceMode, 7u); // Mixed frame/field coding.

        var videoDescriptor = new VideoStreamDescriptor(videoProperties);
        var source = format.Audio is { } sound
            ? new MediaStreamSource(videoDescriptor, new AudioStreamDescriptor(AudioProperties(sound)))
            : new MediaStreamSource(videoDescriptor);
        source.IsLive = true;
        source.BufferTime = TimeSpan.FromMilliseconds(200);
        source.SampleRequested += (_, args) => SupplySample(args.Request);
        return MediaSource.CreateFromMediaStreamSource(source);
    }

    internal TimeSpan BufferedDuration(TimeSpan position)
    {
        var end = Interlocked.Read(ref videoEnd);
        if (reader.HasAudio)
            end = Math.Min(end, Interlocked.Read(ref audioEnd));
        return TimeSpan.FromTicks(Math.Max(0, Time(end).Ticks - position.Ticks));
    }

    public async Task CloseAsync() => await Completion.ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);

    private async Task RunAsync(LiveInput.Pump pump)
    {
        try
        {
            await pump(async (data, cancellation) =>
            {
                await transport.WriteAsync(Consume, data, cancellation).ConfigureAwait(false);
                Interlocked.Add(ref bytes, data.Length);
            }, token).ConfigureAwait(false);
            await transport.FlushAsync(Consume, token).ConfigureAwait(false);
            ready.TrySetException(new IOException("直播在收到首个可播放画面前已结束。"));
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
            ready.TrySetCanceled(token);
        }
        catch (Exception error)
        {
            ready.TrySetException(error);
            throw;
        }
        finally
        {
            video.Writer.Complete();
            audio.Writer.Complete();
        }
    }

    private ValueTask Consume(ReadOnlyMemory<byte> data, CancellationToken cancellation)
    {
        cancellation.ThrowIfCancellationRequested();
        reader.Push(data.Span, transport.ProgramMap);
        if (!ready.Task.IsCompleted && reader.VideoFormat is { } videoFormat && videoEnd > 0 &&
            (!reader.HasAudio || reader.AudioFormat is not null))
            ready.TrySetResult(new Format(videoFormat, reader.IsHevc, reader.VideoDuration, reader.AudioFormat));
        return ValueTask.CompletedTask;
    }

    private void Queue(ChannelWriter<LiveSample> target, LiveSample sample, ref long end)
    {
        if (Interlocked.Add(ref queueBytes, sample.Data.Length) > 64 * 1024 * 1024 || !target.TryWrite(sample))
        {
            Interlocked.Add(ref queueBytes, -sample.Data.Length);
            throw new IOException("直播采样队列已满。");
        }
        if (sample.Pts + sample.Duration > end)
            Interlocked.Exchange(ref end, sample.Pts + sample.Duration);
    }

    private async void SupplySample(MediaStreamSourceSampleRequest request)
    {
        MediaStreamSourceSampleRequestDeferral? deferral = null;
        try
        {
            deferral = request.GetDeferral();
            var track = request.StreamDescriptor is VideoStreamDescriptor ? video.Reader : audio.Reader;
            var unit = await track.ReadAsync(token).ConfigureAwait(false);
            Interlocked.Add(ref queueBytes, -unit.Data.Length);
            var sample = MediaStreamSample.CreateFromBuffer(unit.Data.AsBuffer(), Time(unit.Pts));
            sample.DecodeTimestamp = Time(unit.Dts);
            sample.Duration = Time(unit.Duration);
            sample.KeyFrame = unit.KeyFrame;
            sample.Discontinuous = unit.Discontinuous;
            request.Sample = sample;
        }
        catch (Exception error) when (error is OperationCanceledException or ChannelClosedException or COMException or ObjectDisposedException) { }
        finally
        {
            try { deferral?.Complete(); }
            catch (Exception error) when (token.IsCancellationRequested && error is COMException or ObjectDisposedException) { }
        }
    }

    private static TimeSpan Time(long ticks) => TimeSpan.FromTicks(ticks * 1000 / 9);

    private static AudioEncodingProperties AudioProperties(LiveAudioFormat sound)
    {
        if (sound.Adts)
            return AudioEncodingProperties.CreateAacAdts(sound.SampleRate, sound.Channels, 0);

        var audio = new AudioEncodingProperties
        {
            Subtype = "MPEG", SampleRate = sound.SampleRate, ChannelCount = sound.Channels, Bitrate = sound.Bitrate
        };
        audio.Properties.Add(AudioBlockAlignment, (uint)sound.FrameBytes);
        audio.Properties.Add(PreferWaveFormat, 1u);
        // MPEG1WAVEFORMAT fields following WAVEFORMATEX for the system MPEG Layer II decoder.
        var extension = new byte[22];
        BinaryPrimitives.WriteUInt16LittleEndian(extension, 2);
        BinaryPrimitives.WriteUInt32LittleEndian(extension.AsSpan(2), sound.Bitrate);
        BinaryPrimitives.WriteUInt16LittleEndian(extension.AsSpan(6), (ushort)(1 << sound.Mode));
        BinaryPrimitives.WriteUInt16LittleEndian(extension.AsSpan(10), 1);
        BinaryPrimitives.WriteUInt16LittleEndian(extension.AsSpan(12), 0x10);
        audio.Properties.Add(UserData, extension);
        return audio;
    }

    private sealed record Format(LiveVideoFormat Video, bool Hevc, long Duration, LiveAudioFormat? Audio);
}
