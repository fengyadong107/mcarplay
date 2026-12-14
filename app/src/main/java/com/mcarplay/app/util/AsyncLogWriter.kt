package com.mcarplay.app.util

import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 进程内串行日志队列。满时丢弃新行，绝不让调用方等待磁盘或代写。 */
internal class AsyncLogWriter(
    capacity: Int = 512,
    private val maxPendingChars: Int = 2_000_000,
) : Closeable {
    // 额外留一个位置给导出请求，即使日志排满也能按 FIFO 读取。
    private val executor =
        ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(capacity + 1)) { task ->
            Thread(task, "debug-log-writer").apply { isDaemon = true }
        }
    private val timestamp by lazy(LazyThreadSafetyMode.NONE) { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
    private val pendingChars = AtomicInteger()
    private val dropped = AtomicLong()
    private val writeFailures = AtomicLong()
    private val readFailures = AtomicLong()
    private val sequence = AtomicLong()

    val lastSeq: Long get() = sequence.get()

    fun storageStatus(): String =
        "debugLogDropped=${dropped.get()} debugLogWriteFailures=${writeFailures.get()} debugLogReadFailures=${readFailures.get()}"

    /** 仅在入队时串行记录事件时间。格式化、文件操作、监听者回调均不持有此锁。 */
    @Synchronized
    fun append(
        message: String,
        tap: ((Long, String) -> Unit)? = null,
        write: (String) -> Unit,
    ) {
        if (executor.queue.remainingCapacity() <= 1 || message.length > maxPendingChars - pendingChars.get()) {
            dropped.incrementAndGet()
            return
        }
        val timeMs = System.currentTimeMillis()
        pendingChars.addAndGet(message.length)
        try {
            executor.execute {
                try {
                    val line = "[${timestamp.format(Date(timeMs))}] $message"
                    write(line)
                    if (tap != null) runCatching { tap(sequence.incrementAndGet(), line) }
                } catch (_: Throwable) {
                    writeFailures.incrementAndGet()
                } finally {
                    pendingChars.addAndGet(-message.length)
                }
            }
        } catch (_: Exception) {
            pendingChars.addAndGet(-message.length)
            dropped.incrementAndGet()
        }
    }

    /** 仅供后台导出线程调用。读操作本身排在已接收日志之后，避免刷新和读取之间再次轮转。 */
    fun <T> readAfterPending(
        timeoutMs: Long = 2_000L,
        read: () -> T,
    ): T? {
        val task = FutureTask<T> { read() }
        return try {
            executor.execute(task)
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            task.cancel(false)
            executor.remove(task)
            readFailures.incrementAndGet()
            null
        }
    }

    override fun close() = executor.shutdown()
}
