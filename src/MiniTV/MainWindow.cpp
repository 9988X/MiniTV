#include "Playback.hpp"

#include <algorithm>
#include <array>
#include <commctrl.h>
#include <commdlg.h>
#include <cstdlib>
#include <cwctype>
#include <deque>
#include <dwmapi.h>
#include <format>
#include <shellapi.h>
#include <shlobj.h>
#include <string>
#include <utility>
#include <unordered_set>
#include <uxtheme.h>
#include <windowsx.h>
#include <winrt/Windows.Graphics.Imaging.h>

namespace minitv {
using namespace std::chrono_literals;

namespace {
constexpr wchar_t WindowClass[] = L"MiniTV.Window";
constexpr wchar_t VideoClass[] = L"MiniTV.Video";
constexpr wchar_t PanelClass[] = L"MiniTV.Panel";
constexpr COLORREF VideoColor = RGB(8, 10, 11);
constexpr COLORREF PanelColor = RGB(24, 26, 27);
constexpr COLORREF OverlayKey = RGB(3, 4, 5);
constexpr COLORREF InputColor = RGB(25, 27, 28);
constexpr COLORREF Ink = RGB(244, 244, 241);
constexpr COLORREF Muted = RGB(209, 209, 202);
constexpr COLORREF Accent = RGB(240, 231, 141);
constexpr COLORREF Selection = RGB(55, 54, 37);
constexpr int LogoIcon = 101;
constexpr UINT SelectChannel = WM_APP + 2;
constexpr UINT_PTR PlaybackTimer = 1, OsdTimer = 2, ZapTimer = 3, DigitTimer = 4, ToastTimer = 5, GuideTimer = 6;
constexpr auto ZapInterval = 120ms;
constexpr int OsdHeight = 122, DrawerWidth = 420, InfoWidth = 340;

using winrt::Windows::Storage::Streams::Buffer;
using winrt::Windows::Storage::Streams::InMemoryRandomAccessStream;
using namespace winrt::Windows::Graphics::Imaging;

struct LogoPixels {
    std::uint32_t width{}, height{};
    winrt::com_array<std::uint8_t> data;
};

LogoPixels DownloadLogo(const std::wstring& url, const PlaybackOptions& options, std::stop_token stop)
{
    Deadline deadline(6s, stop);
    const auto client = CreateHttpClient(options);
    const auto response = GetHttp(client, Uri(url), deadline.Token());
    const auto bytes = ReadHttp(response, 1024 * 1024, deadline.Token());
    Buffer data(static_cast<std::uint32_t>(bytes.size()));
    data.Length(data.Capacity());
    std::ranges::copy(bytes, data.data());
    InMemoryRandomAccessStream stream;
    Wait(stream.WriteAsync(data), deadline.Token());
    stream.Seek(0);
    const auto decoder = Wait(BitmapDecoder::CreateAsync(stream), deadline.Token());
    auto width = decoder.PixelWidth();
    auto height = decoder.PixelHeight();
    if (!width || !height || width > 8192 || height > 8192)
        Fail(L"频道台标尺寸无效。");
    const auto scale = (std::min)({1.0, 64.0 / width, 64.0 / height});
    width = (std::max)(1u, static_cast<unsigned>(width * scale));
    height = (std::max)(1u, static_cast<unsigned>(height * scale));
    BitmapTransform transform;
    transform.ScaledWidth(width);
    transform.ScaledHeight(height);
    const auto pixels = Wait(decoder.GetPixelDataAsync(BitmapPixelFormat::Bgra8, BitmapAlphaMode::Premultiplied, transform,
        ExifOrientationMode::IgnoreExifOrientation, ColorManagementMode::DoNotColorManage), deadline.Token());
    return {width, height, pixels.DetachPixelData()};
}

std::filesystem::path LibraryPath()
{
    // LOCALAPPDATA also lets a portable launch use an isolated profile.
    const auto length = GetEnvironmentVariableW(L"LOCALAPPDATA", nullptr, 0);
    if (length > 1) {
        std::wstring folder(length, L'\0');
        const auto read = GetEnvironmentVariableW(L"LOCALAPPDATA", folder.data(), length);
        if (read && read < length) {
            folder.resize(read);
            return std::filesystem::path(folder) / L"MiniTV" / L"library.json";
        }
    }
    PWSTR folder{};
    winrt::check_hresult(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &folder));
    std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> holder(folder, CoTaskMemFree);
    return std::filesystem::path(folder) / L"MiniTV" / L"library.json";
}

std::wstring Text(HWND control)
{
    const auto length = GetWindowTextLengthW(control);
    std::wstring text(static_cast<size_t>(length) + 1, L'\0');
    text.resize(GetWindowTextW(control, text.data(), length + 1));
    return text;
}

void Text(HWND control, const std::wstring& text)
{
    if (Text(control) != text)
        SetWindowTextW(control, text.c_str());
}

void Fill(HDC dc, const RECT& rect, COLORREF color)
{
    SetDCBrushColor(dc, color);
    FillRect(dc, &rect, reinterpret_cast<HBRUSH>(GetStockObject(DC_BRUSH)));
}

void RoundedFace(HDC dc, RECT rect, int radius, COLORREF color, COLORREF border = CLR_INVALID)
{
    const auto brush = SelectObject(dc, GetStockObject(DC_BRUSH));
    const auto pen = SelectObject(dc, GetStockObject(border == CLR_INVALID ? NULL_PEN : DC_PEN));
    SetDCBrushColor(dc, color);
    if (border != CLR_INVALID)
        SetDCPenColor(dc, border);
    RoundRect(dc, rect.left, rect.top, rect.right, rect.bottom, radius * 2, radius * 2);
    SelectObject(dc, pen);
    SelectObject(dc, brush);
}

void DrawTextLine(HDC dc, std::wstring_view text, RECT rect, COLORREF color, UINT style = DT_LEFT | DT_VCENTER)
{
    SetBkMode(dc, TRANSPARENT);
    SetTextColor(dc, color);
    DrawTextW(dc, text.data(), static_cast<int>(text.size()), &rect, style | DT_SINGLELINE | DT_END_ELLIPSIS | DT_NOPREFIX);
}

int ChannelRowHeight(const Schedule& schedule)
{
    if (!schedule.current && !schedule.next)
        return 56;
    return 58 + (schedule.current ? 22 : 0) + (schedule.current && schedule.current->stop ? 10 : 0) +
        (schedule.next ? 16 : 0) + (schedule.later ? 16 : 0);
}

unsigned ShadeAlpha(double position, unsigned first, unsigned middle, unsigned last, double middleAt)
{
    const auto alpha = position <= middleAt ? first + (static_cast<double>(middle) - first) * position / middleAt :
        middle + (static_cast<double>(last) - middle) * (position - middleAt) / (1.0 - middleAt);
    return static_cast<unsigned>(alpha + 0.5);
}

std::uint32_t ShadePixel(unsigned alpha)
{
    return (alpha << 24) | ((8 * alpha / 255) << 16) | ((10 * alpha / 255) << 8) | (11 * alpha / 255);
}

int ListSelection(HWND list)
{
    return static_cast<int>(SendMessageW(list, LB_GETCURSEL, 0, 0));
}

void Select(HWND list, int index)
{
    SendMessageW(list, LB_SETCURSEL, index, 0);
}

void AddRow(HWND list, const std::wstring& row)
{
    SendMessageW(list, LB_ADDSTRING, 0, reinterpret_cast<LPARAM>(row.c_str()));
}
}

class MainWindow : public std::enable_shared_from_this<MainWindow> {
public:
    explicit MainWindow(HINSTANCE instance) : instance_(instance) {}
    ~MainWindow();
    int Run(int show);

private:
    enum class Panel { None, Osd, Drawer, Info, Settings };
    enum class StatusMode { Message, Connecting, Import, Retry };
    enum class Tab { Sources, Guide, Playback };
    enum Control {
        StartIcon, StatusText, MainAction, OsdMark, OsdTitle, OsdMeta, OsdProgramme, OpenChannels,
        Favorite, OpenInfo, OpenSettings, DrawerTitle, CloseDrawer, Groups, Channels, EmptyGroup,
        InfoTitle, InfoMark, InfoName, InfoNotice, CloseInfo, SettingsTitle, CloseSettings,
        TabSources, TabGuide, TabPlayback, SourceTitle, SourceLabel, SourceUrl, ImportUrl, ImportFile,
        ImportStatus, SourceListTitle, Sources, UseSource, RefreshSource, RemoveSource,
        GuideTitle, GuideLabel, GuideUrl, PreferName, SaveGuide, GuideStatus,
        PlaybackTitle, AgentLabel, Agent, RefererLabel, Referer, SavePlayback, Fullscreen, Digits, DigitPreview, Toast,
        InfoLabel, InfoValue = InfoLabel + 11, ControlCount = InfoValue + 11
    };

    struct SettingsState {
        Tab tab{Tab::Sources};
        bool importing{};
        std::stop_source importStop, guideStop;
        size_t guideRequest{};
        std::wstring guideAddress;
    };

    HWND ControlAt(Control id) const { return controls_[id]; }
    int Scale(int value) const { return MulDiv(value, dpi_, 96); }
    static LRESULT CALLBACK WindowProcedure(HWND window, UINT message, WPARAM w, LPARAM l);
    static LRESULT CALLBACK ChildProcedure(HWND window, UINT message, WPARAM w, LPARAM l);
    static LRESULT CALLBACK ButtonProcedure(HWND window, UINT message, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR);
    static LRESULT CALLBACK ListProcedure(HWND window, UINT message, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR owner);
    LRESULT Handle(UINT message, WPARAM w, LPARAM l);
    void Create();
    HWND Child(const wchar_t* windowClass, const wchar_t* title, DWORD style, HWND parent, int id, DWORD extended = 0);
    HWND PanelWindow(bool overlay = false);
    bool HasTransparentBackground(HWND panel) const;
    void MakeControls();
    void UpdateFonts();
    void Layout(int width, int height);
    void Layout();
    void LayoutSettings(int width, int height);
    void UpdateConnectingStatus(int x, int y, int width, int height);
    void UpdateBackdrop(const RECT& bounds);
    LRESULT VideoMouse(UINT message, WPARAM w, LPARAM l);
    void Place(HWND window, int x, int y, int width, int height, HWND above = HWND_TOP);
    void Place(Control id, int x, int y, int width, int height) { Place(ControlAt(id), x, y, width, height); }
    void ShowPanel(Panel panel, bool focus = false);
    void ToggleOsd(bool focus = false);
    void FullScreen();
    void Shutdown();

    bool Key(const MSG& message);
    bool Command(Control id, int code);
    void Timer(UINT_PTR id);
    void Drop(HDROP drop);
    void Draw(const DRAWITEMSTRUCT& item);
    void DrawChannel(const DRAWITEMSTRUCT& item);
    Schedule ChannelSchedule(size_t row) const;
    void UpdateChannelHeights();
    void DrawMark(HDC dc, RECT bounds, const Channel& channel);
    void RequestLogo(const std::wstring& url);

    bool Save(Library library);
    void LoadActiveSource();
    const Channel* Current() const;
    void Tune(int index, bool keepDrawer = false, Clock::time_point requestedAt = Clock::now());
    void PlaybackUpdated(PlaybackUpdate update);
    void ShowStatus(std::wstring text, StatusMode mode = StatusMode::Message);
    void ShowToast(std::wstring text);
    void UpdateChannelInfo();
    void UpdateProgramme();
    void LayoutOsdMeta(bool hasProgramme);
    void ToggleFavorite();
    void RefreshGroups();
    void RefreshChannels(bool preserve = false);
    void PlaySelection();
    void QueueZap(int direction, bool repeat);
    void QueueDigit(int digit);
    void CommitDigits();
    void CommitZap();
    void CancelTuneKeys();

    void DisplaySettings();
    void ChooseTab(Tab tab);
    void RefreshSources();
    void SourceButtons();
    void Import(std::wstring address, bool activate);
    void ImportByUrl();
    void ImportFromFile();
    void SourceAction(Control id);
    void SaveGuideSettings();
    void LoadGuide(bool force);
    void SavePlaybackSettings();

    template<typename Work, typename Ready>
    static winrt::fire_and_forget Background(std::weak_ptr<MainWindow> owner, Work work, Ready ready);

    HINSTANCE instance_;
    HWND window_{}, video_{}, backdrop_{}, status_{}, connectingStatus_{};
    HWND osd_{}, drawer_{}, info_{}, settingsPanel_{}, digits_{}, toast_{};
    std::array<HWND, ControlCount> controls_{};
    HFONT textFont_{}, headingFont_{}, smallFont_{}, rowFont_{}, iconFont_{};
    HBRUSH panelBrush_{}, inputBrush_{}, keyBrush_{};
    int dpi_{96}, backdropDpi_{};
    Panel panel_{Panel::None}, backdropPanel_{Panel::None};
    SIZE backdropSize_{};
    StatusMode statusMode_{StatusMode::Message};
    bool closing_{};
    WINDOWPLACEMENT previousWindow_{};
    SettingsState settings_;
    std::filesystem::path path_;
    Library library_;
    std::optional<ProgrammeGuide> guide_;
    std::unique_ptr<Playback> playback_;
    std::optional<PlaybackDetails> details_;
    std::wstring playbackStatus_;
    std::vector<std::wstring> groups_;
    std::vector<int> rows_;
    std::array<int, 3> listWheelRemainder_{};
    WallClock::time_point scheduleTime_{};
    int channel_{-1}, zapIndex_{-1};
    std::wstring digitsText_;
    Clock::time_point tuneKeyAt_{}, lastZapAt_{};
    std::stop_source logoStop_;
    std::unordered_map<std::wstring, HBITMAP> logos_;
    std::deque<std::wstring> logoOrder_;
    int logoRequests_{};
};

MainWindow::~MainWindow()
{
    for (const auto& [url, logo] : logos_) {
        if (logo)
            DeleteObject(logo);
    }
    DeleteObject(textFont_);
    DeleteObject(headingFont_);
    DeleteObject(smallFont_);
    DeleteObject(rowFont_);
    DeleteObject(iconFont_);
    DeleteObject(panelBrush_);
    DeleteObject(inputBrush_);
    DeleteObject(keyBrush_);
}

int MainWindow::Run(int show)
{
    INITCOMMONCONTROLSEX common{sizeof(common), ICC_STANDARD_CLASSES};
    InitCommonControlsEx(&common);
    const auto icon = LoadIconW(instance_, MAKEINTRESOURCEW(LogoIcon));
    const auto cursor = LoadCursorW(nullptr, IDC_ARROW);
    WNDCLASSEXW registration{};
    registration.cbSize = sizeof(registration);
    registration.lpfnWndProc = WindowProcedure;
    registration.hInstance = instance_;
    registration.hIcon = icon;
    registration.hCursor = cursor;
    registration.hbrBackground = static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH));
    registration.lpszClassName = WindowClass;
    winrt::check_bool(RegisterClassExW(&registration));

    registration.hIcon = nullptr;
    registration.lpfnWndProc = ChildProcedure;
    registration.style = CS_DBLCLKS;
    registration.lpszClassName = VideoClass;
    winrt::check_bool(RegisterClassExW(&registration));
    registration.style = 0;
    registration.lpszClassName = PanelClass;
    winrt::check_bool(RegisterClassExW(&registration));

    dpi_ = static_cast<int>(GetDpiForSystem());
    RECT work{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    constexpr DWORD style = WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN;
    const auto width = (std::min)(Scale(1120), static_cast<int>(work.right - work.left));
    const auto height = (std::min)(Scale(680), static_cast<int>(work.bottom - work.top));
    const auto window = CreateWindowExW(0, WindowClass, L"MiniTV", style, work.left + (work.right - work.left - width) / 2,
        work.top + (work.bottom - work.top - height) / 2, width, height, nullptr, nullptr, instance_, this);
    winrt::check_pointer(window);
    ShowWindow(window, show);
    UpdateWindow(window);
    SetFocus(video_);

    MSG message{};
    BOOL result;
    while ((result = GetMessageW(&message, nullptr, 0, 0)) > 0) {
        if (message.message == WM_KEYDOWN && Key(message))
            continue;
        if (message.message == WM_KEYDOWN && message.wParam == VK_TAB && IsDialogMessageW(window, &message))
            continue;
        TranslateMessage(&message);
        DispatchMessageW(&message);
    }
    return result < 0 ? 1 : static_cast<int>(message.wParam);
}

LRESULT CALLBACK MainWindow::WindowProcedure(HWND window, UINT message, WPARAM w, LPARAM l)
{
    if (message == WM_NCCREATE) {
        auto* self = static_cast<MainWindow*>(reinterpret_cast<CREATESTRUCTW*>(l)->lpCreateParams);
        self->window_ = window;
        SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(self));
    }
    const auto self = reinterpret_cast<MainWindow*>(GetWindowLongPtrW(window, GWLP_USERDATA));
    if (self) {
        try {
            return self->Handle(message, w, l);
        } catch (const winrt::hresult_error& error) {
            if (message == WM_CREATE)
                return -1;
            if (self->toast_ && !self->closing_)
                self->ShowToast(std::wstring(error.message()));
        } catch (const std::exception&) {
            if (message == WM_CREATE)
                return -1;
            if (self->toast_ && !self->closing_)
                self->ShowToast(L"MiniTV 无法完成操作。");
        }
    }
    return DefWindowProcW(window, message, w, l);
}

LRESULT CALLBACK MainWindow::ChildProcedure(HWND window, UINT message, WPARAM w, LPARAM l)
{
    const auto parent = GetParent(window);
    const auto self = reinterpret_cast<MainWindow*>(GetWindowLongPtrW(parent, GWLP_USERDATA));
    switch (message) {
    case WM_ERASEBKGND: {
        RECT bounds{};
        GetClientRect(window, &bounds);
        Fill(reinterpret_cast<HDC>(w), bounds,
            self && window == self->video_ ? VideoColor :
            self && self->HasTransparentBackground(window) ? OverlayKey : PanelColor);
        return 1;
    }
    case WM_COMMAND:
    case WM_DRAWITEM:
    case WM_MEASUREITEM:
    case WM_CTLCOLORSTATIC:
    case WM_CTLCOLOREDIT:
    case WM_CTLCOLORBTN:
    case WM_CTLCOLORLISTBOX:
    case WM_DROPFILES:
        return SendMessageW(parent, message, w, l);
    case WM_LBUTTONDOWN:
    case WM_LBUTTONDBLCLK:
    case WM_RBUTTONUP:
    case WM_MOUSEWHEEL:
    case WM_MOUSEMOVE:
    case WM_SETCURSOR:
        if (self && window == self->video_)
            return self->VideoMouse(message, w, l);
        break;
    }
    return DefWindowProcW(window, message, w, l);
}

LRESULT CALLBACK MainWindow::ListProcedure(HWND window, UINT message, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR owner)
{
    const auto self = reinterpret_cast<MainWindow*>(owner);
    if (message == WM_MOUSEWHEEL) {
        const auto index = window == self->ControlAt(Groups) ? 0 : window == self->ControlAt(Channels) ? 1 : 2;
        auto& remainder = self->listWheelRemainder_[index];
        remainder += GET_WHEEL_DELTA_WPARAM(w);
        const auto steps = remainder / WHEEL_DELTA;
        remainder %= WHEEL_DELTA;
        UINT lines = 3;
        SystemParametersInfoW(SPI_GETWHEELSCROLLLINES, 0, &lines, 0);
        if (lines == WHEEL_PAGESCROLL) {
            for (int i = 0; i < std::abs(steps); ++i)
                SendMessageW(window, WM_VSCROLL, steps > 0 ? SB_PAGEUP : SB_PAGEDOWN, 0);
        } else {
            const auto count = (std::max)(0, static_cast<int>(SendMessageW(window, LB_GETCOUNT, 0, 0)));
            const auto top = static_cast<int>(SendMessageW(window, LB_GETTOPINDEX, 0, 0));
            const auto next = static_cast<long long>(top) - static_cast<long long>(steps) * (std::min)(lines, static_cast<UINT>(count));
            SendMessageW(window, LB_SETTOPINDEX, static_cast<WPARAM>(std::clamp(next, 0ll, static_cast<long long>((std::max)(0, count - 1)))), 0);
        }
        return 0;
    }
    if (message == WM_LBUTTONUP && window == self->ControlAt(Channels) && !self->rows_.empty()) {
        const auto hit = SendMessageW(window, LB_ITEMFROMPOINT, 0, l);
        if (HIWORD(hit) == 0 && LOWORD(hit) == ListSelection(window))
            PostMessageW(self->window_, SelectChannel, 0, 0);
    }
    const auto result = DefSubclassProc(window, message, w, l);
    if (message == LB_RESETCONTENT)
        self->listWheelRemainder_[window == self->ControlAt(Groups) ? 0 : window == self->ControlAt(Channels) ? 1 : 2] = 0;
    if (message == WM_SETFOCUS || message == WM_KILLFOCUS)
        InvalidateRect(window, nullptr, FALSE);
    return result;
}

LRESULT CALLBACK MainWindow::ButtonProcedure(HWND window, UINT message, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR)
{
    if (message == WM_MOUSEMOVE) {
        TRACKMOUSEEVENT track{sizeof(track), TME_LEAVE, window, 0};
        TrackMouseEvent(&track);
        InvalidateRect(window, nullptr, FALSE);
    } else if (message == WM_MOUSELEAVE) {
        InvalidateRect(window, nullptr, FALSE);
    } else if (message == WM_SETCURSOR) {
        SetCursor(LoadCursorW(nullptr, IDC_HAND));
        return TRUE;
    }
    return DefSubclassProc(window, message, w, l);
}

HWND MainWindow::Child(const wchar_t* windowClass, const wchar_t* title, DWORD style, HWND parent, int id, DWORD extended)
{
    return winrt::check_pointer(CreateWindowExW(extended, windowClass, title, WS_CHILD | style,
        0, 0, 0, 0, parent, reinterpret_cast<HMENU>(static_cast<INT_PTR>(id)), instance_, nullptr));
}

HWND MainWindow::PanelWindow(bool overlay)
{
    auto panel = Child(PanelClass, L"", WS_CLIPSIBLINGS | WS_CLIPCHILDREN, window_, 0,
        WS_EX_CONTROLPARENT | (overlay ? WS_EX_LAYERED : 0));
    if (overlay)
        winrt::check_bool(SetLayeredWindowAttributes(panel, OverlayKey, 0, LWA_COLORKEY));
    DragAcceptFiles(panel, TRUE);
    return panel;
}

bool MainWindow::HasTransparentBackground(HWND panel) const
{
    return panel != status_ && (GetWindowLongPtrW(panel, GWL_EXSTYLE) & WS_EX_LAYERED) != 0;
}

void MainWindow::MakeControls()
{
    auto label = [&](HWND parent, Control id, const wchar_t* caption = L"", DWORD style = SS_LEFT | SS_NOPREFIX | SS_ENDELLIPSIS) {
        controls_[id] = Child(L"STATIC", caption, WS_VISIBLE | style, parent, id + 1);
    };
    auto button = [&](HWND parent, Control id, const wchar_t* caption) {
        controls_[id] = Child(L"BUTTON", caption, WS_VISIBLE | WS_TABSTOP | BS_OWNERDRAW, parent, id + 1);
        SetWindowSubclass(controls_[id], ButtonProcedure, 1, 0);
    };
    auto list = [&](HWND parent, Control id, DWORD ownerDraw = LBS_OWNERDRAWFIXED) {
        controls_[id] = Child(L"LISTBOX", L"", WS_VISIBLE | WS_TABSTOP | LBS_HASSTRINGS | LBS_NOTIFY |
            LBS_NOINTEGRALHEIGHT | ownerDraw, parent, id + 1);
        SetWindowSubclass(controls_[id], ListProcedure, 1, reinterpret_cast<DWORD_PTR>(this));
    };
    auto edit = [&](Control id) {
        controls_[id] = Child(L"EDIT", L"", WS_VISIBLE | WS_TABSTOP | WS_BORDER | ES_AUTOHSCROLL, settingsPanel_, id + 1);
        SendMessageW(controls_[id], EM_SETLIMITTEXT, 4096, 0);
    };

    status_ = PanelWindow(true);
    label(status_, StartIcon, L"MiniTV", SS_ICON | SS_CENTERIMAGE);
    SendMessageW(ControlAt(StartIcon), STM_SETICON, reinterpret_cast<WPARAM>(LoadIconW(instance_, MAKEINTRESOURCEW(LogoIcon))), 0);
    label(status_, StatusText, L"正在启动…", SS_CENTER | SS_NOPREFIX);
    button(status_, MainAction, L"导入直播源");
    connectingStatus_ = Child(L"STATIC", L"", WS_CLIPSIBLINGS | SS_CENTER | SS_NOPREFIX, window_, 0,
        WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE);

    osd_ = PanelWindow(true);
    label(osd_, OsdMark, L"", SS_OWNERDRAW);
    label(osd_, OsdTitle, L"", SS_OWNERDRAW);
    label(osd_, OsdProgramme);
    label(osd_, OsdMeta);
    button(osd_, OpenChannels, L"频道");
    button(osd_, Favorite, L"收藏");
    button(osd_, OpenInfo, L"信息");
    button(osd_, OpenSettings, L"设置");

    drawer_ = PanelWindow(true);
    label(drawer_, DrawerTitle, L"频道列表");
    button(drawer_, CloseDrawer, L"关闭");
    list(drawer_, Groups);
    list(drawer_, Channels, LBS_OWNERDRAWVARIABLE);
    label(drawer_, EmptyGroup);

    info_ = PanelWindow(true);
    label(info_, InfoTitle, L"播放信息");
    button(info_, CloseInfo, L"关闭");
    label(info_, InfoMark, L"", SS_OWNERDRAW);
    label(info_, InfoName);
    label(info_, InfoNotice);
    const wchar_t* labels[] = {L"分辨率", L"编码", L"帧率", L"码率", L"解码", L"传输", L"音频", L"时长", L"起播", L"缓冲", L"速度"};
    for (int i = 0; i < std::size(labels); ++i) {
        label(info_, static_cast<Control>(InfoLabel + i), labels[i]);
        label(info_, static_cast<Control>(InfoValue + i), L"—", SS_RIGHT | SS_NOPREFIX | SS_ENDELLIPSIS);
    }

    settingsPanel_ = PanelWindow(true);
    label(settingsPanel_, SettingsTitle, L"设置", SS_CENTER | SS_NOPREFIX);
    button(settingsPanel_, CloseSettings, L"关闭");
    button(settingsPanel_, TabSources, L"直播源");
    button(settingsPanel_, TabGuide, L"节目单");
    button(settingsPanel_, TabPlayback, L"播放");
    label(settingsPanel_, SourceTitle, L"导入直播源");
    label(settingsPanel_, SourceLabel, L"支持 M3U、M3U8 和分组 TXT 列表。");
    edit(SourceUrl);
    SendMessageW(ControlAt(SourceUrl), EM_SETCUEBANNER, FALSE, reinterpret_cast<LPARAM>(L"HTTP / HTTPS 列表地址"));
    button(settingsPanel_, ImportUrl, L"导入地址");
    button(settingsPanel_, ImportFile, L"从文件导入…");
    label(settingsPanel_, ImportStatus);
    label(settingsPanel_, SourceListTitle, L"已导入的直播源");
    list(settingsPanel_, Sources);
    button(settingsPanel_, UseSource, L"切换到此源");
    button(settingsPanel_, RefreshSource, L"刷新列表");
    button(settingsPanel_, RemoveSource, L"移除此源");

    label(settingsPanel_, GuideTitle, L"XMLTV 节目单");
    label(settingsPanel_, GuideLabel, L"支持 .xml 和 .xml.gz。留空时使用直播源附带的节目单。");
    edit(GuideUrl);
    controls_[PreferName] = Child(L"BUTTON", L"优先按频道名称匹配", WS_VISIBLE | WS_TABSTOP | BS_AUTOCHECKBOX,
        settingsPanel_, PreferName + 1);
    // Use WM_CTLCOLORSTATIC for the caption on the dark settings panel.
    SetWindowTheme(ControlAt(PreferName), L"", L"");
    button(settingsPanel_, SaveGuide, L"保存并刷新");
    label(settingsPanel_, GuideStatus, L"未配置节目单。");

    label(settingsPanel_, PlaybackTitle, L"播放");
    label(settingsPanel_, AgentLabel, L"User-Agent");
    edit(Agent);
    label(settingsPanel_, RefererLabel, L"Referer");
    edit(Referer);
    button(settingsPanel_, SavePlayback, L"保存播放设置");
    button(settingsPanel_, Fullscreen, L"全屏 (F11)");

    digits_ = PanelWindow();
    label(digits_, Digits);
    label(digits_, DigitPreview);
    toast_ = PanelWindow();
    label(toast_, Toast, L"", SS_CENTER | SS_CENTERIMAGE | SS_NOPREFIX | SS_ENDELLIPSIS);
}

void MainWindow::Create()
{
    dpi_ = static_cast<int>(GetDpiForWindow(window_));
    const BOOL dark = TRUE;
    DwmSetWindowAttribute(window_, DWMWA_USE_IMMERSIVE_DARK_MODE, &dark, sizeof(dark));
    panelBrush_ = CreateSolidBrush(PanelColor);
    inputBrush_ = CreateSolidBrush(InputColor);
    keyBrush_ = CreateSolidBrush(OverlayKey);
    video_ = Child(VideoClass, L"", WS_VISIBLE | WS_CLIPSIBLINGS, window_, 0);
    // Keep the gradient and native controls in separate layered children so text stays opaque.
    backdrop_ = Child(PanelClass, L"", WS_CLIPSIBLINGS, window_, 0, WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE);
    DragAcceptFiles(window_, TRUE);
    DragAcceptFiles(video_, TRUE);
    MakeControls();
    UpdateFonts();
    try {
        playback_ = std::make_unique<Playback>(window_, video_, [this](auto update) { PlaybackUpdated(std::move(update)); });
    } catch (const winrt::hresult_error&) {
        ShowToast(L"无法启动 Windows 媒体播放组件。");
    }
    try {
        path_ = LibraryPath();
        library_ = Library::Load(path_);
    } catch (...) {
        ShowToast(L"无法读取本地直播源记录。");
    }
    ChooseTab(Tab::Sources);
    LoadActiveSource();
    SetTimer(window_, PlaybackTimer, 200, nullptr);
    SetTimer(window_, GuideTimer, 30'000, nullptr);
    Layout();
}

void MainWindow::UpdateFonts()
{
    auto font = [&](int size, int weight, const wchar_t* family = L"Segoe UI") {
        return CreateFontW(-Scale(size), 0, 0, 0, weight, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
            CLIP_DEFAULT_PRECIS, ANTIALIASED_QUALITY, DEFAULT_PITCH, family);
    };
    const auto oldText = std::exchange(textFont_, font(14, FW_NORMAL));
    const auto oldHead = std::exchange(headingFont_, font(20, FW_SEMIBOLD));
    const auto oldSmall = std::exchange(smallFont_, font(12, FW_NORMAL));
    const auto oldRow = std::exchange(rowFont_, font(14, FW_SEMIBOLD));
    const auto oldIcon = std::exchange(iconFont_, font(19, FW_NORMAL, L"Segoe MDL2 Assets"));
    for (const auto item : controls_)
        SendMessageW(item, WM_SETFONT, reinterpret_cast<WPARAM>(textFont_), FALSE);
    for (const auto id : {OsdTitle, DrawerTitle, InfoTitle, InfoName, SettingsTitle, SourceTitle,
                          SourceListTitle, GuideTitle, PlaybackTitle, Digits})
        SendMessageW(ControlAt(id), WM_SETFONT, reinterpret_cast<WPARAM>(headingFont_), TRUE);
    for (const auto id : {ImportStatus, GuideStatus, DigitPreview})
        SendMessageW(ControlAt(id), WM_SETFONT, reinterpret_cast<WPARAM>(smallFont_), TRUE);
    SendMessageW(ControlAt(Groups), LB_SETITEMHEIGHT, 0, Scale(41));
    SendMessageW(ControlAt(Sources), LB_SETITEMHEIGHT, 0, Scale(40));
    UpdateChannelHeights();
    DeleteObject(oldText);
    DeleteObject(oldHead);
    DeleteObject(oldSmall);
    DeleteObject(oldRow);
    DeleteObject(oldIcon);
}

void MainWindow::Place(HWND window, int x, int y, int width, int height, HWND above)
{
    const auto flags = SWP_NOACTIVATE | (GetParent(window) == window_ ? 0u : SWP_NOZORDER);
    SetWindowPos(window, above, x, y, (std::max)(0, width), (std::max)(0, height), flags);
}

void MainWindow::Layout()
{
    RECT bounds{};
    GetClientRect(window_, &bounds);
    Layout(bounds.right, bounds.bottom);
}

void MainWindow::Layout(int width, int height)
{
    if (!video_ || !status_ || width <= 0 || height <= 0)
        return;
    Place(video_, 0, 0, width, height, HWND_BOTTOM);
    const int margin = Scale(24), gap = Scale(8), button = Scale(34);

    const int statusWidth = (std::min)(width - 2 * margin, Scale(480));
    const int statusHeight = Scale(statusMode_ == StatusMode::Import ? 175 : statusMode_ == StatusMode::Retry ? 120 : 54);
    const int statusX = (width - statusWidth) / 2, statusY = (height - statusHeight) / 2;
    if (statusMode_ == StatusMode::Connecting) {
        UpdateConnectingStatus(statusX, statusY, statusWidth, statusHeight);
    } else {
        Place(status_, statusX, statusY, statusWidth, statusHeight);
        Place(StartIcon, (statusWidth - Scale(44)) / 2, Scale(17), Scale(44), Scale(44));
        Place(StatusText, margin, Scale(statusMode_ == StatusMode::Import ? 75 : 15), statusWidth - 2 * margin, Scale(50));
        Place(MainAction, (statusWidth - Scale(138)) / 2, statusHeight - Scale(48), Scale(138), button);
    }

    const int osdHeight = Scale(OsdHeight);
    Place(osd_, 0, height - osdHeight, width, osdHeight);
    const int markWidth = Scale(66), markHeight = Scale(34), osdButton = Scale(70);
    Place(OsdMark, margin, Scale(51), markWidth, markHeight);
    const int textLeft = Scale(102);
    const int controlsLeft = width - margin - 4 * osdButton;
    const int textWidth = controlsLeft - textLeft - Scale(14);
    Place(OsdTitle, textLeft, Scale(33), textWidth, Scale(27));
    Place(OsdProgramme, textLeft, Scale(64), textWidth, Scale(20));
    LayoutOsdMeta(!Text(ControlAt(OsdProgramme)).empty());
    for (int i = 0; i < 4; ++i)
        Place(static_cast<Control>(OpenChannels + i), controlsLeft + i * osdButton, Scale(39), osdButton, Scale(58));

    const int drawerWidth = (std::min)(width, Scale(DrawerWidth));
    Place(drawer_, 0, 0, drawerWidth, height);
    Place(DrawerTitle, Scale(22), Scale(20), drawerWidth - Scale(88), Scale(29));
    Place(CloseDrawer, drawerWidth - margin - button, Scale(20), button, button);
    const int listY = Scale(65), channelX = Scale(148);
    const int listHeight = height - listY - Scale(16);
    Place(Groups, margin, listY, Scale(114), listHeight);
    Place(Channels, channelX, listY, drawerWidth - channelX - margin, listHeight);
    Place(EmptyGroup, channelX + gap, listY + Scale(14), drawerWidth - channelX - margin - gap, Scale(46));

    const int infoWidth = (std::min)(width, Scale(InfoWidth));
    Place(info_, width - infoWidth, 0, infoWidth, height);
    const int infoMargin = Scale(28), infoLeft = Scale(104);
    Place(InfoTitle, infoMargin, Scale(20), infoWidth - Scale(90), Scale(29));
    Place(CloseInfo, infoWidth - margin - button, Scale(20), button, button);
    Place(InfoMark, infoMargin, Scale(65), markWidth, markHeight);
    Place(InfoName, infoLeft, Scale(69), infoWidth - infoLeft - margin, Scale(28));
    const int noticeHeight = std::min(Scale(42), std::max(0, height - Scale(116 + 11 * 17 + 14)));
    Place(InfoNotice, infoMargin, Scale(107), infoWidth - infoMargin - margin, noticeHeight);
    const int infoY = Scale(114) + (playbackStatus_.empty() ? 0 : noticeHeight);
    const int row = std::clamp((height - infoY - Scale(12)) / 11, Scale(17), Scale(33));
    const int textInset = (row - Scale(18)) / 2;
    for (int i = 0; i < 11; ++i) {
        const auto y = infoY + i * row + textInset;
        Place(static_cast<Control>(InfoLabel + i), infoMargin, y, Scale(72), Scale(19));
        Place(static_cast<Control>(InfoValue + i), infoLeft, y, infoWidth - infoLeft - margin, Scale(19));
    }
    Place(settingsPanel_, 0, 0, width, height);
    LayoutSettings(width, height);
    Place(digits_, margin, margin, Scale(218), Scale(76));
    Place(Digits, gap, gap, Scale(190), Scale(32));
    Place(DigitPreview, gap, Scale(43), Scale(190), Scale(23));
    const auto toastWidth = (std::min)(Scale(380), width - 2 * margin);
    Place(toast_, (width - toastWidth) / 2, height - Scale(64), toastWidth, Scale(39));
    Place(Toast, gap, 0, toastWidth - 2 * gap, Scale(39));
    UpdateBackdrop(RECT{0, 0, width, height});
}

void MainWindow::LayoutSettings(int width, int height)
{
    const auto margin = Scale(24), content = Scale(192);
    const auto field = (std::min)(width - content - margin, Scale(460));
    const auto line = Scale(28), button = Scale(34), gap = Scale(8);
    Place(SettingsTitle, Scale(72), Scale(19), width - Scale(144), line);
    Place(CloseSettings, width - margin - button, Scale(17), button, button);
    for (int i = 0; i < 3; ++i)
        Place(static_cast<Control>(TabSources + i), margin, Scale(67 + i * 41), Scale(144), Scale(39));

    const auto sourceWidth = std::min(field, Scale(296));
    Place(SourceTitle, content, Scale(66), sourceWidth, line);
    Place(SourceLabel, content, Scale(99), sourceWidth, Scale(21));
    Place(SourceUrl, content, Scale(127), sourceWidth - Scale(86) - gap, Scale(35));
    Place(ImportUrl, content + sourceWidth - Scale(86), Scale(127), Scale(86), Scale(35));
    Place(ImportFile, content, Scale(173), Scale(110), button);
    Place(ImportStatus, content, Scale(215), field, Scale(35));
    const auto sourcesTop = std::min(Scale(291), height - Scale(94));
    Place(SourceListTitle, content, sourcesTop - Scale(36), sourceWidth, line);
    const auto listRoom = std::max(0, height - sourcesTop - Scale(53));
    const auto listHeight = std::min(static_cast<int>(std::clamp<size_t>(library_.sources.size(), 1, 5)) * Scale(40), listRoom);
    Place(Sources, content, sourcesTop, sourceWidth, listHeight);
    const int actionX[] = {0, 109, 203};
    const int actionWidth[] = {99, 84, 84};
    for (int i = 0; i < 3; ++i)
        Place(static_cast<Control>(UseSource + i), content + Scale(actionX[i]), sourcesTop + listHeight + Scale(12), Scale(actionWidth[i]), button);

    Place(GuideTitle, content, Scale(66), field, line);
    Place(GuideLabel, content, Scale(99), field, Scale(40));
    Place(GuideUrl, content, Scale(141), field, Scale(35));
    Place(PreferName, content, Scale(191), Scale(212), button);
    Place(SaveGuide, content, Scale(233), Scale(112), button);
    Place(GuideStatus, content, Scale(279), field, Scale(50));

    Place(PlaybackTitle, content, Scale(66), field, line);
    Place(AgentLabel, content, Scale(107), field, Scale(21));
    Place(Agent, content, Scale(131), field, Scale(35));
    Place(RefererLabel, content, Scale(184), field, Scale(21));
    Place(Referer, content, Scale(208), field, Scale(35));
    Place(SavePlayback, content, Scale(260), Scale(116), button);
    Place(Fullscreen, content + Scale(126), Scale(260), Scale(116), button);
}

void MainWindow::UpdateBackdrop(const RECT& bounds)
{
    if (!backdrop_)
        return;
    if (panel_ == Panel::None || bounds.right <= 0 || bounds.bottom <= 0) {
        ShowWindow(backdrop_, SW_HIDE);
        return;
    }
    if (backdropPanel_ != panel_ || backdropDpi_ != dpi_ || backdropSize_.cx != bounds.right || backdropSize_.cy != bounds.bottom) {
        const int width = bounds.right, height = bounds.bottom;
        BITMAPINFO bitmap{};
        bitmap.bmiHeader = {sizeof(BITMAPINFOHEADER), width, -height, 1, 32, BI_RGB};
        void* data{};
        const auto surface = CreateDIBSection(nullptr, &bitmap, DIB_RGB_COLORS, &data, nullptr, 0);
        const auto dc = CreateCompatibleDC(nullptr);
        if (surface && dc) {
            const auto before = SelectObject(dc, surface);
            const auto pixels = static_cast<std::uint32_t*>(data);
            if (panel_ == Panel::Settings) {
                std::fill_n(pixels, static_cast<size_t>(width) * height, ShadePixel(245));
            } else if (panel_ == Panel::Osd) {
                const auto extent = std::min(height, Scale(OsdHeight));
                for (int y = 0; y < height; ++y) {
                    const auto fromBottom = height - y;
                    const auto alpha = fromBottom > extent ? 54 :
                        ShadeAlpha(1 - (fromBottom - 1) / static_cast<double>(extent), 54, 223, 249, 0.4);
                    std::fill_n(pixels + static_cast<size_t>(y) * width, width, ShadePixel(alpha));
                }
            } else {
                const auto drawerWidth = std::min(width, Scale(DrawerWidth));
                const auto infoStart = width - std::min(width, Scale(InfoWidth));
                for (int x = 0; x < width; ++x) {
                    auto alpha = 68u;
                    if (panel_ == Panel::Drawer && x < drawerWidth)
                        alpha = ShadeAlpha(x / static_cast<double>(drawerWidth), 247, 225, 151, 0.63);
                    else if (panel_ == Panel::Info && x >= infoStart)
                        alpha = ShadeAlpha((x - infoStart) / static_cast<double>(width - infoStart), 156, 234, 250, 0.48);
                    pixels[x] = ShadePixel(alpha);
                }
                for (int y = 1; y < height; ++y)
                    std::copy_n(pixels, width, pixels + static_cast<size_t>(y) * width);
            }
            POINT at{}, source{};
            SIZE size{width, height};
            BLENDFUNCTION blend{AC_SRC_OVER, 0, 255, AC_SRC_ALPHA};
            if (UpdateLayeredWindow(backdrop_, nullptr, &at, &size, dc, &source, 0, &blend, ULW_ALPHA)) {
                backdropPanel_ = panel_;
                backdropDpi_ = dpi_;
                backdropSize_ = {bounds.right, bounds.bottom};
            }
            SelectObject(dc, before);
        }
        DeleteDC(dc);
        DeleteObject(surface);
    }
    if (backdropPanel_ == panel_) {
        const auto content = panel_ == Panel::Drawer ? drawer_ : panel_ == Panel::Info ? info_ :
            panel_ == Panel::Osd ? osd_ : settingsPanel_;
        SetWindowPos(backdrop_, content, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
    }
}

LRESULT MainWindow::VideoMouse(UINT message, WPARAM w, LPARAM l)
{
    const auto pane = panel_ == Panel::Drawer ? drawer_ : panel_ == Panel::Info ? info_ :
        panel_ == Panel::Osd ? osd_ : panel_ == Panel::Settings ? settingsPanel_ : nullptr;
    if (pane) {
        // Windows sends clicks on color-keyed pixels to the video. Use the full control bounds there.
        POINT point{GET_X_LPARAM(l), GET_Y_LPARAM(l)};
        if (message == WM_SETCURSOR)
            GetCursorPos(&point);
        else if (message != WM_MOUSEWHEEL)
            ClientToScreen(video_, &point);
        RECT bounds{};
        if (GetWindowRect(pane, &bounds) && PtInRect(&bounds, point)) {
            for (auto target = GetTopWindow(pane); target; target = GetWindow(target, GW_HWNDNEXT)) {
                if (!IsWindowVisible(target) || !IsWindowEnabled(target) ||
                    !GetWindowRect(target, &bounds) || !PtInRect(&bounds, point))
                    continue;
                if (message == WM_SETCURSOR)
                    return SendMessageW(target, message, reinterpret_cast<WPARAM>(target), l);
                if (message == WM_MOUSEWHEEL)
                    return SendMessageW(target, message, w, l);
                ScreenToClient(target, &point);
                return SendMessageW(target, message, w, MAKELPARAM(point.x, point.y));
            }
            if (panel_ != Panel::Osd && message != WM_SETCURSOR)
                return 0;
        }
    }
    if (message == WM_SETCURSOR || message == WM_MOUSEMOVE)
        return DefWindowProcW(video_, message, w, l);
    return SendMessageW(window_, message, w, l);
}

LRESULT MainWindow::Handle(UINT message, WPARAM w, LPARAM l)
{
    switch (message) {
    case WM_CREATE:
        Create();
        return 0;
    case WM_SIZE:
        if (w != SIZE_MINIMIZED)
            Layout(LOWORD(l), HIWORD(l));
        return 0;
    case WM_GETMINMAXINFO: {
        auto& size = *reinterpret_cast<MINMAXINFO*>(l);
        size.ptMinTrackSize = {Scale(700), Scale(420)};
        return 0;
    }
    case WM_DPICHANGED: {
        dpi_ = LOWORD(w);
        UpdateFonts();
        auto rect = *reinterpret_cast<const RECT*>(l);
        if (previousWindow_.length) {
            MONITORINFO monitor{sizeof(monitor), {}, {}, 0};
            if (GetMonitorInfoW(MonitorFromWindow(window_, MONITOR_DEFAULTTONEAREST), &monitor))
                rect = monitor.rcMonitor;
        }
        SetWindowPos(window_, nullptr, rect.left, rect.top, rect.right - rect.left, rect.bottom - rect.top,
            SWP_NOZORDER | SWP_NOACTIVATE);
        Layout();
        return 0;
    }
    case WM_DESTROY:
        Shutdown();
        PostQuitMessage(0);
        return 0;
    case WM_CLOSE:
        Shutdown();
        DestroyWindow(window_);
        return 0;
    case WM_COMMAND:
        if (LOWORD(w) > 0 && LOWORD(w) <= ControlCount && Command(static_cast<Control>(LOWORD(w) - 1), HIWORD(w)))
            return 0;
        break;
    case WM_TIMER:
        Timer(w);
        return 0;
    case WM_LBUTTONDOWN:
        if (panel_ == Panel::Drawer || panel_ == Panel::Info)
            ShowPanel(Panel::None);
        else if (panel_ != Panel::Settings)
            ToggleOsd();
        return 0;
    case WM_LBUTTONDBLCLK:
        if (panel_ != Panel::Settings)
            ShowPanel(Panel::Drawer);
        return 0;
    case WM_RBUTTONUP:
        if (Current() && panel_ != Panel::Settings)
            ShowPanel(panel_ == Panel::Info ? Panel::None : Panel::Info);
        return 0;
    case WM_MOUSEWHEEL:
        if (panel_ == Panel::None || panel_ == Panel::Osd)
            QueueZap(GET_WHEEL_DELTA_WPARAM(w) > 0 ? -1 : 1, false);
        return 0;
    case WM_DROPFILES:
        Drop(reinterpret_cast<HDROP>(w));
        return 0;
    case WM_MEASUREITEM: {
        auto& item = *reinterpret_cast<MEASUREITEMSTRUCT*>(l);
        item.itemHeight = Scale(item.CtlID == Channels + 1 ? ChannelRowHeight(ChannelSchedule(item.itemID)) : 40);
        return TRUE;
    }
    case WM_DRAWITEM: {
        const auto& item = *reinterpret_cast<const DRAWITEMSTRUCT*>(l);
        const auto state = SaveDC(item.hDC);
        Draw(item);
        if (state)
            RestoreDC(item.hDC, state);
        return TRUE;
    }
    case WM_CTLCOLORSTATIC:
    case WM_CTLCOLOREDIT:
    case WM_CTLCOLORBTN:
    case WM_CTLCOLORLISTBOX: {
        auto dc = reinterpret_cast<HDC>(w);
        const auto control = reinterpret_cast<HWND>(l);
        const auto id = GetDlgCtrlID(control) - 1;
        const bool input = message == WM_CTLCOLOREDIT || id == Agent || id == Referer || id == GuideUrl || id == SourceUrl;
        const bool transparent = !input && HasTransparentBackground(GetParent(control));
        const bool muted = id == OsdMeta || id == SourceLabel || id == ImportStatus || id == GuideLabel || id == GuideStatus ||
            id == DigitPreview || id == EmptyGroup ||
            (id >= InfoLabel && id < InfoValue);
        SetTextColor(dc, id == InfoName || id == InfoNotice || id == Digits ? Accent : muted ? Muted : Ink);
        SetBkMode(dc, OPAQUE);
        SetBkColor(dc, input ? InputColor : transparent ? OverlayKey : PanelColor);
        return reinterpret_cast<LRESULT>(input ? inputBrush_ : transparent ? keyBrush_ : panelBrush_);
    }
    case Playback::EventMessage:
        if (!closing_ && playback_)
            playback_->OnEvent(w, l);
        return 0;
    case SelectChannel:
        if (panel_ == Panel::Drawer)
            PlaySelection();
        return 0;
    }
    return DefWindowProcW(window_, message, w, l);
}

bool MainWindow::Command(Control id, int code)
{
    if (id == Groups && code == LBN_SELCHANGE) {
        RefreshChannels();
        return true;
    }
    if (id == Sources && code == LBN_SELCHANGE) {
        SourceButtons();
        return true;
    }
    if (code != BN_CLICKED)
        return false;
    switch (id) {
    case MainAction:
        if (statusMode_ == StatusMode::Import)
            DisplaySettings();
        else if (statusMode_ == StatusMode::Retry && Current())
            Tune(channel_, true);
        break;
    case OpenChannels: ShowPanel(Panel::Drawer); break;
    case OpenInfo: ShowPanel(Panel::Info); break;
    case OpenSettings: DisplaySettings(); break;
    case Favorite: ToggleFavorite(); break;
    case CloseDrawer:
    case CloseInfo:
    case CloseSettings: ShowPanel(Panel::None); break;
    case TabSources: ChooseTab(Tab::Sources); break;
    case TabGuide: ChooseTab(Tab::Guide); break;
    case TabPlayback: ChooseTab(Tab::Playback); break;
    case ImportUrl: ImportByUrl(); break;
    case ImportFile: ImportFromFile(); break;
    case UseSource:
    case RefreshSource:
    case RemoveSource: SourceAction(id); break;
    case SaveGuide: SaveGuideSettings(); break;
    case SavePlayback: SavePlaybackSettings(); break;
    case Fullscreen: FullScreen(); break;
    default: return false;
    }
    return true;
}

bool MainWindow::Key(const MSG& message)
{
    if (closing_ || GetAncestor(message.hwnd, GA_ROOT) != window_)
        return false;
    const auto key = message.wParam;
    const bool repeat = (message.lParam & (1ll << 30)) != 0;
    if (key == VK_F11) {
        if (!repeat)
            FullScreen();
        return true;
    }
    if (key == VK_ESCAPE) {
        if (!digitsText_.empty() || zapIndex_ >= 0)
            CancelTuneKeys();
        else if (panel_ != Panel::None)
            ShowPanel(Panel::None);
        else if (previousWindow_.length)
            FullScreen();
        else
            return false;
        return true;
    }
    const auto focused = GetFocus();
    wchar_t type[16]{};
    GetClassNameW(focused, type, std::size(type));
    const bool isButton = std::wstring_view(type) == L"Button";
    if (panel_ == Panel::Settings) {
        if (key == VK_RETURN && isButton) {
            SendMessageW(focused, BM_CLICK, 0, 0);
            return true;
        }
        if (key == VK_RETURN && focused == ControlAt(SourceUrl)) {
            ImportByUrl();
            return true;
        }
        return false;
    }
    if ((GetKeyState(VK_CONTROL) | GetKeyState(VK_MENU) | GetKeyState(VK_SHIFT)) & 0x8000)
        return false;
    if (key == VK_RETURN && !digitsText_.empty()) {
        CommitDigits();
        return true;
    }
    if (panel_ == Panel::Drawer && (key == VK_LEFT || key == VK_RIGHT || key == VK_RETURN) && !(isButton && key == VK_RETURN)) {
        if (key == VK_RETURN && focused == ControlAt(Channels))
            PlaySelection();
        else
            SetFocus(ControlAt(key == VK_LEFT ? Groups : Channels));
        return true;
    }
    if (key == VK_RETURN && isButton) {
        SendMessageW(focused, BM_CLICK, 0, 0);
        return true;
    }
    if ((key == VK_UP || key == VK_DOWN) && (panel_ == Panel::None || panel_ == Panel::Osd)) {
        QueueZap(key == VK_UP ? -1 : 1, repeat);
        return true;
    }
    if (key == VK_RETURN) {
        ShowPanel(Panel::Drawer);
        return true;
    }
    if (key == VK_SPACE && !isButton) {
        ToggleOsd(true);
        return true;
    }
    if (key == 'I' && Current()) {
        ShowPanel(panel_ == Panel::Info ? Panel::None : Panel::Info);
        return true;
    }
    if (key == 'S') {
        DisplaySettings();
        return true;
    }
    if (!repeat && ((key >= '0' && key <= '9') || (key >= VK_NUMPAD0 && key <= VK_NUMPAD9))) {
        QueueDigit(static_cast<int>(key >= VK_NUMPAD0 ? key - VK_NUMPAD0 : key - '0'));
        return true;
    }
    return false;
}

void MainWindow::Timer(UINT_PTR id)
{
    if (closing_)
        return;
    switch (id) {
    case PlaybackTimer:
        if (playback_)
            playback_->Tick();
        break;
    case OsdTimer: {
        POINT point{};
        GetCursorPos(&point);
        RECT bounds{};
        GetWindowRect(osd_, &bounds);
        if (panel_ == Panel::Osd && !PtInRect(&bounds, point))
            ShowPanel(Panel::None);
        break;
    }
    case ZapTimer:
        KillTimer(window_, id);
        CommitZap();
        break;
    case DigitTimer:
        KillTimer(window_, id);
        CommitDigits();
        break;
    case ToastTimer:
        KillTimer(window_, id);
        ShowWindow(toast_, SW_HIDE);
        break;
    case GuideTimer:
        UpdateProgramme();
        if (panel_ == Panel::Drawer)
            UpdateChannelHeights();
        break;
    }
}

void MainWindow::ShowPanel(Panel next, bool focus)
{
    const bool drawerOpen = panel_ == Panel::Drawer;
    panel_ = next;
    ShowWindow(osd_, next == Panel::Osd ? SW_SHOWNA : SW_HIDE);
    ShowWindow(drawer_, next == Panel::Drawer ? SW_SHOWNA : SW_HIDE);
    ShowWindow(info_, next == Panel::Info ? SW_SHOWNA : SW_HIDE);
    ShowWindow(settingsPanel_, next == Panel::Settings ? SW_SHOWNA : SW_HIDE);
    KillTimer(window_, OsdTimer);
    if (next == Panel::Osd) {
        UpdateProgramme();
        UpdateChannelInfo();
        SetTimer(window_, OsdTimer, 5000, nullptr);
        SetFocus(focus ? ControlAt(OpenChannels) : video_);
    } else if (next == Panel::Drawer) {
        RefreshChannels(drawerOpen);
        SetFocus(rows_.empty() ? ControlAt(Groups) : ControlAt(Channels));
    } else if (next == Panel::Info) {
        UpdateChannelInfo();
        SetFocus(video_);
    } else if (next == Panel::None) {
        SetFocus(video_);
    }
    Layout();
}

void MainWindow::ToggleOsd(bool focus)
{
    if (!Current())
        DisplaySettings();
    else
        ShowPanel(panel_ == Panel::Osd ? Panel::None : Panel::Osd, focus);
}

void MainWindow::FullScreen()
{
    constexpr LONG_PTR normal = WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN | WS_VISIBLE;
    if (previousWindow_.length) {
        SetWindowLongPtrW(window_, GWL_STYLE, normal);
        SetWindowPlacement(window_, &previousWindow_);
        SetWindowPos(window_, nullptr, 0, 0, 0, 0, SWP_FRAMECHANGED | SWP_NOSIZE | SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE);
        previousWindow_ = {};
    } else {
        MONITORINFO monitor{sizeof(monitor), {}, {}, 0};
        if (!GetMonitorInfoW(MonitorFromWindow(window_, MONITOR_DEFAULTTONEAREST), &monitor))
            return;
        previousWindow_.length = sizeof(previousWindow_);
        GetWindowPlacement(window_, &previousWindow_);
        if (IsZoomed(window_))
            ShowWindow(window_, SW_RESTORE);
        const auto& bounds = monitor.rcMonitor;
        SetWindowLongPtrW(window_, GWL_STYLE, (normal & ~WS_OVERLAPPEDWINDOW) | WS_POPUP);
        SetWindowPos(window_, HWND_TOP, bounds.left, bounds.top, bounds.right - bounds.left, bounds.bottom - bounds.top,
            SWP_FRAMECHANGED | SWP_NOACTIVATE);
    }
    Text(ControlAt(Fullscreen), previousWindow_.length ? L"退出全屏 (F11)" : L"全屏 (F11)");
}

void MainWindow::Shutdown()
{
    if (closing_)
        return;
    closing_ = true;
    settings_.importStop.request_stop();
    settings_.guideStop.request_stop();
    logoStop_.request_stop();
    playback_.reset();
}

void MainWindow::Drop(HDROP drop)
{
    std::wstring path;
    if (!settings_.importing && DragQueryFileW(drop, 0xffffffff, nullptr, 0) == 1) {
        const auto length = DragQueryFileW(drop, 0, nullptr, 0);
        path.resize(length + 1);
        path.resize(DragQueryFileW(drop, 0, path.data(), length + 1));
    }
    DragFinish(drop);
    const auto ext = Lower(std::filesystem::path(path).extension().wstring());
    if (ext == L".m3u" || ext == L".m3u8" || ext == L".txt") {
        DisplaySettings();
        Import(std::wstring(FileUri(path).AbsoluteUri()), true);
    }
}

void MainWindow::ShowStatus(std::wstring text, StatusMode mode)
{
    if (text.empty())
        mode = StatusMode::Message;
    const bool relayout = statusMode_ != mode || playbackStatus_.empty() != text.empty();
    if (!relayout && playbackStatus_ == text)
        return;
    playbackStatus_ = std::move(text);
    statusMode_ = mode;
    if (mode == StatusMode::Connecting) {
        ShowWindow(status_, SW_HIDE);
        Text(connectingStatus_, playbackStatus_);
        Layout();
        return;
    }

    ShowWindow(connectingStatus_, SW_HIDE);
    Text(ControlAt(StatusText), playbackStatus_);
    const bool hasAction = mode == StatusMode::Import || mode == StatusMode::Retry;
    if (hasAction)
        Text(ControlAt(MainAction), mode == StatusMode::Import ? L"导入直播源" : L"重新播放");
    ShowWindow(ControlAt(StartIcon), mode == StatusMode::Import ? SW_SHOWNA : SW_HIDE);
    ShowWindow(ControlAt(MainAction), hasAction ? SW_SHOWNA : SW_HIDE);
    ShowWindow(status_, playbackStatus_.empty() ? SW_HIDE : SW_SHOWNA);
    if (relayout) {
        Layout();
        RedrawWindow(status_, nullptr, nullptr, RDW_INVALIDATE | RDW_ERASE | RDW_ALLCHILDREN);
    }
}

void MainWindow::UpdateConnectingStatus(int x, int y, int width, int height)
{
    const int margin = Scale(24);
    if (width <= 2 * margin) {
        ShowWindow(connectingStatus_, SW_HIDE);
        return;
    }

    BITMAPINFO bitmap{};
    bitmap.bmiHeader = {sizeof(BITMAPINFOHEADER), width, -height, 1, 32, BI_RGB};
    void* data{};
    const auto surface = CreateDIBSection(nullptr, &bitmap, DIB_RGB_COLORS, &data, nullptr, 0);
    const auto dc = CreateCompatibleDC(nullptr);
    bool updated = false;
    if (surface && dc) {
        const auto previous = SelectObject(dc, surface);
        if (previous) {
            const auto pixels = static_cast<std::uint32_t*>(data);
            const auto count = static_cast<size_t>(width) * height;
            std::fill_n(pixels, count, 0u);
            SelectObject(dc, textFont_);
            DrawTextLine(dc, playbackStatus_, {margin, Scale(15), width - margin, height}, RGB(255, 255, 255), DT_CENTER);
            GdiFlush();
            // The white-on-black mask stores glyph coverage. Use it to premultiply the light text color.
            constexpr auto red = Ink & 0xffu, green = (Ink >> 8) & 0xffu, blue = Ink >> 16;
            for (size_t i = 0; i < count; ++i) {
                const auto alpha = pixels[i] & 0xffu;
                pixels[i] = (alpha << 24) | ((red * alpha / 255) << 16) | ((green * alpha / 255) << 8) | (blue * alpha / 255);
            }
            SIZE size{width, height};
            POINT source{};
            BLENDFUNCTION blend{AC_SRC_OVER, 0, 255, AC_SRC_ALPHA};
            updated = UpdateLayeredWindow(connectingStatus_, nullptr, nullptr, &size, dc, &source, 0, &blend, ULW_ALPHA) != FALSE;
            SelectObject(dc, previous);
        }
    }
    DeleteDC(dc);
    DeleteObject(surface);
    if (updated)
        SetWindowPos(connectingStatus_, HWND_TOP, x, y, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
    else
        ShowWindow(connectingStatus_, SW_HIDE);
}

void MainWindow::ShowToast(std::wstring text)
{
    Text(ControlAt(Toast), text);
    ShowWindow(toast_, SW_SHOWNA);
    SetWindowPos(toast_, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
    SetTimer(window_, ToastTimer, 2600, nullptr);
}

bool MainWindow::Save(Library state)
{
    try {
        state.Save(path_);
        library_ = std::move(state);
        return true;
    } catch (...) {
        ShowToast(L"无法保存 MiniTV 的本地设置。");
        return false;
    }
}

const Channel* MainWindow::Current() const
{
    const auto source = library_.ActiveSource();
    return source && channel_ >= 0 && static_cast<size_t>(channel_) < source->channels.size() ? &source->channels[channel_] : nullptr;
}

void MainWindow::LoadActiveSource()
{
    CancelTuneKeys();
    details_.reset();
    if (const auto source = library_.ActiveSource()) {
        int index = 0;
        for (const auto& address : library_.history) {
            const auto found = std::ranges::find(source->channels, address, &Channel::address);
            if (found != source->channels.end()) {
                index = static_cast<int>(found - source->channels.begin());
                break;
            }
        }
        Tune(index, true);
    } else {
        channel_ = -1;
        if (playback_)
            playback_->Clear();
        ShowStatus(L"导入 M3U、M3U8 或 TXT 直播列表", StatusMode::Import);
    }
    RefreshGroups();
    RefreshSources();
    LoadGuide(false);
}

void MainWindow::Tune(int index, bool keepDrawer, Clock::time_point requestedAt)
{
    CancelTuneKeys();
    if (!keepDrawer && panel_ != Panel::Settings)
        ShowPanel(Panel::None);
    channel_ = index;
    details_.reset();
    const auto channel = Current();
    if (!channel)
        return;
    if (playback_)
        playback_->Change(*channel, library_.playback, requestedAt);
    else
        ShowStatus(L"无法启动 Windows 媒体播放组件。");
    UpdateProgramme();
    UpdateChannelInfo();
    if (panel_ == Panel::Drawer)
        InvalidateRect(ControlAt(Channels), nullptr, FALSE);
}

void MainWindow::PlaybackUpdated(PlaybackUpdate update)
{
    if (closing_)
        return;
    const bool first = !details_ && update.details.has_value();
    details_ = std::move(update.details);
    const auto mode = update.connecting ? StatusMode::Connecting : update.canRetry ? StatusMode::Retry : StatusMode::Message;
    ShowStatus(std::move(update.status), mode);
    UpdateChannelInfo();
    if (const auto channel = Current(); first && channel && (library_.history.empty() || library_.history.front() != channel->address)) {
        Library state = library_;
        state.Watch(*channel);
        if (Save(std::move(state)) && panel_ == Panel::Drawer && ListSelection(ControlAt(Groups)) == 2)
            RefreshChannels(true);
    }
}

void MainWindow::UpdateChannelInfo()
{
    const auto channel = Current();
    if (!channel)
        return;
    if (panel_ == Panel::Osd) {
        Text(ControlAt(OsdTitle), std::format(L"{:03}    {}", channel->number, channel->name));
        InvalidateRect(ControlAt(OsdTitle), nullptr, FALSE);
        auto meta = channel->group;
        if (details_) {
            for (const auto* value : {&details_->frameRate, &details_->codec, &details_->bitrate}) {
                if (*value != L"—")
                    meta += L" · " + *value;
            }
        }
        Text(ControlAt(OsdMeta), meta);
        const auto favorite = std::ranges::find(library_.favorites, channel->address) != library_.favorites.end();
        Text(ControlAt(Favorite), favorite ? L"已收藏" : L"收藏");
        InvalidateRect(ControlAt(OsdMark), nullptr, FALSE);
    } else if (panel_ == Panel::Info) {
        Text(ControlAt(InfoName), channel->name);
        Text(ControlAt(InfoNotice), playbackStatus_);
        const PlaybackDetails empty{L"—", L"—", L"—", L"—", L"—", L"—", L"—", L"—", 0};
        const auto& details = details_ ? *details_ : empty;
        const std::wstring values[] = {details.resolution, details.codec, details.frameRate, details.bitrate, L"Windows Media Foundation",
            Playback::TransportLabel(channel->address), details.audio, details.duration, details.startup, details.buffer,
            details_ ? std::format(L"{:.2f}×", details.rate) : L"—"};
        for (int i = 0; i < static_cast<int>(std::size(values)); ++i)
            Text(ControlAt(static_cast<Control>(InfoValue + i)), values[i]);
        InvalidateRect(ControlAt(InfoMark), nullptr, FALSE);
    }
}

void MainWindow::UpdateProgramme()
{
    if (const auto channel = Current(); channel && panel_ == Panel::Osd) {
        const auto schedule = guide_ ? guide_->At(*channel, WallClock::now(), library_.preferGuideName) : Schedule{};
        const auto programme = schedule.current ? schedule.current : schedule.next;
        const bool hadProgramme = !Text(ControlAt(OsdProgramme)).empty();
        Text(ControlAt(OsdProgramme), programme ? (schedule.current ? L"正在播 " : L"接下来 ") +
            DisplayTime(programme->start) + L" · " + programme->title : L"");
        if (hadProgramme != static_cast<bool>(programme))
            LayoutOsdMeta(programme != nullptr);
    }
}

void MainWindow::LayoutOsdMeta(bool hasProgramme)
{
    RECT bounds{};
    GetClientRect(ControlAt(OsdTitle), &bounds);
    Place(OsdMeta, Scale(102), Scale(hasProgramme ? 85 : 64), bounds.right, Scale(20));
    ShowWindow(ControlAt(OsdProgramme), hasProgramme ? SW_SHOWNA : SW_HIDE);
}

void MainWindow::ToggleFavorite()
{
    if (const auto channel = Current()) {
        Library state = library_;
        const auto removed = std::erase(state.favorites, channel->address);
        if (!removed)
            state.favorites.push_back(channel->address);
        if (Save(std::move(state))) {
            ShowToast(removed ? L"已取消收藏" : L"已收藏频道");
            UpdateChannelInfo();
        }
    }
}

void MainWindow::RefreshGroups()
{
    groups_ = {L"全部", L"收藏", L"最近"};
    if (const auto source = library_.ActiveSource()) {
        std::unordered_set<std::wstring> included;
        for (const auto& channel : source->channels) {
            if (included.insert(channel.group).second)
                groups_.push_back(channel.group);
        }
    }
    const auto list = ControlAt(Groups);
    SendMessageW(list, LB_RESETCONTENT, 0, 0);
    for (const auto& group : groups_)
        AddRow(list, group);
    Select(list, 0);
    RefreshChannels();
}

void MainWindow::RefreshChannels(bool preserve)
{
    if (panel_ != Panel::Drawer)
        return;
    const auto list = ControlAt(Channels);
    const auto source = library_.ActiveSource();
    const auto group = ListSelection(ControlAt(Groups));
    const auto selected = ListSelection(list);
    const auto previous = preserve && selected >= 0 && static_cast<size_t>(selected) < rows_.size() ? rows_[selected] : channel_;
    scheduleTime_ = WallClock::now();
    rows_.clear();
    if (source && group >= 0 && static_cast<size_t>(group) < groups_.size()) {
        if (group == 2) {
            for (const auto& address : library_.history) {
                const auto found = std::ranges::find(source->channels, address, &Channel::address);
                if (found != source->channels.end())
                    rows_.push_back(static_cast<int>(found - source->channels.begin()));
            }
        } else {
            const std::unordered_set<std::wstring> favorites(library_.favorites.begin(), library_.favorites.end());
            for (size_t i = 0; i < source->channels.size(); ++i) {
                const auto& channel = source->channels[i];
                if (group == 0 || (group == 1 ? favorites.contains(channel.address) : channel.group == groups_[group]))
                    rows_.push_back(static_cast<int>(i));
            }
        }
    }
    SendMessageW(list, WM_SETREDRAW, FALSE, 0);
    SendMessageW(list, LB_RESETCONTENT, 0, 0);
    if (source) {
        SendMessageW(list, LB_INITSTORAGE, rows_.size(), rows_.size() * 96);
        for (const auto index : rows_) {
            const auto& channel = source->channels[index];
            AddRow(list, std::format(L"{:03}  {}", channel.number, channel.name));
        }
        const auto match = std::ranges::find(rows_, previous);
        Select(list, match == rows_.end() ? 0 : static_cast<int>(match - rows_.begin()));
    }
    SendMessageW(list, WM_SETREDRAW, TRUE, 0);
    InvalidateRect(list, nullptr, TRUE);
    Text(ControlAt(EmptyGroup), group == 1 ? L"还没有收藏的频道。" : group == 2 ? L"还没有观看记录。" : L"暂无频道。按 S 导入直播源。");
    ShowWindow(list, rows_.empty() ? SW_HIDE : SW_SHOWNA);
    ShowWindow(ControlAt(EmptyGroup), rows_.empty() ? SW_SHOWNA : SW_HIDE);
    if (rows_.empty())
        SetFocus(ControlAt(Groups));
}

Schedule MainWindow::ChannelSchedule(size_t row) const
{
    const auto source = library_.ActiveSource();
    if (!guide_ || !source || row >= rows_.size() || static_cast<size_t>(rows_[row]) >= source->channels.size())
        return {};
    return guide_->At(source->channels[rows_[row]], scheduleTime_, library_.preferGuideName);
}

void MainWindow::UpdateChannelHeights()
{
    scheduleTime_ = WallClock::now();
    if (panel_ != Panel::Drawer || rows_.empty())
        return;
    const auto list = ControlAt(Channels);
    const auto top = SendMessageW(list, LB_GETTOPINDEX, 0, 0);
    for (size_t i = 0; i < rows_.size(); ++i) {
        const auto height = Scale(ChannelRowHeight(ChannelSchedule(i)));
        if (SendMessageW(list, LB_GETITEMHEIGHT, i, 0) != height)
            SendMessageW(list, LB_SETITEMHEIGHT, i, height);
    }
    SendMessageW(list, LB_SETTOPINDEX, top, 0);
    InvalidateRect(list, nullptr, FALSE);
}

void MainWindow::PlaySelection()
{
    const auto row = ListSelection(ControlAt(Channels));
    if (row >= 0 && static_cast<size_t>(row) < rows_.size())
        Tune(rows_[row], true);
}

void MainWindow::CancelTuneKeys()
{
    KillTimer(window_, ZapTimer);
    KillTimer(window_, DigitTimer);
    zapIndex_ = -1;
    digitsText_.clear();
    ShowWindow(digits_, SW_HIDE);
}

void MainWindow::QueueZap(int direction, bool repeat)
{
    const auto source = library_.ActiveSource();
    if (!source || !Current()) {
        DisplaySettings();
        return;
    }
    const auto now = Clock::now();
    const bool combine = repeat || zapIndex_ >= 0 || now - lastZapAt_ < ZapInterval;
    const auto index = zapIndex_ >= 0 ? zapIndex_ : channel_;
    CancelTuneKeys();
    tuneKeyAt_ = lastZapAt_ = now;
    const auto count = static_cast<int>(source->channels.size());
    zapIndex_ = (index + direction + count) % count;
    if (combine) {
        ShowPanel(Panel::None);
        SetTimer(window_, ZapTimer, static_cast<UINT>(ZapInterval.count()), nullptr);
    } else {
        CommitZap();
    }
}

void MainWindow::CommitZap()
{
    if (zapIndex_ >= 0)
        Tune(zapIndex_, false, tuneKeyAt_);
}

void MainWindow::QueueDigit(int digit)
{
    const auto source = library_.ActiveSource();
    if (!source) {
        DisplaySettings();
        return;
    }
    KillTimer(window_, ZapTimer);
    KillTimer(window_, DigitTimer);
    zapIndex_ = -1;
    tuneKeyAt_ = Clock::now();
    digitsText_ += static_cast<wchar_t>(L'0' + digit);
    const auto number = Decimal(digitsText_).value_or(0);
    const auto total = static_cast<int>(source->channels.size());
    const auto exact = number > 0 && number <= total;
    const auto longer = number > 0 && number <= total / 10;
    Text(ControlAt(Digits), digitsText_);
    Text(ControlAt(DigitPreview), exact ? source->channels[number - 1].name : L"");
    ShowWindow(digits_, SW_SHOWNA);
    if ((number && !longer) || digitsText_.size() == 8)
        CommitDigits();
    else
        SetTimer(window_, DigitTimer, 1200, nullptr);
}

void MainWindow::CommitDigits()
{
    const auto text = digitsText_;
    const auto number = Decimal(text).value_or(0);
    CancelTuneKeys();
    const auto source = library_.ActiveSource();
    if (source && number > 0 && static_cast<size_t>(number) <= source->channels.size())
        Tune(number - 1, panel_ == Panel::Drawer, tuneKeyAt_);
    else if (!text.empty())
        ShowToast(L"没有频道 " + text);
}

void MainWindow::DisplaySettings()
{
    ShowPanel(Panel::Settings);
    ChooseTab(Tab::Sources);
    Text(ControlAt(GuideUrl), library_.guideUrl);
    SendMessageW(ControlAt(PreferName), BM_SETCHECK, library_.preferGuideName ? BST_CHECKED : BST_UNCHECKED, 0);
    Text(ControlAt(Agent), library_.playback.userAgent);
    Text(ControlAt(Referer), library_.playback.referer);
    SetFocus(ControlAt(SourceUrl));
}

void MainWindow::ChooseTab(Tab tab)
{
    settings_.tab = tab;
    auto show = [&](Control first, Control last, Tab match) {
        for (int i = first; i <= last; ++i)
            ShowWindow(controls_[i], tab == match ? SW_SHOWNA : SW_HIDE);
    };
    show(SourceTitle, RemoveSource, Tab::Sources);
    show(GuideTitle, GuideStatus, Tab::Guide);
    show(PlaybackTitle, Fullscreen, Tab::Playback);
    if (tab == Tab::Sources)
        RefreshSources();
    for (const auto id : {TabSources, TabGuide, TabPlayback})
        InvalidateRect(ControlAt(id), nullptr, FALSE);
}

void MainWindow::RefreshSources()
{
    const auto list = ControlAt(Sources);
    const auto selected = ListSelection(list);
    SendMessageW(list, LB_RESETCONTENT, 0, 0);
    int active = -1;
    for (size_t i = 0; i < library_.sources.size(); ++i) {
        const auto& source = library_.sources[i];
        const bool current = source.address == library_.activeAddress;
        if (current)
            active = static_cast<int>(i);
        AddRow(list, std::format(L"{}{}  ·  {} 个频道", current ? L"正在使用  ·  " : L"", source.name, source.channels.size()));
    }
    Select(list, selected >= 0 && static_cast<size_t>(selected) < library_.sources.size() ? selected : active);
    SourceButtons();
    if (panel_ == Panel::Settings && settings_.tab == Tab::Sources) {
        RECT bounds{};
        GetClientRect(settingsPanel_, &bounds);
        LayoutSettings(bounds.right, bounds.bottom);
    }
}

void MainWindow::SourceButtons()
{
    const auto selected = ListSelection(ControlAt(Sources));
    const bool valid = !settings_.importing && selected >= 0 && static_cast<size_t>(selected) < library_.sources.size();
    EnableWindow(ControlAt(UseSource), valid && library_.sources[selected].address != library_.activeAddress);
    EnableWindow(ControlAt(RefreshSource), valid);
    EnableWindow(ControlAt(RemoveSource), valid);
    EnableWindow(ControlAt(ImportFile), !settings_.importing);
    EnableWindow(ControlAt(ImportUrl), !settings_.importing);
}

void MainWindow::ImportByUrl()
{
    const auto uri = WebUri(Trim(Text(ControlAt(SourceUrl))));
    if (!uri) {
        Text(ControlAt(ImportStatus), L"请输入有效的 HTTP 或 HTTPS 列表地址。");
        return;
    }
    Import(std::wstring(uri.AbsoluteUri()), true);
}

void MainWindow::ImportFromFile()
{
    std::wstring path(32'768, L'\0');
    OPENFILENAMEW dialog{};
    dialog.lStructSize = sizeof(dialog);
    dialog.hwndOwner = window_;
    dialog.lpstrTitle = L"导入直播源";
    dialog.lpstrFilter = L"直播列表 (*.m3u;*.m3u8;*.txt)\0*.m3u;*.m3u8;*.txt\0所有文件 (*.*)\0*.*\0";
    dialog.lpstrFile = path.data();
    dialog.nMaxFile = static_cast<DWORD>(path.size());
    dialog.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_EXPLORER;
    if (GetOpenFileNameW(&dialog))
        Import(std::wstring(FileUri(path.c_str()).AbsoluteUri()), true);
}

template<typename Work, typename Ready>
winrt::fire_and_forget MainWindow::Background(std::weak_ptr<MainWindow> owner, Work work, Ready ready)
{
    const winrt::apartment_context ui;
    std::optional<std::invoke_result_t<Work>> result;
    std::wstring error;
    try {
        co_await winrt::resume_background();
        MtaApartment apartment;
        result = work();
    } catch (const winrt::hresult_canceled&) {
        error = L"读取超时。";
    } catch (const winrt::hresult_error& failure) {
        error = failure.message();
    } catch (const std::exception&) {
        error = L"读取数据时发生错误。";
    }
    try {
        co_await ui;
        if (auto window = owner.lock(); window && !window->closing_)
            ready(*window, std::move(result), std::move(error));
    } catch (...) {
        // The UI apartment can shut down while a request is returning.
    }
}

void MainWindow::Import(std::wstring address, bool activate)
{
    if (settings_.importing || closing_)
        return;
    settings_.importing = true;
    SourceButtons();
    Text(ControlAt(ImportStatus), activate ? L"正在导入列表…" : L"正在刷新列表…");
    settings_.importStop = std::stop_source();
    Background(weak_from_this(), [address = std::move(address), options = library_.playback, stop = settings_.importStop.get_token()] {
        Deadline deadline(25s, stop);
        return LoadPlaylist(address, options, deadline.Token());
    }, [activate](MainWindow& self, std::optional<PlaylistSource> source, std::wstring error) {
        self.settings_.importing = false;
        self.SourceButtons();
        if (!source) {
            Text(self.ControlAt(ImportStatus), L"读取列表失败。" + error);
            return;
        }
        auto state = self.library_;
        const auto address = source->address;
        const auto count = source->channels.size();
        const auto label = std::format(L"{} · {} 个频道", source->name, count);
        state.Import(std::move(*source), activate);
        if (!self.Save(std::move(state))) {
            Text(self.ControlAt(ImportStatus), L"无法保存直播源。");
            return;
        }
        if (self.library_.activeAddress == address)
            self.LoadActiveSource();
        else
            self.RefreshSources();
        if (activate) {
            Text(self.ControlAt(SourceUrl), L"");
            if (self.panel_ == Panel::Settings && self.settings_.tab == Tab::Sources)
                self.ShowPanel(Panel::None);
        }
        Text(self.ControlAt(ImportStatus), label);
        self.ShowToast(activate ? std::format(L"已导入 {} 个频道", count) : L"直播源已刷新");
    });
}

void MainWindow::SourceAction(Control id)
{
    const auto selected = ListSelection(ControlAt(Sources));
    if (settings_.importing || selected < 0 || static_cast<size_t>(selected) >= library_.sources.size())
        return;
    const auto& source = library_.sources[selected];
    const auto address = source.address;
    if (id == RefreshSource) {
        Import(address, false);
        return;
    }
    if (id == UseSource) {
        auto state = library_;
        state.activeAddress = address;
        if (Save(std::move(state))) {
            LoadActiveSource();
            ShowPanel(Panel::None);
        }
    } else {
        const auto name = source.name;
        if (MessageBoxW(window_, (L"移除直播源「" + name + L"」？").c_str(), L"移除直播源",
            MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2) != IDYES)
            return;
        const bool active = library_.activeAddress == address;
        auto state = library_;
        state.Remove(address);
        if (Save(std::move(state))) {
            if (active)
                LoadActiveSource();
            else
                RefreshSources();
            Text(ControlAt(ImportStatus), L"已移除 " + name + L"。");
        }
    }
}

void MainWindow::SaveGuideSettings()
{
    auto state = library_;
    auto address = Trim(Text(ControlAt(GuideUrl)));
    if (!address.empty()) {
        const auto uri = WebUri(address);
        if (!uri) {
            Text(ControlAt(GuideStatus), L"请输入有效的 HTTP 或 HTTPS 节目单地址。");
            return;
        }
        address = uri.AbsoluteUri();
    }
    state.guideUrl = std::move(address);
    state.preferGuideName = SendMessageW(ControlAt(PreferName), BM_GETCHECK, 0, 0) == BST_CHECKED;
    if (Save(std::move(state)))
        LoadGuide(true);
}

void MainWindow::LoadGuide(bool force)
{
    auto address = library_.guideUrl;
    if (address.empty()) {
        if (const auto source = library_.ActiveSource())
            address = source->guideUrl;
    }
    if (!force && address == settings_.guideAddress)
        return;
    settings_.guideStop.request_stop();
    settings_.guideStop = std::stop_source();
    const auto request = ++settings_.guideRequest;
    settings_.guideAddress = address;
    guide_.reset();
    UpdateProgramme();
    UpdateChannelHeights();
    const auto uri = WebUri(address);
    if (!uri) {
        Text(ControlAt(GuideStatus), L"未配置节目单。");
        return;
    }
    Text(ControlAt(GuideStatus), L"正在读取节目单…");
    Background(weak_from_this(), [uri, options = library_.playback, stop = settings_.guideStop.get_token()] {
        Deadline deadline(45s, stop);
        return ProgrammeGuide::Load(uri, options, deadline.Token());
    }, [request](MainWindow& self, std::optional<ProgrammeGuide> guide, std::wstring error) {
        if (request != self.settings_.guideRequest)
            return;
        self.guide_ = std::move(guide);
        Text(self.ControlAt(GuideStatus), self.guide_ ? std::format(L"已加载 {} 个频道的节目单。", self.guide_->ChannelCount()) :
            L"读取节目单失败。" + error);
        self.UpdateProgramme();
        self.UpdateChannelHeights();
    });
}

void MainWindow::SavePlaybackSettings()
{
    const PlaybackOptions options{Trim(Text(ControlAt(Agent))), Trim(Text(ControlAt(Referer)))};
    const auto control = [](wchar_t c) { return iswcntrl(c); };
    if (std::ranges::any_of(options.userAgent, control) || std::ranges::any_of(options.referer, control)) {
        ShowToast(L"请求头包含无效字符。");
        return;
    }
    if (options == library_.playback)
        return;
    auto state = library_;
    state.playback = options;
    if (Save(std::move(state))) {
        if (Current())
            Tune(channel_, true);
        ShowToast(L"播放设置已保存");
    }
}

void MainWindow::Draw(const DRAWITEMSTRUCT& item)
{
    if (!item.CtlID || item.CtlID > ControlCount)
        return;
    const auto id = static_cast<Control>(item.CtlID - 1);
    auto rect = item.rcItem;
    if (id == Channels) {
        DrawChannel(item);
        return;
    }
    if (id == InfoMark || id == OsdMark) {
        Fill(item.hDC, rect, OverlayKey);
        if (const auto channel = Current())
            DrawMark(item.hDC, rect, *channel);
        return;
    }
    if (id == OsdTitle) {
        Fill(item.hDC, rect, OverlayKey);
        if (const auto channel = Current()) {
            SelectObject(item.hDC, headingFont_);
            auto number = rect;
            number.right = number.left + Scale(37);
            DrawTextLine(item.hDC, std::format(L"{:03}", channel->number), number, Accent);
            rect.left += Scale(41);
            DrawTextLine(item.hDC, channel->name, rect, Ink);
        }
        return;
    }
    if (item.CtlType == ODT_LISTBOX) {
        Fill(item.hDC, rect, OverlayKey);
        const auto selected = (item.itemState & ODS_SELECTED) != 0;
        const auto focused = selected && GetFocus() == item.hwndItem;
        InflateRect(&rect, -Scale(1), -Scale(2));
        if (selected)
            RoundedFace(item.hDC, rect, Scale(5), Selection, focused ? Accent : CLR_INVALID);
        rect.left += Scale(8);
        rect.right -= Scale(8);
        const auto color = selected ? Accent : Ink;
        if (id == Groups && item.itemID < groups_.size()) {
            SelectObject(item.hDC, rowFont_);
            DrawTextLine(item.hDC, groups_[item.itemID], rect, color);
        } else if (id == Sources && item.itemID < library_.sources.size()) {
            const auto& source = library_.sources[item.itemID];
            const auto summary = std::format(L"{}{} 个频道", source.address == library_.activeAddress ? L"正在使用 · " : L"",
                source.channels.size());
            SelectObject(item.hDC, textFont_);
            SIZE width{};
            GetTextExtentPoint32W(item.hDC, summary.c_str(), static_cast<int>(summary.size()), &width);
            DrawTextLine(item.hDC, summary, rect, Muted, DT_RIGHT | DT_VCENTER);
            rect.right -= width.cx + Scale(12);
            DrawTextLine(item.hDC, source.name, rect, color);
        }
    } else if (item.CtlType == ODT_BUTTON) {
        const bool primary = id == MainAction || id == ImportUrl || id == SaveGuide || id == SavePlayback;
        const bool nav = id >= TabSources && id <= TabPlayback;
        const bool activeTab = nav && id - TabSources == static_cast<int>(settings_.tab);
        const bool close = id == CloseDrawer || id == CloseInfo || id == CloseSettings;
        const bool osdAction = id >= OpenChannels && id <= OpenSettings;
        const bool pressed = (item.itemState & ODS_SELECTED) != 0;
        const bool disabled = (item.itemState & ODS_DISABLED) != 0;
        const bool focused = GetFocus() == item.hwndItem;
        POINT mouse{};
        RECT bounds{};
        GetCursorPos(&mouse);
        GetWindowRect(item.hwndItem, &bounds);
        const bool hovered = !disabled && PtInRect(&bounds, mouse);
        Fill(item.hDC, rect, HasTransparentBackground(GetParent(item.hwndItem)) ? OverlayKey : PanelColor);
        if (primary || activeTab)
            RoundedFace(item.hDC, rect, Scale(6), hovered || pressed ? RGB(70, 67, 43) : Selection,
                focused || activeTab ? Accent : RGB(120, 116, 69));
        else if (focused || hovered || pressed || (!nav && !close && !osdAction))
            RoundedFace(item.hDC, rect, Scale(6), disabled ? RGB(26, 27, 27) : hovered || pressed ? RGB(61, 62, 60) : RGB(43, 45, 45),
                focused ? Accent : CLR_INVALID);

        const auto channel = id == Favorite ? Current() : nullptr;
        const bool favorite = channel && std::ranges::find(library_.favorites, channel->address) != library_.favorites.end();
        const auto color = disabled ? RGB(122, 124, 120) : primary || activeTab || favorite ? Accent : Ink;
        if (close) {
            SelectObject(item.hDC, headingFont_);
            DrawTextLine(item.hDC, L"×", rect, color, DT_CENTER | DT_VCENTER);
            return;
        }
        if (osdAction) {
            constexpr wchar_t glyphs[]{L'\uE8FD', L'\uEB51', L'\uE946', L'\uE713'};
            const wchar_t glyph = favorite ? L'\uEB52' : glyphs[id - OpenChannels];
            SelectObject(item.hDC, iconFont_);
            auto icon = rect;
            icon.top += Scale(5);
            icon.bottom = icon.top + Scale(24);
            DrawTextLine(item.hDC, std::wstring_view(&glyph, 1), icon, color, DT_CENTER | DT_VCENTER);
            rect.top += Scale(32);
            rect.bottom = rect.top + Scale(20);
        }
        SelectObject(item.hDC, primary ? rowFont_ : textFont_);
        if (nav)
            rect.left += Scale(9);
        DrawTextLine(item.hDC, Text(item.hwndItem), rect, color, (nav ? DT_LEFT : DT_CENTER) | DT_VCENTER);
    }
}

void MainWindow::DrawChannel(const DRAWITEMSTRUCT& item)
{
    auto rect = item.rcItem;
    Fill(item.hDC, rect, OverlayKey);
    const auto source = library_.ActiveSource();
    if (!source || item.itemID >= rows_.size() || static_cast<size_t>(rows_[item.itemID]) >= source->channels.size())
        return;
    const auto& channel = source->channels[rows_[item.itemID]];
    const bool onAir = rows_[item.itemID] == channel_;
    const bool selected = (item.itemState & ODS_SELECTED) != 0;
    const bool focused = selected && GetFocus() == item.hwndItem;
    const auto color = onAir || selected ? Accent : Ink;
    if (selected || onAir) {
        auto card = rect;
        card.top += Scale(1);
        card.bottom -= Scale(2);
        RoundedFace(item.hDC, card, Scale(6), Selection, focused ? Accent : CLR_INVALID);
    }
    RECT number{rect.left + Scale(9), rect.top + Scale(9), rect.left + Scale(43), rect.top + Scale(49)};
    const RECT mark{rect.left + Scale(49), rect.top + Scale(12), rect.left + Scale(115), rect.top + Scale(46)};
    SelectObject(item.hDC, textFont_);
    DrawTextLine(item.hDC, std::format(L"{:03}", channel.number), number, Muted);
    DrawMark(item.hDC, mark, channel);
    SelectObject(item.hDC, rowFont_);
    RECT title{rect.left + Scale(123), rect.top + Scale(8), rect.right - Scale(9), rect.top + Scale(50)};
    auto height = title;
    DrawTextW(item.hDC, channel.name.c_str(), static_cast<int>(channel.name.size()), &height, DT_CALCRECT | DT_WORDBREAK | DT_NOPREFIX);
    title.top += std::max(0L, (title.bottom - title.top - (height.bottom - height.top)) / 2);
    SetBkMode(item.hDC, TRANSPARENT);
    SetTextColor(item.hDC, color);
    DrawTextW(item.hDC, channel.name.c_str(), static_cast<int>(channel.name.size()), &title, DT_WORDBREAK | DT_END_ELLIPSIS | DT_NOPREFIX);

    const auto schedule = ChannelSchedule(item.itemID);
    int y = 52;
    auto line = [&](const Programme* programme, COLORREF ink, bool current) {
        if (!programme)
            return;
        SelectObject(item.hDC, current ? textFont_ : smallFont_);
        auto time = DisplayTime(programme->start);
        if (current && programme->stop)
            time += L"–" + DisplayTime(*programme->stop);
        const auto lineHeight = current ? 20 : 16;
        const RECT text{rect.left + Scale(9), rect.top + Scale(y), rect.right - Scale(9), rect.top + Scale(y + lineHeight)};
        DrawTextLine(item.hDC, time + L"  " + programme->title, text, ink);
        y += lineHeight + (current ? 2 : 0);
    };
    line(schedule.current, color, true);
    if (schedule.current && schedule.current->stop) {
        const auto total = std::chrono::duration<double>(*schedule.current->stop - schedule.current->start).count();
        const auto progress = std::clamp(std::chrono::duration<double>(scheduleTime_ - schedule.current->start).count() / total, 0.0, 1.0);
        RECT bar{rect.left + Scale(9), rect.top + Scale(y), rect.right - Scale(9), rect.top + Scale(y + 2)};
        Fill(item.hDC, bar, RGB(81, 82, 78));
        bar.right = bar.left + static_cast<LONG>((bar.right - bar.left) * progress);
        Fill(item.hDC, bar, Accent);
        y += 10;
    }
    line(schedule.next, Muted, false);
    line(schedule.later, Muted, false);
}

void MainWindow::DrawMark(HDC dc, RECT bounds, const Channel& channel)
{
    if (!channel.logo.empty()) {
        const auto found = logos_.find(channel.logo);
        if (found == logos_.end()) {
            RequestLogo(channel.logo);
        } else if (found->second) {
            BITMAP bitmap{};
            GetObjectW(found->second, sizeof(bitmap), &bitmap);
            const auto copy = CreateCompatibleDC(dc);
            if (copy) {
                const auto previous = SelectObject(copy, found->second);
                const auto scale = (std::min)((bounds.right - bounds.left) / static_cast<double>(bitmap.bmWidth),
                    (bounds.bottom - bounds.top) / static_cast<double>(bitmap.bmHeight));
                const int width = static_cast<int>(bitmap.bmWidth * scale);
                const int height = static_cast<int>(bitmap.bmHeight * scale);
                AlphaBlend(dc, (bounds.left + bounds.right - width) / 2, (bounds.top + bounds.bottom - height) / 2,
                    width, height, copy, 0, 0, bitmap.bmWidth, bitmap.bmHeight, {AC_SRC_OVER, 0, 255, AC_SRC_ALPHA});
                SelectObject(copy, previous);
                DeleteDC(copy);
                return;
            }
        }
    }
    auto length = (std::min)(size_t{3}, channel.name.size());
    if (length && length < channel.name.size() && IS_HIGH_SURROGATE(channel.name[length - 1]))
        --length;
    auto fallback = bounds;
    InflateRect(&fallback, -Scale(7), -Scale(3));
    RoundedFace(dc, fallback, Scale(5), RGB(47, 49, 48));
    SelectObject(dc, smallFont_);
    DrawTextLine(dc, std::wstring_view(channel.name).substr(0, length), fallback, Ink, DT_CENTER | DT_VCENTER);
}

void MainWindow::RequestLogo(const std::wstring& url)
{
    if (closing_ || logoRequests_ >= 6)
        return;
    if (logos_.size() >= 128) {
        if (auto old = logos_.extract(logoOrder_.front()); old && old.mapped())
            DeleteObject(old.mapped());
        logoOrder_.pop_front();
    }
    logos_.emplace(url, nullptr);
    logoOrder_.push_back(url);
    ++logoRequests_;
    Background(weak_from_this(), [url, options = library_.playback, stop = logoStop_.get_token()] {
        return DownloadLogo(url, options, stop);
    }, [url](MainWindow& self, std::optional<LogoPixels> logo, const std::wstring&) {
        --self.logoRequests_;
        if (const auto entry = self.logos_.find(url); logo && entry != self.logos_.end()) {
            BITMAPINFO info{};
            info.bmiHeader.biSize = sizeof(info.bmiHeader);
            info.bmiHeader.biWidth = static_cast<LONG>(logo->width);
            info.bmiHeader.biHeight = -static_cast<LONG>(logo->height);
            info.bmiHeader.biPlanes = 1;
            info.bmiHeader.biBitCount = 32;
            info.bmiHeader.biCompression = BI_RGB;
            void* data{};
            entry->second = CreateDIBSection(nullptr, &info, DIB_RGB_COLORS, &data, nullptr, 0);
            if (entry->second)
                std::ranges::copy(logo->data, static_cast<std::uint8_t*>(data));
        }
        for (const auto id : {Channels, InfoMark, OsdMark})
            InvalidateRect(self.ControlAt(id), nullptr, FALSE);
    });
}

}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int show)
{
    int result = 1;
    try {
        winrt::init_apartment(winrt::apartment_type::single_threaded);
        try {
            minitv::InitSockets();
            result = std::make_shared<minitv::MainWindow>(instance)->Run(show);
        } catch (const winrt::hresult_error& error) {
            MessageBoxW(nullptr, error.message().c_str(), L"MiniTV 启动失败", MB_OK | MB_ICONERROR);
        } catch (const std::exception&) {
            MessageBoxW(nullptr, L"MiniTV 无法启动。", L"MiniTV 启动失败", MB_OK | MB_ICONERROR);
        }
        winrt::uninit_apartment();
    } catch (const winrt::hresult_error& error) {
        MessageBoxW(nullptr, error.message().c_str(), L"MiniTV 启动失败", MB_OK | MB_ICONERROR);
    }
    return result;
}
