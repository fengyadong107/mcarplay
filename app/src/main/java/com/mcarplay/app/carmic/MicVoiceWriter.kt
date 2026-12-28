package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeProtocol
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 9242 单写线程：把 16 kHz 单声道小端 PCM16 按 1024B 完整分包，经会话加密器写成 `0x58001`。
 * 队列满丢最旧整帧，过期帧不写；正常结束不补尾包，可选 `0x58009` 空正文结束帧。
 */
internal class MicVoiceWriter(
    private val output: OutputStream,
    private val encrypt: (ByteArray) -> ByteArray,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val isValid: () -> Boolean = { true },
    private val onWriteFailed: (String) -> Unit = {},
    private val onWriteTimeout: (String) -> Unit = {},
    private val queueCapacity: Int = QUEUE_CAPACITY,
    private val staleMs: Long = STALE_MS,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
    private val onSent: (Int) -> Unit = {},
) {
    private sealed class Item {
        class Data(
            val generation: Long,
            val pcm: ByteArray,
            val enqueuedAtMs: Long,
        ) : Item()

        class Done(
            val generation: Long,
        ) : Item()
    }

    private val lock = Object()
    private val queue = ArrayDeque<Item>()
    private val closed = AtomicBoolean(false)
    private val workerAlive = AtomicBoolean(true)
    private val failureNotified = AtomicBoolean(false)
    private val finished = CountDownLatch(1)
    private var generation = 0L
    private var accepting = true
    private var finishing = false
    private var doneSent = false
    private var partial = ByteArray(PCM_FRAME_BYTES)
    private var partialSize = 0
    private var worker: Thread? = null
    private var watchdog: Thread? = null

    @Volatile
    private var writingSinceMs = -1L

    @Volatile
    private var failure: String? = null

    private var framesWritten = 0
    private var bytesWritten = 0L
    private var droppedQueue = 0
    private var droppedStale = 0
    private var droppedOnFinish = 0
    private var writeFailures = 0
    private var maxQueueMs = 0L
    private var tailResult = "none"
    private var doneWritten = false
    private var lastWriteMs = -1L
    private var lastWriteResult = "none"

    init {
        require(queueCapacity > 0)
        worker =
            Thread(::runWorker, "car-mic-vr-writer").apply {
                isDaemon = true
                start()
            }
        watchdog =
            Thread(::runWatchdog, "car-mic-vr-watchdog").apply {
                isDaemon = true
                start()
            }
    }

    /** 收一段 PCM；只把凑满 1024B 的整帧入队，尾包留到下一段或结束时丢弃。 */
    fun offerPcm(pcm: ByteArray): Boolean {
        if (pcm.isEmpty() || pcm.size % 2 != 0) return false
        synchronized(lock) {
            if (!accepting || closed.get()) return false
            var offset = 0
            while (offset < pcm.size) {
                val copy = minOf(PCM_FRAME_BYTES - partialSize, pcm.size - offset)
                pcm.copyInto(partial, partialSize, offset, offset + copy)
                partialSize += copy
                offset += copy
                if (partialSize == PCM_FRAME_BYTES) {
                    val frame = partial.copyOf()
                    partialSize = 0
                    enqueueLocked(Item.Data(generation, frame, nowMs()))
                }
            }
            return true
        }
    }

    private fun enqueueLocked(item: Item) {
        if (queue.size >= queueCapacity) {
            queue.removeFirst()
            droppedQueue++
        }
        queue.addLast(item)
        lock.notifyAll()
    }

    /** 正常结束：丢弃未写成整帧的尾包，排空已入队整帧，可选写一次 0x58009；等待写线程收尾。 */
    fun finish(sendDone: Boolean = false): String {
        synchronized(lock) {
            if (accepting) {
                accepting = false
                if (partialSize > 0) droppedOnFinish++
                partialSize = 0
                if (sendDone && !doneSent) {
                    doneSent = true
                    queue.addLast(Item.Done(generation))
                }
                finishing = true
                lock.notifyAll()
            }
        }
        finished.await(writeTimeoutMs * (queueCapacity + 1L) + 200L, TimeUnit.MILLISECONDS)
        close()
        return statsSummary()
    }

    /** 异常/撤销停止：直接丢弃待写数据并停止线程，不写结束帧。 */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            accepting = false
            queue.clear()
            partialSize = 0
            generation++
            finishing = true
            lock.notifyAll()
        }
        worker?.interrupt()
    }

    fun awaitStopped(timeoutMs: Long): Boolean = finished.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun isWorkerAlive(): Boolean = workerAlive.get()

    fun sentFrames(): Int = synchronized(lock) { framesWritten }

    fun hasFailed(): Boolean = failure != null

    fun statsSummary(): String =
        synchronized(lock) {
            "frames=$framesWritten bytes=$bytesWritten droppedQueue=$droppedQueue droppedStale=$droppedStale " +
                "droppedOnFinish=$droppedOnFinish maxQueueMs=$maxQueueMs tail=$tailResult done=$doneWritten " +
                "failures=$writeFailures lastWriteMs=$lastWriteMs lastWriteResult=$lastWriteResult"
        }

    private fun runWorker() {
        try {
            while (true) {
                val picked =
                    synchronized(lock) {
                        while (queue.isEmpty() && !closed.get() && !finishing) lock.wait(50)
                        if (closed.get()) return
                        if (queue.isEmpty()) {
                            finishing = true
                            return
                        }
                        Pair(queue.removeFirst(), generation)
                    }
                val item = picked.first
                val generationNow = picked.second
                if (item is Item.Done) {
                    if (item.generation != generationNow || !isValid()) {
                        synchronized(lock) { tailResult = "invalid" }
                        continue
                    }
                    val ok = writeFrame(CarLifeProtocol.VR_AUDIO_DONE, ByteArray(0), generationNow)
                    synchronized(lock) {
                        tailResult = if (ok) "written" else failure ?: "failed"
                        doneWritten = ok
                    }
                    continue
                }
                val data = item as Item.Data
                if (data.generation != generationNow || !isValid()) {
                    synchronized(lock) { droppedStale++ }
                    continue
                }
                val age = nowMs() - data.enqueuedAtMs
                if (age > staleMs) {
                    synchronized(lock) { droppedStale++ }
                    continue
                }
                if (age > maxQueueMs) maxQueueMs = age
                writeFrame(CarLifeProtocol.VR_AUDIO_MIC_DATA, data.pcm, generationNow)
            }
        } catch (_: InterruptedException) {
        } finally {
            workerAlive.set(false)
            finished.countDown()
        }
    }

    private fun writeFrame(
        kind: Int,
        pcm: ByteArray,
        expectedGeneration: Long,
    ): Boolean {
        if (!isValid()) return false
        val started = nowMs()
        writingSinceMs = started
        try {
            val body = if (pcm.isEmpty()) ByteArray(0) else encrypt(pcm)
            val wire = CarLifeProtocol.encodeVideo(kind, nowMs().toInt(), body)
            val stillValid =
                synchronized(lock) {
                    !closed.get() && generation == expectedGeneration && isValid()
                }
            if (!stillValid) {
                writingSinceMs = -1L
                synchronized(lock) {
                    lastWriteResult = if (closed.get() || generation != expectedGeneration) "cancelled" else "invalid"
                }
                return false
            }
            output.write(wire)
            output.flush()
            writingSinceMs = -1L
            // flush 已成功的帧按实记账，即使退出信号恰好也在此时到达。
            synchronized(lock) {
                if (kind == CarLifeProtocol.VR_AUDIO_MIC_DATA) {
                    framesWritten++
                    bytesWritten += pcm.size
                }
                if (!closed.get() && generation == expectedGeneration) {
                    lastWriteMs = (nowMs() - started).coerceAtLeast(0L)
                    lastWriteResult = "ok"
                }
            }
            runCatching { onSent(kind) }
            return true
        } catch (error: Exception) {
            writingSinceMs = -1L
            val reason = "write-${error.javaClass.simpleName}"
            synchronized(lock) {
                if (!closed.get()) {
                    lastWriteMs = (nowMs() - started).coerceAtLeast(0L)
                    lastWriteResult = reason
                }
            }
            if (!closed.get()) fail(reason, timeout = false)
            return false
        }
    }

    private fun runWatchdog() {
        while (workerAlive.get() && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            val since = writingSinceMs
            if (since >= 0 && nowMs() - since >= writeTimeoutMs) {
                synchronized(lock) {
                    lastWriteMs = (nowMs() - since).coerceAtLeast(0L)
                    lastWriteResult = "timeout"
                }
                fail("write-timeout", timeout = true)
                return
            }
        }
    }

    private fun fail(
        reason: String,
        timeout: Boolean,
    ) {
        if (failure == null) failure = reason
        closed.set(true)
        synchronized(lock) {
            writeFailures++
            accepting = false
            queue.clear()
            partialSize = 0
            generation++
            finishing = true
            lock.notifyAll()
        }
        worker?.interrupt()
        if (failureNotified.compareAndSet(false, true)) {
            if (timeout) onWriteTimeout(reason) else onWriteFailed(reason)
        }
    }

    companion object {
        const val PCM_FRAME_BYTES = 1024
        const val QUEUE_CAPACITY = 6
        const val STALE_MS = 200L
        const val WRITE_TIMEOUT_MS = 500L
        private const val WATCHDOG_INTERVAL_MS = 50L
    }
}
