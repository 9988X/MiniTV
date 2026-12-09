using System.Runtime.InteropServices;
using Windows.Graphics.DirectX.Direct3D11;
using Windows.Media.Playback;
using Windows.UI.Composition;
using WinRT;

namespace MiniTV;

internal sealed unsafe class VideoSwapChain : IDisposable
{
    private const uint Bgra8 = 87; // DXGI_FORMAT_B8G8R8A8_UNORM
    private const int StillDrawing = unchecked((int)0x887a000a);
    private static readonly Guid FactoryId = new("50c83a1c-e072-4c48-87b0-3630fa36a6d0");
    private static readonly Guid SurfaceId = new("cafcb56c-6ac3-4889-bf47-9e23bbd260ec");
    private readonly nint swapChain;
    private readonly IDirect3DSurface buffer;

    public VideoSwapChain(Compositor compositor, nint device, int width, int height)
    {
        Marshal.ThrowExceptionForHR(CreateDXGIFactory2(0, FactoryId, out var factory));
        try
        {
            var desc = new SwapDescription { Width = (uint)width, Height = (uint)height, Format = Bgra8,
                SampleCount = 1, Usage = 0x20, Buffers = 2, SwapEffect = 3, AlphaMode = 3 };
            nint pointer;
            // IDXGIFactory2::CreateSwapChainForComposition.
            var create = (delegate* unmanaged[Stdcall]<nint, nint, SwapDescription*, nint, nint*, int>)(*(void***)factory)[24];
            Marshal.ThrowExceptionForHR(create(factory, device, &desc, 0, &pointer));
            swapChain = pointer;
        }
        finally { Marshal.Release(factory); }

        try
        {
            buffer = GetBuffer(swapChain);
            try
            {
                compositor.As<ICompositorInterop>().CreateCompositionSurfaceForSwapChain(swapChain, out var surface);
                try { Surface = MarshalInterface<ICompositionSurface>.FromAbi(surface); }
                finally { Marshal.Release(surface); }
            }
            catch
            {
                buffer.Dispose();
                throw;
            }
        }
        catch
        {
            Marshal.Release(swapChain);
            throw;
        }
    }

    public ICompositionSurface Surface { get; }

    public static nint CreateDevice()
    {
        const uint bgraSupport = 0x20;
        var result = D3D11CreateDevice(0, 1, 0, bgraSupport, 0, 0, 7, out var device, 0, 0);
        if (result < 0)
            result = D3D11CreateDevice(0, 5, 0, bgraSupport, 0, 0, 7, out device, 0, 0);
        Marshal.ThrowExceptionForHR(result);
        return device;
    }

    public bool Present(MediaPlayer player)
    {
        player.CopyFrameToVideoSurface(buffer);
        // IDXGISwapChain::Present with DXGI_PRESENT_DO_NOT_WAIT keeps the UI thread responsive.
        var present = (delegate* unmanaged[Stdcall]<nint, uint, uint, int>)(*(void***)swapChain)[8];
        var result = present(swapChain, 0, 8);
        if (result == StillDrawing)
            return false;
        Marshal.ThrowExceptionForHR(result);
        return result == 0;
    }

    public void Dispose()
    {
        buffer.Dispose();
        Marshal.Release(swapChain);
    }

    private static IDirect3DSurface GetBuffer(nint swapChain)
    {
        var id = SurfaceId;
        nint dxgi;
        // IDXGISwapChain::GetBuffer.
        var getBuffer = (delegate* unmanaged[Stdcall]<nint, uint, Guid*, nint*, int>)(*(void***)swapChain)[9];
        Marshal.ThrowExceptionForHR(getBuffer(swapChain, 0, &id, &dxgi));
        try
        {
            Marshal.ThrowExceptionForHR(CreateDirect3D11SurfaceFromDXGISurface(dxgi, out var projected));
            try { return MarshalInterface<IDirect3DSurface>.FromAbi(projected); }
            finally { Marshal.Release(projected); }
        }
        finally { Marshal.Release(dxgi); }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SwapDescription
    {
        public uint Width, Height, Format, Stereo, SampleCount, SampleQuality, Usage, Buffers, Scaling, SwapEffect, AlphaMode, Flags;
    }

    [DllImport("d3d11.dll")]
    private static extern int D3D11CreateDevice(nint adapter, uint driverType, nint software, uint flags,
        nint features, uint count, uint sdkVersion, out nint device, nint featureLevel, nint immediateContext);

    [DllImport("dxgi.dll")]
    private static extern int CreateDXGIFactory2(uint flags, in Guid factoryId, out nint factory);

    [DllImport("d3d11.dll")]
    private static extern int CreateDirect3D11SurfaceFromDXGISurface(nint surface, out nint projected);

    [ComImport, Guid("25297D5C-3AD4-4C9C-B5CF-E36A38512330"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ICompositorInterop
    {
        void CreateCompositionSurfaceForHandle(nint handle, out nint surface);
        void CreateCompositionSurfaceForSwapChain(nint chain, out nint surface);
    }
}
