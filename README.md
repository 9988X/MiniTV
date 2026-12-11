# MiniTV for Windows

MiniTV 是面向 Windows 10 22H2 和 Windows 11 x64 的 IPTV 桌面播放器。界面沿用 Android 横屏版的左侧频道抽屉、底部播放控制和右侧播放信息。界面使用 C++ 和 Win32，解码使用 Windows Media Foundation，画面由 Windows Composition 合成。

Windows v1.0.1 提供约 1 MB 的原生 x64 单文件 EXE，下载即可运行，无需安装 .NET 运行时。 [下载 MiniTV-1.0.1-win-x64.exe](https://github.com/9988X/MiniTV/releases/download/windows-v1.0.1/MiniTV-1.0.1-win-x64.exe) · [查看发布页](https://github.com/9988X/MiniTV/releases/tag/windows-v1.0.1)

## 使用

1. 点击「导入直播源」，输入 HTTP(S) 列表地址，或选择本机的 M3U、M3U8 或分组 TXT 文件。支持 APTV 扩展 M3U 列表，也可以把列表文件拖到播放器。已导入的直播源可在设置中切换、刷新、移除。
2. 打开「频道」，按全部、收藏、最近或列表自带分组浏览。收藏、观看记录和播放设置保存在 `%LOCALAPPDATA%\MiniTV`。
3. 在「设置 → 节目单」可填写 XMLTV 地址，支持 `.xml` 和 `.xml.gz`。留空时使用当前列表的 `x-tvg-url` 或 `url-tvg`。列表提供多个地址时采用首个格式有效的 HTTP(S) 地址。

| 操作 | 快捷键或鼠标 |
| --- | --- |
| 显示底部控制 | 空格或单击画面 |
| 打开频道抽屉 | Enter 或双击画面 |
| 在分组和频道间切换 | ← / →，用 ↑ / ↓ 选择，Enter 播放 |
| 在播放画面换台 | ↑ / ↓、鼠标滚轮或数字键 |
| 显示播放信息 | I 或右击画面 |
| 打开设置 | S |
| 切换全屏 | F11 |
| 关闭浮层或退出全屏 | Esc |

## 播放

- 支持 HLS、HTTP(S) MPEG-TS、RTSP/TCP 交错 MPEG-TS（MP2T）和 UDP/RTP MPEG-TS。UDP 支持单播和组播。RTSP、UDP 和 RTP 的单节目 H.264/HEVC 搭配 MPEG Layer II 或 AAC 直播可将音视频样本直接交给 Windows `MediaStreamSource`。需要系统解封装的频道会自动走本机回环 MPEG-TS。
- 单次按方向键或滚动鼠标滚轮会立即换台。按住方向键或快速连续操作时，后续操作在停下 120 毫秒后切到最后选中的频道。数字键命中唯一完整的频道号时立即换台，有更长的候选号时等待 1.2 秒，也可以按 Enter 确认。
- 换台时保留上一频道的最后一帧，连接提示以浅色文字叠在画面上，背景透明。新频道提交首帧后隐藏连接提示。「播放信息」里的起播耗时计到这一帧。直播遇到起播失败或断流会自动重连一次，也可以点击「重新播放」。
- RTSP、UDP 和 RTP 直播以 0.94× 起播，缓冲达到 1 秒时恢复至 1.00×，低于 0.67 秒时降到 0.94×。播放信息优先显示系统的缓冲时间范围，也可按已接收的样本时间戳或 MPEG-TS 节目时钟估算。缺少时长数据时显示系统的填充百分比。
- 单节目 MPEG-TS 直播的首个关键帧可能先于节目表到达。回环输入会尝试把节目表提前交给系统，避免首个关键帧被丢弃。HEVC HLG 码流保留原有颜色信息，窗口画面通过 Windows 的 SDR 表面输出。
- 可用的编码和硬件解码路径由 Windows 和显卡驱动决定。HEVC 取决于系统是否具备相应的解码器。播放设置可为 HLS、带 `.ts` 或 `.mpegts` 后缀的 HTTP 流、列表和节目单配置 User-Agent 和 Referer。HLS 和这些 MPEG-TS 流优先使用各频道自带的 `http-user-agent` 和 `http-referer`。

## 构建

安装 Visual Studio 2022 或更新版本的「使用 C++ 的桌面开发」工作负载、Windows 10/11 SDK 和 CMake 3.25 或更新版本。在仓库根目录运行以下命令。

```powershell
cmake -S . -B build -A x64
cmake --build build --config Release --parallel
ctest --test-dir build -C Release --output-on-failure
.\build\Release\MiniTV.exe
```

首次配置会下载 zlib 源码并校验 SHA-256。zlib 用于解压 `.xml.gz` 节目单，和 C++ 运行库一起静态链接到 EXE。发布时只需分发 `build/Release/MiniTV.exe`。

原版的直播源、收藏、观看记录和播放设置可以直接从 `%LOCALAPPDATA%\MiniTV\library.json` 读取。

## 发布

在 `windows` 分支为要发布的提交打上 `windows-v<主版本>.<次版本>.<补丁版本>` 标签并推送。GitHub Actions 会运行测试、生成原生单文件 EXE，并将它上传到对应的 GitHub Release。以下以 1.0.2 为例。

```powershell
git tag -a windows-v1.0.2 -m "MiniTV Windows v1.0.2"
git push origin windows-v1.0.2
```
