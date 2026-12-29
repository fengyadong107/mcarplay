package com.mcarplay.app.carlife

import com.mcarplay.app.diagnostics.DiagnosticExportPolicy
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects mcarplay as the CarLife HU to CarWith's seven loopback listeners.
 *
 * A fresh set of sockets is used for every attempt. Partial connections are
 * closed before the next attempt, so CarWith never sees a half-formed session.
 */
class CarLifeChannelConnector(
    private val connect: (Int) -> Socket,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val log: (String) -> Unit = {},
) : Closeable {
    enum class Failure { NONE, REFUSED, TIMEOUT, PERMISSION, IO, OTHER, CANCELLED }

    data class Progress(
        val attempts: Int = 0,
        val openedThisAttempt: List<Int> = emptyList(),
        val pendingPort: Int? = null,
        val lastFailedPort: Int? = null,
        val lastFailure: Failure = Failure.NONE,
        val allConnectedOnce: Boolean = false,
        val timedOut: Boolean = false,
        val commandRefusals: Int = 0,
    ) {
        // 最后一次 7240 拒绝不足以证明此前从未接通过。冷启动和部分接通要分开。
        val refusedCommandOnly: Boolean
            get() = timedOut && !allConnectedOnce && attempts >= 2 && commandRefusals == attempts
    }

    private val closed = AtomicBoolean(false)
    private val sockets = EnumMap<CarLifeChannel, Socket>(CarLifeChannel::class.java)

    @Volatile
    private var progress = Progress()

    @Volatile
    private var startedAtMs: Long? = null

    @Volatile
    private var finishedAtMs: Long? = null

    /** 在所有端口就绪前触发，供调用方只在确有必要时请求 CarWith 入口。 */
    @Volatile
    var onAttemptFailed: ((attempt: Int, error: Exception) -> Unit)? = null

    /** 当前连接的只读进度；用于把超时归因到入口阶段，不额外探测端口。 */
    fun progressSnapshot(): Progress = progress

    /** 观察现有连接尝试；不额外探测端口，避免第二条连接重置 CarLife 会话。 */
    fun diagnosticSummary(): String {
        val current = progress
        val elapsed = startedAtMs?.let { ((finishedAtMs ?: nowMs()) - it).coerceAtLeast(0) } ?: 0
        return "attempts=${current.attempts} waitMs=$elapsed pendingPort=${current.pendingPort?.takeUnless { closed.get() } ?: 0} " +
            "lastFailedPort=${current.lastFailedPort ?: 0} lastFailure=${current.lastFailure} " +
            "openedThisAttempt=${current.openedThisAttempt.joinToString(",").ifEmpty { "none" }} " +
            "allConnectedOnce=${current.allConnectedOnce} timedOut=${current.timedOut} stopped=${closed.get()} " +
            "commandRefusals=${current.commandRefusals}"
    }

    fun connectAll(
        timeoutMs: Long,
        retryDelayMs: Long? = null,
        onCommandConnected: (() -> Unit)? = null,
        onDeadline: (() -> Long)? = null,
    ): Map<CarLifeChannel, Socket> {
        val startedAt = nowMs()
        startedAtMs = startedAt
        var deadline = startedAt + timeoutMs
        var extension = onDeadline
        var attempt = 0
        var startup = retryDelayMs == null
        var lastError = "listeners not ready"
        while (!closed.get()) {
            if (nowMs() >= deadline) {
                val extra = extension?.invoke() ?: break
                extension = null
                if (extra <= 0 || closed.get() || Thread.currentThread().isInterrupted) break
                deadline = nowMs() + extra
            }
            attempt++
            progress = progress.copy(attempts = attempt, openedThisAttempt = emptyList(), pendingPort = null)
            val candidate = EnumMap<CarLifeChannel, Socket>(CarLifeChannel::class.java)
            var connecting: CarLifeChannel? = null
            try {
                CarLifeChannel.entries.forEach { channel ->
                    if (closed.get()) throw IOException("cancelled")
                    connecting = channel
                    progress = progress.copy(pendingPort = channel.port)
                    candidate[channel] = connect(channel.port)
                    // 8240 仍可能阻塞，此时 7240 已接通，不能再按入口被拦截处理。
                    if (channel == CarLifeChannel.COMMAND) onCommandConnected?.invoke()
                    progress = progress.copy(openedThisAttempt = candidate.keys.map { it.port }, pendingPort = null)
                    connecting = null
                }
                synchronized(sockets) {
                    if (closed.get()) throw IOException("cancelled")
                    sockets.putAll(candidate)
                }
                finishedAtMs = nowMs()
                progress = progress.copy(allConnectedOnce = true)
                return candidate
            } catch (error: Exception) {
                lastError = error.message ?: error.javaClass.simpleName
                val failure =
                    when {
                        closed.get() || error is InterruptedException -> Failure.CANCELLED
                        error is SecurityException -> Failure.PERMISSION
                        error is SocketTimeoutException -> Failure.TIMEOUT
                        error is IOException && error.message.orEmpty().contains("refused", ignoreCase = true) -> Failure.REFUSED
                        error is IOException -> Failure.IO
                        else -> Failure.OTHER
                    }
                val changed = progress.lastFailedPort != connecting?.port || progress.lastFailure != failure
                if (failure != Failure.CANCELLED && (attempt == 1 || changed || attempt % 25 == 0)) {
                    DiagnosticExportPolicy.exception("CARLIFE_CONNECT_PORT_${connecting?.port ?: 0}", error)
                }
                val refused = failure == Failure.REFUSED && connecting == CarLifeChannel.COMMAND && candidate.isEmpty()
                progress =
                    progress.copy(
                        pendingPort = null,
                        lastFailedPort = connecting?.port,
                        lastFailure = failure,
                        commandRefusals = progress.commandRefusals + if (refused) 1 else 0,
                    )
                candidate.values.forEach { runCatching { it.close() } }
                if (failure != Failure.CANCELLED) {
                    runCatching { onAttemptFailed?.invoke(attempt, error) }
                }
                log("CARLIFE: 连接尝试 $attempt 未完成 port=${connecting?.port ?: 0} opened=${candidate.size} reason=$failure")
                val remaining = deadline - nowMs()
                if (!closed.get() && remaining > 0) {
                    // 只在启动时 7240 连续拒绝连接的短窗口加快重试。一旦连上过首口，不再加速重建七路。
                    if (!refused) startup = false
                    val delay = if (startup) STARTUP_RETRY_MS.getOrNull(attempt - 1) else retryDelayMs
                    sleep(minOf(delay ?: DEFAULT_RETRY_MS, remaining))
                }
            }
        }
        if (closed.get()) throw IOException("CarLife connection cancelled")
        finishedAtMs = nowMs()
        progress = progress.copy(timedOut = true)
        throw CarLifeListenerTimeoutException("CarLife listener wait deadline: $lastError")
    }

    fun socket(channel: CarLifeChannel): Socket? =
        synchronized(sockets) {
            sockets[channel]?.takeUnless { it.isClosed }
        }

    /** 只关闭仍属于本轮且仍是同一 socket 的单路，供麦克风写失败时隔离 VOICE。 */
    fun closeChannel(
        channel: CarLifeChannel,
        expected: Socket,
    ): Boolean {
        val target =
            synchronized(sockets) {
                if (closed.get() || sockets[channel] !== expected) return false
                sockets.remove(channel) ?: return false
            }
        runCatching { target.close() }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (finishedAtMs == null) finishedAtMs = nowMs()
        synchronized(sockets) {
            sockets.values.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }

    private companion object {
        const val DEFAULT_RETRY_MS = 400L
        val STARTUP_RETRY_MS = longArrayOf(100L, 200L, 200L)
    }
}

enum class CarLifeChannel(
    val port: Int,
) {
    COMMAND(7240),
    VIDEO(8240),
    MEDIA(9240),
    TTS(9241),
    VOICE(9242),
    TOUCH(9340),
    DATA(9440),
    ;

    companion object {
        fun fromPort(port: Int): CarLifeChannel? = entries.firstOrNull { it.port == port }
    }
}

/** CarWith 的七路监听在等待期内未全部就绪。 */
class CarLifeListenerTimeoutException(
    message: String,
) : IOException(message)
