using System.Numerics;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Markup;
using System.Windows.Media;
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

    internal bool IsMinimized => Window.GetWindow(this)?.WindowState == WindowState.Minimized;

    internal void Attach() => host.Attach();

    internal bool Present(MediaPlayer player, uint width, uint height) => host.Present(player, width, height);

    internal void ClearFrame() => host.ClearFrame();

    internal void Detach() => host.Detach();

    private void Align()
    {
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
        private CompositionSurfaceBrush? brush;
        private SpriteVisual? video;
        private VideoSwapChain? frames;
        private nint device;
        private (int Width, int Height) surfaceSize;

        internal void Attach()
        {
            device = VideoSwapChain.CreateDevice();
            if (Handle != IntPtr.Zero && compositor is null)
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

            brush = compositor.CreateSurfaceBrush();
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

        internal bool Present(MediaPlayer player, uint width, uint height)
        {
            if (compositor is null || brush is null || width == 0 || height == 0)
                return false;

            var client = NativeWindow.ClientSize(Handle);
            if (client.Width == 0 || client.Height == 0)
                return false;
            var scale = Math.Min(1, Math.Min(client.Width / (double)width, client.Height / (double)height));
            var size = (Width: Math.Max(1, (int)Math.Round(width * scale)), Height: Math.Max(1, (int)Math.Round(height * scale)));
            if (frames is not null && size == surfaceSize)
                return frames.Present(player);

            VideoSwapChain? next = new(compositor, device, size.Width, size.Height);
            try
            {
                if (!next.Present(player))
                    return false;
                brush.Surface = next.Surface;
                (frames, next) = (next, frames);
                surfaceSize = size;
                return true;
            }
            finally { next?.Dispose(); }
        }

        internal void ClearFrame()
        {
            if (brush is not null)
                brush.Surface = null;
            frames?.Dispose();
            frames = null;
            surfaceSize = default;
        }

        internal void Detach()
        {
            ReleaseSurface();
            if (device != 0)
            {
                Marshal.Release(device);
                device = 0;
            }
        }

        private void ReleaseSurface()
        {
            ClearFrame();
            if (target is not null)
                target.Root = null;
            video?.Dispose();
            brush?.Dispose();
            target?.Dispose();
            compositor?.Dispose();
            (video, brush, target, compositor) = (null, null, null, null);
        }

        protected override HandleRef BuildWindowCore(HandleRef parent)
        {
            const uint style = 0x40000000 | 0x10000000 | 0x04000000;
            var handle = CreateWindowEx(0, "Static", "", style, 0, 0, 0, 0, parent.Handle,
                IntPtr.Zero, IntPtr.Zero, IntPtr.Zero);
            if (handle == IntPtr.Zero)
                throw new System.ComponentModel.Win32Exception();
            if (device != 0)
                CreateSurface(handle);
            return new HandleRef(this, handle);
        }

        protected override void DestroyWindowCore(HandleRef window)
        {
            ReleaseSurface();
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
