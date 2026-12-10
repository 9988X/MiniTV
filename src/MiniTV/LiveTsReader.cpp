#include "TransportStream.hpp"

#include <algorithm>

namespace minitv {

class Bits {
public:
    explicit Bits(Packet data) : data_(data) {}
    bool Valid() const { return position_ <= data_.size() * 8; }
    bool Flag() { return Read(1) == 1; }
    void Skip(size_t count) { position_ += count; }
    int Read(size_t count)
    {
        const auto end = position_ + count;
        if (end > data_.size() * 8) {
            position_ = end;
            return 0;
        }
        int value = 0;
        while (position_ < end) {
            value = (value << 1) | (data_[position_ / 8] >> (7 - position_ % 8) & 1);
            ++position_;
        }
        return value;
    }
    int Unsigned()
    {
        int zeros = 0;
        while (zeros < 20 && !Flag() && Valid())
            ++zeros;
        if (Valid() && zeros < 20)
            return (1 << zeros) - 1 + Read(zeros);
        position_ = data_.size() * 8 + 1;
        return 0;
    }
    int Signed()
    {
        const auto code = Unsigned();
        return (code & 1) ? (code + 1) / 2 : -(code / 2);
    }

private:
    Packet data_;
    size_t position_{};
};

static std::optional<LiveVideoFormat> Size(Bits& bits, int width, int height, int chroma, bool interlaced)
{
    if (bits.Flag()) {
        const auto x = chroma == 1 || chroma == 2 ? 2 : 1;
        const auto y = (chroma == 1 ? 2 : 1) * (interlaced ? 2 : 1);
        const auto left = bits.Unsigned();
        const auto right = bits.Unsigned();
        const auto top = bits.Unsigned();
        const auto bottom = bits.Unsigned();
        width -= x * (left + right);
        height -= y * (top + bottom);
    }
    if (!bits.Valid() || width <= 0 || width > 8192 || height <= 0 || height > 8192)
        return {};
    return LiveVideoFormat{static_cast<std::uint32_t>(width), static_cast<std::uint32_t>(height), interlaced};
}

static std::optional<LiveVideoFormat> AvcSize(Bits& bits)
{
    constexpr int highProfiles[] = {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135, 144};
    const auto profile = bits.Read(8);
    bits.Skip(16);
    bits.Unsigned(); // seq_parameter_set_id
    int chroma = 1;
    if (std::ranges::find(highProfiles, profile) != std::end(highProfiles)) {
        chroma = bits.Unsigned();
        if (chroma > 3)
            return {};
        const auto separateColours = chroma == 3 && bits.Flag();
        bits.Unsigned(); // bit_depth_luma_minus8
        bits.Unsigned(); // bit_depth_chroma_minus8
        bits.Skip(1);
        if (bits.Flag()) {
            for (int list = 0; list < (chroma == 3 ? 12 : 8); ++list) {
                if (!bits.Flag())
                    continue;
                int scale = 8;
                for (int i = 0; i < (list < 6 ? 16 : 64) && scale != 0; ++i)
                    scale = (scale + bits.Signed()) & 255;
            }
        }
        if (separateColours)
            chroma = 0;
    }
    bits.Unsigned(); // log2_max_frame_num_minus4
    const auto order = bits.Unsigned();
    if (order > 2)
        return {};
    if (order == 0)
        bits.Unsigned();
    if (order == 1) {
        bits.Skip(1);
        bits.Signed();
        bits.Signed();
        const auto count = bits.Unsigned();
        if (count > 255)
            return {};
        for (int i = 0; i < count; ++i)
            bits.Signed();
    }
    bits.Unsigned(); // max_num_ref_frames
    bits.Skip(1);
    const auto width = (bits.Unsigned() + 1) * 16;
    const auto mapHeight = (bits.Unsigned() + 1) * 16;
    const auto frameOnly = bits.Flag();
    if (!frameOnly)
        bits.Skip(1);
    bits.Skip(1);
    return Size(bits, width, mapHeight * (frameOnly ? 1 : 2), chroma, !frameOnly);
}

static std::optional<LiveVideoFormat> HevcSize(Bits& bits)
{
    bits.Skip(4);
    const auto subLayers = bits.Read(3);
    if (subLayers > 6)
        return {};
    bits.Skip(1 + 96); // sps_temporal_id_nesting_flag and general_profile_tier_level
    std::array<int, 6> flags{};
    for (int i = 0; i < subLayers; ++i)
        flags[i] = bits.Read(2);
    if (subLayers > 0)
        bits.Skip((8 - subLayers) * 2);
    for (int i = 0; i < subLayers; ++i)
        bits.Skip(((flags[i] & 2) ? 88 : 0) + ((flags[i] & 1) ? 8 : 0));

    bits.Unsigned(); // sps_seq_parameter_set_id
    auto chroma = bits.Unsigned();
    if (chroma > 3)
        return {};
    if (chroma == 3 && bits.Flag())
        chroma = 0;
    const auto width = bits.Unsigned();
    const auto height = bits.Unsigned();
    return Size(bits, width, height, chroma, false);
}

std::optional<LiveVideoFormat> LiveVideoFormat::Read(Packet sps, bool hevc)
{
    std::array<std::uint8_t, 1024> rbsp{};
    size_t length = 0;
    int zeros = 0;
    for (auto value : sps) {
        if (length == rbsp.size())
            break;
        if (zeros == 2 && value == 3) {
            zeros = 0;
            continue;
        }
        rbsp[length++] = value;
        zeros = value == 0 ? zeros + 1 : 0;
    }
    Bits bits(Packet(rbsp).first(length));
    return hevc ? HevcSize(bits) : AvcSize(bits);
}

LiveAudioFormat LiveAudioFormat::Read(Packet data, bool adts)
{
    constexpr std::uint32_t aacRates[] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
    constexpr std::uint32_t mp2Rates[] = {44100, 48000, 32000};
    constexpr std::uint32_t mp2Bitrates[] = {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384};
    if (adts && data.size() >= 7 && data[0] == 0xff && (data[1] & 0xf6) == 0xf0 && (data[6] & 3) == 0) {
        const unsigned rate = (data[2] >> 2) & 15;
        const unsigned channels = ((data[2] & 1) << 2) | (data[3] >> 6);
        const auto size = ((data[3] & 3) << 11) | (data[4] << 3) | (data[5] >> 5);
        if (rate < std::size(aacRates) && channels > 0 && size > ((data[1] & 1) ? 7 : 9) && static_cast<size_t>(size) <= data.size())
            return {true, aacRates[rate], channels == 7 ? 8u : channels, 0, size, 0};
    }
    if (!adts && data.size() >= 4 && data[0] == 0xff && (data[1] & 0xfe) == 0xfc) {
        const unsigned rate = (data[2] >> 2) & 3;
        const unsigned bitrate = data[2] >> 4;
        const auto mode = data[3] >> 6;
        if (rate < std::size(mp2Rates) && bitrate > 0 && bitrate < std::size(mp2Bitrates)) {
            const auto hz = mp2Rates[rate];
            const auto bps = mp2Bitrates[bitrate] * 1000;
            const auto size = static_cast<int>(144 * bps / hz) + ((data[2] >> 1) & 1);
            if (static_cast<size_t>(size) <= data.size())
                return {false, hz, mode == 3 ? 1u : 2u, bps, size, mode};
        }
    }
    Fail(L"直播音频需要由系统 MPEG-TS 媒体源处理。");
}

static constexpr std::array<std::uint8_t, 3> StartCode{0, 0, 1};

static std::int64_t Difference(std::int64_t then, std::int64_t origin)
{
    return ((then - origin + TsWrap / 2) & (TsWrap - 1)) - TsWrap / 2;
}

static bool ReadTimestamp(Packet data, std::int64_t& stamp)
{
    stamp = (std::int64_t(data[0]) & 14) << 29 | std::int64_t(data[1]) << 22 | (std::int64_t(data[2]) & 254) << 14 |
        std::int64_t(data[3]) << 7 | std::int64_t(data[4]) >> 1;
    return (data[0] & data[2] & data[4] & 1) == 1;
}

static bool Timestamps(Packet data, std::int64_t& pts, std::int64_t& dts)
{
    if (data.size() < 14 || !std::ranges::equal(data.first(3), StartCode) || (data[6] & 0xc0) != 0x80 ||
        (data[7] & 0x80) == 0 || data[8] < 5 || !ReadTimestamp(data.subspan(9), pts))
        return false;
    dts = pts;
    return (data[7] & 0x40) == 0 || (data.size() >= 19 && data[8] >= 10 && ReadTimestamp(data.subspan(14), dts));
}

static Packet Elementary(Packet data, std::int64_t& pts, std::int64_t& dts)
{
    if (!Timestamps(data, pts, dts))
        return {};
    const auto start = static_cast<size_t>(9 + data[8]);
    const auto length = ReadBig16(data.subspan(4));
    const auto end = length > 0 ? static_cast<size_t>(length + 6) : data.size();
    return start < end && end <= data.size() ? data.subspan(start, end - start) : Packet{};
}

LiveTsReader::LiveTsReader(SampleSink video, SampleSink audio) : video_(std::move(video)), audio_(std::move(audio)) {}

void LiveTsReader::Push(Packet data, Packet map)
{
    if (data.empty())
        return;
    if (!videoPes_)
        SetTracks(map);
    if (partialSize_) {
        const auto take = (std::min)(TsPacketSize - partialSize_, data.size());
        std::copy_n(data.begin(), take, partial_.begin() + partialSize_);
        partialSize_ += take;
        if (partialSize_ < TsPacketSize)
            return;
        PushPacket(partial_);
        data = data.subspan(take);
    }
    while (data.size() >= TsPacketSize) {
        PushPacket(data.first(TsPacketSize));
        data = data.subspan(TsPacketSize);
    }
    std::ranges::copy(data, partial_.begin());
    partialSize_ = data.size();
}

void LiveTsReader::SetTracks(Packet map)
{
    if (map.size() < 16)
        Fail(L"直播需要由系统 MPEG-TS 媒体源识别节目表。");
    auto descriptor = static_cast<size_t>(12 + (ReadBig16(map.subspan(10)) & 0xfff));
    const auto entries = map.first(map.size() - 4);
    while (descriptor + 5 <= entries.size()) {
        const auto entry = entries.subspan(descriptor);
        const auto pid = ReadBig16(entry.subspan(1)) & 0x1fff;
        descriptor += 5 + (ReadBig16(entry.subspan(3)) & 0xfff);
        if ((entry[0] == 0x1b || entry[0] == 0x24) && !videoPes_) {
            hevc_ = entry[0] == 0x24;
            videoPes_.emplace(pid, 8 * 1024 * 1024);
        } else if ((entry[0] == 0x03 || entry[0] == 0x04 || entry[0] == 0x0f) && !audioPes_) {
            adts_ = entry[0] == 0x0f;
            audioPes_.emplace(pid, 64 * 1024);
        } else {
            Fail(L"直播轨道需要由系统 MPEG-TS 媒体源处理。");
        }
    }
    if (!videoPes_ || descriptor != entries.size() || (audioPes_ && videoPes_->pid == audioPes_->pid))
        Fail(L"无法从 MPEG-TS 节目表读取低延迟播放轨道。");
}

void LiveTsReader::PushPacket(Packet packet)
{
    if (packet[0] != 0x47)
        Fail(L"MPEG-TS 数据包未对齐。");
    const auto pid = PacketPid(packet);
    const auto video = pid == videoPes_->pid;
    auto pes = video ? &*videoPes_ : audioPes_ && pid == audioPes_->pid ? &*audioPes_ : nullptr;
    if (!pes)
        return;
    if (packet[3] & 0xc0)
        Fail(L"低延迟播放需要未加扰的直播数据。");
    const bool adaptation = (packet[3] & 0x20) != 0;
    const auto offset = static_cast<size_t>(adaptation ? 5 + packet[4] : 4);
    const bool carriesPayload = (packet[3] & 0x10) != 0;
    const auto counter = packet[3] & 15;
    const bool gap = (packet[1] & 0x80) || offset > TsPacketSize ||
        (adaptation && packet[4] > 0 && (packet[5] & 0x80));
    if (carriesPayload && pes->counter == counter && !gap)
        return;
    if (gap || (carriesPayload && pes->counter >= 0 && counter != ((pes->counter + 1) & 15))) {
        pes->Discard();
        if (video)
            needsKey_ = true;
    }
    if (!carriesPayload || offset >= TsPacketSize || (packet[1] & 0x80))
        return;
    pes->counter = counter;
    const auto payload = packet.subspan(offset);
    if (packet[1] & 0x40) {
        if (video && !pes->data.empty())
            PushVideo(*pes, pes->data, payload);
        pes->Reset();
        pes->started = true;
    }
    pes->Append(payload);
    if (!video && pes->data.size() >= 6) {
        const auto expected = static_cast<size_t>(6 + ReadBig16(Packet(pes->data).subspan(4)));
        if (expected > 6 && pes->data.size() >= expected) {
            PushAudio(*pes, Packet(pes->data).first(expected));
            pes->Reset();
        }
    }
}

void LiveTsReader::PushVideo(Pes& track, Packet previous, Packet next)
{
    std::int64_t rawPts{}, rawDts{};
    auto payload = Elementary(previous, rawPts, rawDts);
    if (payload.empty()) {
        needsKey_ = true;
        return;
    }
    bool key = false, hasPps = false, hasVps = !hevc_;
    int pictures = 0;
    std::optional<LiveVideoFormat> candidate;
    const size_t header = hevc_ ? 2 : 1;
    auto start = std::search(payload.begin(), payload.end(), StartCode.begin(), StartCode.end());
    while (payload.end() - start >= static_cast<std::ptrdiff_t>(3 + header)) {
        const auto body = start + 3;
        const auto type = hevc_ ? (*body >> 1) & 63 : *body & 31;
        start = std::search(body, payload.end(), StartCode.begin(), StartCode.end());
        const auto length = static_cast<size_t>(start - body);
        if (type == (hevc_ ? 33 : 7) && length > header)
            candidate = LiveVideoFormat::Read(Packet(body, length).subspan(header), hevc_);
        hasPps |= type == (hevc_ ? 34 : 8);
        hasVps |= hevc_ && type == 32;
        // AVC first_mb_in_slice and HEVC first_slice_segment_in_pic_flag mark the start of a picture.
        if ((hevc_ ? type < 32 : type == 1 || type == 2 || type == 5) && length > header && (body[header] & 0x80)) {
            ++pictures;
            const auto& format = candidate ? candidate : videoFormat_;
            if (pictures > (format && format->interlaced ? 2 : 1))
                Fail(L"同一 MPEG-TS 媒体包中的多个画面需要由系统解封装。");
            if (pictures == 1)
                key = hevc_ ? type >= 16 && type <= 21 : type == 5;
        }
        // The search starts at the NAL header, which may itself be zero for HEVC.
        if (start == body)
            start = std::search(body + header, payload.end(), StartCode.begin(), StartCode.end());
    }
    if (!pictures || (needsKey_ && (!key || !hasPps || !hasVps || !candidate)))
        return;
    if (candidate && videoFormat_ && *candidate != *videoFormat_)
        Fail(L"直播视频参数在播放中发生变化。");
    if (!videoFormat_)
        videoFormat_ = candidate;
    if (!videoFormat_)
        return;
    const auto discontinuous = needsKey_;
    needsKey_ = false;
    if (!origin_) {
        origin_ = rawDts;
        firstVideoPts_ = Difference(rawPts, rawDts);
        while (!leadingAudio_.empty()) {
            EmitAudio(std::move(leadingAudio_.front()), *audioPes_);
            leadingAudio_.pop_front();
        }
    }
    const auto dts = track.Unwrap(rawDts, *origin_);
    const auto pts = dts + Difference(rawPts, rawDts);
    std::int64_t nextPts{}, nextDts{};
    if (Timestamps(next, nextPts, nextDts)) {
        const auto duration = Difference(nextDts, rawDts);
        if (duration >= 450 && duration <= 18'000)
            duration_ = duration;
    }
    if (pts >= firstVideoPts_ && dts >= 0)
        video_({Bytes(payload.begin(), payload.end()), pts, dts, duration_, key, discontinuous});
}

void LiveTsReader::PushAudio(Pes& track, Packet packet)
{
    std::int64_t pts{}, dts{};
    auto payload = Elementary(packet, pts, dts);
    if (payload.empty())
        return;
    auto discontinuous = track.discontinuous;
    track.discontinuous = false;
    std::int64_t samples = 0;
    while (!payload.empty()) {
        const auto format = LiveAudioFormat::Read(payload, adts_);
        if (audioFormat_ && (audioFormat_->sampleRate != format.sampleRate || audioFormat_->channels != format.channels))
            Fail(L"直播音频参数在播放中发生变化。");
        if (!audioFormat_)
            audioFormat_ = format;
        const auto stamp = (pts + samples * (adts_ ? 1024 : 1152) * TsFrequency / format.sampleRate) & (TsWrap - 1);
        const auto frame = payload.first(format.frameBytes);
        LiveSample sample{Bytes(frame.begin(), frame.end()), stamp, stamp, format.Duration(), true, discontinuous};
        if (!origin_) {
            if (leadingAudio_.size() == 32)
                leadingAudio_.pop_front();
            leadingAudio_.push_back(std::move(sample));
        } else {
            EmitAudio(std::move(sample), track);
        }
        payload = payload.subspan(format.frameBytes);
        discontinuous = false;
        ++samples;
    }
}

void LiveTsReader::EmitAudio(LiveSample sample, Pes& track)
{
    sample.pts = sample.dts = track.Unwrap(sample.pts, *origin_);
    if (sample.pts >= firstVideoPts_)
        audio_(std::move(sample));
}

void LiveTsReader::Pes::Append(Packet part)
{
    if (!started)
        return;
    if (data.size() + part.size() > maximum)
        Fail(L"MPEG-TS 媒体包过大。");
    data.insert(data.end(), part.begin(), part.end());
}

void LiveTsReader::Pes::Reset()
{
    started = false;
    data.clear();
}

void LiveTsReader::Pes::Discard()
{
    Reset();
    counter = -1;
    discontinuous = true;
}

std::int64_t LiveTsReader::Pes::Unwrap(std::int64_t raw, std::int64_t origin)
{
    const auto delta = Difference(raw, previous.value_or(origin));
    if (previous && (delta < -TsFrequency || delta > 5 * TsFrequency))
        Fail(L"直播时间戳发生跳变。");
    previous = raw;
    return time += delta;
}

}
