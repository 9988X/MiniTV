# MiniTV 直播

MiniTV 是适配 Android TV、手机和平板的 IPTV 客户端，支持 Android 5.0（API 21）及以上。使用 Kotlin、Media3 和系统 MediaCodec，视频仅使用硬件解码。

## 开始使用

1. 在「设置 → 直播 → 导入直播源」填写播放列表或单频道 HLS 地址，支持会跳转到 HLS 清单的地址。也可以点「从文件导入」选择本机的 M3U、M3U8 或分组 TXT 文件。Android TV 可用同一局域网内的手机扫描电视设置页的二维码，在网页配置页导入手机里的列表。设置页支持切换和删除直播源，也可以刷新网络源或重新读取本机原文件。
2. **电视遥控器**　播放时按 **OK** 打开频道列表。用 **← / →** 在分组和频道之间切换，用 **↑ / ↓** 选择，按 **OK** 播放。列表内换台时保留列表，重选当前台可重试。按 **菜单 / INFO / 空格** 打开底部 OSD，可收藏频道、查看播放信息或进入设置。
3. **手机和平板**　轻触画面显示或收起 OSD，上下滑动换台。横屏可双击画面打开频道列表，长按画面打开播放信息。竖屏可通过 OSD 上的按钮进入频道列表、播放信息和设置。

电视固定使用与手机横屏共用的布局，频道列表在左侧，播放信息在右侧。遥控器焦点随方向键移动。手机和平板随系统旋转，切换布局时保留播放画面。

节目单支持 XMLTV（`.xml` / `.xml.gz`）。可在「设置 → 节目」指定地址，留空时使用列表头的 `x-tvg-url` 或 `url-tvg`。列表提供多个地址时，采用首个格式有效的 HTTP(S) 地址。开启「优先按频道名称匹配」后，应用会在名称匹配未命中时再按节目单频道 ID 匹配。

在「设置 → 关于 → 版本更新」可以检查 GitHub Releases 中的 Android 正式版。发现新版本后，选择「下载并安装」，按系统提示完成覆盖升级。

## 播放

- 在「设置 → 播放 → 主题色」选择默认、海洋蓝、翡翠绿、薰衣草紫或珊瑚橙。选中后立即生效并自动保存，也可通过扫码配置页修改。
- 支持 HTTP(S) MPEG-TS、HLS、RTSP 和 UDP/RTP MPEG-TS。运营商 RTSP/TCP MPEG-TS 由 Kotlin 取流，交给 Media3 解封装。
- 支持 APTV 扩展 M3U。线路探测、播放及 HLS 分片请求优先使用线路指定的 `User-Agent` 和 `Referer`，可识别无 `.m3u8` 后缀的 HLS 跳转地址。
- 电视播放时按 **↑ / ↓** 换台。连按时从最后一次按键等 320 ms，只连接最终频道。数字键无歧义地命中完整频道号时立即换台，有更长候选时等待 1.2 秒。
- M3U 中同 `tvg-name` 的条目会合并为一个频道。起播优先选择本机响应最快的 HTTP 线路，失败时尝试备用线路。播放界面未打开面板时，按 **← / →** 可在当前频道内循环切换线路。
- 普通换台复用播放器并取消旧流。设备允许抓帧时，旧台末帧保留到新台出画或报错。应用退到后台时停止取流。
- 播放信息显示编码、解码器、分辨率、源帧率、渲染帧率、缓冲和丢帧计数。隔行 H.264 支持 GPU 去隔行，处理失败时恢复普通硬解。4K 播放要求 Android 提供支持该编码、位深和帧率的硬件解码器。
- WSA 的 Latte 硬解可尝试播放能力表未声明 Profile 或 Level 超出上报范围的未加密 HEVC。显示设备未报告 HLG 支持时，Latte 的 BT.2020 HLG 输出使用 SDR 兼容显示。
- 对声明 Leanback 的 Android 10 及以上设备，未加密 HEVC 可在通过 Profile、分辨率和已知帧率检查后，尝试播放超出设备上报 Level 的视频。

此前在 MuMu 用 CCTV1 和 CCTV2 测试时，数字换台首帧中位数从 464 ms 降到 117 ms，方向键从 482 ms 降到 439 ms。

在 Intel UHD 770 上，WSA 2407.40000.4.0 的 Latte 解码器硬解了两路 HEVC Main 10、4K 50 fps 原始抓样。MuMu 6.8.14.0 的 Android 15 实例在 Vulkan 和 DirectX 下均可硬解 H.264 4K 25 fps 样片，两路 HEVC 直播均触发硬解能力提示。

## 构建

在仓库目录中通过 GitHub CLI 触发 `android` 分支的 **Build APK** 工作流。

```bash
gh workflow run build-apk.yml --ref android
```

构建完成后，在 GitHub Actions 运行详情的 **Artifacts** 中下载 `MiniTV-<版本号>.apk`。

每次新运行将 `versionName` 和 `versionCode` 各加 1。首次为 `1.4.1`（`versionCode` 28），版本号按十进制进位，例如 `1.4.9` → `1.5.0`、`1.9.9` → `2.0.0`。重新运行同一条记录沿用该次版本号。

GitHub 打包要求在仓库 Actions secrets 中配置 `MINITV_KEYSTORE_BASE64`（密钥文件的 Base64 内容）、`MINITV_STORE_PASS` 和 `MINITV_KEY_PASS`。签名别名默认为 `minitv`，可通过 Actions 变量 `MINITV_KEY_ALIAS` 设置。后续发版请沿用同一把签名密钥，确保用户可以保留应用数据覆盖安装。

发布更新时，创建公开的 `android-v<版本号>` Release 并上传 `MiniTV-<版本号>.apk`，例如 `android-v1.4.6` 和 `MiniTV-1.4.6.apk`。

已安装旧的调试签名包时，切换到正式签名需要先卸载旧版再安装。卸载前请保存直播源等设置。

### 本地构建

安装 JDK 17 和 Android SDK 34，通过 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir` 指定 SDK 路径。

```bash
./gradlew :app:assembleRelease :app:testDebugUnitTest
```

在 Windows PowerShell 中运行 `.\gradlew.bat :app:assembleRelease :app:testDebugUnitTest`。

Release APK 位于 `app/build/outputs/apk/release/MiniTV-<versionName>.apk`（例如 `MiniTV-1.4.0.apk`），文件名随 `versionName` 自动更新。正式签名使用本地的 `keystore/minitv.jks`，并通过 `MINITV_STORE_PASS` 和 `MINITV_KEY_PASS` 读取口令。签名别名默认为 `minitv`，可通过 `MINITV_KEY_ALIAS` 设置。缺少密钥时使用 Android 调试证书。设置 `MINITV_RTSP_URL` 可启用真实 RTSP 源联调测试。

## 开发与验收

- [应用源码与测试](app/src)
- [TCL 电视推送安装工具](tools/tcast-push.py)
