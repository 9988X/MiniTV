#pragma once

#include "VideoView.hpp"
#include <future>

namespace minitv {

struct PlaybackDetails {
    std::wstring resolution, codec, frameRate, bitrate, audio, duration, startup, buffer;
    double rate{};
};

struct PlaybackUpdate {
    std::wstring status;
    bool canRetry{};
    std::optional<PlaybackDetails> details;
    bool connecting{};
};

class Playback {
public:
    static constexpr UINT EventMessage = WM_APP + 1;
    Playback(HWND window, HWND surface, std::function<void(PlaybackUpdate)> publish);
    ~Playback();
    void Change(const Channel& channel, const PlaybackOptions& options, Clock::time_point requestedAt);
    void Clear();
    void OnEvent(WPARAM generation, LPARAM kind);
    void Tick();
    static std::wstring TransportLabel(std::wstring_view address);

private:
    struct Attempt;
    void Start(Channel channel, PlaybackOptions options, Clock::time_point requestedAt, bool retry);
    static winrt::fire_and_forget Open(std::shared_ptr<Attempt> attempt);
    void Opened(const std::shared_ptr<Attempt>& attempt);
    void Frame(Attempt& attempt);
    void Stop();
    void FailAttempt(const Attempt& attempt, std::wstring error);
    static PlaybackDetails Describe(Attempt& attempt, Clock::time_point now);
    static std::optional<double> BufferSeconds(const Attempt& attempt, bool& estimated);
    static void ApplyRate(Attempt& attempt, double rate);

    HWND window_;
    VideoView video_;
    std::function<void(PlaybackUpdate)> publish_;
    std::shared_ptr<Attempt> active_;
    std::shared_future<void> previousInput_;
    WPARAM generation_{};
};

}
