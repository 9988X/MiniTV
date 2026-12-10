#pragma once

#include "Network.hpp"
#include <array>
#include <atomic>
#include <deque>

namespace minitv {

inline constexpr size_t TsPacketSize = 188;
inline constexpr std::int64_t TsFrequency = 90'000;
inline constexpr std::int64_t TsWrap = std::int64_t{1} << 33;
inline constexpr double RefillRate = 0.94;

double NextLiveRate(double current, std::optional<double> seconds);
int ReadBig16(Packet bytes);
int PacketPid(Packet packet);

class TransportStream {
public:
    void Push(Packet data, const PacketSink& write);
    void Flush(const PacketSink& write);
    Packet ProgramMap() const { return programMap_; }
    std::optional<double> BufferedSeconds(double position) const;

private:
    bool FindTables(Packet data);
    bool ReadProgram(Packet entries);
    void ObserveClocks(Packet data);
    void ObserveClock(Packet packet);
    void InvalidateClock();

    std::optional<Bytes> startup_{std::in_place};
    Clock::time_point firstData_{};
    size_t inspected_{};
    std::optional<size_t> patOffset_, pmtOffset_;
    int program_{}, pmtPid_{}, clockPid_{-1};
    Bytes programMap_;
    std::array<std::uint8_t, TsPacketSize> partial_{};
    size_t partialSize_{};
    std::int64_t lastClock_{};
    std::atomic<std::int64_t> clockSpan_{-1};
};

struct LiveVideoFormat {
    std::uint32_t width{}, height{};
    bool interlaced{};
    bool operator==(const LiveVideoFormat&) const = default;
    static std::optional<LiveVideoFormat> Read(Packet sps, bool hevc);
};

struct LiveAudioFormat {
    bool adts{};
    std::uint32_t sampleRate{}, channels{}, bitrate{};
    int frameBytes{}, mode{};
    bool operator==(const LiveAudioFormat&) const = default;
    std::int64_t Duration() const { return (adts ? 1024 : 1152) * TsFrequency / sampleRate; }
    static LiveAudioFormat Read(Packet data, bool adts);
};

struct LiveSample {
    Bytes data;
    std::int64_t pts{}, dts{}, duration{};
    bool keyFrame{}, discontinuous{};
};

// Timestamped access units for the single-program TS formats handled by MediaStreamSource.
class LiveTsReader {
public:
    using SampleSink = std::function<void(LiveSample)>;
    LiveTsReader(SampleSink video, SampleSink audio);
    void Push(Packet data, Packet programMap);
    bool IsHevc() const { return hevc_; }
    bool HasAudio() const { return audioPes_.has_value(); }
    std::int64_t VideoDuration() const { return duration_; }
    const auto& VideoFormat() const { return videoFormat_; }
    const auto& AudioFormat() const { return audioFormat_; }

private:
    struct Pes {
        Pes(int pid, size_t maximum) : pid(pid), maximum(maximum) {}
        void Append(Packet data);
        void Reset();
        void Discard();
        std::int64_t Unwrap(std::int64_t raw, std::int64_t origin);

        int pid, counter{-1};
        size_t maximum;
        bool started{}, discontinuous{true};
        std::optional<std::int64_t> previous;
        std::int64_t time{};
        Bytes data;
    };

    void SetTracks(Packet map);
    void PushPacket(Packet packet);
    void PushVideo(Pes& track, Packet previous, Packet next);
    void PushAudio(Pes& track, Packet packet);
    void EmitAudio(LiveSample sample, Pes& track);

    SampleSink video_, audio_;
    std::optional<Pes> videoPes_, audioPes_;
    std::optional<LiveVideoFormat> videoFormat_;
    std::optional<LiveAudioFormat> audioFormat_;
    std::array<std::uint8_t, TsPacketSize> partial_{};
    size_t partialSize_{};
    std::deque<LiveSample> leadingAudio_;
    bool hevc_{}, adts_{}, needsKey_{true};
    std::optional<std::int64_t> origin_;
    std::int64_t firstVideoPts_{}, duration_{3600};
};

}
