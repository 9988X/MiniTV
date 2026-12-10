#include "TransportStream.hpp"

#include <algorithm>
#include <condition_variable>
#include <cwctype>
#include <format>
#include <mutex>
#include <thread>
#include <winrt/Windows.Networking.h>
#include <winrt/Windows.Networking.Sockets.h>
#include <winrt/Windows.Security.Cryptography.h>
#include <winrt/Windows.Security.Cryptography.Core.h>

namespace minitv {
using namespace std::chrono_literals;
using namespace winrt::Windows::Networking;
using namespace winrt::Windows::Networking::Sockets;
using namespace winrt::Windows::Security::Cryptography;
using namespace winrt::Windows::Security::Cryptography::Core;
using namespace winrt::Windows::Storage::Streams;

static std::vector<std::wstring_view> Words(std::wstring_view text)
{
    std::vector<std::wstring_view> words;
    while (!text.empty()) {
        const auto start = text.find_first_not_of(L" \t");
        if (start == text.npos)
            break;
        text.remove_prefix(start);
        const auto end = text.find_first_of(L" \t");
        words.push_back(text.substr(0, end));
        text.remove_prefix(end == text.npos ? text.size() : end + 1);
    }
    return words;
}

RtspTrack ParseSdp(std::wstring_view text)
{
    struct Track {
        std::vector<int> payloads;
        std::unordered_map<int, std::wstring> codecs;
        std::wstring control;
    };
    std::wstring aggregate;
    std::vector<Track> tracks;
    while (!text.empty()) {
        const auto end = text.find(L'\n');
        const auto line = Trim(text.substr(0, end));
        text.remove_prefix(end == text.npos ? text.size() : end + 1);
        const auto tag = Lower(std::wstring_view(line).substr(0, 10));
        if (tag.starts_with(L"m=")) {
            auto& track = tracks.emplace_back();
            const auto fields = Words(std::wstring_view(line).substr(2));
            for (size_t i = 3; i < fields.size(); ++i) {
                const auto number = Decimal(fields[i]);
                if (number && *number <= 127)
                    track.payloads.push_back(*number);
            }
        } else if (tag == L"a=control:") {
            (tracks.empty() ? aggregate : tracks.back().control) = Trim(std::wstring_view(line).substr(10));
        } else if (!tracks.empty() && tag.starts_with(L"a=rtpmap:")) {
            const auto fields = Words(std::wstring_view(line).substr(9));
            if (fields.size() >= 2) {
                if (const auto number = Decimal(fields[0]))
                    tracks.back().codecs[*number] = Lower(fields[1].substr(0, fields[1].find(L'/')));
            }
        }
    }
    for (const auto& track : tracks) {
        for (const auto number : track.payloads) {
            const auto codec = track.codecs.find(number);
            if (codec == track.codecs.end() ? number == 33 :
                codec->second == L"mp2t" || codec->second == L"mpeg-ts" || codec->second == L"mpeg2-ts")
                return {number, track.control, aggregate};
        }
    }
    Fail(L"RTSP 节目没有 MPEG-TS（MP2T）轨道。");
}

static std::unordered_map<std::wstring, std::wstring> DigestFields(std::wstring_view text)
{
    std::unordered_map<std::wstring, std::wstring> fields;
    while (!text.empty()) {
        const auto start = text.find_first_not_of(L", \t");
        if (start == text.npos)
            break;
        text.remove_prefix(start);
        const auto equal = text.find(L'=');
        if (equal == text.npos)
            break;
        auto key = Lower(Trim(text.substr(0, equal)));
        text.remove_prefix(equal + 1);
        const auto value = text.find_first_not_of(L" \t");
        if (value == text.npos)
            break;
        text.remove_prefix(value);
        std::wstring field;
        if (text.front() == L'"') {
            text.remove_prefix(1);
            size_t length = 0;
            while (length < text.size() && text[length] != L'"') {
                if (text[length] == L'\\' && length + 1 < text.size())
                    ++length;
                field += text[length++];
            }
            text.remove_prefix((std::min)(length + 1, text.size()));
        } else {
            const auto end = text.find_first_of(L", \t");
            field = text.substr(0, end);
            text.remove_prefix(end == text.npos ? text.size() : end);
        }
        fields.try_emplace(std::move(key), std::move(field));
    }
    return fields;
}

static std::wstring Quote(std::wstring_view value)
{
    std::wstring quoted;
    for (const auto c : value) {
        if (c == L'\\' || c == L'"')
            quoted += L'\\';
        quoted += c;
    }
    return quoted;
}

static std::wstring Authorization(std::wstring_view challenge, const Uri& credentials,
    std::wstring_view method, std::wstring_view target, unsigned count)
{
    const auto user = std::wstring(Uri::UnescapeComponent(credentials.UserName()));
    const auto password = std::wstring(Uri::UnescapeComponent(credentials.Password()));
    if (Lower(challenge.substr(0, 6)) == L"basic ") {
        const auto data = CryptographicBuffer::ConvertStringToBinary(user + L":" + password, BinaryStringEncoding::Utf8);
        return L"Authorization: Basic " + std::wstring(CryptographicBuffer::EncodeToBase64String(data)) + L"\r\n";
    }
    if (Lower(challenge.substr(0, 7)) != L"digest " || std::ranges::any_of(user, [](wchar_t c) { return iswcntrl(c); }))
        return {};
    auto fields = DigestFields(challenge.substr(7));
    if (!fields.contains(L"realm") || !fields.contains(L"nonce"))
        return {};
    const auto& realm = fields.at(L"realm");
    const auto& nonce = fields.at(L"nonce");
    const auto algorithm = fields.contains(L"algorithm") ? Lower(fields.at(L"algorithm")) : L"md5";
    if (algorithm != L"md5" && algorithm != L"md5-sess" && algorithm != L"sha-256" && algorithm != L"sha-256-sess")
        return {};
    const bool session = algorithm.ends_with(L"-sess");
    const bool md5 = algorithm.starts_with(L"md5");
    const bool hasQop = fields.contains(L"qop");
    if (hasQop) {
        auto offered = fields.at(L"qop");
        std::ranges::replace(offered, L',', L' ');
        const auto values = Words(offered);
        if (std::ranges::none_of(values, [](auto value) { return Lower(value) == L"auth"; }))
            return {};
    }
    const auto provider = HashAlgorithmProvider::OpenAlgorithm(md5 ? HashAlgorithmNames::Md5() : HashAlgorithmNames::Sha256());
    auto hash = [&](std::wstring_view text) {
        const auto bytes = CryptographicBuffer::ConvertStringToBinary(text, BinaryStringEncoding::Utf8);
        return Lower(CryptographicBuffer::EncodeToHexString(provider.HashData(bytes)));
    };
    const auto cnonce = Lower(CryptographicBuffer::EncodeToHexString(CryptographicBuffer::GenerateRandom(12)));
    const auto nc = std::format(L"{:08x}", count);
    auto a1 = hash(user + L":" + realm + L":" + password);
    if (session)
        a1 = hash(a1 + L":" + nonce + L":" + cnonce);
    const auto a2 = hash(std::wstring(method) + L":" + std::wstring(target));
    const auto digest = hash(a1 + L":" + nonce + (hasQop ? L":" + nc + L":" + cnonce + L":auth" : L"") + L":" + a2);
    const auto label = md5 ? (session ? L"MD5-sess" : L"MD5") : (session ? L"SHA-256-sess" : L"SHA-256");
    auto header = std::format(L"Authorization: Digest username=\"{}\", realm=\"{}\", nonce=\"{}\", uri=\"{}\", algorithm={}, response=\"{}\"",
        Quote(user), Quote(realm), Quote(nonce), Quote(target), label, digest);
    if (hasQop)
        header += L", qop=auth, nc=" + nc;
    if (hasQop || session)
        header += L", cnonce=\"" + cnonce + L"\"";
    if (const auto opaque = fields.find(L"opaque"); opaque != fields.end())
        header += L", opaque=\"" + Quote(opaque->second) + L"\"";
    return header + L"\r\n";
}

struct Response {
    int code{};
    std::unordered_map<std::wstring, std::wstring> headers;
    std::wstring body;

    std::wstring Header(std::wstring_view name) const
    {
        const auto entry = headers.find(std::wstring(name));
        return entry == headers.end() ? L"" : entry->second;
    }

    void RequireSuccess(std::wstring_view method) const
    {
        if (code < 200 || code >= 300)
            Fail(std::format(L"RTSP {} 返回 {}。", method, code));
    }
};

static std::wstring Target(const Uri& address)
{
    auto host = std::wstring(address.Host());
    if (host.find(L':') != host.npos && !host.starts_with(L'['))
        host = L"[" + host + L"]";
    const auto scheme = std::wstring(address.SchemeName());
    auto result = scheme + L"://" + host;
    if (const auto port = address.Port(); port > 0 && port != (scheme == L"rtsps" ? 322 : 554))
        result += L":" + std::to_wstring(port);
    result += address.Path();
    result += address.Query();
    return result;
}

class Wire {
public:
    Wire(const StreamSocket& socket, std::wstring userAgent, Uri credentials)
        : input_(socket.InputStream()), output_(socket.OutputStream()), agent_(std::move(userAgent)),
          credentials_(std::move(credentials)) {}

    Response Request(std::wstring_view method, const Uri& target, std::wstring_view headers, std::stop_token stop)
    {
        Send(method, target, headers, stop);
        auto response = ReadReply(FirstReplyByte(stop), stop);
        if (response.code == 401 && credentials_ && !credentials_.UserName().empty()) {
            if (auto auth = response.Header(L"www-authenticate"); !auth.empty()) {
                challenge_ = std::move(auth);
                nonceCount_ = 0;
                Send(method, target, headers, stop);
                response = ReadReply(FirstReplyByte(stop), stop);
            }
        }
        return response;
    }

    void Send(std::wstring_view method, const Uri& address, std::wstring_view headers, std::stop_token stop)
    {
        CheckStopped(stop);
        const auto target = Target(address);
        const auto auth = challenge_.empty() ? L"" : Authorization(challenge_, credentials_, method, target, ++nonceCount_);
        const auto request = std::format(L"{} {} RTSP/1.0\r\nCSeq: {}\r\nUser-Agent: {}\r\n{}{}\r\n", method, target,
            ++sequence_, agent_.empty() ? L"MiniTV/1.0 (Windows)" : agent_, headers, auth);
        const auto bytes = CryptographicBuffer::ConvertStringToBinary(request, BinaryStringEncoding::Utf8);
        if (Wait(output_.WriteAsync(bytes), stop) != bytes.Length())
            Fail(L"无法发送完整的 RTSP 请求。");
    }

    void ReadPackets(int channel, int payload, const PacketSink& write, std::stop_token stop)
    {
        while (!stop.stop_requested()) {
            const auto first = Byte(stop);
            if (first == '$') {
                const auto [found, frame] = ReadFrame(stop);
                if (found == channel) {
                    const auto data = RtpPayload(frame, payload);
                    if (!data.empty())
                        write(data);
                }
            } else {
                ReadReply(first, stop);
            }
        }
    }

private:
    void Fill(std::stop_token stop)
    {
        auto received = Wait(input_.ReadAsync(buffer_, buffer_.Capacity(), InputStreamOptions::Partial), stop);
        buffered_ = std::move(received);
        cursor_ = 0;
        if (!buffered_.Length())
            Fail(L"RTSP 服务器断开了连接。");
    }

    std::uint8_t Byte(std::stop_token stop)
    {
        if (!buffered_ || cursor_ == buffered_.Length())
            Fill(stop);
        return buffered_.data()[cursor_++];
    }

    void Read(std::span<std::uint8_t> destination, std::stop_token stop)
    {
        while (!destination.empty()) {
            if (!buffered_ || cursor_ == buffered_.Length())
                Fill(stop);
            const auto take = (std::min)(destination.size(), static_cast<size_t>(buffered_.Length() - cursor_));
            std::copy_n(buffered_.data() + cursor_, take, destination.begin());
            cursor_ += static_cast<std::uint32_t>(take);
            destination = destination.subspan(take);
        }
    }

    std::pair<int, Packet> ReadFrame(std::stop_token stop)
    {
        const auto channel = Byte(stop);
        const auto high = Byte(stop);
        const auto length = high * 256 + Byte(stop);
        Read(std::span(packet_).first(length), stop);
        return {channel, Packet(packet_).first(length)};
    }

    std::uint8_t FirstReplyByte(std::stop_token stop)
    {
        auto first = Byte(stop);
        while (first == '$') {
            ReadFrame(stop);
            first = Byte(stop);
        }
        return first;
    }

    std::wstring Line(std::uint8_t first, std::stop_token stop)
    {
        std::wstring line;
        for (auto next = first; next != '\n'; next = Byte(stop)) {
            if (line.size() >= 8192)
                Fail(L"RTSP 响应行过长。");
            line.push_back(next);
        }
        if (!line.empty() && line.back() == L'\r')
            line.pop_back();
        return line;
    }

    Response ReadReply(std::uint8_t first, std::stop_token stop)
    {
        if (first == '\r')
            first = Byte(stop);
        if (first == '\n')
            first = Byte(stop);
        const auto status = Line(first, stop);
        const auto parts = Words(status);
        const auto code = parts.size() >= 2 ? Decimal(parts[1]) : std::nullopt;
        if (!code || !Lower(parts[0]).starts_with(L"rtsp/"))
            Fail(L"RTSP 响应格式无效。");
        Response response{*code, {}, {}};
        for (int i = 0; i < 64; ++i) {
            const auto line = Line(Byte(stop), stop);
            if (line.empty()) {
                if (!response.headers.contains(L"content-length"))
                    return response;
                const auto length = Decimal(response.Header(L"content-length"));
                if (!length || *length > 65'536)
                    Fail(L"RTSP 响应正文长度无效。");
                Bytes bytes(*length);
                Read(bytes, stop);
                if (*length)
                    response.body = DecodePlaylist(bytes, L"utf-8");
                return response;
            }
            const auto colon = line.find(L':');
            if (colon != line.npos && colon > 0 && std::ranges::none_of(line, [](auto c) { return c != L'\t' && iswcntrl(c); }))
                response.headers.try_emplace(Lower(std::wstring_view(line).substr(0, colon)), Trim(std::wstring_view(line).substr(colon + 1)));
        }
        Fail(L"RTSP 响应头过长。");
    }

    IInputStream input_;
    IOutputStream output_;
    std::wstring agent_;
    Uri credentials_;
    Buffer buffer_{16 * 1024};
    IBuffer buffered_{nullptr};
    std::array<std::uint8_t, 65'535> packet_{};
    std::uint32_t cursor_{};
    unsigned sequence_{}, nonceCount_{};
    std::wstring challenge_;
};

static bool IsRtsp(const Uri& uri)
{
    return uri && !uri.Host().empty() && (uri.SchemeName() == L"rtsp" || uri.SchemeName() == L"rtsps");
}

static Uri ControlAddress(const Uri& base, std::wstring_view control)
{
    if (control.empty() || control == L"*")
        return base;
    auto address = TryUri(control, base);
    if (!IsRtsp(address))
        Fail(L"RTSP 控制地址无效。");
    return address;
}

static void Receive(Wire& wire, const Uri& address, const Response& description, const PacketSink& write, std::stop_token stop)
{
    const auto sdp = ParseSdp(description.body);
    auto supplied = description.Header(L"content-base");
    if (supplied.empty())
        supplied = description.Header(L"content-location");
    auto base = TryUri(supplied, address);
    if (!IsRtsp(base))
        base = address;
    auto aggregate = ControlAddress(base, sdp.aggregate);
    const auto track = ControlAddress(base, sdp.control);
    constexpr auto transport = L"Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n";
    auto setup = wire.Request(L"SETUP", track, transport, stop);
    if (setup.code >= 400 && setup.code < 500 && !sdp.control.empty() && sdp.control != L"*" && !TryUri(sdp.control)) {
        auto basePath = Target(base);
        basePath.resize(basePath.size() - base.Query().size());
        if (!basePath.ends_with(L'/'))
            basePath += L'/';
        const auto appended = TryUri(basePath + sdp.control.substr(sdp.control.starts_with(L'/') ? 1 : 0));
        if (appended && appended.AbsoluteUri() != track.AbsoluteUri())
            setup = wire.Request(L"SETUP", appended, transport, stop);
    }
    setup.RequireSuccess(L"SETUP");
    auto session = setup.Header(L"session");
    session = Trim(std::wstring_view(session).substr(0, session.find(L';')));
    if (session.empty())
        Fail(L"RTSP 响应缺少会话编号。");
    auto interleaved = Lower(setup.Header(L"transport"));
    int channel = 0;
    if (const auto found = interleaved.find(L"interleaved="); found != interleaved.npos) {
        const auto channels = std::wstring_view(interleaved).substr(found + 12);
        channel = Decimal(channels.substr(0, channels.find_first_not_of(L"0123456789"))).value_or(0);
        if (channel > 255)
            channel = 0;
    }
    const auto headers = L"Session: " + session + L"\r\n";
    const auto playHeaders = headers + L"Range: npt=0.000-\r\n";
    std::exception_ptr failure;
    try {
        auto play = wire.Request(L"PLAY", aggregate, playHeaders, stop);
        if ((play.code == 404 || play.code == 454 || play.code == 459 || play.code == 460) && aggregate.AbsoluteUri() != address.AbsoluteUri()) {
            aggregate = address;
            play = wire.Request(L"PLAY", aggregate, playHeaders, stop);
        }
        if (play.code == 457)
            play = wire.Request(L"PLAY", aggregate, headers, stop);
        play.RequireSuccess(L"PLAY");

        std::jthread keepAlive([&](std::stop_token finished) {
            winrt::init_apartment();
            try {
                std::mutex mutex;
                std::unique_lock lock(mutex);
                std::condition_variable_any timer;
                while (!finished.stop_requested()) {
                    timer.wait_for(lock, finished, 15s, [] { return false; });
                    if (!finished.stop_requested())
                        wire.Send(L"OPTIONS", aggregate, headers, finished);
                }
            } catch (...) {}
            winrt::uninit_apartment();
        });
        wire.ReadPackets(channel, sdp.payload, write, stop);
    } catch (...) {
        failure = std::current_exception();
    }
    try {
        Deadline teardown(180ms);
        wire.Send(L"TEARDOWN", aggregate, headers, teardown.Token());
    } catch (...) {}
    if (failure)
        std::rethrow_exception(failure);
}

void PumpRtsp(const Uri& origin, const PlaybackOptions& options, const PacketSink& write, std::stop_token stop)
{
    auto address = origin;
    for (int hops = 0; hops <= 5; ++hops) {
        CheckStopped(stop);
        const auto tls = address.SchemeName() == L"rtsps";
        const auto port = address.Port() > 0 ? address.Port() : tls ? 322 : 554;
        auto host = std::wstring(address.Host());
        if (host.starts_with(L'[') && host.ends_with(L']'))
            host = host.substr(1, host.size() - 2);
        StreamSocket socket;
        socket.Control().NoDelay(true);
        Wait(socket.ConnectAsync(HostName(host), std::to_wstring(port), tls ? SocketProtectionLevel::Tls12 : SocketProtectionLevel::PlainSocket), stop);
        auto credentials = !address.UserName().empty() ? address : address.Host() == origin.Host() ? origin : nullptr;
        Wire wire(socket, options.userAgent, std::move(credentials));
        const auto description = wire.Request(L"DESCRIBE", address, L"Accept: application/sdp\r\n", stop);
        if (description.code == 301 || description.code == 302 || description.code == 307 || description.code == 308) {
            const auto next = TryUri(description.Header(L"location"), address);
            if (IsRtsp(next)) {
                address = next;
                continue;
            }
        }
        description.RequireSuccess(L"DESCRIBE");
        Receive(wire, address, description, write, stop);
        return;
    }
    Fail(L"RTSP 重定向次数过多。");
}

}
