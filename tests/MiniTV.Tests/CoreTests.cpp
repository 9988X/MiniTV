#include "TransportStream.hpp"

#include <algorithm>
#include <fstream>
#include <iostream>
#include <source_location>
#include <stdexcept>

using namespace minitv;
using namespace std::chrono;

static void Require(bool condition, std::source_location where = std::source_location::current())
{
    if (!condition)
        throw std::runtime_error(std::string(where.file_name()) + ":" + std::to_string(where.line()));
}

static Bytes Join(std::initializer_list<Packet> parts)
{
    Bytes data;
    for (const auto part : parts)
        data.insert(data.end(), part.begin(), part.end());
    return data;
}

static Bytes Hex(std::string_view text)
{
    Bytes data;
    for (size_t i = 0; i < text.size(); i += 2)
        data.push_back(static_cast<std::uint8_t>(std::stoi(std::string(text.substr(i, 2)), nullptr, 16)));
    return data;
}

static void Playlists()
{
    auto source = ParsePlaylist(LR"(#EXTM3U x-tvg-url="guides/tv.xml.gz"
#EXTINF:-1 tvg-id="007" group-title="新闻,直播" tvg-logo="logos/1.png",新闻直播
stream/main.m3u8
#EXTINF:-1,综合
#EXTGRP:央视
http://streams.test/live?options=a,b
)", Uri(L"https://iptv.test/list/channels.m3u"), L"channels.m3u");
    Require(source.guideUrl == L"https://iptv.test/list/guides/tv.xml.gz");
    Require(source.channels.size() == 2);
    Require(source.channels[0] == Channel{1, L"新闻直播", L"https://iptv.test/list/stream/main.m3u8", L"新闻,直播",
        L"https://iptv.test/list/logos/1.png", L"007"});
    Require(source.channels[1] == Channel{2, L"综合", L"http://streams.test/live?options=a,b", L"央视", {}, {}});

    const auto aptv = ParsePlaylist(LR"(#EXTM3U x-tvg-url="https://epg.test/tv.xml.gz,https://epg.test/tv.xml" catchup="append"
#EXT-X-APP APTV
#EXT-X-APTV-TYPE remote
#EXT-X-SUB-URL https://iptv.test/list.m3u
#EXT-X-APTV-LATENCY: FALSE
#EXTINF:-1 tvg-id="CCTV1" group-title="央视IPV4" http-user-agent="AptvPlayer-UA" http-referer="https://tv.test/",CCTV1
http://streams.test/live.php?id=CCTV1
#EXTINF:-1 group-title="历年春晚",春晚1983
https://streams.test/1983.mp4
)", Uri(L"https://iptv.test/list.m3u"), L"list.m3u");
    Require(aptv.guideUrl == L"https://epg.test/tv.xml.gz");
    Require(aptv.channels.size() == 2);
    Require(aptv.channels[0] == Channel{1, L"CCTV1", L"http://streams.test/live.php?id=CCTV1", L"央视IPV4", {}, L"CCTV1",
        {L"AptvPlayer-UA", L"https://tv.test/"}});
    Require(aptv.channels[1] == Channel{2, L"春晚1983", L"https://streams.test/1983.mp4", L"历年春晚", {}, {}});

    const std::string gbk = "\xd1\xeb\xca\xd3,#genre#\r\nCCTV1 \xd7\xdb\xba\xcf,udp://239.1.1.1:8000#rtp://@239.1.1.2:8000";
    const auto grouped = ParsePlaylist(DecodePlaylist({reinterpret_cast<const std::uint8_t*>(gbk.data()), gbk.size()}),
        Uri(L"file:///C:/live.txt"), L"live.txt");
    Require(grouped.channels.size() == 2);
    Require(grouped.channels[0] == Channel{1, L"CCTV1 综合", L"udp://@239.1.1.1:8000", L"央视", {}, {}});
    Require(grouped.channels[1] == Channel{2, L"CCTV1 综合·线路2", L"rtp://@239.1.1.2:8000", L"央视", {}, {}});

    const auto hls = ParsePlaylist(L"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nvideo.ts\n#EXT-X-ENDLIST",
        Uri(L"http://iptv.test/hd.m3u8"), L"hd.m3u8");
    Require(hls.channels.size() == 1 && hls.channels.front().address == L"http://iptv.test/hd.m3u8");
    const auto master = ParsePlaylist(L"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nvideo.m3u8",
        Uri(L"http://iptv.test/master.m3u8"), L"master.m3u8");
    Require(master.channels.size() == 1 && master.channels.front().address == L"http://iptv.test/master.m3u8");
    const auto local = ParsePlaylist(L"#EXTINF:-1,样片\n录制.ts", FileUri(L"C:\\TV\\列表.m3u"), L"列表.m3u");
    Require(local.channels.size() == 1 && FilePath(Uri(local.channels.front().address)) == L"C:\\TV\\录制.ts");
    Require(ParsePlaylist(L"#EXTINF:-1,样片\nfile:///C:/TV/录制.ts", Uri(L"https://iptv.test/list.m3u"), L"list.m3u").channels.empty());

    Require(NormalizeDatagram(L"UDP://@:7000") == L"udp://@:7000");
    Require(NormalizeDatagram(L"rtp://192.0.2.1@239.1.1.1:8000") == L"rtp://192.0.2.1@239.1.1.1:8000");
    Require(NormalizeDatagram(L"udp://[ff15::1]:7000") == L"udp://@[ff15::1]:7000");
    Require(NormalizeDatagram(L"udp://@:65536").empty());
}

static void Programmes()
{
    constexpr std::string_view xml = R"(<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE tv SYSTEM "xmltv.dtd">
<tv>
 <channel id="1"><display-name>CCTV-1</display-name></channel>
 <programme channel="1" start="20261209170000 +0800" stop="20261209180000 +0800"><title>新闻</title></programme>
 <programme channel="1" start="20261209100000 Z" stop="20261209110000Z"><title>纪录片</title></programme>
</tv>)";
    const auto guide = ProgrammeGuide::Parse({reinterpret_cast<const std::uint8_t*>(xml.data()), xml.size()});
    const auto time = sys_days(2026y / December / 9) + 9h + 30min;
    const Channel id{1, L"频道一", L"http://iptv.test/1.ts", L"央视", {}, L"001"};
    auto name = id;
    name.name = L"央视１综合高清";
    name.guideId.clear();
    const auto schedule = guide.At(id, time, false);
    Require(schedule.current && schedule.current->title == L"新闻" && schedule.next && schedule.next->title == L"纪录片");
    Require(guide.At(name, time, true).current == schedule.current);
    Require(guide.At(name, time + 30min, true).current == schedule.next);
    Require(ParseProgrammeTime(L"2026-12-09 12:30 +08:00") == sys_days(2026y / December / 9) + 4h + 30min);
    Require(ParseProgrammeTime(L"20261209020000-0530") == sys_days(2026y / December / 9) + 7h + 30min);
}

static void LibraryMigration()
{
    wchar_t temporary[MAX_PATH]{};
    Require(GetTempPathW(MAX_PATH, temporary) > 0);
    GUID id{};
    winrt::check_hresult(CoCreateGuid(&id));
    const auto folder = std::filesystem::path(temporary) / winrt::to_hstring(id).c_str();
    std::filesystem::create_directory(folder);
    const auto path = folder / L"library.json";
    try {
        std::ofstream(path, std::ios::binary) << R"({"Sources":[{"Address":"http://iptv.test/list.m3u","Name":"节目","Channels":[{"Number":1,"Name":"综合","Address":"http://iptv.test/stream.ts","Group":"央视","Logo":null,"GuideId":null}],"GuideUrl":null}],"ActiveAddress":"http://iptv.test/list.m3u","Favorites":["http://iptv.test/stream.ts"],"History":[],"GuideUrl":"","PreferGuideName":true,"Playback":{"UserAgent":"旧客户端","Referer":"https://iptv.test/"}})";
        auto state = Library::Load(path);
        Require(state.ActiveSource() && state.ActiveSource()->name == L"节目");
        Require(state.ActiveSource()->guideUrl.empty() && state.preferGuideName && state.playback.userAgent == L"旧客户端");
        auto refreshed = *state.ActiveSource();
        Require(refreshed.channels[0].headers == PlaybackOptions{});
        state.Watch(refreshed.channels[0]);
        refreshed.channels[0].name = L"综合高清";
        refreshed.channels[0].headers = {L"AptvPlayer-UA", L"https://iptv.test/channel"};
        state.Import(std::move(refreshed), false);
        state.Save(path);
        const auto loaded = Library::Load(path);
        Require(loaded.ActiveSource() && loaded.ActiveSource()->channels[0].name == L"综合高清");
        Require(loaded.ActiveSource()->channels[0].headers == PlaybackOptions{L"AptvPlayer-UA", L"https://iptv.test/channel"});
        Require(loaded.favorites == std::vector<std::wstring>{L"http://iptv.test/stream.ts"} && loaded.history == loaded.favorites);
        state.Remove(state.activeAddress);
        state.Save(path);
        Require(Library::Load(path).activeAddress.empty());
    } catch (...) {
        DeleteFileW(path.c_str());
        RemoveDirectoryW(folder.c_str());
        throw;
    }
    DeleteFileW(path.c_str());
    RemoveDirectoryW(folder.c_str());
}

static void NetworkFormats()
{
    auto packet = Hex("b1a10001000000010000000200000003bede000100000000");
    Bytes body(188);
    body[0] = 0x47;
    const Bytes padding{0, 0, 3};
    packet = Join({packet, body, padding});
    Require(std::ranges::equal(RtpPayload(packet, 33), body));
    Require(RtpPayload(packet, 96).empty());
    Require(RtpPayload(Packet(packet).first(19), 33).empty());
    const auto track = ParseSdp(L"v=0\r\na=control:*\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 MP2T/90000\r\na=control:trackID=1\r\n");
    Require(track.payload == 96 && track.control == L"trackID=1" && track.aggregate == L"*");
    Require(ParseSdp(L"v=0\r\nm=video 0 RTP/AVP 33\r\n").payload == 33);
    Require(NextLiveRate(1, 0.666) == RefillRate && NextLiveRate(RefillRate, .667) == RefillRate);
    Require(NextLiveRate(1, .75) == 1 && NextLiveRate(RefillRate, 1) == 1 && NextLiveRate(RefillRate, {}) == 1);
}

static Bytes TsPacket(int pid, Packet payload, int counter = 0)
{
    Bytes packet(188, 0xff);
    packet[0] = 0x47;
    packet[1] = static_cast<std::uint8_t>(0x40 | pid >> 8);
    packet[2] = static_cast<std::uint8_t>(pid);
    packet[3] = static_cast<std::uint8_t>(0x10 | counter);
    std::ranges::copy(payload, packet.begin() + 4);
    return packet;
}

static Bytes Table(int pid, Bytes section)
{
    std::uint32_t crc = 0xffffffff;
    for (auto value : section) {
        crc ^= static_cast<std::uint32_t>(value) << 24;
        for (int bit = 0; bit < 8; ++bit)
            crc = (crc << 1) ^ ((crc & 0x80000000) ? 0x04c11db7u : 0u);
    }
    section.insert(section.begin(), 0);
    for (int shift : {24, 16, 8, 0})
        section.push_back(static_cast<std::uint8_t>(crc >> shift));
    return TsPacket(pid, section);
}

static Bytes Pcr(int pid, std::int64_t time, bool discontinuous = false)
{
    auto packet = TsPacket(pid, {});
    packet[1] &= 0x1f;
    packet[3] = 0x20;
    packet[4] = 183;
    packet[5] = discontinuous ? 0x90 : 0x10;
    for (int i = 0; i < 4; ++i)
        packet[6 + i] = static_cast<std::uint8_t>(time >> (25 - 8 * i));
    packet[10] = static_cast<std::uint8_t>(((time & 1) << 7) | 0x7e);
    packet[11] = 0;
    return packet;
}

static void TransportPackets()
{
    const auto pat = Table(0, Hex("00b00d0001c100000001e200"));
    const auto pmt = Table(0x200, Hex("02b0120001c10000e201f00024e201f000"));
    const auto video = TsPacket(0x201, Hex("000001e00000808000"));
    const auto next = TsPacket(0x201, Hex("000001e00000808000"), 1);
    const auto expected = Join({pat, pmt, video, next});
    for (const bool pmtFirst : {false, true}) {
        const auto data = pmtFirst ? Join({video, pmt, pat, next}) : Join({video, pat, pmt, next});
        TransportStream transport;
        Bytes output;
        const PacketSink write = [&](Packet part) { output.insert(output.end(), part.begin(), part.end()); };
        transport.Push(Packet(data).first(203), write);
        transport.Push(Packet(data).subspan(203, 167), write);
        transport.Push(Packet(data).subspan(370), write);
        transport.Flush(write);
        Require(output == expected);

        transport.Push(Pcr(0x202, 10'000), write);
        transport.Push(Pcr(0x201, TsWrap - 45'000), write);
        transport.Push(Pcr(0x202, 12'000), write);
        const auto wrap = Pcr(0x201, 90'000);
        transport.Push(Packet(wrap).first(7), write);
        transport.Push(Packet(wrap).subspan(7), write);
        Require(transport.BufferedSeconds(0.5) == 1.0 && transport.BufferedSeconds(2) == 0);
        transport.Push(Pcr(0x201, 99'000, true), write);
        Require(!transport.BufferedSeconds(0));
    }
    TransportStream transport;
    Bytes output;
    const PacketSink write = [&](Packet part) { output.insert(output.end(), part.begin(), part.end()); };
    const auto unrecognised = Join({video, next, Hex("4742")});
    transport.Push(unrecognised, write);
    transport.Flush(write);
    Require(output == unrecognised && !transport.BufferedSeconds(0));
}

static Bytes Map(int videoType = 0x1b, int audioType = 0)
{
    auto map = Hex("02b0000001c10000e101f00000e101f000");
    map[12] = static_cast<std::uint8_t>(videoType);
    if (audioType) {
        const Bytes audio{static_cast<std::uint8_t>(audioType), 0xe1, 2, 0xf0, 0};
        map.insert(map.end(), audio.begin(), audio.end());
    }
    map.resize(map.size() + 4);
    return map;
}

static void WriteTimestamp(std::span<std::uint8_t> bytes, std::int64_t value, int kind)
{
    bytes[0] = static_cast<std::uint8_t>(kind | ((value >> 29) & 14) | 1);
    bytes[1] = static_cast<std::uint8_t>(value >> 22);
    bytes[2] = static_cast<std::uint8_t>(((value >> 14) & 254) | 1);
    bytes[3] = static_cast<std::uint8_t>(value >> 7);
    bytes[4] = static_cast<std::uint8_t>((value << 1) | 1);
}

static Bytes Pes(int pid, std::int64_t pts, std::int64_t dts, Packet data, int& counter)
{
    auto pes = Hex("000001e0000080c00a00000000000000000000");
    pes[3] = pid == 0x101 ? 0xe0 : 0xc0;
    const auto size = pes.size() + data.size() - 6;
    pes[4] = static_cast<std::uint8_t>(size >> 8);
    pes[5] = static_cast<std::uint8_t>(size);
    WriteTimestamp(std::span(pes).subspan(9), pts, 0x30);
    WriteTimestamp(std::span(pes).subspan(14), dts, 0x10);
    pes.insert(pes.end(), data.begin(), data.end());
    Bytes stream;
    for (size_t offset = 0; offset < pes.size(); offset += 184) {
        const auto count = (std::min)(size_t{184}, pes.size() - offset);
        auto packet = TsPacket(pid, {}, counter++ & 15);
        packet[1] = static_cast<std::uint8_t>((offset == 0 ? 0x40 : 0) | pid >> 8);
        if (count < 184) {
            packet[3] |= 0x20;
            packet[4] = static_cast<std::uint8_t>(183 - count);
            if (packet[4])
                packet[5] = 0;
        }
        std::copy_n(pes.begin() + offset, count, packet.end() - count);
        stream.insert(stream.end(), packet.begin(), packet.end());
    }
    return stream;
}

static void LiveSamples()
{
    constexpr int videoPid = 0x101, audioPid = 0x102;
    const auto avc = Hex("000000016742C01EDA0280BFE5C044000003000400000300C83C58BA800000000168CE3C80");
    const auto idr = Hex("000001658002");
    const auto predicted = Hex("000001418003");
    const auto key = Join({avc, idr});
    std::vector<LiveSample> video, audio;
    auto makeReader = [&] {
        video.clear();
        audio.clear();
        return LiveTsReader([&](auto sample) { video.push_back(std::move(sample)); },
                            [&](auto sample) { audio.push_back(std::move(sample)); });
    };

    int v = 0, a = 0;
    auto reader = makeReader();
    Bytes mp2(384);
    std::ranges::copy(Hex("fffd8400"), mp2.begin());
    const auto packet = Join({Pes(videoPid, TsWrap - 4500, TsWrap - 4500, predicted, v),
        Pes(audioPid, TsWrap - 1800, TsWrap - 1800, Join({mp2, mp2}), a),
        Pes(videoPid, TsWrap - 900, TsWrap - 900, key, v), Pes(videoPid, 6300, 2700, predicted, v),
        Pes(videoPid, 2700, 6300, predicted, v)});
    reader.Push(Packet(packet).first(213), Map(0x1b, 0x03));
    reader.Push(Packet(packet).subspan(213), {});
    Require(reader.VideoFormat() == LiveVideoFormat{640, 360, false});
    Require(video.size() == 2 && video[0].data == key && video[0].pts == 0 && video[0].dts == 0 &&
        video[0].duration == 3600 && video[0].keyFrame && video[0].discontinuous && video[1].pts == 7200 && video[1].dts == 3600);
    Require(audio.size() == 1 && audio[0].pts == 1260 && audio[0].duration == 2160 &&
        reader.AudioFormat()->sampleRate == 48'000 && reader.AudioFormat()->channels == 2);

    reader = makeReader();
    v = 0;
    const auto fields = Join({Hex("0000000167640028ACD94078044FDE0220000003002000000643E2C5B2C00000000168FBA3CB22C0"), idr, predicted});
    reader.Push(Pes(videoPid, 9000, 9000, fields, v), Map());
    reader.Push(Pes(videoPid, 12'600, 12'600, predicted, v), {});
    Require(reader.VideoFormat() == LiveVideoFormat{1920, 1080, true});
    Require(video.size() == 1 && video[0].keyFrame && video[0].data == fields);

    reader = makeReader();
    v = 0;
    const auto dropped = Pes(videoPid, 9000, 9000, Join({key, Bytes(300)}), v);
    reader.Push(Packet(dropped).first(188), Map());
    reader.Push(Pes(videoPid, 12'600, 12'600, key, v), {});
    reader.Push(Pes(videoPid, 16'200, 16'200, predicted, v), {});
    Require(video.size() == 1 && video[0].data == key && video[0].discontinuous);

    reader = makeReader();
    bool rejected = false;
    try { reader.Push(Pes(videoPid, 9000, 9000, idr, v), Map(2)); }
    catch (const winrt::hresult_error&) { rejected = true; }
    Require(rejected);

    const auto hevc = Hex("0102200000030090000003000003005AA0078200887DB6595952930BC05A848904820000030002000003003210");
    Require(LiveVideoFormat::Read(hevc, true) == LiveVideoFormat{960, 540, false});
    Require(!LiveVideoFormat::Read(Packet(hevc).first(4), true));

    reader = makeReader();
    v = a = 0;
    const auto adts = Hex("fff14c80013ffc0102");
    reader.Push(Pes(videoPid, 9000, 9000, key, v), Map(0x1b, 0x0f));
    reader.Push(Pes(videoPid, 12'600, 12'600, predicted, v), {});
    reader.Push(Pes(audioPid, 9000, 9000, Join({adts, adts}), a), {});
    Require(reader.AudioFormat() == LiveAudioFormat{true, 48'000, 2, 0, 9, 0});
    Require(audio.size() == 2 && audio[0].pts == 0 && audio[1].pts == 1920 && audio[0].data == adts && audio[1].data == adts);
}

int main()
{
    MtaApartment apartment;
    const std::pair<const char*, void(*)()> tests[] = {{"playlists", Playlists}, {"XMLTV", Programmes},
        {"library migration", LibraryMigration}, {"RTP, SDP and rate adaptation", NetworkFormats},
        {"transport packets", TransportPackets}, {"live samples", LiveSamples}};
    int failures = 0;
    for (const auto& [name, test] : tests) {
        try {
            test();
            std::cout << "PASS " << name << '\n';
        } catch (const winrt::hresult_error& error) {
            ++failures;
            std::cerr << "FAIL " << name << ": " << winrt::to_string(error.message()) << '\n';
        } catch (const std::exception& error) {
            ++failures;
            std::cerr << "FAIL " << name << ": " << error.what() << '\n';
        }
    }
    return failures ? 1 : 0;
}
