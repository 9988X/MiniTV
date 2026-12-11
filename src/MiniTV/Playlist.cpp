#include "Network.hpp"

#include <algorithm>
#include <array>
#include <cwctype>
#include <mlang.h>
#include <shlwapi.h>
#include <winrt/Windows.Web.Http.Headers.h>

namespace minitv {

std::wstring Trim(std::wstring_view text)
{
    while (!text.empty() && iswspace(text.front()))
        text.remove_prefix(1);
    while (!text.empty() && iswspace(text.back()))
        text.remove_suffix(1);
    return std::wstring(text);
}

std::wstring Lower(std::wstring_view text)
{
    if (text.empty())
        return {};
    std::wstring result(text.size(), L'\0');
    const auto count = static_cast<int>(text.size());
    if (LCMapStringEx(LOCALE_NAME_INVARIANT, LCMAP_LOWERCASE, text.data(), count, result.data(), count, nullptr, nullptr, 0) == count)
        return result;
    return std::wstring(text);
}

std::optional<int> Decimal(std::wstring_view text)
{
    int value = 0;
    if (text.empty())
        return {};
    for (const auto c : text) {
        if (c < L'0' || c > L'9' || value > (INT_MAX - (c - L'0')) / 10)
            return {};
        value = value * 10 + (c - L'0');
    }
    return value;
}

Uri TryUri(std::wstring_view value, const Uri& base)
{
    if (value.empty() || std::ranges::any_of(value, [](wchar_t c) { return iswcntrl(c); }))
        return nullptr;
    try {
        if (base) {
            if (base.SchemeName() == L"file" && (value.starts_with(L"\\\\") ||
                (value.size() >= 3 && iswalpha(value[0]) && value[1] == L':' && (value[2] == L'\\' || value[2] == L'/'))))
                return FileUri(value);
            return base.CombineUri(value);
        }
        return Uri(value);
    } catch (const winrt::hresult_error&) {
        return nullptr;
    }
}

Uri WebUri(std::wstring_view value, const Uri& base)
{
    const auto uri = TryUri(value, base);
    if (uri && (uri.SchemeName() == L"http" || uri.SchemeName() == L"https") && !uri.Host().empty())
        return uri;
    return nullptr;
}

Uri FileUri(std::wstring_view path)
{
    const std::wstring input(path);
    std::wstring url(32'768, L'\0');
    auto count = static_cast<DWORD>(url.size());
    winrt::check_hresult(UrlCreateFromPathW(input.c_str(), url.data(), &count, 0));
    url.resize(count);
    return Uri(url);
}

std::wstring FilePath(const Uri& uri)
{
    std::wstring path(32'768, L'\0');
    auto count = static_cast<DWORD>(path.size());
    winrt::check_hresult(PathCreateFromUrlW(uri.AbsoluteUri().c_str(), path.data(), &count, 0));
    path.resize(count);
    return path;
}

std::wstring UriName(const Uri& uri)
{
    const auto path = std::wstring(uri.Path());
    const auto last = path.find_last_not_of(L'/');
    if (last == path.npos)
        return std::wstring(uri.Host());
    const auto slash = path.rfind(L'/', last);
    return std::wstring(Uri::UnescapeComponent(std::wstring_view(path).substr(slash + 1, last - slash)));
}

bool IsHls(const Uri& uri)
{
    return Lower(uri.Path()).ends_with(L".m3u8");
}

bool IsHttpTs(const Uri& uri)
{
    if (uri.SchemeName() != L"http" && uri.SchemeName() != L"https")
        return false;
    const auto path = Lower(uri.Path());
    return path.ends_with(L".ts") || path.ends_with(L".mpegts");
}

static std::wstring DecodeWide(Packet data, bool bigEndian)
{
    std::wstring text;
    text.reserve(data.size() / 2);
    for (size_t i = 0; i + 1 < data.size(); i += 2) {
        const auto low = i + (bigEndian ? 1 : 0);
        const auto high = i + (bigEndian ? 0 : 1);
        text.push_back(static_cast<wchar_t>(data[low] | (data[high] << 8)));
    }
    if (data.size() % 2 != 0)
        text.push_back(L'\ufffd');
    return text;
}

static std::wstring DecodeCodePage(Packet data, UINT codePage, DWORD flags = 0)
{
    if (data.empty())
        return {};
    const auto input = reinterpret_cast<const char*>(data.data());
    const auto length = static_cast<int>(data.size());
    const auto count = MultiByteToWideChar(codePage, flags, input, length, nullptr, 0);
    std::wstring text(count, L'\0');
    if (count)
        MultiByteToWideChar(codePage, flags, input, length, text.data(), count);
    return text;
}

static UINT CodePage(std::wstring_view charset)
{
    auto name = Lower(Trim(charset));
    if (name.size() >= 2 && (name[0] == L'"' || name[0] == L'\'') && name.back() == name[0])
        name = name.substr(1, name.size() - 2);
    if (name == L"gb18030")
        return 54936;
    if (name == L"gbk" || name == L"gb2312")
        return 936;
    if (name == L"utf-8" || name == L"utf8")
        return CP_UTF8;
    if (name == L"utf-16" || name == L"utf-16le")
        return 1200;
    if (name == L"utf-16be")
        return 1201;
    if (!name.empty()) {
        winrt::com_ptr<IMultiLanguage> languages;
        if (SUCCEEDED(CoCreateInstance(CLSID_CMultiLanguage, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(languages.put())))) {
            if (auto label = SysAllocString(name.c_str())) {
                MIMECSETINFO info{};
                const auto result = languages->GetCharsetInfo(label, &info);
                SysFreeString(label);
                if (SUCCEEDED(result))
                    return info.uiInternetEncoding;
            }
        }
    }
    return 0;
}

std::wstring DecodePlaylist(Packet data, std::wstring_view charset)
{
    if (data.size() >= 3 && data[0] == 0xef && data[1] == 0xbb && data[2] == 0xbf)
        return DecodeCodePage(data.subspan(3), CP_UTF8);
    if (data.size() >= 2 && data[0] == 0xff && data[1] == 0xfe)
        return DecodeWide(data.subspan(2), false);
    if (data.size() >= 2 && data[0] == 0xfe && data[1] == 0xff)
        return DecodeWide(data.subspan(2), true);
    if (const auto codePage = CodePage(charset)) {
        if (codePage == 1200 || codePage == 1201)
            return DecodeWide(data, codePage == 1201);
        if (auto text = DecodeCodePage(data, codePage); !text.empty())
            return text;
    }
    auto text = DecodeCodePage(data, CP_UTF8, MB_ERR_INVALID_CHARS);
    return text.empty() && !data.empty() ? DecodeCodePage(data, 54936) : text;
}

static size_t UnquotedComma(std::wstring_view line)
{
    wchar_t quote{};
    for (size_t i = 0; i < line.size(); ++i) {
        const auto c = line[i];
        if (quote) {
            if (c == quote)
                quote = 0;
        } else if (c == L'\'' || c == L'"') {
            quote = c;
        } else if (c == L',') {
            return i;
        }
    }
    return line.npos;
}

static std::unordered_map<std::wstring, std::wstring> Attributes(std::wstring_view line)
{
    std::unordered_map<std::wstring, std::wstring> attributes;
    size_t index = 0;
    while (index < line.size()) {
        const auto begin = index;
        while (index < line.size() && (iswalnum(line[index]) || line[index] == L'-' || line[index] == L'_'))
            ++index;
        if (index == begin) {
            ++index;
            continue;
        }
        const auto name = line.substr(begin, index - begin);
        while (index < line.size() && iswspace(line[index]))
            ++index;
        if (index == line.size() || line[index] != L'=')
            continue;
        ++index;
        while (index < line.size() && iswspace(line[index]))
            ++index;
        if (index == line.size())
            break;
        auto start = index;
        if (line[index] == L'\'' || line[index] == L'"') {
            start = index + 1;
            index = line.find(line[index], start);
            if (index == line.npos)
                break;
        } else {
            while (index < line.size() && !iswspace(line[index]))
                ++index;
        }
        auto value = Trim(line.substr(start, index - start));
        if (!value.empty())
            attributes.try_emplace(Lower(name), std::move(value));
        if (start > 0 && (line[start - 1] == L'\'' || line[start - 1] == L'"'))
            ++index;
    }
    return attributes;
}

static std::wstring ResolvedMedia(const Uri& origin, std::wstring_view value, bool relative)
{
    if (value.empty() || value.size() > 4096 || std::ranges::any_of(value, [](wchar_t c) { return iswcntrl(c); }))
        return {};
    const auto prefix = Lower(value.substr(0, 6));
    if (prefix == L"udp://" || prefix == L"rtp://")
        return NormalizeDatagram(value);
    const auto uri = TryUri(value, relative ? origin : nullptr);
    if (!uri)
        return {};
    const auto scheme = uri.SchemeName();
    if (scheme == L"file" ? origin.SchemeName() == L"file" :
        (!uri.Host().empty() && (scheme == L"http" || scheme == L"https" || scheme == L"rtsp" || scheme == L"rtsps")))
        return std::wstring(uri.AbsoluteUri());
    return {};
}

static size_t AddressSeparator(std::wstring_view address, wchar_t separator)
{
    for (auto mark = address.find(separator); mark != address.npos; mark = address.find(separator, mark + 1)) {
        auto start = mark + 1;
        while (start < address.size() && iswspace(address[start]))
            ++start;
        const auto colon = address.find(L"://", start);
        if (colon == address.npos)
            break;
        if (colon > start && iswalpha(address[start]) &&
            address.substr(start, colon - start).find_first_not_of(L"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_+.-") == address.npos)
            return mark;
    }
    return address.npos;
}

static Uri FirstGuideUri(std::wstring_view urls, const Uri& origin)
{
    while (!urls.empty()) {
        const auto comma = AddressSeparator(urls, L',');
        if (auto uri = WebUri(Trim(urls.substr(0, comma)), origin))
            return uri;
        urls.remove_prefix(comma == urls.npos ? urls.size() : comma + 1);
    }
    return nullptr;
}

PlaylistSource ParsePlaylist(std::wstring_view text, const Uri& origin, std::wstring name)
{
    constexpr auto defaultGroup = L"未分组";
    PlaylistSource source{std::wstring(origin.AbsoluteUri()), std::move(name), {}, {}};
    std::wstring title, logo, guideId, pendingGroup;
    PlaybackOptions headers;
    std::wstring group = defaultGroup;
    bool metadata = false;
    while (!text.empty() && text.front() == L'\ufeff')
        text.remove_prefix(1);

    while (!text.empty()) {
        const auto end = text.find_first_of(L"\r\n");
        const auto line = Trim(text.substr(0, end));
        text.remove_prefix(end == text.npos ? text.size() : end + 1);
        if (line.empty())
            continue;
        if (line[0] == L'#') {
            const auto tag = Lower(std::wstring_view(line).substr(0, 8));
            if (tag.starts_with(L"#ext-x-")) {
                const auto hlsTag = Lower(std::wstring_view(line).substr(0, line.find(L':')));
                if (hlsTag == L"#ext-x-targetduration" || hlsTag == L"#ext-x-stream-inf" ||
                    hlsTag == L"#ext-x-i-frame-stream-inf" || hlsTag == L"#ext-x-media") {
                    source.channels.assign(1, Channel{1, std::filesystem::path(source.name).stem().wstring(),
                        source.address, defaultGroup, {}, {}});
                    return source;
                }
            }
            if (tag.starts_with(L"#extm3u")) {
                auto attributes = Attributes(line);
                auto guide = FirstGuideUri(attributes[L"x-tvg-url"], origin);
                if (!guide)
                    guide = FirstGuideUri(attributes[L"url-tvg"], origin);
                if (guide)
                    source.guideUrl = guide.AbsoluteUri();
            } else if (tag == L"#extinf:") {
                const auto comma = UnquotedComma(line);
                auto attributes = Attributes(std::wstring_view(line).substr(0, comma));
                title = comma == line.npos ? L"" : Trim(std::wstring_view(line).substr(comma + 1));
                if (title.empty())
                    title = attributes[L"tvg-name"];
                auto image = WebUri(attributes[L"tvg-logo"], origin);
                logo = image ? std::wstring(image.AbsoluteUri()) : L"";
                guideId = attributes[L"tvg-id"];
                pendingGroup = attributes[L"group-title"];
                headers = {std::move(attributes[L"http-user-agent"]), std::move(attributes[L"http-referer"])};
                metadata = true;
            } else if (tag == L"#extgrp:") {
                pendingGroup = Trim(std::wstring_view(line).substr(8));
                metadata = true;
            }
            continue;
        }

        const auto separator = line.find(L',');
        const auto scheme = line.find(L"://");
        const auto hasTitle = separator != line.npos && separator < scheme;
        const auto location = Trim(std::wstring_view(line).substr(hasTitle ? separator + 1 : 0));
        if (hasTitle && Lower(location) == L"#genre#") {
            group = Trim(std::wstring_view(line).substr(0, separator));
            if (group.empty())
                group = defaultGroup;
            continue;
        }

        auto display = title;
        if (display.empty() && hasTitle)
            display = Trim(std::wstring_view(line).substr(0, separator));
        int alternate = 1;
        std::wstring_view addresses(location);
        while (!addresses.empty()) {
            const auto split = AddressSeparator(addresses, L'#');
            auto address = ResolvedMedia(origin, Trim(addresses.substr(0, split)), hasTitle || metadata);
            addresses.remove_prefix(split == addresses.npos ? addresses.size() : split + 1);
            if (address.empty())
                continue;
            auto label = display;
            if (label.empty()) {
                const auto uri = TryUri(address);
                label = uri ? UriName(uri) : L"";
                if (label.empty())
                    label = L"频道";
            }
            if (alternate > 1)
                label += L"·线路" + std::to_wstring(alternate);
            source.channels.push_back({static_cast<int>(source.channels.size()) + 1, std::move(label), std::move(address),
                pendingGroup.empty() ? group : pendingGroup, logo, guideId, headers});
            ++alternate;
        }
        title.clear();
        logo.clear();
        guideId.clear();
        pendingGroup.clear();
        headers = {};
        metadata = false;
    }
    return source;
}

PlaylistSource LoadPlaylist(std::wstring address, const PlaybackOptions& options, std::stop_token stop)
{
    constexpr size_t maxBytes = 24 * 1024 * 1024;
    Uri origin(address);
    Bytes data;
    std::wstring charset;
    if (origin.SchemeName() == L"file") {
        data = ReadFile(FilePath(origin), maxBytes, stop);
    } else {
        const auto client = CreateHttpClient(options);
        const auto response = GetHttp(client, origin, stop);
        data = ReadHttp(response, maxBytes, stop);
        if (const auto request = response.RequestMessage())
            origin = request.RequestUri();
        if (const auto type = response.Content().Headers().ContentType())
            charset = type.CharSet();
    }
    auto playlist = ParsePlaylist(DecodePlaylist(data, charset), origin, UriName(origin));
    CheckStopped(stop);
    if (playlist.channels.empty())
        Fail(L"列表里没有可播放的频道。");
    playlist.address = std::move(address);
    return playlist;
}

}
