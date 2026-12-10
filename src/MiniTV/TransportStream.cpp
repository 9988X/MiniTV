#include "TransportStream.hpp"

#include <algorithm>

namespace minitv {
using namespace std::chrono_literals;

static constexpr size_t StartupBytes = 4 * 1024 * 1024;

double NextLiveRate(double current, std::optional<double> seconds)
{
    if (!seconds || *seconds >= 1)
        return 1;
    return *seconds < 0.667 ? RefillRate : current;
}

int ReadBig16(Packet bytes)
{
    return bytes[0] * 256 + bytes[1];
}

int PacketPid(Packet packet)
{
    return ReadBig16(packet.subspan(1)) & 0x1fff;
}

static Packet Section(Packet packet, int table, size_t minimum)
{
    if ((packet[1] & 0xc0) != 0x40 || (packet[3] & 0xd0) != 0x10)
        return {};
    const size_t payload = (packet[3] & 0x20) == 0 ? 4 : 5 + packet[4];
    if (payload >= TsPacketSize)
        return {};
    const auto offset = payload + 1 + packet[payload];
    if (offset > TsPacketSize - minimum || packet[offset] != table ||
        (packet[offset + 1] & 0x80) == 0 || (packet[offset + 5] & 1) == 0)
        return {};
    const auto length = static_cast<size_t>(3 + (ReadBig16(packet.subspan(offset + 1)) & 0xfff));
    if (length < minimum || offset + length > TsPacketSize)
        return {};
    const auto section = packet.subspan(offset, length);
    std::uint32_t crc = 0xffffffff;
    for (auto value : section) {
        crc ^= static_cast<std::uint32_t>(value) << 24;
        for (int bit = 0; bit < 8; ++bit)
            crc = (crc << 1) ^ ((crc & 0x80000000) != 0 ? 0x04c11db7u : 0);
    }
    return crc == 0 ? section : Packet{};
}

void TransportStream::Push(Packet data, const PacketSink& write)
{
    if (startup_) {
        if (firstData_ == Clock::time_point{})
            firstData_ = Clock::now();
        const auto take = (std::min)(data.size(), StartupBytes - startup_->size());
        const auto chunk = data.first(take);
        startup_->insert(startup_->end(), chunk.begin(), chunk.end());
        if (!FindTables(*startup_) && startup_->size() < StartupBytes && Clock::now() - firstData_ < 500ms)
            return;
        Flush(write);
        data = data.subspan(take);
    }
    if (!data.empty()) {
        write(data);
        ObserveClocks(data);
    }
}

void TransportStream::Flush(const PacketSink& write)
{
    if (!startup_)
        return;
    auto data = std::move(*startup_);
    startup_.reset();
    if (pmtOffset_) {
        // The first key frame can precede PAT and PMT on the wire.
        auto move = [&](size_t from, size_t to) {
            std::rotate(data.begin() + to, data.begin() + from, data.begin() + from + TsPacketSize);
        };
        move(*patOffset_, 0);
        move(*pmtOffset_ < *patOffset_ ? *pmtOffset_ + TsPacketSize : *pmtOffset_, TsPacketSize);
    }
    if (!data.empty()) {
        write(data);
        ObserveClocks(data);
    }
}

bool TransportStream::FindTables(Packet data)
{
    while (inspected_ + TsPacketSize <= data.size()) {
        const auto offset = inspected_;
        inspected_ += TsPacketSize;
        const auto packet = data.subspan(offset, TsPacketSize);
        if (packet[0] != 0x47)
            return true;
        const auto pid = PacketPid(packet);
        if (!patOffset_) {
            if (pid != 0)
                continue;
            const auto pat = Section(packet, 0, 12);
            if (pat.empty() || pat[6] != 0 || pat[7] != 0 || !ReadProgram(pat.subspan(8, pat.size() - 12)))
                return true;
            patOffset_ = offset;
            inspected_ = 0;
        } else if (pid == pmtPid_) {
            const auto pmt = Section(packet, 2, 16);
            if (!pmt.empty() && ReadBig16(pmt.subspan(3)) == program_ && pmt[6] == 0 && pmt[7] == 0) {
                pmtOffset_ = offset;
                programMap_.assign(pmt.begin(), pmt.end());
                const auto clock = ReadBig16(pmt.subspan(8)) & 0x1fff;
                clockPid_ = clock == 0x1fff ? -1 : clock;
            }
            return true;
        }
    }
    return false;
}

bool TransportStream::ReadProgram(Packet entries)
{
    if (entries.size() % 4 != 0)
        return false;
    for (size_t offset = 0; offset < entries.size(); offset += 4) {
        const auto number = ReadBig16(entries.subspan(offset));
        if (!number)
            continue;
        if (program_)
            return false;
        program_ = number;
        pmtPid_ = ReadBig16(entries.subspan(offset + 2)) & 0x1fff;
    }
    return program_ && pmtPid_ >= 0x10 && pmtPid_ < 0x1fff;
}

void TransportStream::ObserveClocks(Packet data)
{
    if (clockPid_ < 0)
        return;
    if (partialSize_) {
        const auto take = (std::min)(TsPacketSize - partialSize_, data.size());
        std::copy_n(data.begin(), take, partial_.begin() + partialSize_);
        partialSize_ += take;
        if (partialSize_ < TsPacketSize)
            return;
        ObserveClock(partial_);
        data = data.subspan(take);
    }
    while (clockPid_ >= 0 && data.size() >= TsPacketSize) {
        ObserveClock(data.first(TsPacketSize));
        data = data.subspan(TsPacketSize);
    }
    if (clockPid_ >= 0) {
        std::ranges::copy(data, partial_.begin());
        partialSize_ = data.size();
    }
}

void TransportStream::ObserveClock(Packet packet)
{
    if (packet[0] != 0x47) {
        InvalidateClock();
        return;
    }
    if (PacketPid(packet) != clockPid_ || (packet[1] & 0x80) || (packet[3] & 0x20) == 0 || packet[4] < 1 || packet[4] > 183)
        return;
    const auto span = clockSpan_.load(std::memory_order_relaxed);
    if (span >= 0 && (packet[5] & 0x80)) {
        InvalidateClock();
        return;
    }
    if (packet[4] < 7 || (packet[5] & 0x10) == 0)
        return;
    const auto clock = std::int64_t(packet[6]) << 25 | std::int64_t(packet[7]) << 17 | std::int64_t(packet[8]) << 9 |
        std::int64_t(packet[9]) << 1 | std::int64_t(packet[10]) >> 7;
    const auto delta = span < 0 ? 0 : (clock - lastClock_) & (TsWrap - 1);
    if (delta > 10 * TsFrequency) {
        InvalidateClock();
        return;
    }
    lastClock_ = clock;
    clockSpan_.store((std::max)(span, std::int64_t{0}) + delta, std::memory_order_relaxed);
}

void TransportStream::InvalidateClock()
{
    clockPid_ = -1;
    clockSpan_.store(-1, std::memory_order_relaxed);
}

std::optional<double> TransportStream::BufferedSeconds(double position) const
{
    const auto span = clockSpan_.load(std::memory_order_relaxed);
    if (span <= 0)
        return {};
    return (std::max)(0.0, static_cast<double>(span) / TsFrequency - position);
}

}
