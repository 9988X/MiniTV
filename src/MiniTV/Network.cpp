#include "Network.hpp"

#include <array>
#include <cstring>
#include <fstream>
#include <memory>
#include <utility>
#include <winrt/Windows.Web.Http.Headers.h>

namespace minitv {
using namespace std::chrono_literals;
using namespace winrt::Windows::Storage::Streams;
using namespace winrt::Windows::Web::Http;

void CheckStopped(std::stop_token stop)
{
    if (stop.stop_requested())
        throw winrt::hresult_canceled();
}

void Fail(std::wstring_view message)
{
    throw winrt::hresult_error(E_FAIL, message);
}

Deadline::Deadline(std::chrono::milliseconds time, std::stop_token parent)
    : parent_(parent, [this] { stop_.request_stop(); }),
      timer_(CreateThreadpoolTimer([](PTP_CALLBACK_INSTANCE, void* context, PTP_TIMER) {
          static_cast<Deadline*>(context)->stop_.request_stop();
      }, this, nullptr))
{
    winrt::check_pointer(timer_);
    const auto due = static_cast<std::uint64_t>(-time.count() * 10000);
    FILETIME relative{static_cast<DWORD>(due), static_cast<DWORD>(due >> 32)};
    SetThreadpoolTimer(timer_, &relative, 0, 0);
}

Deadline::~Deadline()
{
    SetThreadpoolTimer(timer_, nullptr, 0, 0);
    WaitForThreadpoolTimerCallbacks(timer_, TRUE);
    CloseThreadpoolTimer(timer_);
}

HttpClient CreateHttpClient(const PlaybackOptions& options)
{
    HttpClient client;
    auto headers = client.DefaultRequestHeaders();
    headers.TryAppendWithoutValidation(L"User-Agent",
        options.userAgent.empty() ? L"MiniTV/1.0 (Windows)" : options.userAgent);
    if (!options.referer.empty())
        headers.TryAppendWithoutValidation(L"Referer", options.referer);
    return client;
}

HttpResponse GetHttp(const HttpClient& client, const Uri& uri, std::stop_token stop)
{
    auto response = Wait(client.GetAsync(uri, HttpCompletionOption::ResponseHeadersRead), stop);
    if (!response.IsSuccessStatusCode())
        Fail(L"服务器返回 HTTP " + std::to_wstring(static_cast<int>(response.StatusCode())) + L"。");
    return response;
}

void ReadHttp(const HttpResponse& response, const PacketSink& write, std::stop_token stop)
{
    auto source = Wait(response.Content().ReadAsInputStreamAsync(), stop);
    Buffer buffer(32 * 1024);
    while (!stop.stop_requested()) {
        auto data = Wait(source.ReadAsync(buffer, buffer.Capacity(), InputStreamOptions::Partial), stop);
        if (data.Length() == 0)
            break;
        write({data.data(), data.Length()});
    }
    CheckStopped(stop);
}

Bytes ReadHttp(const HttpResponse& response, size_t limit, std::stop_token stop)
{
    Bytes data;
    ReadHttp(response, [&](Packet part) {
        if (part.size() > limit - data.size())
            Fail(L"文件过大。");
        data.insert(data.end(), part.begin(), part.end());
    }, stop);
    return data;
}

Bytes ReadFile(const std::filesystem::path& path, size_t limit, std::stop_token stop)
{
    std::ifstream file(path, std::ios::binary);
    if (!file)
        Fail(L"无法打开文件。");
    std::array<std::uint8_t, 64 * 1024> buffer;
    Bytes data;
    while (file) {
        CheckStopped(stop);
        file.read(reinterpret_cast<char*>(buffer.data()), buffer.size());
        const auto count = static_cast<size_t>(file.gcount());
        if (count > limit - data.size())
            Fail(L"文件过大。");
        data.insert(data.end(), buffer.begin(), buffer.begin() + count);
    }
    if (file.bad())
        Fail(L"无法读取文件。");
    return data;
}

void InitSockets()
{
    static const int result = [] {
        WSADATA data{};
        return WSAStartup(MAKEWORD(2, 2), &data);
    }();
    if (result != 0)
        winrt::throw_hresult(HRESULT_FROM_WIN32(result));
}

static std::wstring Unbracket(std::wstring_view host)
{
    if (host.size() >= 2 && host.front() == L'[' && host.back() == L']')
        host = host.substr(1, host.size() - 2);
    return std::wstring(host);
}

std::optional<DatagramEndpoint> ParseDatagram(std::wstring_view value)
{
    const auto scheme = Lower(value.substr(0, 6));
    if (scheme != L"udp://" && scheme != L"rtp://")
        return {};
    value.remove_prefix(6);
    DatagramEndpoint result;
    result.rtp = scheme == L"rtp://";
    if (const auto at = value.find(L'@'); at != value.npos) {
        const auto sender = value.substr(0, at);
        const auto host = Unbracket(sender);
        if (host.find_first_not_of(L"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.:-%") != host.npos)
            return {};
        result.sender = sender;
        value.remove_prefix(at + 1);
    }
    const auto colon = value.rfind(L':');
    if (colon == value.npos)
        return {};
    const auto port = Decimal(value.substr(colon + 1));
    if (!port || *port <= 0 || *port > 65535)
        return {};
    result.port = *port;
    result.host = value.substr(0, colon);
    const bool ipv6 = result.host.starts_with(L'[') && result.host.ends_with(L']');
    if ((!ipv6 && result.host.find_first_not_of(L"0123456789.") != result.host.npos) ||
        (ipv6 && result.host.find_first_of(L" \t\r\n") != result.host.npos))
        return {};

    InitSockets();
    ADDRINFOW hints{};
    hints.ai_family = ipv6 ? AF_INET6 : AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    hints.ai_flags = AI_NUMERICHOST | AI_NUMERICSERV | AI_PASSIVE;
    const auto host = Unbracket(result.host);
    ADDRINFOW* entry{};
    if (GetAddrInfoW(host.empty() ? nullptr : host.c_str(), std::to_wstring(*port).c_str(), &hints, &entry) != 0)
        return {};
    result.addressLength = static_cast<int>(entry->ai_addrlen);
    std::memcpy(&result.address, entry->ai_addr, entry->ai_addrlen);
    FreeAddrInfoW(entry);
    return result;
}

std::wstring NormalizeDatagram(std::wstring_view value)
{
    const auto endpoint = ParseDatagram(value);
    if (!endpoint)
        return {};
    return (endpoint->rtp ? L"rtp://" : L"udp://") + endpoint->sender + L"@" + endpoint->host + L":" +
        std::to_wstring(endpoint->port);
}

Packet RtpPayload(Packet packet, int type)
{
    if (packet.size() < 12 || (packet[0] >> 6) != 2 || (packet[1] & 0x7f) != type)
        return {};
    size_t offset = 12 + (packet[0] & 15) * 4;
    if (packet[0] & 0x10) {
        if (offset + 4 > packet.size())
            return {};
        offset += 4 + 4 * (packet[offset + 2] * 256 + packet[offset + 3]);
    }
    size_t end = packet.size();
    if (packet[0] & 0x20) {
        if (packet.back() == 0 || packet.back() > end)
            return {};
        end -= packet.back();
    }
    return offset < end ? packet.subspan(offset, end - offset) : Packet{};
}

static void CheckSocket(int result)
{
    if (result == SOCKET_ERROR)
        winrt::throw_hresult(HRESULT_FROM_WIN32(WSAGetLastError()));
}

Socket::Socket(SOCKET handle) : socket_(handle)
{
    if (socket_ == INVALID_SOCKET)
        winrt::throw_hresult(HRESULT_FROM_WIN32(WSAGetLastError()));
}

Socket::~Socket()
{
    if (socket_ != INVALID_SOCKET)
        closesocket(socket_);
}

Socket::Socket(Socket&& other) noexcept : socket_(std::exchange(other.socket_, INVALID_SOCKET)) {}

Socket& Socket::operator=(Socket&& other) noexcept
{
    std::swap(socket_, other.socket_);
    return *this;
}

void Socket::Nonblocking() const
{
    u_long on = 1;
    CheckSocket(ioctlsocket(socket_, FIONBIO, &on));
}

void Socket::WaitReady(bool writing, std::stop_token stop, Clock::time_point deadline) const
{
    while (true) {
        CheckStopped(stop);
        const auto now = Clock::now();
        if (now >= deadline)
            winrt::throw_hresult(HRESULT_FROM_WIN32(ERROR_TIMEOUT));
        const auto delay = (std::min)(100ms, std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now));
        timeval timeout{0, static_cast<long>(delay.count() * 1000)};
        fd_set active{};
        FD_SET(socket_, &active);
        const auto count = select(0, writing ? nullptr : &active, writing ? &active : nullptr, nullptr, &timeout);
        CheckSocket(count);
        if (count > 0)
            return;
    }
}

void Socket::Write(Packet data, std::stop_token stop) const
{
    while (!data.empty()) {
        WaitReady(true, stop);
        const auto count = send(socket_, reinterpret_cast<const char*>(data.data()), static_cast<int>(data.size()), 0);
        if (count == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK)
            continue;
        CheckSocket(count);
        if (!count)
            Fail(L"媒体连接已关闭。");
        data = data.subspan(count);
    }
}

void Socket::Write(std::string_view text, std::stop_token stop) const
{
    Write({reinterpret_cast<const std::uint8_t*>(text.data()), text.size()}, stop);
}

static sockaddr_storage ResolveSender(std::wstring_view host, int family)
{
    ADDRINFOEXW hints{};
    hints.ai_family = family;
    hints.ai_socktype = SOCK_DGRAM;
    ADDRINFOEXW* result{};
    timeval timeout{3, 0};
    const auto name = Unbracket(host);
    if (GetAddrInfoExW(name.c_str(), nullptr, NS_DNS, nullptr, &hints, &result, &timeout, nullptr, nullptr, nullptr) != 0)
        Fail(L"无法解析组播源地址。");
    sockaddr_storage address{};
    std::memcpy(&address, result->ai_addr, result->ai_addrlen);
    FreeAddrInfoExW(result);
    return address;
}

static void SetOption(SOCKET socket, int level, int key, const auto& value)
{
    CheckSocket(setsockopt(socket, level, key, reinterpret_cast<const char*>(&value), sizeof(value)));
}

void PumpDatagrams(const DatagramEndpoint& endpoint, const PacketSink& write, std::stop_token stop)
{
    const auto family = endpoint.address.ss_family;
    const bool ipv6 = family == AF_INET6;
    const auto& group4 = reinterpret_cast<const sockaddr_in&>(endpoint.address);
    const auto& group6 = reinterpret_cast<const sockaddr_in6&>(endpoint.address);
    const bool multicast = ipv6 ? IN6_IS_ADDR_MULTICAST(&group6.sin6_addr) : IN_MULTICAST(ntohl(group4.sin_addr.s_addr));
    const auto sender = endpoint.sender.empty() ? sockaddr_storage{} : ResolveSender(endpoint.sender, family);
    CheckStopped(stop);

    Socket socket(::socket(family, SOCK_DGRAM, IPPROTO_UDP));
    const auto handle = socket.Get();
    SetOption(handle, SOL_SOCKET, SO_RCVBUF, 2 * 1024 * 1024);
    if (multicast)
        SetOption(handle, SOL_SOCKET, SO_REUSEADDR, TRUE);

    sockaddr_storage any{};
    if (ipv6) {
        auto& address = reinterpret_cast<sockaddr_in6&>(any);
        address.sin6_family = AF_INET6;
        address.sin6_port = htons(static_cast<u_short>(endpoint.port));
    } else {
        auto& address = reinterpret_cast<sockaddr_in&>(any);
        address.sin_family = AF_INET;
        address.sin_port = htons(static_cast<u_short>(endpoint.port));
    }
    CheckSocket(bind(handle, reinterpret_cast<const sockaddr*>(&any), endpoint.addressLength));
    if (multicast && ipv6) {
        const ipv6_mreq membership{group6.sin6_addr, group6.sin6_scope_id};
        SetOption(handle, IPPROTO_IPV6, IPV6_JOIN_GROUP, membership);
    } else if (multicast && sender.ss_family) {
        const ip_mreq_source membership{group4.sin_addr, reinterpret_cast<const sockaddr_in&>(sender).sin_addr, {}};
        SetOption(handle, IPPROTO_IP, IP_ADD_SOURCE_MEMBERSHIP, membership);
    } else if (multicast) {
        const ip_mreq membership{group4.sin_addr, {}};
        SetOption(handle, IPPROTO_IP, IP_ADD_MEMBERSHIP, membership);
    }

    socket.Nonblocking();
    std::array<std::uint8_t, 65'535> buffer;
    while (!stop.stop_requested()) {
        socket.WaitReady(false, stop);
        sockaddr_storage peer{};
        int length = sizeof(peer);
        const auto count = recvfrom(handle, reinterpret_cast<char*>(buffer.data()), static_cast<int>(buffer.size()), 0,
            reinterpret_cast<sockaddr*>(&peer), &length);
        if (count == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK)
            continue;
        CheckSocket(count);
        if (sender.ss_family) {
            if (ipv6 ? std::memcmp(&reinterpret_cast<const sockaddr_in6&>(peer).sin6_addr,
                                   &reinterpret_cast<const sockaddr_in6&>(sender).sin6_addr, sizeof(in6_addr)) != 0
                     : reinterpret_cast<const sockaddr_in&>(peer).sin_addr.s_addr !=
                       reinterpret_cast<const sockaddr_in&>(sender).sin_addr.s_addr)
                continue;
        }
        const Packet packet{buffer.data(), static_cast<size_t>(count)};
        const auto data = endpoint.rtp ? RtpPayload(packet, 33) : packet;
        if (!data.empty())
            write(data);
    }
}

}
