#include "Playback.hpp"
#include "LiveInput.hpp"

#include <algorithm>
#include <cmath>
#include <cwctype>
#include <format>
#include <utility>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Media.MediaProperties.h>
#include <winrt/Windows.Media.Streaming.Adaptive.h>
#include <winrt/Windows.Storage.h>

namespace minitv {
using namespace std::chrono;
using namespace winrt::Windows::Media::Core;
using namespace winrt::Windows::Media::MediaProperties;
using namespace winrt::Windows::Media::Playback;
using namespace winrt::Windows::Media::Streaming::Adaptive;
using namespace winrt::Windows::Storage;

namespace {
enum Event : LPARAM { SourceReady, FrameReady, PlaybackFailed, PlaybackEnded };
constexpr auto Unavailable = L"—";

std::wstring Scheme(std::wstring_view address)
{
    return Lower(address.substr(0, address.find(L':')));
}

std::wstring Codec(std::wstring name)
{
    const auto value = Lower(name);
    if (value == L"h264" || value == L"h264es" || value == L"avc1")
        return L"H.264";
    if (value == L"h265" || value == L"hevc" || value == L"hevces" || value == L"hev1" || value == L"hvc1")
        return L"HEVC";
    if (value == L"mpeg2")
        return L"MPEG-2";
    if (value == L"mpeg" || value == L"mp2")
        return L"MPEG 音频";
    return name.empty() ? Unavailable : std::move(name);
}

std::wstring Elapsed(Clock::duration elapsed)
{
    const hh_mm_ss time(duration_cast<seconds>(elapsed));
    const auto h = time.hours().count();
    const auto m = time.minutes().count();
    const auto s = time.seconds().count();
    return h ? std::format(L"{}:{:02}:{:02}", h, m, s) : std::format(L"{:02}:{:02}", m, s);
}
}

struct Playback::Attempt {
    void Signal(Event event) const
    {
        if (!stop.stop_requested())
            PostMessageW(window, EventMessage, generation, event);
    }

    struct SourceResult {
        MediaSource source{nullptr};
        AdaptiveMediaSource adaptive{nullptr};
        HttpClient http{nullptr};
        std::wstring error;
        bool finite{};
    };

    HWND window{};
    WPARAM generation{};
    Channel channel;
    PlaybackOptions options;
    Uri uri{nullptr};
    bool retry{}, fast{}, finite{}, rateUnsupported{}, hasChannelHeaders{};
    std::stop_source stop;
    std::shared_ptr<LiveInput> input;
    MediaPlayer player{nullptr};
    MediaPlaybackItem item{nullptr};
    AdaptiveMediaSource adaptive{nullptr};
    HttpClient http{nullptr};
    std::mutex resultMutex;
    SourceResult opened;
    std::wstring mediaError;
    std::atomic<bool> framePending{};
    double rate{1};
    Clock::time_point requestedAt{}, firstFrame{}, lastProgress{Clock::now()}, lastReport{};
    winrt::Windows::Foundation::TimeSpan previousPosition{};
    std::uint64_t reportBytes{};
};

Playback::Playback(HWND window, HWND surface, std::function<void(PlaybackUpdate)> publish)
    : window_(window), video_(surface), publish_(std::move(publish)) {}

Playback::~Playback()
{
    Stop();
}

void Playback::Change(const Channel& channel, const PlaybackOptions& options, Clock::time_point requestedAt)
{
    Stop();
    Start(channel, options, requestedAt, false);
}

void Playback::Start(Channel channel, PlaybackOptions options, Clock::time_point requestedAt, bool retry)
{
    auto attempt = std::make_shared<Attempt>();
    attempt->window = window_;
    attempt->generation = ++generation_;
    attempt->channel = std::move(channel);
    attempt->options = std::move(options);
    attempt->requestedAt = requestedAt;
    attempt->retry = retry;
    active_ = attempt;
    publish_({.status = retry ? L"正在重新连接…" : L"正在连接直播…", .connecting = true});
    try {
        const auto scheme = Scheme(attempt->channel.address);
        if (scheme == L"http" || scheme == L"https") {
            const auto applyHeader = [&](std::wstring& setting, const std::wstring& value) {
                if (!value.empty() && std::ranges::none_of(value, [](wchar_t c) { return iswcntrl(c); })) {
                    setting = value;
                    attempt->hasChannelHeaders = true;
                }
            };
            applyHeader(attempt->options.userAgent, attempt->channel.headers.userAgent);
            applyHeader(attempt->options.referer, attempt->channel.headers.referer);
        }
        const bool datagram = scheme == L"udp" || scheme == L"rtp";
        attempt->fast = datagram || scheme == L"rtsp" || scheme == L"rtsps";
        attempt->rate = attempt->fast ? RefillRate : 1;
        if (!datagram)
            attempt->uri = Uri(attempt->channel.address);
        if (attempt->fast || (attempt->uri && IsHttpTs(attempt->uri))) {
            attempt->input = std::make_shared<LiveInput>(attempt->channel.address, attempt->options, attempt->fast && !retry);
            attempt->input->Start(previousInput_);
            previousInput_ = attempt->input->Completion();
        }
        Open(attempt);
    } catch (const winrt::hresult_error& error) {
        FailAttempt(*attempt, std::wstring(error.message()));
    }
}

winrt::fire_and_forget Playback::Open(std::shared_ptr<Attempt> attempt)
{
    co_await winrt::resume_background();
    Attempt::SourceResult result;
    const auto stop = attempt->stop.get_token();
    try {
        MtaApartment apartment;
        CheckStopped(stop);
        if (attempt->input) {
            result.source = attempt->input->Open(stop);
        } else if (attempt->uri.SchemeName() == L"file") {
            result.finite = true;
            const auto file = Wait(StorageFile::GetFileFromPathAsync(FilePath(attempt->uri)), stop);
            result.source = MediaSource::CreateFromStorageFile(file);
        } else {
            const bool hls = IsHls(attempt->uri);
            // Channels with their own headers can redirect to an HLS manifest from a URL without an HLS suffix.
            if (hls || attempt->hasChannelHeaders) {
                auto http = CreateHttpClient(attempt->options);
                const auto adaptive = Wait(AdaptiveMediaSource::CreateFromUriAsync(attempt->uri, http), stop);
                const auto status = adaptive.Status();
                if (status == AdaptiveMediaSourceCreationStatus::Success) {
                    result.http = std::move(http);
                    result.adaptive = adaptive.MediaSource();
                    result.finite = !result.adaptive.IsLive();
                    result.source = MediaSource::CreateFromAdaptiveMediaSource(result.adaptive);
                } else if (hls || (status != AdaptiveMediaSourceCreationStatus::UnsupportedManifestContentType &&
                                   status != AdaptiveMediaSourceCreationStatus::ManifestParseFailure)) {
                    if (const auto response = adaptive.HttpResponseMessage(); response && !response.IsSuccessStatusCode())
                        Fail(std::format(L"服务器返回 HTTP {}。", static_cast<int>(response.StatusCode())));
                    Fail(std::format(L"Windows 无法打开 HLS 列表（{}）。", static_cast<int>(status)));
                }
            }
            if (!result.source)
                result.source = MediaSource::CreateFromUri(attempt->uri);
        }
    } catch (const winrt::hresult_error& error) {
        result.error = error.message();
    } catch (const std::exception&) {
        result.error = L"无法打开直播。";
    }
    if (stop.stop_requested())
        co_return;
    {
        std::lock_guard lock(attempt->resultMutex);
        attempt->opened = std::move(result);
    }
    attempt->Signal(SourceReady);
}

void Playback::Opened(const std::shared_ptr<Attempt>& attempt)
{
    Attempt::SourceResult result;
    {
        std::lock_guard lock(attempt->resultMutex);
        result = std::move(attempt->opened);
    }
    attempt->finite = result.finite;
    if (!result.source) {
        FailAttempt(*attempt, std::move(result.error));
        return;
    }
    try {
        attempt->adaptive = std::move(result.adaptive);
        attempt->http = std::move(result.http);
        attempt->item = MediaPlaybackItem(result.source);
        attempt->player = MediaPlayer();
        auto player = attempt->player;
        player.AutoPlay(false);
        player.RealTimePlayback(true);
        player.IsVideoFrameServerEnabled(true);
        auto weak = std::weak_ptr(attempt);
        player.VideoFrameAvailable([weak](const auto&, const auto&) {
            if (auto owner = weak.lock(); owner && !owner->framePending.exchange(true))
                owner->Signal(FrameReady);
        });
        player.MediaFailed([weak](const auto&, const MediaPlayerFailedEventArgs& event) {
            if (auto owner = weak.lock()) {
                try {
                    std::lock_guard lock(owner->resultMutex);
                    owner->mediaError = std::format(L"Windows 无法播放此频道（0x{:08X}）。", static_cast<std::uint32_t>(event.ExtendedErrorCode()));
                } catch (...) {}
                owner->Signal(PlaybackFailed);
            }
        });
        player.MediaEnded([weak](const auto&, const auto&) {
            if (auto owner = weak.lock())
                owner->Signal(PlaybackEnded);
        });
        player.Source(attempt->item);
        ApplyRate(*attempt, attempt->rate);
        player.Play();
    } catch (const winrt::hresult_error& error) {
        FailAttempt(*attempt, std::wstring(error.message()));
    }
}

void Playback::OnEvent(WPARAM generation, LPARAM kind)
{
    const auto attempt = active_;
    if (!attempt || attempt->generation != generation)
        return;
    if (kind == SourceReady) {
        Opened(attempt);
    } else if (kind == FrameReady) {
        attempt->framePending = false;
        Frame(*attempt);
    } else if (kind == PlaybackFailed) {
        std::wstring error;
        {
            std::lock_guard lock(attempt->resultMutex);
            error = attempt->mediaError;
        }
        FailAttempt(*attempt, std::move(error));
    } else if (kind == PlaybackEnded) {
        const auto session = attempt->player.PlaybackSession();
        const auto duration = session.NaturalDuration();
        if (attempt->finite || (!attempt->input && duration > 0s && session.Position() >= duration - 1s)) {
            Stop();
            publish_({L"播放结束。", true, {}});
        } else {
            FailAttempt(*attempt, L"直播连接已断开。");
        }
    }
}

void Playback::Frame(Attempt& attempt)
{
    try {
        const auto session = attempt.player.PlaybackSession();
        if (!video_.Present(attempt.player, session.NaturalVideoWidth(), session.NaturalVideoHeight()))
            return;
        attempt.lastProgress = Clock::now();
        if (attempt.firstFrame == Clock::time_point{}) {
            attempt.firstFrame = attempt.lastProgress;
            publish_({L"", false, Describe(attempt, attempt.firstFrame)});
        }
    } catch (const winrt::hresult_error&) {
        // Copying a frame can race with a source transition. Tick handles sustained stalls.
    }
}

void Playback::Tick()
{
    const auto attempt = active_;
    if (!attempt)
        return;
    const auto now = Clock::now();
    if (attempt->item && attempt->player) {
        try {
            const auto session = attempt->player.PlaybackSession();
            if (session.PlaybackState() == MediaPlaybackState::Playing) {
                const auto position = session.Position();
                const auto audioOnly = attempt->item.VideoTracks().Size() == 0 && attempt->item.AudioTracks().Size() > 0;
                if (position != attempt->previousPosition && (attempt->firstFrame != Clock::time_point{} || audioOnly || IsIconic(window_)))
                    attempt->lastProgress = now;
                attempt->previousPosition = position;
                if (position > 0s && audioOnly && attempt->firstFrame == Clock::time_point{}) {
                    video_.Clear();
                    attempt->firstFrame = now;
                }
                if (!attempt->rateUnsupported) {
                    auto rate = attempt->rate;
                    if (attempt->fast && attempt->firstFrame != Clock::time_point{}) {
                        bool estimated{};
                        rate = NextLiveRate(rate, BufferSeconds(*attempt, estimated));
                    }
                    ApplyRate(*attempt, rate);
                }
            }
            if (attempt->firstFrame != Clock::time_point{} && now - attempt->lastReport >= 1s)
                publish_({L"", false, Describe(*attempt, now)});
        } catch (const winrt::hresult_error&) {}
    }
    if (attempt->input && attempt->firstFrame == Clock::time_point{}) {
        if (auto error = attempt->input->Error(); !error.empty()) {
            FailAttempt(*attempt, std::move(error));
            return;
        }
    }
    if (now - attempt->lastProgress > 18s)
        FailAttempt(*attempt, L"连接超时，未收到可播放的数据。");
}

void Playback::ApplyRate(Attempt& attempt, double rate)
{
    const auto session = attempt.player.PlaybackSession();
    try {
        if (std::abs(session.PlaybackRate() - rate) >= 0.001)
            session.PlaybackRate(rate);
        attempt.rate = rate;
    } catch (const winrt::hresult_error&) {
        if (session.PlaybackState() == MediaPlaybackState::Playing) {
            attempt.rateUnsupported = true;
            attempt.rate = session.PlaybackRate();
        }
    }
}

std::optional<double> Playback::BufferSeconds(const Attempt& attempt, bool& estimated)
{
    const auto session = attempt.player.PlaybackSession();
    const auto position = session.Position();
    for (const auto& range : session.GetBufferedRanges()) {
        if (range.Start <= position && range.End > position) {
            estimated = false;
            return duration<double>(range.End - position).count();
        }
    }
    estimated = true;
    return attempt.input ? attempt.input->BufferSeconds(duration<double>(position).count()) : std::nullopt;
}

PlaybackDetails Playback::Describe(Attempt& attempt, Clock::time_point now)
{
    const auto session = attempt.player.PlaybackSession();
    const auto videos = attempt.item.VideoTracks();
    const auto audios = attempt.item.AudioTracks();
    const auto videoTrack = videos.SelectedIndex();
    const auto audioTrack = audios.SelectedIndex();
    const auto video = videoTrack >= 0 ? videos.GetAt(videoTrack).GetEncodingProperties() : nullptr;
    const auto audio = audioTrack >= 0 ? audios.GetAt(audioTrack).GetEncodingProperties() : nullptr;
    const auto width = session.NaturalVideoWidth();
    const auto height = session.NaturalVideoHeight();
    const auto resolution = width && height ? std::format(L"{} × {}", width, height) : Unavailable;
    const auto fps = video && video.FrameRate().Denominator() ? static_cast<double>(video.FrameRate().Numerator()) / video.FrameRate().Denominator() : 0;
    const auto audioInfo = audio ? std::format(L"{} · {} 声道 · {:g} kHz", Codec(std::wstring(audio.Subtype())),
        audio.ChannelCount(), audio.SampleRate() / 1000.0) : Unavailable;
    double bitrate = attempt.adaptive ? attempt.adaptive.CurrentDownloadBitrate() : video ? video.Bitrate() : 0;
    if (attempt.input) {
        const auto bytes = attempt.input->BytesReceived();
        if (attempt.lastReport != Clock::time_point{} && now > attempt.lastReport)
            bitrate = (bytes - attempt.reportBytes) * 8.0 / duration<double>(now - attempt.lastReport).count();
        attempt.reportBytes = bytes;
    }
    attempt.lastReport = now;
    bool estimated{};
    const auto buffer = BufferSeconds(attempt, estimated);
    return {resolution, video ? Codec(std::wstring(video.Subtype())) : Unavailable,
        fps > 0 ? std::format(L"{:g} fps", std::round(fps * 100) / 100) : Unavailable,
        bitrate > 0 ? std::format(L"{:.2f} Mbps", bitrate / 1'000'000) : Unavailable, audioInfo,
        Elapsed(now - attempt.firstFrame), std::format(L"{} ms", duration_cast<milliseconds>(attempt.firstFrame - attempt.requestedAt).count()),
        buffer ? std::format(L"{}{:.1f} 秒", estimated ? L"约 " : L"", *buffer) : std::format(L"填充 {:.0f}%", session.BufferingProgress() * 100),
        session.PlaybackRate()};
}

void Playback::FailAttempt(const Attempt& attempt, std::wstring error)
{
    const bool retry = !attempt.retry && !attempt.finite && Scheme(attempt.channel.address) != L"file";
    if (retry) {
        auto channel = attempt.channel;
        auto options = attempt.options;
        const auto at = attempt.requestedAt;
        Stop();
        Start(std::move(channel), std::move(options), at, true);
    } else {
        if (attempt.input) {
            if (auto inputError = attempt.input->Error(); !inputError.empty())
                error = std::move(inputError);
        }
        Stop();
        publish_({error.empty() ? L"Windows 无法播放此频道。" : std::move(error), true, {}});
    }
}

void Playback::Clear()
{
    Stop();
    video_.Clear();
}

void Playback::Stop()
{
    if (auto attempt = std::exchange(active_, nullptr)) {
        attempt->stop.request_stop();
        if (attempt->input)
            attempt->input->Stop();
        try {
            if (attempt->player)
                attempt->player.Close();
        } catch (const winrt::hresult_error&) {}
    }
}

std::wstring Playback::TransportLabel(std::wstring_view address)
{
    const auto scheme = Scheme(address);
    if (scheme == L"file")
        return L"本地文件";
    if (scheme == L"rtsp" || scheme == L"rtsps")
        return scheme == L"rtsp" ? L"RTSP / TCP MPEG-TS" : L"RTSPS / TCP MPEG-TS";
    if (scheme == L"rtp" || scheme == L"udp")
        return scheme == L"rtp" ? L"RTP / UDP MPEG-TS" : L"UDP MPEG-TS";
    if (const auto uri = WebUri(address)) {
        const std::wstring protocol = scheme == L"https" ? L"HTTPS" : L"HTTP";
        if (IsHls(uri))
            return L"HLS / " + protocol;
        return IsHttpTs(uri) ? protocol + L" MPEG-TS" : protocol;
    }
    return scheme;
}

}
