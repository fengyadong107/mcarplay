package com.mcarplay.app.bt

/**
 * 每个出站 worker 一份。UI 只投递，先关闭握手失败的 RFCOMM，再由同一 worker 操作车机的普通蓝牙。
 * 回连只要登记过一次就作废旧请求，即使在下次轮询前已经再次断开。
 */
internal class CheryProfileRetry(
    val address: String,
    private val now: () -> Long,
    private val incoming: () -> Long,
) {
    enum class Trigger { AUTO, MANUAL }

    private var observed: Long? = null
    private var automaticUsed = false
    private var queued: Trigger? = null
    private var queuedAt = 0L
    private var running = false
    private var disconnectedAt: Long? = null
    private var quietUntil = 0L

    @Synchronized
    fun stalled(
        revision: Long,
        allowAutomatic: Boolean,
    ): Boolean {
        if (revision != incoming() || running || queued != null) return false
        observed = revision
        if (automaticUsed || !allowAutomatic) return false
        queuedAt = now()
        queued = Trigger.AUTO
        return true
    }

    @Synchronized
    fun clearStall() {
        observed = null
        queued = null
    }

    @Synchronized
    fun available() = observed == incoming() && !running && queued == null && now() >= quietUntil

    /** 和 UI 投递互斥。已经接下的请求优先于拨号，进入拨号后只由下次快断重新开放。 */
    @Synchronized
    fun beginDial(): Boolean {
        if (running || queued != null || remainingMs() > 0) return false
        observed = null
        return true
    }

    @Synchronized
    fun request(): Boolean {
        if (!available()) return false
        queuedAt = now()
        queued = Trigger.MANUAL
        return true
    }

    @Synchronized
    fun begin(): Trigger? {
        val trigger = queued ?: return null
        queued = null
        if (observed != incoming() || now() - queuedAt >= QUEUE_TIMEOUT_MS) return null
        automaticUsed = true
        running = true
        disconnectedAt = null
        return trigger
    }

    @Synchronized
    fun isCurrent() = running && observed == incoming()

    /** 热点证据只授权断开。车机在断开后撤热点时，同一轮仍应尝试恢复原先在线的媒体。 */
    @Synchronized
    fun needsBinding(trigger: Trigger) = trigger == Trigger.AUTO && disconnectedAt == null

    @Synchronized
    fun disconnectAccepted(commandAt: Long) {
        if (running) disconnectedAt = commandAt
    }

    @Synchronized
    fun complete() {
        running = false
        quietUntil = if (disconnectedAt == null) 0L else now() + RETURN_MS
    }

    /** 不受普通探测的 ACL 唤醒影响；回连线程始终可以接管。 */
    @Synchronized
    fun remainingMs(): Long = (quietUntil - now()).coerceAtLeast(0)

    /** 只为本次操作期间的目标 ACL 短断补足等待，不能反复延期或改变其它下车事件。 */
    @Synchronized
    fun graceMs(
        peer: String,
        lossMs: Long,
    ): Long {
        val start = disconnectedAt ?: return 0
        val end = if (running) start + RETURN_MS else quietUntil
        if (!address.equals(peer, true) || lossMs < start || lossMs >= end) return 0
        return (end - now()).coerceIn(0L, RETURN_MS)
    }

    private companion object {
        const val QUEUE_TIMEOUT_MS = 5_000L
        const val RETURN_MS = 8_000L
    }
}
