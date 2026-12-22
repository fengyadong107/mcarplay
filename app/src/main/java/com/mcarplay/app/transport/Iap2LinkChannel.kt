package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 链路通道：一个读线程 + 一个节奏线程驱动 [Iap2LinkEngine]，向会话层暴露
 * 阻塞式的 sendControl/recvControl 与 awaitReady。
 */
class Iap2LinkChannel(
    private val stream: DuplexStream,
    name: String = "iap2-link",
    private val bluetoothResponder: Boolean = false,
    private val log: (String) -> Unit = {},
) : Closeable {
    private val engine = Iap2LinkEngine()
    private val lock = Object()

    /** 只护 socket 写：写不能持 [lock]（见 drainOutput 注释）。锁序固定 writeLock → lock。 */
    private val writeLock = Object()
    private val controls = LinkedBlockingQueue<InboundControl>()
    private val readyLatch = CountDownLatch(1)
    private val terminatedLatch = CountDownLatch(1)

    @Volatile
    private var terminated = false
    private var readySignalled = false
    private val startedAt = nowMillis()

    private class InboundControl(
        val bytes: ByteArray,
        val readAtMs: Long,
    )

    private var currentReadAtMs = -1L

    @Volatile
    private var deliveredReadAtMs = -1L

    /** 最近一次 recvControl 返回非空载荷的 read 时刻，距链路创建的毫秒数。 */
    internal val lastControlReadAtMs: Long get() = deliveredReadAtMs

    /** 与整批入队共用锁，避免首帧出队时漏掉同一次 read 的后续帧。 */
    internal val hasQueuedControl: Boolean
        get() = synchronized(lock) { controls.peek()?.let { it !== POISON } == true }

    /** 只跟踪 0x4300 末片，独立于引擎的重传与发送窗口。 */
    private class Availability {
        var ordinal: Long? = null
        var written = false
        var ackLog: String? = null
    }

    private val availability = ArrayList<Availability>()

    @Volatile
    private var writingThrough = 0L

    /** 仅在就绪前读到 EOF 或读取失败时记录。使用通道时间，排除建会话前查本机身份及关闭流的耗时。 */
    @Volatile
    internal var readClosedBeforeReadyMs: Long? = null
        private set

    /** 仅供出站限拨。写端 EPIPE 不能作对端 EOF 或读端关闭的证据。 */
    @Volatile
    internal var brokenPipeBeforeReadyMs: Long? = null
        private set

    /** 读端收到对端 EOF（read 返回 -1 或 Android RFCOMM EOF 异常）时置位；本机取消、普通读异常、写失败、引擎判死不算。 */
    @Volatile
    internal var closedByPeer: Boolean = false
        private set

    /** 对端最后一帧（含纯 ACK）的单调时钟毫秒；从未收到为 -1。 */
    @Volatile
    private var lastPeerFrameAtMillis = -1L

    /** 原始字节转储预算（每方向每连接），真车字节级对照用。 */
    private var rxDumpBudget = RAW_DUMP_LIMIT
    private var txDumpBudget = RAW_DUMP_LIMIT_TX

    /** 逐帧摘要日志预算（每方向每连接）。 */
    private var rxFrameLogs = 0
    private var txFrameLogs = 0

    val isAlive: Boolean get() = !terminated

    init {
        log("LINK handshake role=${if (bluetoothResponder) "responder" else "initiator"}")
        engine.onPeerAck = ::observeAvailabilityAck
        engine.onPeerSynchronizationAdopted = { sync ->
            log(
                "LINK: 采纳对端会话表 maxOutgoing=${sync.maxOutgoing} maxLen=${sync.maxLength} " +
                    "sessions=" + sync.sessions.joinToString { "${it.id}/k${it.kind}/v${it.version}" },
            )
        }
        engine.onUnknownSessionData = { sessionId, size ->
            log("LINK: 丢弃未知会话 $sessionId 的数据帧（$size 字节）")
        }
        engine.onFrameReceived = { control, sequence, ack, sessionId, size ->
            lastPeerFrameAtMillis = nowMillis()
            // 真车调试关键观测：车机在识别阶段是否回帧、回什么（静默分歧全靠它定位）
            if (rxFrameLogs < FRAME_LOG_LIMIT) {
                rxFrameLogs++
                log(
                    "LINK rx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack " +
                        "session=$sessionId len=$size",
                )
            }
        }
        engine.onFrameSent = { control, sequence, ack, sessionId, size ->
            if (txFrameLogs < FRAME_LOG_LIMIT) {
                txFrameLogs++
                log(
                    "LINK tx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack " +
                        "session=$sessionId len=$size",
                )
            }
        }
        Thread({ runReader() }, "$name-reader").apply {
            isDaemon = true
            start()
        }
        Thread({ runPacer() }, "$name-pacer").apply {
            isDaemon = true
            start()
        }
    }

    /** 等待链路协商完成（会话 10 可写）。 */
    fun awaitReady(timeoutMillis: Long): Boolean {
        if (!readyLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        return !terminated
    }

    /** 对端最后一帧距今的毫秒数；从未收到过对端帧返回 null。只用于诊断日志。 */
    fun millisSinceLastPeerFrame(): Long? = lastPeerFrameAtMillis.takeIf { it >= 0 }?.let { nowMillis() - it }

    /**
     * 等待链路终结（[close] 或读写失败），最多 [timeoutMillis]；返回是否已终结。
     * 可被中断：调用方若需要在已中断状态下等待，先清除中断标志、等完再恢复。
     */
    fun awaitTerminated(timeoutMillis: Long): Boolean = terminatedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS) || terminated

    /** 对端协商的最大控制载荷（已扣除帧头与校验和），协商前为 null。 */
    fun peerMaxControlPayload(): Int? = synchronized(lock) { engine.peerSynchronization?.maxLength?.minus(Iap2LinkEngine.HEADER_BYTES + 1) }

    /** 窗口满时内部积压，由 ACK 驱动发出。[trackAvailability] 只用于 0x4300 末片诊断。 */
    fun sendControl(
        bytes: ByteArray,
        awaitAck: Boolean = true,
        trackAvailability: Boolean = false,
    ): Boolean {
        val accepted =
            synchronized(lock) {
                if (terminated) return false
                if (!trackAvailability) return@synchronized engine.sendControl(bytes, nowMillis(), awaitAck)
                val request = Availability()
                val queued = engine.sendControl(bytes, nowMillis(), awaitAck) { request.ordinal = it }
                if (queued) availability += request
                queued
            }
        drainOutput()
        return accepted
    }

    /**
     * 排入控制载荷并确认它实际写到底层流。窗口满/链路先断/写失败都返回 false；
     * 用于「对端断链」这类强证据前确认挑战确实发出。
     */
    internal fun sendControlWritten(
        bytes: ByteArray,
        awaitAck: Boolean = true,
    ): Boolean {
        synchronized(writeLock) {
            val ready =
                synchronized(lock) {
                    if (terminated) return false
                    if (!engine.sendControl(bytes, nowMillis(), awaitAck)) return false
                    !engine.hasPendingControlSends()
                }
            return ready && drainOutputLocked()
        }
    }

    /** 取下一个控制载荷；超时或链路结束返回 null。 */
    fun recvControl(timeoutMillis: Long): ByteArray? {
        if (timeoutMillis == 0L && terminated && controls.isEmpty()) return null
        val polled =
            try {
                controls.poll(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        if (polled == null || polled === POISON) return null
        deliveredReadAtMs = polled.readAtMs
        return polled.bytes
    }

    override fun close() {
        finish(null)
    }

    // ---- 内部 ----

    private fun runReader() {
        try {
            synchronized(lock) {
                if (bluetoothResponder) engine.startBluetoothResponder() else engine.start(nowMillis())
            }
            drainOutput()
            val buffer = ByteArray(4096)
            while (true) {
                val count =
                    try {
                        stream.read(buffer)
                    } catch (error: IOException) {
                        synchronized(lock) {
                            finishLocked(error, readEnded = true, byPeer = isPeerReadEnd(error))
                        }
                        return
                    }
                if (count < 0) {
                    synchronized(lock) { finishLocked(null, readEnded = true, byPeer = true) }
                    return
                }
                if (count == 0) continue
                val sentAtArrival = writingThrough
                val readAtMs = nowMillis() - startedAt
                synchronized(lock) {
                    if (terminated) return
                    currentReadAtMs = readAtMs
                    val bytes = buffer.copyOf(count)
                    dumpInbound(bytes)
                    engine.feed(bytes, nowMillis(), sentAtArrival)
                    processEventsLocked()
                    signalReadyLocked()
                }
                drainOutput()
            }
        } catch (error: Throwable) {
            finish(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * 原始字节抓包（真车字节级对照的唯一手段）：每方向仅转储前
     * [RAW_DUMP_LIMIT] 字节，防止长期会话日志爆炸。
     */
    private fun isPeerReadEnd(error: IOException): Boolean {
        if (error is EOFException) return true
        val message = error.message ?: return false
        return Regex("(?i)bt socket closed,\\s*read return:\\s*-\\d+").containsMatchIn(message) ||
            message.contains("connection reset", ignoreCase = true)
    }

    private fun dumpInbound(bytes: ByteArray) {
        if (bytes.isEmpty() || rxDumpBudget <= 0) return
        val shown = minOf(bytes.size, rxDumpBudget)
        log("RAW rx: " + bytes.copyOf(shown).joinToString(" ") { "%02x".format(it) })
        rxDumpBudget -= shown
    }

    private fun runPacer() {
        while (!terminated) {
            val deadline =
                synchronized(lock) {
                    if (terminated) return
                    engine.advanceTime(nowMillis())
                    processEventsLocked()
                    signalReadyLocked()
                    engine.nextDeadlineMillis()
                }
            drainOutput()
            if (deadline == null) {
                synchronized(lock) {
                    try {
                        lock.wait(PACER_POLL_MILLIS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            } else {
                val sleep = (deadline - nowMillis()).coerceIn(1, PACER_POLL_MILLIS)
                try {
                    Thread.sleep(sleep)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** 持锁调用：抽取引擎事件并搬运输出。 */
    private fun processEventsLocked() {
        while (true) {
            when (val event = engine.pollEvent() ?: return) {
                is Iap2LinkEngine.Event.Control -> {
                    if (!controls.offer(InboundControl(event.bytes, currentReadAtMs))) {
                        engine.feedEof()
                        return
                    }
                }

                is Iap2LinkEngine.Event.Dead -> {
                    finishLocked(event.reason?.let { IOException(it) })
                    signalReadyLocked()
                    return
                }
            }
        }
    }

    /**
     * 把引擎积压的输出写出去。**写 socket 不持通道锁**。
     *
     * RFCOMM / 事件通道的写没有超时，对端不读、L2CAP 窗口耗尽时 `write` 会一直阻塞。
     * 若持 [lock] 阻塞，读线程（入站 ACK 处理与 EOF 收尾）、节拍线程（重传/协商定时器）
     * 和 `close()` 会被一起冻住，连对端断开都检测不到（`DuplexStream.kt` 记录过读方向
     * 的同类踩坑）。写序由 [writeLock] 保证：取缓冲与写 socket 都在它里面，两个线程
     * 不会交叉写，也不会乱序；锁序固定 writeLock → lock，反向不存在。
     */
    private fun drainOutput() {
        synchronized(writeLock) { drainOutputLocked() }
    }

    /** 持 [writeLock] 调用：把引擎积压输出写出；返回是否实际写出至少一帧。 */
    private fun drainOutputLocked(): Boolean {
        val bytes =
            synchronized(lock) {
                if (terminated) return false
                engine.takeOutput()
            }
        if (bytes.isEmpty()) return false
        dumpOutbound(bytes)
        try {
            // 读线程可能在 write 返回前收到 ACK；先记录边界，成功返回后才报告写出与 ACK。
            writingThrough = engine.takenThrough
            stream.write(bytes)
        } catch (error: IOException) {
            synchronized(lock) {
                if (!terminated &&
                    !readySignalled &&
                    generateSequence<Throwable>(error) { it.cause }.take(4).any { BROKEN_PIPE.containsMatchIn(it.message.orEmpty()) }
                ) {
                    brokenPipeBeforeReadyMs = nowMillis() - startedAt
                }
                finishLocked(error)
            }
            return false
        }
        val writtenAt = nowMillis() - startedAt
        synchronized(lock) {
            reportAvailability(writingThrough, writtenAt)
            signalReadyLocked()
        }
        return true
    }

    private fun observeAvailabilityAck(
        ack: Int,
        sentAtArrival: Long,
    ) {
        for (request in availability) {
            val ordinal = request.ordinal ?: continue
            // 累计 ACK 必须落在末片到本次 read 时已交给 write 的区间内。超过半圈不再归因。
            val span = sentAtArrival - ordinal
            if (span !in 0L..127L || ((ack - ordinal.toInt()) and 0xFF) > span || request.ackLog != null) continue
            request.ackLog = "LINK 0x4300 ACK seq=${ordinal and 0xFF} ack=$ack atMs=$currentReadAtMs"
        }
        reportAvailability()
    }

    /** 持 lock。写失败或关闭时，不能把已分配序号、未完成写入的请求算成写出。 */
    private fun reportAvailability(
        writtenThrough: Long = 0,
        writtenAt: Long = 0,
    ) {
        availability.removeAll { request ->
            val ordinal = request.ordinal
            if (ordinal != null && ordinal <= writtenThrough && !request.written) {
                request.written = true
                log("LINK 0x4300 written seq=${ordinal and 0xFF} atMs=$writtenAt")
            }
            val ackLog = request.ackLog
            when {
                request.written && ackLog != null -> log(ackLog)
                terminated && !request.written -> log("LINK 0x4300 write=unconfirmed ACK=unconfirmed")
                terminated || (ordinal != null && writtenThrough - ordinal >= 128) ->
                    log("LINK 0x4300 ACK=unconfirmed seq=${ordinal?.and(0xFF)}")
                else -> return@removeAll false
            }
            true
        }
    }

    private fun dumpOutbound(bytes: ByteArray) {
        if (txDumpBudget <= 0) return
        val shown = minOf(bytes.size, txDumpBudget)
        log("RAW tx: " + bytes.copyOf(shown).joinToString(" ") { "%02x".format(it) })
        txDumpBudget -= shown
    }

    private fun signalReadyLocked() {
        if (!readySignalled && engine.state == Iap2LinkEngine.State.NORMAL) {
            readySignalled = true
            readyLatch.countDown()
        }
    }

    private fun finish(reason: String?) {
        synchronized(lock) { finishLocked(reason?.let { IOException(it) }) }
    }

    private fun finishLocked(
        failure: IOException?,
        readEnded: Boolean = false,
        byPeer: Boolean = false,
    ) {
        if (terminated) return
        if (byPeer) closedByPeer = true
        if (readEnded && !readySignalled) readClosedBeforeReadyMs = nowMillis() - startedAt
        terminated = true
        reportAvailability()
        controls.offer(POISON) // 哨兵：唤醒阻塞的接收方（LBQ 不接受 null）
        readyLatch.countDown()
        lock.notifyAll()
        runCatching { stream.close() }
        terminatedLatch.countDown()
        if (failure != null) {
            log("LINK closed: ${failure.message}")
        } else {
            log("LINK closed")
        }
    }

    private fun nowMillis(): Long = System.nanoTime() / 1_000_000L

    private companion object {
        const val PACER_POLL_MILLIS = 20L
        val BROKEN_PIPE = Regex("(?i)\\b(?:EPIPE|broken pipe)\\b")

        /** 原始字节转储预算：rx 需覆盖车机全部协商帧（Audi 实测约 140B），给 512B 余量。 */
        // 预算按字节计。曾为 512/256：一次完整 bring-up 都盖不住（0x1D01 单帧即 565B），
        // 提取重放 fixture（tools/extract_car_fixtures.py）会缺尾部——提到 4096 覆盖
        // 整个识别/MFi/凭据交换，长会话靠预算封顶防日志爆炸
        const val RAW_DUMP_LIMIT = 4096
        const val RAW_DUMP_LIMIT_TX = 4096

        /** 逐帧摘要日志上限（每方向每连接）。 */
        const val FRAME_LOG_LIMIT = 40

        /** 链路终结哨兵，按对象身份区分。 */
        val POISON = InboundControl(ByteArray(0), -1L)
    }
}
