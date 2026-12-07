package com.minitv.live.player

import java.io.InterruptedIOException

/** 换台时主动打断阻塞的读写。旧输入即使随后重试，也不能再注册连接。 */
internal class InputScope {
    private val resources = LinkedHashMap<Any, () -> Unit>()

    @Volatile var cancelled = false
        private set

    fun checkOpen() {
        if (cancelled) throw InterruptedIOException("播放输入已取消")
    }

    @Synchronized
    fun track(resource: Any, cancel: () -> Unit) {
        if (cancelled) {
            runCatching(cancel)
            checkOpen()
        }
        resources[resource] = cancel
    }

    @Synchronized
    fun forget(resource: Any) {
        resources.remove(resource)
    }

    fun cancel() {
        val actions = synchronized(this) {
            cancelled = true
            resources.values.toList().also { resources.clear() }
        }
        actions.forEach { runCatching { it() } }
    }
}
