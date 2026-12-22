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
    enum class Trigger { AUTO, MANUAL, LIGHT }

    class Request(
        val trigger: Trigger,
        val queuedAt: Long,
        val previousLoss: BtAclTracker.Observation? = null,
    )

    private val selection = TargetDevicePrefs.selectionRevision
    private var observed: Long? = null
    private var dialPaused = false
    private var automaticUsed = false
    private var queued: Request? = null
    private var running = false
    private var disconnectedAt: Long? = null
    private var quietUntil = 0L
    private var beforeRecovery: BtAclTracker.Observation? = null
    private var aclTrigger: Trigger? = null

    @Synchronized
    fun stalled(
        revision: Long,
        allowAutomatic: Boolean,
        pauseDial: Boolean = false,
    ): Boolean {
        if (selection != TargetDevicePrefs.selectionRevision || revision != incoming() || running || queued != null) return false
        observed = revision
        if (pauseDial) {
            dialPaused = true
            // 即使后来获得热点证据或用户只要求探测，也不能补做自动断媒体。
            automaticUsed = true
        }
        if (automaticUsed || !allowAutomatic) return false
        queued = Request(Trigger.AUTO, now())
        return true
    }

    @Synchronized
    fun clearStall() {
        observed = null
        dialPaused = false
        queued = null
        aclTrigger = null
    }

    @Synchronized
    fun queuedRequest() = queued

    /** 只丢弃筛选候选前已排队的请求，避免旧离线快照取消刚上线时用户投递的新请求。 */
    @Synchronized
    fun pauseProbes(beforeProbe: Request?) {
        if (queued === beforeProbe || BtAclTracker.observe(address)?.connected == false) queued = null
    }

    private fun sameAttempt() = selection == TargetDevicePrefs.selectionRevision && observed == incoming()

    @Synchronized
    fun awaitingActivation() = dialPaused && sameAttempt()

    @Synchronized
    fun available() =
        sameAttempt() && !running && queued == null && now() >= quietUntil && BtAclTracker.observe(address)?.connected != false

    /** 和 UI 投递互斥。已经接下的请求优先于拨号，进入拨号后只由下次快断重新开放。 */
    @Synchronized
    fun beginDial(): Boolean {
        if (running || queued != null || remainingMs() > 0 || awaitingActivation()) return false
        observed = null
        dialPaused = false
        aclTrigger = null
        return true
    }

    @Synchronized
    fun request(): Boolean {
        if (!available()) return false
        queued = Request(Trigger.MANUAL, now())
        return true
    }

    /** 显式重新启动允许覆盖已有的离线记录。与强制恢复共用队列，只能领取一次。 */
    @Synchronized
    fun requestLight(restart: Boolean = false): Boolean {
        if (!awaitingActivation() || running || queued != null || now() < quietUntil) return false
        val loss = BtAclTracker.observe(address)?.takeUnless { it.connected }
        if (!restart && loss != null) return false
        queued = Request(Trigger.LIGHT, now(), loss)
        return true
    }

    @Synchronized
    fun begin(): Trigger? {
        val request = queued ?: return null
        queued = null
        if (!sameAttempt() || now() - request.queuedAt >= QUEUE_TIMEOUT_MS) return null
        val acl = BtAclTracker.observe(address)
        if (request.trigger == Trigger.LIGHT && acl?.connected == false && acl !== request.previousLoss) return null
        automaticUsed = true
        running = true
        disconnectedAt = null
        beforeRecovery = acl
        aclTrigger = request.trigger.takeUnless { it == Trigger.LIGHT }
        return request.trigger
    }

    @Synchronized
    fun isCurrent() = running && sameAttempt()

    /** 重新点连接可以越过点击之前的离线快照，不能越过之后出现的新下车事件。 */
    @Synchronized
    fun canProbeOnce(): Boolean {
        val acl = BtAclTracker.observe(address)
        return isCurrent() && awaitingActivation() && aclTrigger == null && (acl?.connected != false || acl === beforeRecovery)
    }

    /** 热点证据只授权断开。车机在断开后撤热点时，同一轮仍应尝试恢复原先在线的媒体。 */
    @Synchronized
    fun needsBinding(trigger: Trigger) = trigger == Trigger.AUTO && disconnectedAt == null

    @Synchronized
    fun disconnectAccepted(commandAt: Long) {
        if (running && aclTrigger != null) disconnectedAt = commandAt
    }

    @Synchronized
    fun complete() {
        running = false
        quietUntil = if (disconnectedAt == null) 0L else now() + RETURN_MS
        if (disconnectedAt == null) aclTrigger = null
    }

    /** 只在本轮既有静默窗内观察，既不等待广播也不把 A2DP 请求受理当成 ACL 重建。 */
    @Synchronized
    fun takeAclReport(): String? {
        val trigger = aclTrigger ?: return null
        val start = disconnectedAt ?: return null
        if (running) return null
        val expired = now() >= quietUntil
        val cycle = BtAclTracker.observe(address)?.lastRebuild
        // 入站先于轮询时，只承认入站前已经完成的重建。同毫秒的旧广播也不能跨操作复用。
        val rebuilt =
            cycle != null &&
                cycle !== beforeRecovery?.lastRebuild &&
                cycle.lostAt != beforeRecovery?.downSince &&
                cycle.lostAt >= start &&
                cycle.restoredAt < quietUntil &&
                cycle.inboundRevision == observed
        val superseded = observed != incoming()
        if (!rebuilt && !expired && !superseded) return null
        aclTrigger = null
        if (!rebuilt && superseded) return null
        val status =
            when {
                rebuilt -> "REBUILT"
                // 只保留最近一次断连。窗外的新记录可能已覆盖窗内的重建，不能断言未观察到。
                cycle != null && cycle.restoredAt >= quietUntil -> "UNKNOWN"
                else -> "NO_REBUILD_OBSERVED"
            }
        return "BT-RECOVERY trigger=$trigger acl=$status"
    }

    /** 不受普通探测的 ACL 唤醒影响；回连线程始终可以接管。 */
    @Synchronized
    fun remainingMs(): Long = (quietUntil - now()).coerceAtLeast(0)

    /** 筛选设备期间静默窗可能刚好到期。下一次拨号或恢复覆盖本轮状态前，先取走诊断。 */
    fun quietBeforeDial(publish: (String) -> Unit): Long {
        val quiet = remainingMs()
        if (quiet == 0L) takeAclReport()?.let(publish)
        return quiet
    }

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
