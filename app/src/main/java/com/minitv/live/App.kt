package com.minitv.live

import android.app.Application
import com.minitv.live.data.Net
import com.minitv.live.data.Repo
import com.minitv.live.ui.LogoLoader
import com.minitv.live.util.ProblemFeedback

class App : Application() {

    lateinit var repo: Repo
        private set
    lateinit var feedback: ProblemFeedback
        private set

    override fun onCreate() {
        super.onCreate()
        repo = Repo(this)
        feedback = ProblemFeedback(this)
        // 台标缓存放在 filesDir，重启后仍然命中；先建好目录再进播放页
        LogoLoader.init(this)
        // 系统网络栈的默认 UA 对很多运营商源不友好，这里一次性注入
        Net.userAgent = repo.userAgent
        Net.referer = repo.referer.ifBlank { null }
        // 后台预热 MediaCodec 能力探测：部分盒子 getCapabilitiesForType 要 30ms+，
        // 放到启动线程里会和首帧抢 CPU，这里提前算好，进播放页就是读缓存。
        val warm = Thread {
            try { com.minitv.live.util.DeviceCaps.get() } catch (e: Throwable) { }
        }
        warm.name = "minitv-caps"
        warm.priority = Thread.MIN_PRIORITY
        warm.isDaemon = true
        warm.start()
    }
}
