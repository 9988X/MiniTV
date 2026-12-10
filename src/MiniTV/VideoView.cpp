#include "VideoView.hpp"

#include <algorithm>
#include <cmath>
#include <DispatcherQueue.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <windows.ui.composition.interop.h>
#include <winrt/Windows.Foundation.Numerics.h>
#include <winrt/Windows.UI.h>

namespace minitv {
using namespace winrt::Windows::Foundation::Numerics;
using namespace winrt::Windows::Media::Playback;
using namespace winrt::Windows::UI::Composition;
using namespace winrt::Windows::System;

VideoView::VideoView(HWND window) : window_(window)
{
    auto result = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
        nullptr, 0, D3D11_SDK_VERSION, device_.put(), nullptr, nullptr);
    if (FAILED(result)) {
        device_ = nullptr;
        result = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_WARP, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            nullptr, 0, D3D11_SDK_VERSION, device_.put(), nullptr, nullptr);
    }
    winrt::check_hresult(result);
    if (!DispatcherQueue::GetForCurrentThread()) {
        const DispatcherQueueOptions options{sizeof(DispatcherQueueOptions), DQTYPE_THREAD_CURRENT, DQTAT_COM_NONE};
        winrt::check_hresult(CreateDispatcherQueueController(options, reinterpret_cast<PDISPATCHERQUEUECONTROLLER*>(winrt::put_abi(queue_))));
    }
    compositor_ = Compositor();
    const auto interop = compositor_.as<ABI::Windows::UI::Composition::Desktop::ICompositorDesktopInterop>();
    winrt::check_hresult(interop->CreateDesktopWindowTarget(window_, TRUE,
        reinterpret_cast<ABI::Windows::UI::Composition::Desktop::IDesktopWindowTarget**>(winrt::put_abi(target_))));

    brush_ = compositor_.CreateSurfaceBrush();
    brush_.Stretch(CompositionStretch::Uniform);
    brush_.HorizontalAlignmentRatio(0.5f);
    brush_.VerticalAlignmentRatio(0.5f);
    const auto video = compositor_.CreateSpriteVisual();
    video.RelativeSizeAdjustment({1.f, 1.f});
    video.Brush(brush_);
    const auto root = compositor_.CreateSpriteVisual();
    root.RelativeSizeAdjustment({1.f, 1.f});
    root.Brush(compositor_.CreateColorBrush({255, 8, 10, 11}));
    root.Children().InsertAtTop(video);
    target_.Root(root);
}

VideoView::~VideoView()
{
    try {
        Clear();
        target_.Root(nullptr);
        if (queue_)
            queue_.ShutdownQueueAsync();
    } catch (...) {}
}

VideoView::Frames VideoView::CreateFrames(UINT width, UINT height)
{
    Frames result{width, height, {}, nullptr, nullptr};
    winrt::com_ptr<IDXGIFactory2> factory;
    winrt::check_hresult(CreateDXGIFactory2(0, IID_PPV_ARGS(factory.put())));
    DXGI_SWAP_CHAIN_DESC1 desc{};
    desc.Width = width;
    desc.Height = height;
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    desc.BufferCount = 2;
    desc.Scaling = DXGI_SCALING_STRETCH;
    desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL;
    desc.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
    winrt::check_hresult(factory->CreateSwapChainForComposition(device_.get(), &desc, nullptr, result.swapChain.put()));
    winrt::com_ptr<IDXGISurface> buffer;
    winrt::check_hresult(result.swapChain->GetBuffer(0, IID_PPV_ARGS(buffer.put())));
    winrt::com_ptr<IInspectable> surface;
    winrt::check_hresult(CreateDirect3D11SurfaceFromDXGISurface(buffer.get(), surface.put()));
    result.buffer = surface.as<winrt::Windows::Graphics::DirectX::Direct3D11::IDirect3DSurface>();
    winrt::check_hresult(compositor_.as<ABI::Windows::UI::Composition::ICompositorInterop>()->CreateCompositionSurfaceForSwapChain(
        result.swapChain.get(), reinterpret_cast<ABI::Windows::UI::Composition::ICompositionSurface**>(winrt::put_abi(result.surface))));
    return result;
}

bool VideoView::Present(const MediaPlayer& player, std::uint32_t width, std::uint32_t height)
{
    RECT bounds{};
    if (!width || !height || !GetClientRect(window_, &bounds) || bounds.right <= 0 || bounds.bottom <= 0)
        return false;
    const auto scale = (std::min)({1.0, bounds.right / static_cast<double>(width), bounds.bottom / static_cast<double>(height)});
    const auto w = static_cast<UINT>((std::max)(1l, std::lround(width * scale)));
    const auto h = static_cast<UINT>((std::max)(1l, std::lround(height * scale)));
    auto present = [&](const Frames& frames) {
        player.CopyFrameToVideoSurface(frames.buffer);
        const auto result = frames.swapChain->Present(0, DXGI_PRESENT_DO_NOT_WAIT);
        if (result == DXGI_ERROR_WAS_STILL_DRAWING)
            return false;
        winrt::check_hresult(result);
        return result == S_OK;
    };
    if (frames_.width == w && frames_.height == h)
        return present(frames_);
    auto next = CreateFrames(w, h);
    if (!present(next))
        return false;
    brush_.Surface(next.surface);
    frames_ = std::move(next);
    return true;
}

void VideoView::Clear()
{
    brush_.Surface(nullptr);
    frames_ = {};
}

}
