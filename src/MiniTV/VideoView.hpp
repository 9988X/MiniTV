#pragma once

#include "Network.hpp"
#include <d3d11.h>
#include <dxgi1_3.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>
#include <winrt/Windows.Media.Playback.h>
#include <winrt/Windows.System.h>
#include <winrt/Windows.UI.Composition.Desktop.h>

namespace minitv {

class VideoView {
public:
    explicit VideoView(HWND window);
    ~VideoView();
    bool Present(const winrt::Windows::Media::Playback::MediaPlayer& player, std::uint32_t width, std::uint32_t height);
    void Clear();

private:
    struct Frames {
        UINT width{}, height{};
        winrt::com_ptr<IDXGISwapChain1> swapChain;
        winrt::Windows::Graphics::DirectX::Direct3D11::IDirect3DSurface buffer{nullptr};
        winrt::Windows::UI::Composition::ICompositionSurface surface{nullptr};
    };
    Frames CreateFrames(UINT width, UINT height);

    HWND window_;
    winrt::Windows::System::DispatcherQueueController queue_{nullptr};
    winrt::Windows::UI::Composition::Compositor compositor_{nullptr};
    winrt::Windows::UI::Composition::Desktop::DesktopWindowTarget target_{nullptr};
    winrt::Windows::UI::Composition::CompositionSurfaceBrush brush_{nullptr};
    winrt::com_ptr<ID3D11Device> device_;
    Frames frames_;
};

}
