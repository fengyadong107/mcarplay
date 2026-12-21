package com.mcarplay.app.bt

import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 只限制出站 connect()。同一 socket 随后交给 iAP2，撤销已开始执行的定时任务不足以保护它。 */
internal object RfcommDial {
    class Timeout : SocketTimeoutException("RFCOMM connect deadline")

    private val timer by lazy {
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "rfcomm-connect-timeout").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    /** owner 已登记本轮 socket。成功保留登记，主动退役返回 false，其余失败抛回拨号线程统一记账。 */
    fun <T : Closeable> connect(
        socket: T,
        owner: AtomicReference<T?>,
        timeoutMs: Long?,
        isCurrent: () -> Boolean,
        schedule: (Long, Runnable) -> Future<*> = { ms, task -> timer.schedule(task, ms, TimeUnit.MILLISECONDS) },
        connect: () -> Unit,
    ): Boolean {
        val lock = Any()
        var connecting = true
        var timedOut = false
        val deadline =
            timeoutMs?.let { ms ->
                val expire =
                    Runnable {
                        synchronized(lock) {
                            if (!connecting || !owner.compareAndSet(socket, null)) return@Runnable
                            timedOut = true
                        }
                        runCatching { socket.close() }
                    }
                schedule(ms, expire)
            }
        val failure =
            try {
                connect()
                null
            } catch (error: IOException) {
                error
            } catch (error: SecurityException) {
                error
            } finally {
                synchronized(lock) { connecting = false }
                deadline?.cancel(false)
            }
        if (timedOut) {
            if (!isCurrent()) return false
            throw Timeout()
        }
        if (failure == null && isCurrent() && owner.get() === socket) return true
        if (!owner.compareAndSet(socket, null)) return false
        runCatching { socket.close() }
        if (failure == null || !isCurrent()) return false
        throw failure
    }
}
