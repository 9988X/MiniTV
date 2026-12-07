# MiniTV iOS

MiniTV 是面向 iPhone 和 iPad 的 IPTV 播放器，支持 iOS 16 / iPadOS 16 及以上。应用使用 SwiftUI 和 AVFoundation，依赖仓库内的 `MiniTVCore` Swift Package 和系统库。

## 导入直播源与节目单

1. 首次启动后点「导入直播源」。粘贴 M3U、M3U8 或分组 TXT 的 HTTP(S) 地址，或从「文件」选择本地列表。可保存多份直播源，并在「设置」中切换、刷新网络直播源或删除直播源。
2. 在「频道列表」按分组浏览，或按名称、频道号搜索。支持收藏、换台、查看最近观看记录和恢复上次观看的频道。播放支持横竖屏，进入后台会断开直播，回到前台会重新连接。
3. 在「设置」中填写 XMLTV 节目单的 HTTP(S) 地址，支持 `.xml.gz`。留空时使用当前直播列表附带的节目单地址。当前和后续节目可在「播放信息」中查看。

## 播放兼容性

| 格式与协议 | 播放说明 |
| --- | --- |
| HLS、MP4 | 由 `AVPlayer` 播放。远程 HLS 播放列表可作为单个频道导入。 |
| HTTP(S)、UDP 或 RTP 上的 MPEG-TS | 由 Swift 取流和解封装，支持 UDP/RTP 组播。 |
| RTSP | 支持 TCP 交错传输的 MPEG-TS（MP2T）。SDP 必须包含 MPEG-TS 轨道，支持通过 URL 中的用户名和密码进行 Basic 鉴权。 |

MPEG-TS 支持 H.264、HEVC 视频和 AAC（ADTS）、MP2 音频。MP2 由 Swift 解码为 PCM，再与视频同步播放。MPEG Layer I/III 音轨依赖设备的系统解码器，缺少对应解码器时会提示音轨不可用。多节目 TS 取首个节目。

## 在 macOS 构建运行

使用 Xcode 15.3 或更新版本打开仓库根目录的 `MiniTV.xcodeproj`，选择 `MiniTV` scheme，再选择 iPhone 或 iPad 模拟器运行。接入真机时，在 `Signing & Capabilities` 选择 Apple Development Team，按需修改 Bundle Identifier。

从仓库根目录运行以下命令可构建无签名的模拟器应用。

```bash
xcodebuild -project MiniTV.xcodeproj -scheme MiniTV \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath DerivedData CODE_SIGNING_ALLOWED=NO build
```

访问家庭或运营商局域网的直播源时允许 iOS 的局域网权限。UDP/RTP 组播还需要 Apple 批准的 `com.apple.developer.networking.multicast` entitlement 和相应的签名配置。

## 用 GitHub Actions 打包 IPA

在仓库的 **Actions → Build IPA → Run workflow** 中选择 `ios` 分支并运行。构建成功后，在该次运行的 **Artifacts** 中下载 `MiniTV-<版本号>.ipa`。

每次启动新的打包运行，应用版本和构建号各加 1。应用版本按三段十进制进位，例如 `1.2.9 → 1.3.0`、`1.9.9 → 2.0.0`。失败或取消的运行也会占用编号，重跑同一次运行沿用已分配的版本。

产物是适用于 iOS 16 及以上的未签名真机包，安装前需要签名。

## 运行核心测试

核心测试可在 macOS 或 Linux 上使用 Swift 5.9 及以上版本运行。Windows 可通过 WSL 运行。Linux 环境还需要 zlib 开发头文件（Ubuntu 上为 `zlib1g-dev`）。从仓库根目录运行以下命令。

```bash
swift test --package-path Core
```

测试覆盖直播列表、XMLTV 节目单、RTSP 响应、RTP 解包、丢包恢复，以及 H.264/AAC 和 HEVC/MP2 两组 MPEG-TS 样流。运行 iOS 模拟器和连接真机调试需要 macOS 上的 Xcode。4K HEVC、1080i、MP2 实际播放和运营商 RTSP 线路仍需在 iPhone 或 iPad 上验收。

MP2 解码器引用的第三方量化与合成表声明见 [MP2-LICENSE.txt](MiniTV/MP2-LICENSE.txt)。
