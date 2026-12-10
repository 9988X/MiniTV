#pragma once

#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <objbase.h>

#include "Library.hpp"
#include <functional>
#include <winrt/Windows.Storage.Streams.h>
#include <winrt/Windows.Web.Http.h>

namespace minitv {

using Packet = std::span<const std::uint8_t>;
using PacketSink = std::function<void(Packet)>;

void CheckStopped(std::stop_token stop);
[[noreturn]] void Fail(std::wstring_view message);

// All synchronous WinRT waits run on background threads in the MTA.
template<typename Operation>
auto Wait(const Operation& operation, std::stop_token stop)
{
    std::stop_callback cancel(stop, [&operation]() noexcept {
        try { operation.Cancel(); } catch (...) {}
    });
    CheckStopped(stop);
    return operation.get();
}

struct MtaApartment {
    MtaApartment() { winrt::init_apartment(); }
    ~MtaApartment() { winrt::uninit_apartment(); }
};

class Deadline {
public:
    explicit Deadline(std::chrono::milliseconds time, std::stop_token parent = {});
    ~Deadline();
    std::stop_token Token() const { return stop_.get_token(); }

private:
    std::stop_source stop_;
    std::stop_callback<std::function<void()>> parent_;
    PTP_TIMER timer_;
};

using HttpClient = winrt::Windows::Web::Http::HttpClient;
using HttpResponse = winrt::Windows::Web::Http::HttpResponseMessage;
HttpClient CreateHttpClient(const PlaybackOptions& options);
HttpResponse GetHttp(const HttpClient& client, const Uri& uri, std::stop_token stop);
void ReadHttp(const HttpResponse& response, const PacketSink& write, std::stop_token stop);
Bytes ReadHttp(const HttpResponse& response, size_t limit, std::stop_token stop);
Bytes ReadFile(const std::filesystem::path& path, size_t limit, std::stop_token stop = {});

void InitSockets();
struct DatagramEndpoint {
    bool rtp{};
    std::wstring sender, host;
    int port{};
    sockaddr_storage address{};
    int addressLength{};
};
std::optional<DatagramEndpoint> ParseDatagram(std::wstring_view value);
std::wstring NormalizeDatagram(std::wstring_view value);
Packet RtpPayload(Packet packet, int type);
void PumpDatagrams(const DatagramEndpoint& endpoint, const PacketSink& write, std::stop_token stop);

class Socket {
public:
    Socket() = default;
    explicit Socket(SOCKET handle);
    ~Socket();
    Socket(Socket&& other) noexcept;
    Socket& operator=(Socket&& other) noexcept;
    SOCKET Get() const { return socket_; }
    void Nonblocking() const;
    void WaitReady(bool writing, std::stop_token stop, Clock::time_point deadline = Clock::time_point::max()) const;
    void Write(Packet data, std::stop_token stop) const;
    void Write(std::string_view text, std::stop_token stop) const;

private:
    SOCKET socket_{INVALID_SOCKET};
};

struct RtspTrack {
    int payload{};
    std::wstring control, aggregate;
};
RtspTrack ParseSdp(std::wstring_view description);
void PumpRtsp(const Uri& address, const PlaybackOptions& options, const PacketSink& write, std::stop_token stop);

}
