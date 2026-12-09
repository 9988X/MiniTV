using System.Numerics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
using Windows.Media.Playback;
using Windows.System;
using Windows.UI.Composition;
using Windows.UI.Composition.Desktop;
using WinRT;
using MediaPlayer = Windows.Media.Playback.MediaPlayer;

namespace MiniTV;

[ContentProperty(nameof(Overlay))]
public sealed class VideoView : Grid
{
    private readonly VideoHost host = new();
    private Window? overlayWindow;

    public VideoView()
    {
        Children.Add(host);
        Loaded += OnLoaded;
    }

    public UIElement? Overlay { get; set; }

    internal void Attach(MediaPlayer player) => host.Attach(player);

    internal void Detach() => host.Detach();

    private void Align()
    {
        host.ResizeSurface();
        if (overlayWindow is { IsVisible: true })
            NativeWindow.AlignOverlay(overlayWindow, host.Handle);
    }

    internal void CloseOverlay()
    {
        if (overlayWindow is { } overlay)
            overlay.Closing -= ForwardClose;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (overlayWindow is not null || Window.GetWindow(this) is not { } owner)
            return;

        // WPF visuals cannot overlap a native child HWND within the same window.
        overlayWindow = new Window
        {
            Owner = owner,
            Title = "MiniTV 播放控制",
            Content = Overlay,
            Background = Brushes.Transparent,
            AllowsTransparency = true,
            ShowInTaskbar = false,
            ShowActivated = false,
            WindowStyle = WindowStyle.None,
            ResizeMode = ResizeMode.NoResize,
            Width = 1,
            Height = 1
        };
        overlayWindow.Closing += ForwardClose;
        owner.LocationChanged += (_, _) => Align();
        owner.StateChanged += (_, _) => Align();
        host.LayoutUpdated += (_, _) => Align();
        overlayWindow.Show();
        Align();
    }

    private void ForwardClose(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        if (Window.GetWindow(this) is { } owner)
        {
            e.Cancel = true;
            _ = Dispatcher.BeginInvoke(owner.Close);
        }
    }

    private sealed class VideoHost : HwndHost
    {
        private DispatcherQueueController? queue;
        private Compositor? compositor;
        private DesktopWindowTarget? target;
        private MediaPlayerSurface? surface;
        private CompositionSurfaceBrush? brush;
        private SpriteVisual? video;
        private MediaPlayer? pendingPlayer;
        private (int Width, int Height) surfaceSize;

        internal void Attach(MediaPlayer player)
        {
            pendingPlayer = player;
            if (Handle != IntPtr.Zero)
                CreateSurface(Handle);
        }

        private void CreateSurface(IntPtr handle)
        {
            if (DispatcherQueue.GetForCurrentThread() is null)
            {
                Marshal.ThrowExceptionForHR(CreateDispatcherQueueController(new QueueOptions(12, 2, 0), out var pointer));
                try { queue = MarshalInspectable<DispatcherQueueController>.FromAbi(pointer); }
                finally { Marshal.Release(pointer); }
            }

            compositor = new Compositor();
            compositor.As<ICompositorDesktopInterop>().CreateDesktopWindowTarget(handle, true, out var targetPointer);
            try { target = MarshalInspectable<DesktopWindowTarget>.FromAbi(targetPointer); }
            finally { Marshal.Release(targetPointer); }

            surface = pendingPlayer!.GetSurface(compositor);
            ResizeSurface();
            brush = compositor.CreateSurfaceBrush(surface.CompositionSurface);
            brush.Stretch = CompositionStretch.Uniform;
            brush.HorizontalAlignmentRatio = 0.5f;
            brush.VerticalAlignmentRatio = 0.5f;

            video = compositor.CreateSpriteVisual();
            video.RelativeSizeAdjustment = Vector2.One;
            video.Brush = brush;

            var root = compositor.CreateSpriteVisual();
            root.RelativeSizeAdjustment = Vector2.One;
            root.Brush = compositor.CreateColorBrush(Windows.UI.Color.FromArgb(255, 8, 10, 11));
            root.Children.InsertAtTop(video);
            target.Root = root;
        }

        internal void ResizeSurface()
        {
            if (surface is null || pendingPlayer is null || Handle == IntPtr.Zero)
                return;

            var size = NativeWindow.ClientSize(Handle);
            if (size == surfaceSize || size.Width <= 0 || size.Height <= 0)
                return;

            pendingPlayer.SetSurfaceSize(new Windows.Foundation.Size(size.Width, size.Height));
            surfaceSize = size;
        }

        internal void Detach()
        {
            pendingPlayer = null;
            if (target is not null)
                target.Root = null;
            video?.Dispose();
            brush?.Dispose();
            surface?.Dispose();
            target?.Dispose();
            compositor?.Dispose();
            (video, brush, surface, target, compositor) = (null, null, null, null, null);
            surfaceSize = default;
        }

        protected override HandleRef BuildWindowCore(HandleRef parent)
        {
            const uint style = 0x40000000 | 0x10000000 | 0x04000000;
            var handle = CreateWindowEx(0, "Static", "", style, 0, 0, 0, 0, parent.Handle,
                IntPtr.Zero, IntPtr.Zero, IntPtr.Zero);
            if (handle == IntPtr.Zero)
                throw new System.ComponentModel.Win32Exception();
            if (pendingPlayer is not null)
                CreateSurface(handle);
            return new HandleRef(this, handle);
        }

        protected override void DestroyWindowCore(HandleRef window)
        {
            Detach();
            DestroyWindow(window.Handle);
        }

        [DllImport("CoreMessaging.dll")]
        private static extern int CreateDispatcherQueueController(QueueOptions options, out IntPtr controller);

        [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateWindowEx(uint extendedStyle, string className, string title, uint style, int x, int y,
            int width, int height, IntPtr parent, IntPtr menu, IntPtr instance, IntPtr parameter);

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool DestroyWindow(IntPtr window);

        [StructLayout(LayoutKind.Sequential)]
        private readonly record struct QueueOptions(int Size, int ThreadType, int ApartmentType);

        [ComImport]
        [Guid("29E691FA-4567-4DCA-B319-D0F207EB6807")]
        [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface ICompositorDesktopInterop
        {
            void CreateDesktopWindowTarget(IntPtr window, [MarshalAs(UnmanagedType.Bool)] bool topmost, out IntPtr target);
        }
    }
}
