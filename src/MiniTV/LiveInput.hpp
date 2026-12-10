#pragma once

#include "TransportStream.hpp"
#include <condition_variable>
#include <future>
#include <memory>
#include <mutex>
#include <winrt/Windows.Media.Core.h>

namespace minitv {

class LiveInput : public std::enable_shared_from_this<LiveInput> {
public:
    LiveInput(std::wstring address, PlaybackOptions options, bool samples);
    void Start(std::shared_future<void> previous);
    void Stop() { stop_.request_stop(); }
    std::shared_future<void> Completion() const { return completion_; }
    winrt::Windows::Media::Core::MediaSource Open(std::stop_token stop);
    std::uint64_t BytesReceived() const { return bytes_.load(std::memory_order_relaxed); }
    std::optional<double> BufferSeconds(double position) const;
    std::wstring Error() const;

private:
    using Request = winrt::Windows::Media::Core::MediaStreamSourceSampleRequest;
    using Deferral = winrt::Windows::Media::Core::MediaStreamSourceSampleRequestDeferral;

    struct Format {
        LiveVideoFormat video;
        bool hevc{}, hasAudio{};
        std::int64_t duration{};
        std::optional<LiveAudioFormat> audio;
    };
    struct Pending {
        Request request{nullptr};
        Deferral deferral{nullptr};
    };
    struct Track {
        std::deque<LiveSample> samples;
        std::deque<Pending> requests;
        std::int64_t end{};
    };

    static winrt::fire_and_forget Run(std::shared_ptr<LiveInput> input, std::shared_future<void> previous);
    void Pump(const PacketSink& write);
    void Serve();
    void Consume(Packet data);
    void Queue(Track& track, LiveSample sample);
    void RequestSample(const Request& request) noexcept;
    static void Supply(const Pending& pending, const std::optional<LiveSample>& unit) noexcept;
    void Finish(std::wstring error);

    std::wstring address_;
    PlaybackOptions options_;
    bool samples_;
    Socket listener_;
    std::string path_;
    Uri relay_{nullptr};
    std::stop_source stop_;
    std::promise<void> finished_;
    std::shared_future<void> completion_{finished_.get_future().share()};
    TransportStream transport_;
    LiveTsReader reader_;
    std::atomic<std::uint64_t> bytes_{};
    mutable std::mutex mutex_;
    std::condition_variable_any ready_;
    std::optional<Format> format_;
    Track video_, audio_;
    size_t queueBytes_{};
    std::wstring error_;
    bool done_{};
};

}
