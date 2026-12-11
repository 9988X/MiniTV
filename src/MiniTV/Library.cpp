#include "Network.hpp"

#include <algorithm>
#include <fstream>
#include <limits>
#include <winrt/Windows.Data.Json.h>
#include <winrt/Windows.Foundation.Collections.h>

namespace minitv {
using namespace winrt::Windows::Data::Json;

const PlaylistSource* Library::ActiveSource() const
{
    const auto source = std::ranges::find(sources, activeAddress, &PlaylistSource::address);
    return source != sources.end() && !source->channels.empty() ? &*source : nullptr;
}

void Library::Import(PlaylistSource source, bool activate)
{
    if (activate)
        activeAddress = source.address;
    const auto existing = std::ranges::find(sources, source.address, &PlaylistSource::address);
    if (existing == sources.end())
        sources.push_back(std::move(source));
    else
        *existing = std::move(source);
}

void Library::Remove(std::wstring_view address)
{
    const bool wasActive = activeAddress == address;
    std::erase_if(sources, [&](const auto& source) { return source.address == address; });
    if (wasActive)
        activeAddress = sources.empty() ? L"" : sources.front().address;
}

void Library::Watch(const Channel& channel)
{
    std::erase(history, channel.address);
    history.insert(history.begin(), channel.address);
    if (history.size() > 60)
        history.resize(60);
}

static std::vector<std::wstring> ReadStrings(const JsonArray& array)
{
    std::vector<std::wstring> strings;
    if (array) {
        strings.reserve(array.Size());
        for (const auto& value : array)
            strings.emplace_back(value.GetString());
    }
    return strings;
}

static std::wstring OptionalString(const JsonObject& object, const wchar_t* name)
{
    const auto field = object.TryLookup(name);
    return field && field.ValueType() != JsonValueType::Null ? std::wstring(field.GetString()) : L"";
}

Library Library::Load(const std::filesystem::path& path)
{
    if (!std::filesystem::exists(path))
        return {};
    const auto bytes = ReadFile(path, std::numeric_limits<int>::max());
    const std::string_view text(reinterpret_cast<const char*>(bytes.data()), bytes.size());
    const auto root = JsonObject::Parse(winrt::to_hstring(text));
    Library library;
    library.activeAddress = OptionalString(root, L"ActiveAddress");
    library.favorites = ReadStrings(root.GetNamedArray(L"Favorites", nullptr));
    library.history = ReadStrings(root.GetNamedArray(L"History", nullptr));
    library.guideUrl = root.GetNamedString(L"GuideUrl", L"");
    library.preferGuideName = root.GetNamedBoolean(L"PreferGuideName", false);
    if (const auto playback = root.GetNamedObject(L"Playback", nullptr)) {
        library.playback.userAgent = playback.GetNamedString(L"UserAgent", L"");
        library.playback.referer = playback.GetNamedString(L"Referer", L"");
    }
    if (const auto sources = root.GetNamedArray(L"Sources", nullptr)) {
        for (const auto& entry : sources) {
            const auto value = entry.GetObject();
            PlaylistSource source{std::wstring(value.GetNamedString(L"Address")),
                std::wstring(value.GetNamedString(L"Name")), {}, OptionalString(value, L"GuideUrl")};
            const auto channels = value.GetNamedArray(L"Channels");
            source.channels.reserve(channels.Size());
            for (const auto& item : channels) {
                const auto channel = item.GetObject();
                source.channels.push_back({static_cast<int>(source.channels.size() + 1),
                    std::wstring(channel.GetNamedString(L"Name")), std::wstring(channel.GetNamedString(L"Address")),
                    std::wstring(channel.GetNamedString(L"Group")), OptionalString(channel, L"Logo"),
                    OptionalString(channel, L"GuideId"), {OptionalString(channel, L"UserAgent"), OptionalString(channel, L"Referer")}});
            }
            library.sources.push_back(std::move(source));
        }
    }
    return library;
}

static void StringField(const JsonObject& object, const wchar_t* name, std::wstring_view value, bool nullable = false)
{
    object.Insert(name, nullable && value.empty() ? JsonValue::CreateNullValue() : JsonValue::CreateStringValue(value));
}

static JsonArray WriteStrings(const std::vector<std::wstring>& strings)
{
    JsonArray array;
    for (const auto& text : strings)
        array.Append(JsonValue::CreateStringValue(text));
    return array;
}

void Library::Save(const std::filesystem::path& path) const
{
    JsonObject root;
    StringField(root, L"ActiveAddress", activeAddress, true);
    root.Insert(L"Favorites", WriteStrings(favorites));
    root.Insert(L"History", WriteStrings(history));
    StringField(root, L"GuideUrl", guideUrl);
    root.Insert(L"PreferGuideName", JsonValue::CreateBooleanValue(preferGuideName));
    JsonObject options;
    StringField(options, L"UserAgent", playback.userAgent);
    StringField(options, L"Referer", playback.referer);
    root.Insert(L"Playback", options);

    JsonArray sourceRecords;
    for (const auto& source : this->sources) {
        JsonObject object;
        StringField(object, L"Address", source.address);
        StringField(object, L"Name", source.name);
        StringField(object, L"GuideUrl", source.guideUrl, true);
        JsonArray channels;
        for (const auto& channel : source.channels) {
            JsonObject entry;
            entry.Insert(L"Number", JsonValue::CreateNumberValue(channel.number));
            StringField(entry, L"Name", channel.name);
            StringField(entry, L"Address", channel.address);
            StringField(entry, L"Group", channel.group);
            StringField(entry, L"Logo", channel.logo, true);
            StringField(entry, L"GuideId", channel.guideId, true);
            if (!channel.headers.userAgent.empty())
                StringField(entry, L"UserAgent", channel.headers.userAgent);
            if (!channel.headers.referer.empty())
                StringField(entry, L"Referer", channel.headers.referer);
            channels.Append(entry);
        }
        object.Insert(L"Channels", channels);
        sourceRecords.Append(object);
    }
    root.Insert(L"Sources", sourceRecords);
    const auto bytes = winrt::to_string(root.Stringify());

    std::filesystem::create_directories(path.parent_path());
    GUID id{};
    winrt::check_hresult(CoCreateGuid(&id));
    auto temporary = path;
    temporary += winrt::to_hstring(id).c_str();
    temporary += L".tmp";
    try {
        std::ofstream file(temporary, std::ios::binary);
        file.write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
        file.close();
        if (!file)
            Fail(L"无法写入本地设置。");
        winrt::check_bool(MoveFileExW(temporary.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH));
    } catch (...) {
        std::error_code ignored;
        std::filesystem::remove(temporary, ignored);
        throw;
    }
}

}
