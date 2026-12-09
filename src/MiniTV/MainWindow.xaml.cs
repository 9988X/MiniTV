using System.ComponentModel;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using System.Xml;
using Microsoft.Win32;

namespace MiniTV;

public partial class MainWindow : Window
{
    private const int ZapIntervalMs = 120;
    private readonly LibraryStore store = new(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "MiniTV", "library.json"));
    private readonly CancellationTokenSource shutdown = new();
    private readonly DispatcherTimer osdTimeout;
    private readonly DispatcherTimer zapTimeout;
    private readonly DispatcherTimer digitTimeout;
    private readonly DispatcherTimer toastTimeout;
    private readonly DispatcherTimer guideClock;

    private Library library = new();
    private Playback? playback;
    private Tune? tune;
    private PlaybackDetails? details;
    private Channel? current;
    private ProgrammeGuide? guide;
    private CancellationTokenSource? guideRequest;
    private string? guideAddress;
    private string? playbackStatus;
    private string transport = "—";
    private int? zapIndex;
    private string digitBuffer = "";
    private long tuneKeyAt;
    private long lastZapAt;
    private bool importing;
    private bool closing;
    private bool readyToClose;
    private Panel panel;
    private StatusActionKind statusAction;
    private Rect? windowBounds;
    private WindowState previousWindowState;

    public MainWindow()
    {
        InitializeComponent();
        osdTimeout = Timer(5000, () =>
        {
            if (panel == Panel.Osd && !Osd.IsMouseOver)
                ShowPanel(Panel.None);
            else if (panel == Panel.Osd)
                osdTimeout!.Start();
        });
        zapTimeout = Timer(ZapIntervalMs, CommitZap);
        digitTimeout = Timer(1200, CommitDigits);
        toastTimeout = Timer(2600, () => Toast.Visibility = Visibility.Collapsed);
        guideClock = Timer(30_000, () =>
        {
            RefreshProgramme();
            if (guide is not null && panel == Panel.Drawer)
                RefreshChannels(preserveSelection: true);
            guideClock!.Start();
        });
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        NativeWindow.UseDarkCaption(this);
    }

    private DispatcherTimer Timer(int milliseconds, Action tick)
    {
        var timer = new DispatcherTimer(DispatcherPriority.Background, Dispatcher)
        {
            Interval = TimeSpan.FromMilliseconds(milliseconds)
        };
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            tick();
        };
        return timer;
    }

    private void OnOverlayLoaded(object sender, RoutedEventArgs e)
    {
        if (GetWindow(Overlay) is { } host)
        {
            host.PreviewKeyDown -= OnPreviewKeyDown;
            host.PreviewKeyDown += OnPreviewKeyDown;
        }
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        try
        {
            playback = new Playback(Dispatcher, Screen, OnPlayback);
        }
        catch (Exception error) when (error is COMException or DllNotFoundException)
        {
            SetStatus("无法启动 Windows 媒体播放组件。", StatusActionKind.None);
            return;
        }

        try { library = store.Load(); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
        {
            ShowToast("无法读取本地直播源记录。");
        }

        LoadActiveSource();
        guideClock.Start();
    }

    private void LoadActiveSource()
    {
        CancelTuneKeys();
        var source = library.ActiveSource;
        if (source is null)
        {
            current = null;
            tune = null;
            details = null;
            playback?.Change(null);
            SetStatus("导入 M3U、M3U8 或 TXT 直播列表", StatusActionKind.Import);
        }
        else
        {
            var byAddress = source.Channels.DistinctBy(channel => channel.Address).ToDictionary(channel => channel.Address);
            var last = library.History.Select(address => byAddress.GetValueOrDefault(address)).FirstOrDefault(channel => channel is not null);
            TuneTo(last ?? source.Channels[0]);
        }

        RefreshGroups();
        RefreshSources();
        _ = LoadGuideAsync(force: false);
    }

    private bool Save(Library updated)
    {
        try
        {
            store.Save(updated);
            library = updated;
            return true;
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            ShowToast("无法保存 MiniTV 的本地设置。");
            return false;
        }
    }

    private void TuneTo(Channel channel, long? requestedAt = null)
    {
        CancelTuneKeys();
        current = channel;
        details = null;
        tune = new Tune(channel, library.Playback) { RequestedAt = requestedAt ?? Stopwatch.GetTimestamp() };
        transport = Playback.TransportLabel(channel.Address);
        playbackStatus = "正在连接直播…";
        SetStatus(playbackStatus, StatusActionKind.None);
        playback?.Change(tune);
        RefreshProgramme();
        RefreshChannelInfo();
        RefreshFavorite();
        if (panel == Panel.Drawer)
            RefreshChannels(preserveSelection: true);
    }

    private void OnPlayback(PlaybackUpdate update)
    {
        if (closing || !ReferenceEquals(tune, update.Tune))
            return;

        var firstFrame = details is null && update.Details is not null;
        details = update.Details;
        transport = update.Transport;
        playbackStatus = update.Status;
        SetStatus(update.Status, update.CanRetry ? StatusActionKind.Retry : StatusActionKind.None);
        RefreshChannelInfo();
        if (firstFrame && current is { } channel && library.History.FirstOrDefault() != channel.Address)
            Save(library.Watch(channel));
    }

    private void PickChannel(Channel channel, bool keepDrawer = false, long? requestedAt = null)
    {
        requestedAt ??= Stopwatch.GetTimestamp();
        if (!keepDrawer && panel != Panel.Settings)
            ShowPanel(Panel.None);
        TuneTo(channel, requestedAt);
    }

    private void SetStatus(string? message, StatusActionKind action)
    {
        statusAction = action;
        StatusPanel.Visibility = message is null ? Visibility.Collapsed : Visibility.Visible;
        StatusText.Text = message ?? "";
        StartLogo.Visibility = action == StatusActionKind.Import ? Visibility.Visible : Visibility.Collapsed;
        StatusAction.Visibility = action == StatusActionKind.None ? Visibility.Collapsed : Visibility.Visible;
        StatusAction.Content = action == StatusActionKind.Import ? "导入直播源" : "重新播放";
    }

    private void OnStatusAction(object sender, RoutedEventArgs e)
    {
        if (statusAction == StatusActionKind.Import)
            OpenSettings();
        else if (statusAction == StatusActionKind.Retry && current is { } channel)
            TuneTo(channel);
    }

    private void ShowToast(string message)
    {
        ToastText.Text = message;
        Toast.Visibility = Visibility.Visible;
        toastTimeout.Stop();
        toastTimeout.Start();
    }

    private void ShowPanel(Panel next, bool focus = false)
    {
        panel = next;
        Osd.Visibility = next == Panel.Osd ? Visibility.Visible : Visibility.Collapsed;
        Drawer.Visibility = next == Panel.Drawer ? Visibility.Visible : Visibility.Collapsed;
        Info.Visibility = next == Panel.Info ? Visibility.Visible : Visibility.Collapsed;
        Settings.Visibility = next == Panel.Settings ? Visibility.Visible : Visibility.Collapsed;
        osdTimeout.Stop();
        if ((focus || next is Panel.Drawer or Panel.Info or Panel.Settings) && GetWindow(Overlay) is { IsActive: false } host)
            host.Activate();

        switch (next)
        {
            case Panel.Osd:
                if (focus)
                    ChannelAction.Focus();
                osdTimeout.Start();
                break;
            case Panel.Drawer:
                RefreshChannels();
                FocusRow(Channels.Items.Count > 0 ? Channels : Groups);
                break;
            case Panel.Info:
                RefreshChannelInfo();
                InfoClose.Focus();
                break;
            case Panel.None:
                Overlay.Focus();
                break;
        }
    }

    private void ToggleOsd(bool focus = false)
    {
        if (current is null)
            OpenSettings();
        else
            ShowPanel(panel == Panel.Osd ? Panel.None : Panel.Osd, focus);
    }

    private void OnOpenDrawer(object sender, RoutedEventArgs e) => ShowPanel(Panel.Drawer);
    private void OnOpenInfo(object sender, RoutedEventArgs e) => ShowPanel(Panel.Info);
    private void OnOpenSettings(object sender, RoutedEventArgs e) => OpenSettings();
    private void OnCloseOverlay(object sender, RoutedEventArgs e) => ShowPanel(Panel.None);

    private void OnSurfaceClick(object sender, MouseButtonEventArgs e)
    {
        if (e.ClickCount >= 2)
            ShowPanel(Panel.Drawer);
        else if (panel is Panel.Drawer or Panel.Info)
            ShowPanel(Panel.None);
        else
            ToggleOsd();
    }

    private void OnSurfaceRightClick(object sender, MouseButtonEventArgs e)
    {
        if (current is not null)
            ShowPanel(panel == Panel.Info ? Panel.None : Panel.Info);
    }

    private void OnSurfaceWheel(object sender, MouseWheelEventArgs e)
    {
        if (panel is Panel.None or Panel.Osd)
            QueueZap(e.Delta > 0 ? -1 : 1);
    }

    private void RefreshGroups()
    {
        var source = library.ActiveSource;
        var groups = new List<ChannelGroup> { new("全部", GroupKind.All), new("收藏", GroupKind.Favorites), new("最近", GroupKind.History) };
        if (source is not null)
            groups.AddRange(source.Channels.Select(channel => channel.Group).Distinct().Select(group => new ChannelGroup(group, GroupKind.Source)));
        Groups.ItemsSource = groups;
        Groups.SelectedIndex = 0;
    }

    private void OnGroupChanged(object sender, SelectionChangedEventArgs e) => RefreshChannels();

    private void RefreshChannels(bool preserveSelection = false)
    {
        if (panel != Panel.Drawer || Groups.SelectedItem is not ChannelGroup group)
            return;

        var channels = library.ActiveSource?.Channels ?? [];
        IEnumerable<Channel> filtered = group.Kind switch
        {
            GroupKind.Favorites => channels.Where(channel => library.Favorites.Contains(channel.Address)),
            GroupKind.History => library.History.Select(address => channels.FirstOrDefault(channel => channel.Address == address)).OfType<Channel>(),
            GroupKind.Source => channels.Where(channel => channel.Group == group.Label),
            _ => channels
        };
        var focused = Channels.IsKeyboardFocusWithin;
        var previous = preserveSelection ? (Channels.SelectedItem as ChannelRow)?.Channel : null;
        var now = DateTimeOffset.Now;
        var rows = filtered.Select(channel => new ChannelRow(channel, current == channel,
            guide?.At(channel, now, library.PreferGuideName) ?? default, now)).ToArray();
        Channels.ItemsSource = rows;
        Channels.SelectedItem = rows.FirstOrDefault(row => row.Channel == (previous ?? current)) ?? rows.FirstOrDefault();
        if (Channels.SelectedItem is { } selected)
            Channels.ScrollIntoView(selected);
        if (focused)
            FocusRow(rows.Length > 0 ? Channels : Groups);
        EmptyGroup.Text = rows.Length > 0 ? "" : group.Kind switch
        {
            GroupKind.Favorites => "还没有收藏的频道。",
            GroupKind.History => "还没有观看记录。",
            _ => "暂无频道。按 S 导入直播源。"
        };
    }

    private void OnChannelClick(object sender, MouseButtonEventArgs e)
    {
        if (e.OriginalSource is DependencyObject origin &&
            ItemsControl.ContainerFromElement(Channels, origin) is ListBoxItem { Content: ChannelRow row })
            PickChannel(row.Channel, keepDrawer: true);
    }

    private static void FocusRow(ListBox list)
    {
        if (list.SelectedItem is not { } selected)
        {
            list.Focus();
            return;
        }

        list.ScrollIntoView(selected);
        list.UpdateLayout();
        if (list.ItemContainerGenerator.ContainerFromItem(selected) is ListBoxItem row)
            row.Focus();
        else
            list.Focus();
    }

    private void OnToggleFavorite(object sender, RoutedEventArgs e)
    {
        if (current is not { } channel)
            return;

        var wasFavorite = library.Favorites.Contains(channel.Address);
        var favorites = wasFavorite ? library.Favorites.Where(item => item != channel.Address).ToArray()
            : [.. library.Favorites, channel.Address];
        if (Save(library with { Favorites = favorites }))
        {
            RefreshFavorite();
            ShowToast(wasFavorite ? "已取消收藏" : "已收藏频道");
        }
    }

    private void RefreshFavorite()
    {
        var favorite = current is { } channel && library.Favorites.Contains(channel.Address);
        FavoriteGlyph.Text = favorite ? "\uEB52" : "\uEB51";
        FavoriteGlyph.Foreground = (Brush)Overlay.FindResource(favorite ? "Accent" : "Ink");
        FavoriteLabel.Text = favorite ? "已收藏" : "收藏";
        System.Windows.Automation.AutomationProperties.SetName(FavoriteAction, FavoriteLabel.Text);
    }

    private void RefreshProgramme()
    {
        if (current is null)
            return;

        var (now, next, _) = guide?.At(current, DateTimeOffset.Now, library.PreferGuideName) ?? default;
        OsdProgramme.Text = now is not null ? $"正在播 {now.DisplayStart} · {now.Title}"
            : next is not null ? $"接下来 {next.DisplayStart} · {next.Title}" : "";
        OsdProgramme.Visibility = OsdProgramme.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void RefreshChannelInfo()
    {
        if (current is null)
            return;

        OsdMark.Content = InfoMark.Content = current;
        OsdNumber.Text = current.DisplayNumber;
        OsdTitle.Text = InfoName.Text = current.Name;
        var meta = new[] { current.Group, details?.FrameRate, details?.Codec, details?.Bitrate };
        OsdMeta.Text = string.Join(" · ", meta.Where(item => !string.IsNullOrEmpty(item) && item != "—"));
        if (panel != Panel.Info)
            return;

        InfoNotice.Text = playbackStatus ?? "";
        InfoNotice.Visibility = playbackStatus is not null ? Visibility.Visible : Visibility.Collapsed;
        InfoValues.ItemsSource = new InfoRow[]
        {
            new("分辨率", details?.Resolution), new("编码", details?.Codec), new("帧率", details?.FrameRate),
            new("码率", details?.Bitrate), new("解码", "Windows Media Foundation"),
            new("传输", transport), new("音频", details?.Audio), new("时长", details?.Duration),
            new("起播", details?.Startup), new("缓冲", details?.Buffer),
            new("速度", details is { } info ? $"{info.Rate:0.00}×" : null)
        };
    }

    private void OnLogoFailed(object sender, ExceptionRoutedEventArgs e)
    {
        if (sender is Image logo)
            logo.SetCurrentValue(Image.SourceProperty, null);
    }

    private void OpenSettings()
    {
        ShowPanel(Panel.Settings);
        SettingsNav.SelectedIndex = 0;
        RefreshSources();
        GuideAddress.Text = library.GuideUrl;
        PreferGuideName.IsChecked = library.PreferGuideName;
        UserAgent.Text = library.Playback.UserAgent;
        Referer.Text = library.Playback.Referer;
        SourceAddress.Focus();
    }

    private void OnSettingsTabChanged(object sender, SelectionChangedEventArgs e)
    {
        if (SourcePane is null || GuidePane is null || PlaybackPane is null)
            return;

        SourcePane.Visibility = SettingsNav.SelectedIndex == 0 ? Visibility.Visible : Visibility.Collapsed;
        GuidePane.Visibility = SettingsNav.SelectedIndex == 1 ? Visibility.Visible : Visibility.Collapsed;
        PlaybackPane.Visibility = SettingsNav.SelectedIndex == 2 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void RefreshSources()
    {
        var selectedAddress = (Sources.SelectedItem as SourceRow)?.Source.Address;
        var rows = library.Sources.Select(source => new SourceRow(source, source.Address == library.ActiveAddress)).ToArray();
        Sources.ItemsSource = rows;
        Sources.SelectedItem = rows.FirstOrDefault(row => row.Source.Address == selectedAddress) ?? rows.FirstOrDefault(row => row.Active);
        RefreshSourceButtons();
    }

    private void OnSourceSelectionChanged(object sender, SelectionChangedEventArgs e) => RefreshSourceButtons();

    private void RefreshSourceButtons()
    {
        if (ActivateSource is null || RefreshSource is null || RemoveSource is null)
            return;

        var selected = Sources.SelectedItem as SourceRow;
        ActivateSource.IsEnabled = !importing && selected is { Active: false };
        RefreshSource.IsEnabled = RemoveSource.IsEnabled = !importing && selected is not null;
        ImportUrl.IsEnabled = ImportFile.IsEnabled = !importing;
    }

    private async void OnImportUrl(object sender, RoutedEventArgs e) => await ImportUrlAsync();

    private async void OnSourceAddressKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter)
        {
            e.Handled = true;
            await ImportUrlAsync();
        }
    }

    private async Task ImportUrlAsync()
    {
        var address = Playlist.ResolveWeb(null, SourceAddress.Text.Trim());
        if (address is null)
        {
            ImportStatus.Text = "请输入有效的 HTTP 或 HTTPS 列表地址。";
            return;
        }

        await ImportAsync(address, activate: true);
    }

    private async void OnImportFile(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog
        {
            Title = "导入直播源",
            Filter = "直播列表 (*.m3u;*.m3u8;*.txt)|*.m3u;*.m3u8;*.txt|所有文件 (*.*)|*.*"
        };
        if (dialog.ShowDialog(GetWindow(Overlay) ?? this) == true)
            await ImportAsync(new Uri(dialog.FileName).AbsoluteUri, activate: true);
    }

    private static string? DroppedPlaylist(IDataObject data)
    {
        if (data.GetData(DataFormats.FileDrop) is string[] { Length: 1 } paths &&
            Path.GetExtension(paths[0]).ToLowerInvariant() is ".m3u" or ".m3u8" or ".txt")
            return paths[0];
        return null;
    }

    private void OnDragOver(object sender, DragEventArgs e)
    {
        e.Effects = !importing && DroppedPlaylist(e.Data) is not null ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private async void OnDrop(object sender, DragEventArgs e)
    {
        if (importing || DroppedPlaylist(e.Data) is not { } path)
            return;

        e.Handled = true;
        OpenSettings();
        await ImportAsync(new Uri(path).AbsoluteUri, activate: true);
    }

    private void OnActivateSource(object sender, RoutedEventArgs e)
    {
        if (Sources.SelectedItem is SourceRow row && Save(library with { ActiveAddress = row.Source.Address }))
        {
            LoadActiveSource();
            ShowPanel(Panel.None);
        }
    }

    private async void OnRefreshSource(object sender, RoutedEventArgs e)
    {
        if (Sources.SelectedItem is SourceRow row)
            await ImportAsync(row.Source.Address, activate: false);
    }

    private void OnRemoveSource(object sender, RoutedEventArgs e)
    {
        if (Sources.SelectedItem is not SourceRow row ||
            MessageBox.Show(GetWindow(Overlay) ?? this, $"移除直播源「{row.Source.Name}」？", "移除直播源",
                MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes)
            return;

        if (!Save(library.Remove(row.Source)))
            return;

        if (row.Active)
            LoadActiveSource();
        else
            RefreshSources();
        ImportStatus.Text = $"已移除 {row.Source.Name}。";
    }

    private async Task ImportAsync(string address, bool activate)
    {
        if (importing || closing)
            return;

        importing = true;
        RefreshSourceButtons();
        ImportStatus.Text = activate ? "正在导入列表…" : "正在刷新列表…";
        using var request = CancellationTokenSource.CreateLinkedTokenSource(shutdown.Token);
        request.CancelAfter(TimeSpan.FromSeconds(25));
        try
        {
            var options = library.Playback;
            var source = await Task.Run(() => Playlist.LoadAsync(address, options, request.Token), request.Token);
            if (closing || !Save(library.Import(source, activate)))
            {
                ImportStatus.Text = "无法保存直播源。";
                return;
            }

            if (library.ActiveAddress == source.Address)
                LoadActiveSource();
            else
                RefreshSources();

            if (activate)
            {
                SourceAddress.Clear();
                if (panel == Panel.Settings && SettingsNav.SelectedIndex == 0)
                    ShowPanel(Panel.None);
            }
            ImportStatus.Text = $"{source.Name} · {source.Channels.Length} 个频道";
            ShowToast(activate ? $"已导入 {source.Channels.Length} 个频道" : "直播源已刷新");
        }
        catch (OperationCanceledException) when (!closing) { ImportStatus.Text = "读取列表超时。"; }
        catch (OperationCanceledException) { }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or HttpRequestException or InvalidDataException)
        {
            ImportStatus.Text = $"读取列表失败。{error.Message}";
        }
        finally
        {
            importing = false;
            if (!closing)
                RefreshSourceButtons();
        }
    }

    private async void OnSaveGuide(object sender, RoutedEventArgs e)
    {
        var input = GuideAddress.Text.Trim();
        var address = Playlist.ResolveWeb(null, input);
        if (input.Length > 0 && address is null)
        {
            GuideStatus.Text = "请输入有效的 HTTP 或 HTTPS 节目单地址。";
            return;
        }

        if (Save(library with { GuideUrl = address ?? "", PreferGuideName = PreferGuideName.IsChecked == true }))
            await LoadGuideAsync(force: true);
    }

    private async Task LoadGuideAsync(bool force)
    {
        var address = library.GuideUrl.Length > 0 ? library.GuideUrl : library.ActiveSource?.GuideUrl;
        if (!force && address == guideAddress && (guide is not null || guideRequest is not null))
            return;

        guideRequest?.Cancel();
        if (address != guideAddress)
            guide = null;
        guideAddress = address;
        RefreshProgramme();
        RefreshChannels(preserveSelection: true);
        if (address is null)
        {
            guideRequest = null;
            GuideStatus.Text = "当前直播源没有附带节目单。";
            return;
        }

        using var request = CancellationTokenSource.CreateLinkedTokenSource(shutdown.Token);
        guideRequest = request;
        request.CancelAfter(TimeSpan.FromSeconds(35));
        GuideStatus.Text = "正在更新节目单…";
        try
        {
            var options = library.Playback;
            var updated = await Task.Run(() => ProgrammeGuide.LoadAsync(address, options, request.Token), request.Token);
            if (closing || !ReferenceEquals(request, guideRequest))
                return;

            guide = updated;
            GuideStatus.Text = $"已更新 {guide.ChannelCount} 个频道的节目单";
            RefreshProgramme();
            RefreshChannels(preserveSelection: true);
        }
        catch (OperationCanceledException)
        {
            if (!closing && ReferenceEquals(request, guideRequest))
                GuideStatus.Text = "读取节目单超时。";
        }
        catch (Exception error) when (error is IOException or HttpRequestException or XmlException or InvalidDataException)
        {
            if (!closing && ReferenceEquals(request, guideRequest))
                GuideStatus.Text = $"读取节目单失败。{error.Message}";
        }
        finally
        {
            if (ReferenceEquals(request, guideRequest))
                guideRequest = null;
        }
    }

    private void OnSavePlayback(object sender, RoutedEventArgs e)
    {
        var options = new PlaybackOptions(UserAgent.Text.Trim(), Referer.Text.Trim());
        if (options.UserAgent.Any(char.IsControl) || options.Referer.Any(char.IsControl))
        {
            ShowToast("请求头包含无效字符。");
            return;
        }

        if (options == library.Playback)
            return;

        if (Save(library with { Playback = options }))
        {
            if (current is { } channel)
                TuneTo(channel);
            ShowToast("播放设置已保存");
        }
    }

    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F11)
        {
            ToggleFullScreen();
            e.Handled = true;
            return;
        }
        if (e.Key == Key.Escape)
        {
            if (digitBuffer.Length > 0 || zapIndex is not null)
                CancelTuneKeys();
            else if (panel != Panel.None)
                ShowPanel(Panel.None);
            else if (windowBounds is not null)
                ToggleFullScreen();
            else
                return;

            e.Handled = true;
            return;
        }
        if (panel == Panel.Settings || Keyboard.Modifiers != ModifierKeys.None)
            return;

        if (e.Key == Key.Enter && digitBuffer.Length > 0)
        {
            CommitDigits();
            e.Handled = true;
            return;
        }

        if (panel == Panel.Drawer && e.Key is Key.Left or Key.Right or Key.Enter)
        {
            if (e.Key == Key.Enter && Channels.IsKeyboardFocusWithin && Channels.SelectedItem is ChannelRow choice)
                PickChannel(choice.Channel, keepDrawer: true);
            else if (e.Key == Key.Left)
                FocusRow(Groups);
            else
                FocusRow(Channels);
            e.Handled = true;
            return;
        }
        if (panel == Panel.Drawer && e.Key is Key.Up or Key.Down)
            return;

        switch (e.Key)
        {
            case Key.Up when panel is Panel.None or Panel.Osd:
            case Key.Down when panel is Panel.None or Panel.Osd:
                QueueZap(e.Key == Key.Up ? -1 : 1, e.IsRepeat);
                break;
            case Key.Enter when Keyboard.FocusedElement is not Button:
                ShowPanel(Panel.Drawer);
                break;
            case Key.Space when Keyboard.FocusedElement is not Button:
                ToggleOsd(focus: true);
                break;
            case Key.I:
                if (current is not null)
                    ShowPanel(panel == Panel.Info ? Panel.None : Panel.Info);
                break;
            case Key.S:
                OpenSettings();
                break;
            case >= Key.D0 and <= Key.D9 when !e.IsRepeat:
                QueueDigit(e.Key - Key.D0);
                break;
            case >= Key.NumPad0 and <= Key.NumPad9 when !e.IsRepeat:
                QueueDigit(e.Key - Key.NumPad0);
                break;
            default:
                return;
        }
        e.Handled = true;
    }

    private void QueueZap(int direction, bool isRepeat = false)
    {
        if (library.ActiveSource is not { } source || current is null)
        {
            OpenSettings();
            return;
        }

        var now = Stopwatch.GetTimestamp();
        var combine = isRepeat || zapIndex is not null || Stopwatch.GetElapsedTime(lastZapAt, now).TotalMilliseconds < ZapIntervalMs;
        var index = zapIndex ?? current.Number - 1;
        CancelTuneKeys();
        tuneKeyAt = lastZapAt = now;
        zapIndex = (index + direction + source.Channels.Length) % source.Channels.Length;
        if (combine)
        {
            ShowPanel(Panel.None);
            zapTimeout.Start();
        }
        else
            CommitZap();
    }

    private void CommitZap()
    {
        if (zapIndex is { } index && library.ActiveSource is { } source)
            PickChannel(source.Channels[index], requestedAt: tuneKeyAt);
    }

    private void QueueDigit(int digit)
    {
        if (library.ActiveSource is not { } source)
        {
            OpenSettings();
            return;
        }

        zapTimeout.Stop();
        zapIndex = null;
        digitTimeout.Stop();
        tuneKeyAt = Stopwatch.GetTimestamp();
        digitBuffer += digit.ToString(CultureInfo.InvariantCulture);
        var prefix = digitBuffer.TrimStart('0');
        var exact = int.TryParse(digitBuffer, out var number) && number > 0 && number <= source.Channels.Length;
        var candidate = source.Channels.FirstOrDefault(channel => channel.Number > number &&
            channel.Number.ToString(CultureInfo.InvariantCulture).StartsWith(prefix, StringComparison.Ordinal));

        Digits.Text = digitBuffer;
        DigitPreview.Text = exact ? source.Channels[number - 1].Name : candidate?.Name ?? "";
        DigitHud.Visibility = Visibility.Visible;
        if ((prefix.Length > 0 && candidate is null) || digitBuffer.Length == 8)
            CommitDigits();
        else
            digitTimeout.Start();
    }

    private void CommitDigits()
    {
        var typed = digitBuffer;
        var requestedAt = tuneKeyAt;
        CancelTuneKeys();
        if (library.ActiveSource is { } source && int.TryParse(typed, out var number) && number > 0 && number <= source.Channels.Length)
            PickChannel(source.Channels[number - 1], panel == Panel.Drawer, requestedAt);
        else if (typed.Length > 0)
            ShowToast($"没有频道 {typed}");
    }

    private void CancelTuneKeys()
    {
        zapTimeout.Stop();
        zapIndex = null;
        digitTimeout.Stop();
        digitBuffer = "";
        DigitHud.Visibility = Visibility.Collapsed;
    }

    private void OnToggleFullScreen(object sender, RoutedEventArgs e) => ToggleFullScreen();

    private void ToggleFullScreen()
    {
        if (windowBounds is { } bounds)
        {
            WindowStyle = WindowStyle.SingleBorderWindow;
            ResizeMode = ResizeMode.CanResize;
            Left = bounds.Left;
            Top = bounds.Top;
            Width = bounds.Width;
            Height = bounds.Height;
            WindowState = previousWindowState;
            windowBounds = null;
        }
        else
        {
            windowBounds = WindowState == WindowState.Normal ? new Rect(Left, Top, ActualWidth, ActualHeight) : RestoreBounds;
            previousWindowState = WindowState;
            WindowState = WindowState.Normal;
            WindowStyle = WindowStyle.None;
            ResizeMode = ResizeMode.NoResize;
            NativeWindow.FillMonitor(this);
        }
        FullScreenAction.Content = windowBounds is null ? "全屏 (F11)" : "退出全屏 (F11)";
    }

    private async void OnClosing(object? sender, CancelEventArgs e)
    {
        if (readyToClose)
            return;

        e.Cancel = true;
        if (closing)
            return;

        closing = true;
        shutdown.Cancel();
        osdTimeout.Stop();
        toastTimeout.Stop();
        guideClock.Stop();
        CancelTuneKeys();
        if (playback is not null)
        {
            try { await playback.StopAsync(); }
            finally
            {
                Screen.Detach();
                playback.Dispose();
            }
        }
        Screen.CloseOverlay();
        readyToClose = true;
        _ = Dispatcher.BeginInvoke(Close);
    }

    private enum Panel { None, Osd, Drawer, Info, Settings }
    private enum GroupKind { All, Favorites, History, Source }
    private enum StatusActionKind { None, Import, Retry }
    private sealed record ChannelGroup(string Label, GroupKind Kind);
    private sealed record SourceRow(PlaylistSource Source, bool Active)
    {
        public string Summary => $"{(Active ? "正在使用 · " : "")}{Source.Channels.Length} 个频道";
    }
    private sealed record InfoRow(string Label, string? Description)
    {
        public string Value => Description ?? "—";
    }
    private sealed record ChannelRow(Channel Channel, bool OnAir, (Programme? Current, Programme? Next, Programme? Later) Schedule,
        DateTimeOffset Time)
    {
        public bool HasSchedule => Schedule.Current is not null || Schedule.Next is not null;
        public bool HasProgress => Schedule.Current?.Stop is not null;
        public string Current => Schedule.Current is { } item ? $"{item.DisplayRange}  {item.Title}" : "";
        public string Next => Schedule.Next is { } item ? $"{item.DisplayStart}  {item.Title}" : "";
        public string Later => Schedule.Later is { } item ? $"{item.DisplayStart}  {item.Title}" : "";
        public double Progress => Schedule.Current is { Stop: { } stop } item
            ? Math.Clamp((Time - item.Start).TotalSeconds / (stop - item.Start).TotalSeconds, 0, 1) : 0;
    }
}
