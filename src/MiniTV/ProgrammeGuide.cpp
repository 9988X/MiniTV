#include "Network.hpp"

#include <algorithm>
#include <array>
#include <cwctype>
#include <shlwapi.h>
#include <xmllite.h>
#include <zlib.h>

namespace minitv {
using namespace std::chrono;

static constexpr size_t XmlLimit = 120 * 1024 * 1024;

static Bytes InflateGuide(Packet input, std::stop_token stop)
{
    z_stream stream{};
    if (inflateInit2(&stream, 16 + MAX_WBITS) != Z_OK)
        Fail(L"无法打开压缩节目单。");
    struct EndInflate {
        z_stream& stream;
        ~EndInflate() { inflateEnd(&stream); }
    } cleanup{stream};

    stream.next_in = const_cast<Bytef*>(input.data());
    stream.avail_in = static_cast<uInt>(input.size());
    std::array<std::uint8_t, 64 * 1024> buffer;
    Bytes output;
    while (true) {
        CheckStopped(stop);
        stream.next_out = buffer.data();
        stream.avail_out = static_cast<uInt>(buffer.size());
        const auto result = inflate(&stream, Z_NO_FLUSH);
        if (result != Z_OK && result != Z_STREAM_END)
            Fail(L"压缩节目单损坏。");
        const auto length = buffer.size() - stream.avail_out;
        if (length > XmlLimit - output.size())
            Fail(L"节目单过大。");
        output.insert(output.end(), buffer.begin(), buffer.begin() + length);
        if (result == Z_STREAM_END) {
            if (stream.avail_in == 0)
                return output;
            if (inflateReset2(&stream, 16 + MAX_WBITS) != Z_OK)
                Fail(L"压缩节目单损坏。");
        }
    }
}

std::optional<WallClock::time_point> ParseProgrammeTime(std::wstring_view input)
{
    auto text = Trim(input);
    auto end = text.size();
    std::optional<minutes> offset;
    if (end && (text.back() == L'Z' || text.back() == L'z')) {
        offset = 0min;
        --end;
    } else if (end >= 5) {
        const bool colon = text[end - 3] == L':';
        const auto length = colon ? 6u : 5u;
        if (end >= length && (text[end - length] == L'+' || text[end - length] == L'-')) {
            const auto hour = Decimal(std::wstring_view(text).substr(end - length + 1, 2));
            const auto minute = Decimal(std::wstring_view(text).substr(end - 2, 2));
            if (!hour || !minute || *minute >= 60 || *hour * 60 + *minute > 14 * 60)
                return {};
            offset = minutes((*hour * 60 + *minute) * (text[end - length] == L'-' ? -1 : 1));
            end -= length;
        }
    }
    text = Trim(std::wstring_view(text).substr(0, end));
    if ((text.size() == 16 || text.size() == 19) && text[4] == L'-' && text[7] == L'-' &&
        text[10] == L' ' && text[13] == L':' && (text.size() == 16 || text[16] == L':')) {
        text = text.substr(0, 4) + text.substr(5, 2) + text.substr(8, 2) + text.substr(11, 2) +
            text.substr(14, 2) + (text.size() == 19 ? text.substr(17, 2) : L"");
    }
    if (text.size() != 12 && text.size() != 14)
        return {};
    const auto y = Decimal(std::wstring_view(text).substr(0, 4));
    const auto m = Decimal(std::wstring_view(text).substr(4, 2));
    const auto d = Decimal(std::wstring_view(text).substr(6, 2));
    const auto h = Decimal(std::wstring_view(text).substr(8, 2));
    const auto min = Decimal(std::wstring_view(text).substr(10, 2));
    const auto sec = text.size() == 14 ? Decimal(std::wstring_view(text).substr(12, 2)) : std::optional(0);
    if (!y || !m || !d || !h || !min || !sec || *y < 1 || *h >= 24 || *min >= 60 || *sec >= 60)
        return {};
    const auto date = year(*y) / month(*m) / day(*d);
    if (!date.ok())
        return {};
    if (offset)
        return sys_days(date) + hours(*h) + minutes(*min) + seconds(*sec) - *offset;

    SYSTEMTIME local{static_cast<WORD>(*y), static_cast<WORD>(*m), 0, static_cast<WORD>(*d),
        static_cast<WORD>(*h), static_cast<WORD>(*min), static_cast<WORD>(*sec), 0};
    SYSTEMTIME utc{};
    if (!TzSpecificLocalTimeToSystemTimeEx(nullptr, &local, &utc))
        return {};
    return sys_days(year(utc.wYear) / month(utc.wMonth) / day(utc.wDay)) +
        hours(utc.wHour) + minutes(utc.wMinute) + seconds(utc.wSecond);
}

std::wstring DisplayTime(WallClock::time_point time)
{
    const auto stamp = WallClock::to_time_t(time);
    std::tm local{};
    if (localtime_s(&local, &stamp) != 0)
        return {};
    wchar_t text[6]{};
    wcsftime(text, std::size(text), L"%H:%M", &local);
    return text;
}

static std::wstring NormalizeName(std::wstring_view name)
{
    std::wstring normalized(name);
    if (const auto length = NormalizeString(NormalizationKC, name.data(), static_cast<int>(name.size()), nullptr, 0); length > 0) {
        std::wstring buffer(length, L'\0');
        const auto count = NormalizeString(NormalizationKC, name.data(), static_cast<int>(name.size()), buffer.data(), length);
        if (count > 0)
            normalized.assign(buffer.data(), count);
    }
    if (normalized.empty())
        return {};
    std::vector<WORD> types(normalized.size());
    winrt::check_bool(GetStringTypeW(CT_CTYPE1, normalized.c_str(), static_cast<int>(normalized.size()), types.data()));
    std::wstring result;
    for (size_t i = 0; i < types.size(); ++i) {
        if ((types[i] & (C1_ALPHA | C1_DIGIT)) || normalized[i] == L'+')
            result += normalized[i];
    }
    return Lower(result);
}

static std::wstring CanonicalName(std::wstring name)
{
    constexpr std::wstring_view suffixes[] = {L"超高清", L"高清", L"标清", L"uhd", L"hd", L"sd", L"4k"};
    constexpr std::wstring_view labels[] = {L"综合", L"财经", L"综艺", L"中文国际", L"体育", L"电影", L"国防军事",
        L"电视剧", L"纪录", L"科教", L"戏曲", L"社会与法", L"新闻", L"少儿", L"音乐", L"奥林匹克", L"农业农村"};
    if (name.starts_with(L"中央电视台"))
        name.replace(0, 5, L"cctv");
    else if (name.starts_with(L"央视"))
        name.replace(0, 2, L"cctv");
    if (name.ends_with(L"频道"))
        name.resize(name.size() - 2);
    for (auto suffix : suffixes) {
        if (name != L"cctv4k" && name.size() > suffix.size() && name.ends_with(suffix)) {
            name.resize(name.size() - suffix.size());
            break;
        }
    }
    if (name == L"cctv体育赛事")
        return L"cctv5+";
    if (name.starts_with(L"cctv")) {
        auto rest = std::wstring_view(name).substr(4);
        const auto digits = rest.find_first_not_of(L"0123456789");
        const auto number = Decimal(rest.substr(0, digits));
        if (number && *number > 0 && static_cast<size_t>(*number) <= std::size(labels)) {
            rest.remove_prefix(digits == rest.npos ? rest.size() : digits);
            const auto plus = rest.starts_with(L"+") || rest.starts_with(L"plus");
            if (plus)
                rest.remove_prefix(rest.front() == L'+' ? 1 : 4);
            if (rest.empty() || (plus && *number == 5 && (rest == L"体育赛事" || rest == L"赛事")) ||
                (!plus && rest == labels[*number - 1]))
                return L"cctv" + std::to_wstring(*number) + (plus ? L"+" : L"");
        }
    }
    return name;
}

static std::wstring Attribute(IXmlReader* reader, const wchar_t* name)
{
    const auto result = reader->MoveToAttributeByName(name, nullptr);
    winrt::check_hresult(result);
    if (result == S_FALSE)
        return {};
    const wchar_t* value{};
    UINT length{};
    winrt::check_hresult(reader->GetValue(&value, &length));
    std::wstring text(value, length);
    winrt::check_hresult(reader->MoveToElement());
    return text;
}

ProgrammeGuide ProgrammeGuide::Parse(Packet data, std::stop_token stop)
{
    if (data.size() > XmlLimit)
        Fail(L"节目单过大。");
    Bytes expanded;
    if (data.size() >= 2 && data[0] == 0x1f && data[1] == 0x8b) {
        expanded = InflateGuide(data, stop);
        data = expanded;
    }
    winrt::com_ptr<IStream> stream;
    stream.attach(SHCreateMemStream(data.data(), static_cast<UINT>(data.size())));
    winrt::check_pointer(stream.get());
    winrt::com_ptr<IXmlReader> reader;
    winrt::check_hresult(CreateXmlReader(__uuidof(IXmlReader), reader.put_void(), nullptr));
    // Accept the standard XMLTV DOCTYPE with external resolution disabled.
    winrt::check_hresult(reader->SetProperty(XmlReaderProperty_DtdProcessing, DtdProcessing_Parse));
    winrt::check_hresult(reader->SetProperty(XmlReaderProperty_XmlResolver, 0));
    winrt::check_hresult(reader->SetProperty(XmlReaderProperty_MaxEntityExpansion, 4096));
    winrt::check_hresult(reader->SetInput(stream.get()));

    ProgrammeGuide guide;
    std::vector<std::pair<std::wstring, std::wstring>> aliases;
    std::wstring id, field, text;
    std::optional<WallClock::time_point> start, end;
    bool root = false;
    bool channel = false;
    bool acceptedTitle = false;
    XmlNodeType type;
    HRESULT result;
    while ((result = reader->Read(&type)) == S_OK) {
        CheckStopped(stop);
        UINT depth{};
        winrt::check_hresult(reader->GetDepth(&depth));
        if (type == XmlNodeType_Element) {
            const wchar_t* value{};
            UINT length{};
            winrt::check_hresult(reader->GetLocalName(&value, &length));
            const std::wstring name(value, length);
            if (depth == 0) {
                if (name != L"tv")
                    Fail(L"文件不是 XMLTV 节目单。");
                root = true;
            } else if (depth == 1) {
                channel = name == L"channel";
                id = channel ? Attribute(reader.get(), L"id") : name == L"programme" ? Attribute(reader.get(), L"channel") : L"";
                start = channel || id.empty() ? std::nullopt : ParseProgrammeTime(Attribute(reader.get(), L"start"));
                end = start ? ParseProgrammeTime(Attribute(reader.get(), L"stop")) : std::nullopt;
                acceptedTitle = false;
            } else if (depth == 2 && !id.empty() && !reader->IsEmptyElement()) {
                if ((channel && name == L"display-name") || (start && !acceptedTitle && name == L"title")) {
                    field = name;
                    text.clear();
                }
            }
        } else if (depth >= 3 && !field.empty() && (type == XmlNodeType_Text || type == XmlNodeType_Whitespace || type == XmlNodeType_CDATA)) {
            const wchar_t* value{};
            UINT length{};
            winrt::check_hresult(reader->GetValue(&value, &length));
            text.append(value, length);
        } else if (depth == 2 && type == XmlNodeType_EndElement && !field.empty()) {
            const auto label = Trim(text);
            if (channel) {
                const auto key = NormalizeName(label);
                if (!key.empty())
                    aliases.emplace_back(key, id);
            } else {
                acceptedTitle = true;
                if (!label.empty() && (!end || *end > *start))
                    guide.schedules_[id].push_back({*start, end, label});
            }
            field.clear();
        }
    }
    winrt::check_hresult(result);
    if (!root)
        Fail(L"文件不是 XMLTV 节目单。");
    for (auto& [idKey, programmes] : guide.schedules_)
        std::ranges::stable_sort(programmes, {}, &Programme::start);
    for (const auto& [name, idKey] : aliases) {
        if (guide.schedules_.contains(idKey))
            guide.names_.try_emplace(name, idKey);
    }
    for (const auto& [name, idKey] : aliases) {
        if (guide.schedules_.contains(idKey))
            guide.names_.try_emplace(CanonicalName(name), idKey);
    }
    return guide;
}

ProgrammeGuide ProgrammeGuide::Load(const Uri& uri, const PlaybackOptions& options, std::stop_token stop)
{
    const auto client = CreateHttpClient(options);
    const auto response = GetHttp(client, uri, stop);
    const auto data = ReadHttp(response, 48 * 1024 * 1024, stop);
    return Parse(data, stop);
}

Schedule ProgrammeGuide::At(const Channel& channel, WallClock::time_point time, bool preferName) const
{
    auto id = [&] {
        auto found = schedules_.find(channel.guideId);
        if (found == schedules_.end() && channel.guideId.starts_with(L'0'))
            found = schedules_.find(channel.guideId.substr((std::min)(channel.guideId.find_first_not_of(L'0'), channel.guideId.size())));
        return found;
    };
    auto name = [&] {
        const auto key = NormalizeName(channel.name);
        auto found = names_.find(key);
        if (found == names_.end())
            found = names_.find(CanonicalName(key));
        return found == names_.end() ? schedules_.end() : schedules_.find(found->second);
    };
    auto found = preferName ? name() : id();
    if (found == schedules_.end())
        found = preferName ? id() : name();
    if (found == schedules_.end())
        return {};

    const auto& programmes = found->second;
    const auto next = std::ranges::upper_bound(programmes, time, {}, &Programme::start);
    const auto current = next == programmes.begin() ? nullptr : &*std::prev(next);
    return {current && (!current->stop || *current->stop > time) ? current : nullptr,
        next == programmes.end() ? nullptr : &*next,
        programmes.end() - next > 1 ? &*std::next(next) : nullptr};
}

}
