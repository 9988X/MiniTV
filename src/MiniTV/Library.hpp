#pragma once

#include <chrono>
#include <cstdint>
#include <filesystem>
#include <optional>
#include <span>
#include <stop_token>
#include <string>
#include <unordered_map>
#include <vector>
#include <winrt/Windows.Foundation.h>

namespace minitv {

using Bytes = std::vector<std::uint8_t>;
using Uri = winrt::Windows::Foundation::Uri;
using Clock = std::chrono::steady_clock;
using WallClock = std::chrono::system_clock;

struct PlaybackOptions {
    std::wstring userAgent, referer;
    bool operator==(const PlaybackOptions&) const = default;
};

struct Channel {
    int number{};
    std::wstring name, address, group, logo, guideId;
    PlaybackOptions headers{};
    bool operator==(const Channel&) const = default;
};

struct PlaylistSource {
    std::wstring address, name;
    std::vector<Channel> channels;
    std::wstring guideUrl;
};

struct Library {
    std::vector<PlaylistSource> sources;
    std::wstring activeAddress;
    std::vector<std::wstring> favorites, history;
    std::wstring guideUrl;
    bool preferGuideName{};
    PlaybackOptions playback;

    const PlaylistSource* ActiveSource() const;
    void Import(PlaylistSource source, bool activate);
    void Remove(std::wstring_view address);
    void Watch(const Channel& channel);

    static Library Load(const std::filesystem::path& path);
    void Save(const std::filesystem::path& path) const;
};

std::wstring Trim(std::wstring_view text);
std::wstring Lower(std::wstring_view text);
std::optional<int> Decimal(std::wstring_view text);
Uri TryUri(std::wstring_view value, const Uri& base = nullptr);
Uri WebUri(std::wstring_view value, const Uri& base = nullptr);
Uri FileUri(std::wstring_view path);
std::wstring FilePath(const Uri& uri);
std::wstring UriName(const Uri& uri);
bool IsHls(const Uri& uri);
bool IsHttpTs(const Uri& uri);
std::wstring DecodePlaylist(std::span<const std::uint8_t> bytes, std::wstring_view charset = {});
PlaylistSource ParsePlaylist(std::wstring_view text, const Uri& origin, std::wstring name);
PlaylistSource LoadPlaylist(std::wstring address, const PlaybackOptions& options, std::stop_token stop);

struct Programme {
    WallClock::time_point start;
    std::optional<WallClock::time_point> stop;
    std::wstring title;
};

struct Schedule {
    const Programme* current{};
    const Programme* next{};
    const Programme* later{};
};

class ProgrammeGuide {
public:
    static ProgrammeGuide Parse(std::span<const std::uint8_t> data, std::stop_token stop = {});
    static ProgrammeGuide Load(const Uri& uri, const PlaybackOptions& options, std::stop_token stop);
    Schedule At(const Channel& channel, WallClock::time_point time, bool preferName) const;
    size_t ChannelCount() const { return schedules_.size(); }

private:
    std::unordered_map<std::wstring, std::vector<Programme>> schedules_;
    std::unordered_map<std::wstring, std::wstring> names_;
};

std::optional<WallClock::time_point> ParseProgrammeTime(std::wstring_view text);
std::wstring DisplayTime(WallClock::time_point time);

}
