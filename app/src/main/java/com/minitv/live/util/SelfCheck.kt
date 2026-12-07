package com.minitv.live.util

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.minitv.live.data.Repo

/**
 * 设备自检：把「这台电视到底能不能稳住 4K」变成一组可读的数字。
 * 验收时在设置里点一下，比靠肉眼猜靠谱。
 */
object SelfCheck {

    fun run(context: Context, repo: Repo): String {
        val sb = StringBuilder()
        val caps = DeviceCaps.get()

        // ---------- 画面输出 ----------
        sb.append("【画面输出】\n")
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            sb.append("分辨率  ${dm.widthPixels}×${dm.heightPixels}")
            if (Build.VERSION.SDK_INT >= 23) {
                val mode = wm.defaultDisplay.mode
                if (mode != null) {
                    sb.append(" @ %.0fHz".format(mode.refreshRate))
                    if (mode.physicalWidth > 0) {
                        sb.append("\n物理面板  ${mode.physicalWidth}×${mode.physicalHeight}")
                    }
                }
            }
            sb.append('\n')
            val is4k = maxOf(dm.widthPixels, dm.heightPixels) >= 3000
            sb.append("输出能力  ")
            sb.append(if (is4k) "4K 直出" else "非 4K（4K 源会被系统缩放到本机分辨率）")
            sb.append('\n')
        } catch (e: Exception) {
            sb.append("分辨率  读取失败\n")
        }

        // ---------- 解码能力 ----------
        sb.append("\n【解码能力】\n")
        sb.append("H.265/HEVC  ")
        sb.append(if (caps.hevcHw) {
            "硬解 ${caps.hevcMaxW}×${caps.hevcMaxH}${if (caps.verifiedByProbe) "（4K 经实测验证）" else ""}"
        } else "无硬解")
        sb.append('\n')
        sb.append("H.265 10bit ")
        sb.append(caps.hevc10bitLabel)
        sb.append('\n')
        sb.append("H.264/AVC   ")
        sb.append(if (caps.avcHw) "硬解" else "无硬解")
        sb.append('\n')
        if (!caps.hevcDecoderName.isNullOrEmpty()) {
            sb.append("解码器      ${caps.hevcDecoderName}\n")
        }

        // ---------- 内存 ----------
        sb.append("\n【内存】\n")
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            sb.append("系统可用  %.0f MB / 共 %.0f MB\n".format(
                mi.availMem / 1048576.0, mi.totalMem / 1048576.0
            ))
            sb.append("本应用上限 %.0f MB\n".format(am.memoryClass.toDouble()))
        } catch (e: Exception) {
            sb.append("内存  读取失败\n")
        }

        // ---------- 网络 ----------
        sb.append("\n【网络】\n")
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            var line = "未连接"
            if (Build.VERSION.SDK_INT >= 23) {
                val n = cm.activeNetwork
                val nc = n?.let { cm.getNetworkCapabilities(it) }
                if (nc != null) {
                    line = when {
                        nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                        nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线以太网"
                        nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝网络"
                        else -> "其它"
                    }
                    if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) line += "（已连通）"
                }
            }
            sb.append("链路      $line\n")
        } catch (e: Exception) {
            sb.append("链路      读取失败\n")
        }

        // ---------- 播放源 ----------
        sb.append("\n【播放源】\n")
        sb.append("频道      ${repo.channels.size} 个 · ${repo.groups.size} 个分组\n")
        repo.activeSource?.let { sb.append("列表      ${it.name}\n") }

        // ---------- 结论 ----------
        sb.append("\n【结论】\n")
        val issues = ArrayList<String>(4)
        if (!caps.hevcHw) issues.add("无 H.265 硬解：4K 直播源将无法播放（本应用不做软解）")
        // verifiedByProbe 表示能力表低报但已用真实 4K 格式验证过可解，不再报「可能超限」。
        if (caps.hevcHw && !caps.verifiedByProbe && caps.hevcMaxW in 1 until 3800) {
            issues.add("HEVC 最大只到 ${caps.hevcMaxW}×${caps.hevcMaxH}，4K 源可能超限")
        }
        if (!caps.hevc10bitHw) {
            val issue = if (caps.hasWsaHevcDecoder) {
                "WSA 的 HEVC 10bit 硬解能力以实际播放为准"
            } else {
                "不支持 HEVC 10bit：部分 4K HDR 频道会播不了"
            }
            issues.add(issue)
        }
        if (repo.channels.isEmpty()) issues.add("还没有导入播放列表")

        if (issues.isEmpty()) {
            sb.append("✓ 具备 4K H.265 直播硬解条件。\n")
            sb.append("  建议开启帧率匹配，并使用有线网络。")
        } else {
            for (i in issues) sb.append("· $i\n")
            sb.append("\n能播的部分不受影响；1080p 源通常仍然流畅。")
        }
        return sb.toString()
    }
}
