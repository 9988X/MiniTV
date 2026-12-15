# MiniTV

MiniTV 是一款 IPTV 直播播放器，支持 iPhone、iPad、Android 手机和平板、Android TV 和 Windows 电脑。导入 M3U、M3U8 或分组 TXT 直播列表后，可以按分组浏览频道、收藏常看的频道，也可以通过 XMLTV 节目单查看正在播出和接下来的节目。

## 下载与平台支持

在发布页的 **Assets** 中下载对应平台的文件。 [GitHub Releases](https://github.com/9988X/MiniTV/releases)

| 平台 | 系统要求 | 发布文件 | 源码与平台文档 |
| --- | --- | --- | --- |
| iPhone、iPad | iOS 16 / iPadOS 16 及以上 | `MiniTV-<版本号>.ipa` | [`ios` 分支](https://github.com/9988X/MiniTV/tree/ios) |
| Android 手机、平板、电视 | Android 5.0（API 21）及以上 | `MiniTV-<版本号>.apk` | [`android` 分支](https://github.com/9988X/MiniTV/tree/android) |
| Windows x64 | Windows 10 22H2 或 Windows 11 | [MiniTV-1.0.1-win-x64.exe](https://github.com/9988X/MiniTV/releases/download/windows-v1.0.1/MiniTV-1.0.1-win-x64.exe) | [`windows` 分支](https://github.com/9988X/MiniTV/tree/windows) |

IPA 需要签名后才能安装到真机。Android 覆盖安装需要新旧安装包使用同一签名证书。

Windows 版采用原生 C++ 和 Win32，单文件 EXE 约 1 MB，下载即可运行，无需安装 .NET 运行时。

## 开始使用

1. **导入直播源**。iOS 首次启动时点「导入直播源」，粘贴 HTTP(S) 列表地址，或从「文件」选择本地列表。Android 在「设置 → 直播 → 导入直播源」填写列表地址。Android TV 也可用同一局域网内的手机扫描电视设置页的二维码来管理直播源。Windows 点击「导入直播源」后可输入列表地址或选择本地文件，也可以把列表文件拖到播放器。
2. **选择频道**。在频道列表按分组浏览，或从收藏和最近观看记录中选台。Android TV 播放时按遥控器 **OK** 打开列表，按 **↑ / ↓** 或数字键换台。Android 手机和平板可以上下滑动换台。Windows 在播放画面按 **Enter** 打开频道列表，可用 **↑ / ↓**、鼠标滚轮或数字键直接换台。
3. **配置节目单**。在设置中填写 XMLTV 地址，支持 `.xml` 和 `.xml.gz`。留空时使用当前直播列表附带的节目单地址。

## 播放兼容性

各平台均支持 HLS、HTTP(S) MPEG-TS 和 UDP/RTP MPEG-TS。手机和平板支持横竖屏播放。

- **iOS** 使用 `AVPlayer` 播放 HLS 和 MP4。RTSP 支持通过 TCP 交错传输 MPEG-TS（MP2T）。访问局域网直播源时需要允许局域网权限，接收 UDP/RTP 组播还需要 Apple 批准的 `com.apple.developer.networking.multicast` entitlement 和相应的签名配置。
- **Android** 支持 RTSP，包括运营商的 RTSP/TCP MPEG-TS。视频通过 MediaCodec 硬件解码，4K 播放取决于设备对编码、位深和帧率的支持。
- **Windows** 支持通过 RTSP/TCP 交错传输 MPEG-TS（MP2T），使用 Windows Media Foundation 解码。支持的视频编码和硬件解码能力取决于系统组件与显卡驱动。

## Android TV 推广视频

这支 40 秒的 [Android TV 专题视频](promo/MiniTV-Android-Bilibili.mp4) 展示 MiniTV 的轻量安装包、遥控器选台、快速换台和设备硬件解码能力检测。

![MiniTV Android TV 专题视频封面](promo/MiniTV-Android-Bilibili-cover.jpg)

片中测试数字来自指定版本和 MuMu 模拟器配置。MiniTV 1.5.0 Android 安装包为 1.84 MB。在 MuMu 6.8.14 Android 15、2 核 CPU 和 2 GB 内存配置下，两个高清频道交替切换 12 次，按键到首帧耗时中位数为 236 ms。4K 演示片段由 HEVC 50 fps 在本机转码为 H.264 25 fps 后播放，在 MuMu 4 核 CPU、2 GB 内存、720p 输出的配置下连续回放 3 分 25 秒，播放信息显示累计丢帧 7 帧。实际电视播放原生 4K 直播流的能力取决于设备支持的硬件解码编码格式、位深和帧率，具体效果需在目标电视上验证。

## Android 界面预览

### 横屏

| 频道列表 | 播放控制（OSD） | 播放信息 |
| --- | --- | --- |
| ![横屏频道列表](image/横屏-频道列表.png) | ![横屏播放控制](image/横屏-OSD.png) | ![横屏播放信息](image/横屏-播放信息.png) |

### 竖屏

| 频道列表 | 播放控制（OSD） | 播放信息 |
| --- | --- | --- |
| ![竖屏频道列表](image/竖屏-频道列表.png) | ![竖屏播放控制](image/竖屏-OSD.png) | ![竖屏播放信息](image/竖屏-播放信息.png) |

## 从源码构建

### iOS

切换到 `ios` 分支，在 macOS 上用 Xcode 15.3 或更新版本打开 `MiniTV.xcodeproj`，选择 `MiniTV` scheme，并选用 iPhone 或 iPad 模拟器运行。真机调试时，在 **Signing & Capabilities** 中选择开发团队。

在仓库根目录运行核心测试。

```bash
swift test --package-path Core
```

### Android

切换到 `android` 分支，安装 JDK 17 和 Android SDK 34，通过 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir` 指定 SDK 路径。在仓库根目录构建 Release APK 并运行单元测试。

```bash
bash ./gradlew :app:assembleRelease :app:testDebugUnitTest
```

Windows PowerShell 中使用 `.\gradlew.bat :app:assembleRelease :app:testDebugUnitTest`。产物位于 `app/build/outputs/apk/release/MiniTV-<versionName>.apk`。

### Windows

切换到 `windows` 分支，安装 Visual Studio 2022 或更新版本的「使用 C++ 的桌面开发」工作负载、Windows 10/11 SDK 和 CMake 3.25 或更新版本。在仓库根目录用 PowerShell 构建并运行测试。

```powershell
cmake -S . -B build -A x64
cmake --build build --config Release --parallel
ctest --test-dir build -C Release --output-on-failure
```

产物位于 `build/Release/MiniTV.exe`。

### GitHub Actions

在对应工作流中点击 **Run workflow** 并选择 `ios` 分支。**Build IPA** 打包 iOS 真机应用，**Build APK** 检出 `android` 分支并构建 Release APK。构建完成后，从运行详情的 **Artifacts** 下载。 [Build IPA](https://github.com/9988X/MiniTV/actions/workflows/build-ipa.yml) · [Build APK](https://github.com/9988X/MiniTV/actions/workflows/build-apk.yml)

推送 Windows 发布标签后，**Release Windows EXE** 会自动构建和测试，并把 EXE 上传到对应的 GitHub Release。 [Windows 发布流程](https://github.com/9988X/MiniTV/tree/windows#发布)

## 交流

使用 QQ 扫码加入 XEmby&MiniTV 群（698011070）。

<img src="image/qrcode.jpg" alt="XEmby&MiniTV QQ 群二维码" width="200">
