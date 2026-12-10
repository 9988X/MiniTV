#include "LiveInput.hpp"

#include <algorithm>
#include <cstring>
#include <format>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Media.MediaProperties.h>

namespace minitv {
using namespace std::chrono_literals;
using namespace winrt::Windows::Media::Core;
using namespace winrt::Windows::Media::MediaProperties;
using namespace winrt::Windows::Storage::Streams;

LiveInput::LiveInput(std::wstring address, PlaybackOptions options, bool samples)
    : address_(std::move(address)), options_(std::move(options)), samples_(samples),
      reader_([this](auto unit) { Queue(video_, std::move(unit)); },
              [this](auto unit) { Queue(audio_, std::move(unit)); })
{
    if (samples_)
        return;
    InitSockets();
    listener_ = Socket(socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
    const BOOL exclusive = TRUE;
    sockaddr_in address4{};
    address4.sin_family = AF_INET;
    address4.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    const auto handle = listener_.Get();
    int size = sizeof(address4);
    if (setsockopt(handle, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, reinterpret_cast<const char*>(&exclusive), sizeof(exclusive)) ||
        bind(handle, reinterpret_cast<const sockaddr*>(&address4), sizeof(address4)) ||
        listen(handle, SOMAXCONN) || getsockname(handle, reinterpret_cast<sockaddr*>(&address4), &size))
        winrt::throw_hresult(HRESULT_FROM_WIN32(WSAGetLastError()));
    listener_.Nonblocking();
    GUID id{};
    winrt::check_hresult(CoCreateGuid(&id));
    const auto key = std::wstring(winrt::to_hstring(id));
    const auto path = L"/" + key.substr(1, key.size() - 2) + L"/live.ts";
    path_ = winrt::to_string(path);
    relay_ = Uri(std::format(L"http://127.0.0.1:{}{}", ntohs(address4.sin_port), path));
}

void LiveInput::Start(std::shared_future<void> previous)
{
    Run(shared_from_this(), std::move(previous));
}

winrt::fire_and_forget LiveInput::Run(std::shared_ptr<LiveInput> input, std::shared_future<void> previous)
{
    co_await winrt::resume_background();
    MtaApartment apartment;
    std::wstring error;
    try {
        if (previous.valid())
            previous.wait();
        CheckStopped(input->stop_.get_token());
        if (input->samples_)
            input->Pump([&](auto data) { input->Consume(data); });
        else
            input->Serve();
    } catch (const winrt::hresult_error& failure) {
        if (!input->stop_.stop_requested())
            error = failure.message();
    } catch (const std::exception&) {
        if (!input->stop_.stop_requested())
            error = L"直播输入发生错误。";
    }
    input->listener_ = Socket{};
    input->Finish(std::move(error));
    input->finished_.set_value();
}

static std::string ReadHeader(const Socket& client, std::stop_token stop)
{
    const auto deadline = Clock::now() + 3s;
    std::array<char, 8192> buffer;
    size_t length = 0;
    while (length < buffer.size()) {
        client.WaitReady(false, stop, deadline);
        const auto count = recv(client.Get(), buffer.data() + length, static_cast<int>(buffer.size() - length), 0);
        if (count == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK)
            continue;
        if (count <= 0)
            return {};
        length += count;
        const std::string_view header(buffer.data(), length);
        if (header.find("\r\n\r\n") != header.npos)
            return std::string(header.substr(0, header.find("\r\n")));
    }
    return {};
}

void LiveInput::Serve()
{
    const auto stop = stop_.get_token();
    while (!stop.stop_requested()) {
        listener_.WaitReady(false, stop);
        const auto handle = accept(listener_.Get(), nullptr, nullptr);
        if (handle == INVALID_SOCKET && WSAGetLastError() == WSAEWOULDBLOCK)
            continue;
        Socket client(handle);
        client.Nonblocking();
        const int noDelay = 1;
        setsockopt(handle, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&noDelay), sizeof(noDelay));
        std::string request;
        try {
            request = ReadHeader(client, stop);
        } catch (const winrt::hresult_error& error) {
            if (error.code() == HRESULT_FROM_WIN32(ERROR_TIMEOUT))
                continue;
            throw;
        }
        const auto hasPath = [&](std::string_view method) {
            return std::string_view(request).starts_with(std::string(method) + " " + path_ + " HTTP/");
        };
        const bool get = hasPath("GET");
        if (!get && !hasPath("HEAD"))
            continue;
        client.Write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n", stop);
        if (get) {
            Pump([&](auto data) { client.Write(data, stop); });
            return;
        }
    }
}

void LiveInput::Pump(const PacketSink& write)
{
    const auto stop = stop_.get_token();
    const auto forward = [&](auto data) {
        CheckStopped(stop);
        transport_.Push(data, write);
        bytes_.fetch_add(data.size(), std::memory_order_relaxed);
    };
    if (const auto endpoint = ParseDatagram(address_)) {
        PumpDatagrams(*endpoint, forward, stop);
    } else {
        const Uri uri(address_);
        if (uri.SchemeName() == L"rtsp" || uri.SchemeName() == L"rtsps") {
            PumpRtsp(uri, options_, forward, stop);
        } else if (IsHttpTs(uri)) {
            const auto client = CreateHttpClient(options_);
            const auto response = GetHttp(client, uri, stop);
            ReadHttp(response, forward, stop);
        } else {
            Fail(L"直播传输地址无效。");
        }
    }
    transport_.Flush(write);
}

static winrt::Windows::Foundation::TimeSpan Time(std::int64_t ticks)
{
    return winrt::Windows::Foundation::TimeSpan(ticks * 1000 / 9);
}

static AudioEncodingProperties AudioProperties(const LiveAudioFormat& sound)
{
    if (sound.adts)
        return AudioEncodingProperties::CreateAacAdts(sound.sampleRate, sound.channels, 0);
    constexpr winrt::guid blockAlignment{0x322de230, 0x9eeb, 0x43bd, {0xab, 0x7a, 0xff, 0x41, 0x22, 0x51, 0x54, 0x1d}};
    constexpr winrt::guid preferWaveFormat{0xa901aaba, 0xe037, 0x458a, {0xbd, 0xf6, 0x54, 0x5b, 0xe2, 0x07, 0x40, 0x42}};
    constexpr winrt::guid userData{0xb6bc765f, 0x4c3b, 0x40a4, {0xbd, 0x51, 0x25, 0x35, 0xb6, 0x6f, 0xe0, 0x9d}};
    AudioEncodingProperties audio;
    audio.Subtype(L"MPEG");
    audio.SampleRate(sound.sampleRate);
    audio.ChannelCount(sound.channels);
    audio.Bitrate(sound.bitrate);
    auto properties = audio.Properties();
    properties.Insert(blockAlignment, winrt::box_value(static_cast<std::uint32_t>(sound.frameBytes)));
    properties.Insert(preferWaveFormat, winrt::box_value(1u));

    // MPEG1WAVEFORMAT fields following WAVEFORMATEX for the system Layer II decoder.
    std::array<std::uint8_t, 22> wave{};
    wave[0] = 2;
    for (unsigned i = 0; i < 4; ++i)
        wave[2 + i] = static_cast<std::uint8_t>(sound.bitrate >> (i * 8));
    wave[6] = static_cast<std::uint8_t>(1 << sound.mode);
    wave[10] = 1;
    wave[12] = 0x10;
    properties.Insert(userData, winrt::Windows::Foundation::PropertyValue::CreateUInt8Array(wave));
    return audio;
}

MediaSource LiveInput::Open(std::stop_token stop)
{
    if (!samples_)
        return MediaSource::CreateFromUri(relay_);

    Format format;
    {
        std::unique_lock lock(mutex_);
        ready_.wait_for(lock, stop, 4s, [&] { return done_ || format_.has_value(); });
        CheckStopped(stop);
        if (!error_.empty())
            Fail(error_);
        if (!format_)
            Fail(done_ ? L"直播在收到首个可播放画面前已结束。" : L"未及时收到可解码的直播数据。");
        format = *format_;
    }
    auto video = format.hevc ? VideoEncodingProperties::CreateHevc() : VideoEncodingProperties::CreateH264();
    video.Width(format.video.width);
    video.Height(format.video.height);
    video.FrameRate().Numerator(90'000);
    video.FrameRate().Denominator(static_cast<std::uint32_t>(format.video.interlaced && format.duration <= 1800 ?
        format.duration * 2 : format.duration));
    if (format.video.interlaced) {
        constexpr winrt::guid interlace{0xe2724bb8, 0xe676, 0x4806, {0xb4, 0xb2, 0xa8, 0xd6, 0xef, 0xb4, 0x4c, 0xcd}};
        video.Properties().Insert(interlace, winrt::box_value(7u)); // Mixed frame/field coding.
    }
    const VideoStreamDescriptor descriptor(video);
    MediaStreamSource source = format.audio ? MediaStreamSource(descriptor, AudioStreamDescriptor(AudioProperties(*format.audio))) :
        MediaStreamSource(descriptor);
    source.IsLive(true);
    source.BufferTime(200ms);
    source.SampleRequested([weak = weak_from_this()](const auto&, const MediaStreamSourceSampleRequestedEventArgs& event) {
        if (auto input = weak.lock())
            input->RequestSample(event.Request());
    });
    return MediaSource::CreateFromMediaStreamSource(source);
}

void LiveInput::Consume(Packet data)
{
    reader_.Push(data, transport_.ProgramMap());
    std::lock_guard lock(mutex_);
    if (!format_ && reader_.VideoFormat() && video_.end > 0 && (!reader_.HasAudio() || reader_.AudioFormat())) {
        format_ = Format{*reader_.VideoFormat(), reader_.IsHevc(), reader_.HasAudio(), reader_.VideoDuration(), reader_.AudioFormat()};
        ready_.notify_all();
    }
}

void LiveInput::Queue(Track& track, LiveSample unit)
{
    Pending pending;
    {
        std::lock_guard lock(mutex_);
        track.end = (std::max)(track.end, unit.pts + unit.duration);
        if (track.requests.empty()) {
            if (queueBytes_ + unit.data.size() > 64 * 1024 * 1024 || track.samples.size() >= 256)
                Fail(L"直播采样队列已满。");
            queueBytes_ += unit.data.size();
            track.samples.push_back(std::move(unit));
            return;
        }
        pending = std::move(track.requests.front());
        track.requests.pop_front();
    }
    Supply(pending, std::move(unit));
}

void LiveInput::RequestSample(const Request& request) noexcept
{
    Pending pending;
    try {
        const auto isVideo = static_cast<bool>(request.StreamDescriptor().try_as<VideoStreamDescriptor>());
        pending = {request, request.GetDeferral()};
        std::optional<LiveSample> unit;
        {
            std::lock_guard lock(mutex_);
            auto& track = isVideo ? video_ : audio_;
            if (!stop_.stop_requested()) {
                if (!track.samples.empty()) {
                    unit = std::move(track.samples.front());
                    track.samples.pop_front();
                    queueBytes_ -= unit->data.size();
                } else if (!done_) {
                    track.requests.push_back(pending);
                    return;
                }
            }
        }
        Supply(pending, unit);
    } catch (...) {
        if (pending.deferral)
            Supply(pending, std::nullopt);
    }
}

void LiveInput::Supply(const Pending& pending, const std::optional<LiveSample>& unit) noexcept
{
    try {
        if (unit) {
            const auto length = static_cast<std::uint32_t>(unit->data.size());
            Buffer bytes(length);
            bytes.Length(length);
            std::memcpy(bytes.data(), unit->data.data(), length);
            const auto sample = MediaStreamSample::CreateFromBuffer(bytes, Time(unit->pts));
            sample.DecodeTimestamp(Time(unit->dts));
            sample.Duration(Time(unit->duration));
            sample.KeyFrame(unit->keyFrame);
            sample.Discontinuous(unit->discontinuous);
            pending.request.Sample(sample);
        }
    } catch (...) {}
    try { pending.deferral.Complete(); } catch (...) {}
}

void LiveInput::Finish(std::wstring error)
{
    std::deque<Pending> video, audio;
    {
        std::lock_guard lock(mutex_);
        error_ = std::move(error);
        done_ = true;
        video.swap(video_.requests);
        audio.swap(audio_.requests);
    }
    ready_.notify_all();
    for (const auto& pending : video)
        Supply(pending, std::nullopt);
    for (const auto& pending : audio)
        Supply(pending, std::nullopt);
}

std::optional<double> LiveInput::BufferSeconds(double position) const
{
    if (!samples_)
        return transport_.BufferedSeconds(position);
    std::lock_guard lock(mutex_);
    const auto end = format_ && format_->hasAudio ? (std::min)(video_.end, audio_.end) : video_.end;
    return (std::max)(0.0, static_cast<double>(end) / TsFrequency - position);
}

std::wstring LiveInput::Error() const
{
    std::lock_guard lock(mutex_);
    return error_;
}

}
