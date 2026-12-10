package com.minitv.live.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.RequiresApi
import com.minitv.live.BuildConfig
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 一次由用户开启的播放记录。关键事件边测边写，进程重启后仍可读取。 */
class ProblemFeedback(context: Context) {
    private val app = context.applicationContext
    private val pending = AtomicFile(File(app.noBackupFilesDir, "minitv-feedback-active.txt"))
    private val report = File(app.noBackupFilesDir, "minitv-feedback.txt")
    private val main = Handler(Looper.getMainLooper())
    private val io = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "minitv-feedback").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(30, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val fileLock = Any()
    private class Session(val startedAt: Long) {
        var mainStalled = false
    }

    @Volatile private var session: Session? = null
    @Volatile private var lastMainPulse: Long? = null
    private var starting = false
    private var watchdog: ScheduledFuture<*>? = null

    val recording: Boolean get() = session != null
    val hasReport: Boolean get() = report.isFile

    init {
        Thread.getDefaultUncaughtExceptionHandler()?.let { previous ->
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    recordCrash(thread, error)
                } finally {
                    previous.uncaughtException(thread, error)
                }
            }
        }
    }

    fun start(snapshot: String, onStarted: (Boolean) -> Unit) {
        if (starting || recording) return
        starting = true
        mainPulse()
        val startedAt = System.currentTimeMillis()
        val next = Session(SystemClock.elapsedRealtime())
        io.execute {
            val started = synchronized(fileLock) {
                try {
                    if (pending.baseFile.exists()) throw IOException("有待恢复的反馈记录")
                    val header = "MiniTV ${BuildConfig.VERSION_NAME} 问题反馈\n" +
                        "设备 ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                        "启动时间戳 $startedAt\n进程 ${Process.myPid()}\n$snapshot\n\n"
                    replacePending(header)
                    if (!pending.baseFile.isFile) throw IOException("未写入反馈记录")
                    session = next
                    watchdog = io.scheduleWithFixedDelay({ checkMainThread(next) }, 1, 1, TimeUnit.SECONDS)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "无法开启问题反馈记录", e)
                    false
                }
            }
            main.post {
                starting = false
                onStarted(started)
            }
        }
    }

    fun mainPulse() {
        lastMainPulse = SystemClock.uptimeMillis()
    }

    fun background() {
        lastMainPulse = null
    }

    fun record(event: () -> String) {
        val active = session ?: return
        val line = formatEvent(active, event())
        io.execute {
            synchronized(fileLock) {
                if (session === active) tryAppend(line)
            }
        }
    }

    fun finish() {
        if (!recording && !starting) return
        io.execute {
            synchronized(fileLock) {
                watchdog?.cancel(false)
                watchdog = null
                session = null
                try {
                    if (pending.baseFile.isFile) archive(NORMAL_EXIT)
                } catch (e: Exception) {
                    Log.w(TAG, "无法归档问题反馈记录", e)
                }
            }
        }
    }

    /** 从加载频道的后台线程读取，先于上次频道的自动播放。 */
    fun recoverInterrupted(): Boolean = synchronized(fileLock) {
        if (recording) return false
        try {
            val saved = pending.openRead().bufferedReader().use { it.readText() }
            val end = saved.lineSequence().lastOrNull { it.startsWith(END_PREFIX) }
            val reason = if (Build.VERSION.SDK_INT >= 30 && end == null) exitReason(saved) else null
            archive(if (end == null) "${END_PREFIX}记录中断（${reason ?: "系统退出原因未知"}）" else null)
            end != NORMAL_EXIT
        } catch (_: FileNotFoundException) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "无法恢复问题反馈记录", e)
            false
        }
    }

    fun readReport(): String? = try {
        report.readText()
    } catch (_: IOException) {
        null
    }

    fun readReport(onRead: (String?) -> Unit) {
        io.execute {
            val text = readReport()
            main.post { onRead(text) }
        }
    }

    private fun recordCrash(thread: Thread, error: Throwable) {
        val active = session ?: return
        synchronized(fileLock) {
            if (session !== active) return
            val label = if (thread === main.looper.thread) "主线程" else "后台线程"
            writeEvent(active, "Java 崩溃 $label ${error.javaClass.name}\n${stack(error.stackTrace)}")
        }
    }

    private fun checkMainThread(active: Session) = synchronized(fileLock) {
        if (session !== active) return@synchronized
        val pulse = lastMainPulse ?: return@synchronized
        val pause = SystemClock.uptimeMillis() - pulse
        val stalled = pause >= 5_000
        if (stalled == active.mainStalled) return@synchronized
        active.mainStalled = stalled
        val event = if (stalled) "主线程 ${pause}ms 未响应\n${stack(main.looper.thread.stackTrace)}"
            else "主线程恢复响应"
        writeEvent(active, event)
    }

    private fun stack(trace: Array<StackTraceElement>): String = trace.take(12).joinToString("\n") {
        "  ${it.className}.${it.methodName}:${it.lineNumber}"
    }

    private fun formatEvent(active: Session, event: String) =
        "+${SystemClock.elapsedRealtime() - active.startedAt}ms $event"

    private fun writeEvent(active: Session, event: String) = tryAppend(formatEvent(active, event))

    private fun tryAppend(line: String) {
        try {
            append(line)
        } catch (e: IOException) {
            Log.w(TAG, "无法写入问题反馈事件", e)
        }
    }

    private fun append(line: String) {
        val file = pending.baseFile
        val bytes = "$line\n".toByteArray()
        if (file.length() + bytes.size <= MAX_BYTES) {
            file.appendBytes(bytes)
            return
        }
        val text = file.readText()
        val headerEnd = text.indexOf("\n\n") + 2
        val tailStart = text.indexOf('\n', text.length / 2) + 1
        replacePending(text.take(headerEnd) + "较早的事件已轮换\n" + text.substring(tailStart) + "$line\n")
    }

    private fun replacePending(text: String) {
        val output = pending.startWrite()
        try {
            output.write(text.toByteArray())
            pending.finishWrite(output)
        } catch (e: IOException) {
            pending.failWrite(output)
            throw e
        }
    }

    private fun archive(end: String?) {
        if (end != null) append("\n$end")
        Os.rename(pending.baseFile.path, report.path)
    }

    @RequiresApi(30)
    private fun exitReason(saved: String): String? {
        val pid = saved.lineSequence().firstOrNull { it.startsWith("进程 ") }?.substringAfter(' ')?.toIntOrNull()
            ?: return null
        val start = saved.lineSequence().firstOrNull { it.startsWith("启动时间戳 ") }
            ?.substringAfter(' ')?.toLongOrNull() ?: return null
        val info = runCatching {
            app.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(app.packageName, pid, 1)
                ?.firstOrNull { it.timestamp >= start && it.processName == app.packageName }
        }.getOrNull() ?: return null
        return when (info.reason) {
            ApplicationExitInfo.REASON_ANR -> "系统记录 ANR"
            ApplicationExitInfo.REASON_CRASH -> "系统记录 Java 崩溃"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "系统记录原生崩溃"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "系统因内存不足终止进程"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "用户或系统请求停止应用"
            else -> "系统退出原因 ${info.reason}"
        }
    }

    private companion object {
        const val TAG = "MinitvFeedback"
        const val END_PREFIX = "记录结束 "
        const val NORMAL_EXIT = "${END_PREFIX}正常退出"
        const val MAX_BYTES = 128 * 1024
    }
}
