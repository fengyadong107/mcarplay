package com.mcarplay.app.bt

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * 奇瑞的出站 RFCOMM 会连上，但 iAP2 协商约 500 ms 即结束。给已选车机留出反向连接的机会。
 * 每个客户端工作线程持有一份，服务可登记首轮退避内需等回连的 ACL 断开。不延长探测预算。
 */
internal class CheryReconnect(
    private val address: String,
    private var mode: Mode = Mode.CONFIRMED,
    manualStart: Boolean = false,
    private val now: () -> Long,
) {
    enum class Mode(
        val threshold: Int,
    ) {
        CONFIRMED(2),
        OBSERVE_ONLY(3),
    }

    /** ACL 上线可以唤醒暂停的探测及观察模式。已确认车机的快断退避只由用户主动打断。 */
    class Signals {
        private val manual = AtomicReference(CountDownLatch(1))
        private val probe = AtomicReference(CountDownLatch(1))

        fun paused() = probe.get()

        fun backoff(plan: CheryReconnect) = if (plan.mode == Mode.CONFIRMED) manual.get() else probe.get()

        fun wake(automatic: Boolean) {
            if (!automatic) manual.getAndSet(CountDownLatch(1)).countDown()
            probe.getAndSet(CountDownLatch(1)).countDown()
        }
    }

    private class ListenerWindow(
        val from: Long,
        val until: Long,
        val inbound: Long,
        val signal: CountDownLatch?,
    ) {
        @Volatile
        var guardedDownSince: Long? = null
    }

    private val selection = TargetDevicePrefs.selectionRevision
    private var listenerDeadline = if (manualStart) now() + OutboundProbePolicy.USER_WINDOW_MILLIS else 0L

    @Volatile
    private var listenerWindow: ListenerWindow? = null

    private var responderUsed = false
    private var attempted = false
    private var fastCloses = 0
    private var activationCloses = 0
    private var lastInbound = BtSessionGate.inboundRevision
    private var nextDialAt = 0L
    private var prompted = false
    private var lastAcl = BtAclTracker.observe(address)

    val confirmedStall: Boolean get() = mode == Mode.CONFIRMED && fastCloses >= mode.threshold

    /** 仅已学习的目标使用。试验车型仍走原退避；写端快断只累计到此处。 */
    val activationRequired: Boolean get() = activationCloses >= Mode.CONFIRMED.threshold

    /** 拨号时复核当前目标和车型，避免沿用旧绑定或观察期的结论。 */
    fun connectTimeoutMs(
        peer: String,
        stillConfirmed: () -> Boolean,
    ): Long? = if (mode == Mode.CONFIRMED && address.equals(peer, true) && stillConfirmed()) CONNECT_TIMEOUT_MS else null

    /** 仅在一次真实快断后的正常拨通时领取。重置连续计数、ACL 唤醒均不补发机会。 */
    fun claimResponder(
        peer: String,
        learnedAndBonded: () -> Boolean,
    ): Boolean {
        if (responderUsed || mode != Mode.CONFIRMED || fastCloses != 1 || !address.equals(peer, true)) return false
        if (selection != TargetDevicePrefs.selectionRevision || lastInbound != BtSessionGate.inboundRevision || !learnedAndBonded()) {
            return false
        }
        responderUsed = true
        return true
    }

    /** 只补足手动启动的首次退避。不重新打开出站探测，不因新的 ACL 广播或后续快断延期。 */
    fun listenerGraceMs(
        peer: String,
        lossMs: Long,
    ): Long {
        val window = listenerWindow ?: return 0
        if (!address.equals(peer, true) || lossMs !in window.from until window.until || window.signal?.count == 0L) return 0
        if (selection != TargetDevicePrefs.selectionRevision || window.inbound != BtSessionGate.inboundRevision) return 0
        return (window.until - now()).coerceAtLeast(0)
    }

    /** 服务决定延后下车判定时，只保留监听。即使这次掉线落在自发操作尾窗，也不能在到期时抢先重拨。 */
    fun guardAclLoss(lossMs: Long) {
        val loss = BtAclTracker.observe(address) ?: return
        if (loss.atMillis == lossMs && !loss.connected) listenerWindow?.guardedDownSince = loss.downSince
    }

    fun listenerOnly(
        peer: String,
        acl: BtAclTracker.Observation?,
    ): Boolean {
        val downSince = acl?.downSince ?: return false
        val window = listenerWindow ?: return false
        return address.equals(peer, true) &&
            selection == TargetDevicePrefs.selectionRevision &&
            window.signal?.count != 0L &&
            window.guardedDownSince == downSince
    }

    /** 退避休眠期间一条回连可能已完整地开始又结束，不能跨过它累计快断；已开始的退避照常等完。 */
    fun observeInbound(revision: Long) {
        if (revision != lastInbound) {
            fastCloses = 0
            activationCloses = 0
            // 观察模式的旧信号也会被 ACL 释放，回连后不能再用它缩短已开始的等待。
            if (mode == Mode.OBSERVE_ONLY) retrySignal = null
        }
        lastInbound = revision
    }

    /** 仅在快断退避时持有，不干扰初始回连窗口。 */
    var retrySignal: CountDownLatch? = null
        private set

    var firstProbe = true
        private set

    /** 普通蓝牙只在首轮有机会请求。回连结束、策略或配对数据就绪后仍可恢复本轮的快断观察。 */
    fun probe(
        peer: String?,
        eligible: Mode?,
        onFirstConfirmed: () -> Unit = {},
    ): CheryReconnect? {
        val initial = firstProbe
        firstProbe = false
        if (!address.equals(peer, true) || eligible == null) {
            reset()
            return null
        }
        if (mode != eligible) {
            reset()
            mode = eligible
        }
        if (initial && mode == Mode.CONFIRMED) onFirstConfirmed()
        return this
    }

    /** 同一目标的观察期内学到车型时切换模式，沿用 probe 的快断重置规则，不补做首轮蓝牙请求。 */
    fun confirmIfLearned(learned: Boolean?) {
        if (learned == true && mode == Mode.OBSERVE_ONLY) probe(address, Mode.CONFIRMED)
    }

    /** ACL 自动启动时链路已经建立，只等回连。普通蓝牙请求仅随用户点击发起一次。 */
    fun prepare(
        automatic: Boolean,
        isCurrent: () -> Boolean,
        request: () -> BtProfiles.ConnectResult,
        log: (String) -> Unit,
    ) {
        if (mode == Mode.OBSERVE_ONLY || attempted || !isCurrent()) return
        attempted = true
        val result = if (automatic) null else request()
        if (!isCurrent() || result == BtProfiles.ConnectResult.CANCELLED) return
        val wait =
            result == null ||
                result == BtProfiles.ConnectResult.REQUESTED ||
                result == BtProfiles.ConnectResult.ALREADY_ACTIVE
        if (wait) nextDialAt = now() + RETURN_WINDOW_MS
        val action = if (wait) "先等车机回连，最多 3 秒后尝试主动连接" else "继续原 iAP2 主动连接"
        log("BT-CHERY: 普通蓝牙=${result?.name ?: "ACL_AUTO"}，$action")
    }

    fun waiting(peer: String): Boolean = remainingMillis(peer) > 0

    fun remainingMillis(peer: String): Long {
        if (!address.equals(peer, true)) return 0
        val remaining = nextDialAt - now()
        val acl = BtAclTracker.observe(peer)
        if (remaining > 0 && retrySignal?.count != 0L) {
            // 暂停探测后的 ACL 上线也可能只是抖动。已确认车型始终等到原截止时间或手动唤醒。
            if (mode == Mode.CONFIRMED || fastCloses < mode.threshold || acl === lastAcl) return remaining
        }
        if (fastCloses >= mode.threshold) lastAcl = acl
        nextDialAt = 0
        retrySignal = null
        return 0
    }

    private fun backoff(
        delay: Long,
        signal: CountDownLatch?,
    ) {
        val start = now()
        nextDialAt = start + delay
        retrySignal = signal
        if (mode == Mode.CONFIRMED && start < listenerDeadline) {
            listenerWindow = ListenerWindow(start, minOf(nextDialAt, listenerDeadline), lastInbound, signal)
            listenerDeadline = 0L
        }
    }

    /** 对端没发起握手时仍让出 RFCOMM，但本机超时不能算第二次早断或触发普通蓝牙恢复。 */
    fun responderTimedOut(signal: CountDownLatch) {
        fastCloses = 0
        activationCloses = 0
        backoff(SLOW_RETRY_MS, signal)
    }

    /** 只统计本轮目标真正开始协商后的快速关链。拨通 RFCOMM 不能清空这个计数。 */
    fun finished(
        peer: String,
        readClosedBeforeReadyMs: Long?,
        signal: CountDownLatch? = null,
        log: (String) -> Unit = {},
        learned450: Boolean = false,
        brokenPipeBeforeReadyMs: Long? = null,
    ): Boolean {
        if (!address.equals(peer, true)) return false
        val learned = learned450 && mode == Mode.CONFIRMED
        val readClosed = readClosedBeforeReadyMs != null && readClosedBeforeReadyMs in 0 until FAST_CLOSE_MS
        val brokenPipe = learned && brokenPipeBeforeReadyMs != null && brokenPipeBeforeReadyMs in 0 until FAST_CLOSE_MS
        if ((!readClosed && !brokenPipe) ||
            selection != TargetDevicePrefs.selectionRevision ||
            lastInbound != BtSessionGate.inboundRevision
        ) {
            reset()
            return false
        }
        // 学习前的读失败不能跨过车型确认，EPIPE 也不能授权响应方试验或自动断媒体。
        if (learned != (activationCloses > 0)) fastCloses = 0
        fastCloses = if (readClosed) fastCloses + 1 else 0
        activationCloses = if (learned) activationCloses + 1 else 0
        if (activationRequired) {
            // 首次 30 秒只保护 ACL 掉线后的监听。到期不重新放行常规拨号。
            backoff(SLOW_RETRY_MS, signal)
            log("BT-CHERY: 连续两次出站 iAP2 就绪前在 1 秒内断开，暂停本轮主动拨号，等待车机启动 CarPlay")
            return true
        }
        if (fastCloses < mode.threshold) return false
        val retries = fastCloses - mode.threshold
        val shortRetries = if (mode == Mode.OBSERVE_ONLY) SHORT_RETRIES else 0
        val delay = if (retries < shortRetries) RETRY_MS else SLOW_RETRY_MS
        backoff(delay, signal)
        // 观察模式保留原 ACL 唤醒逻辑，拨号本身拉起的 ACL 不算新的唤醒事件。
        BtAclTracker.observe(peer)?.takeIf { it.connected }?.let { lastAcl = it }
        if (retries == 0 || retries == shortRetries) {
            log(
                "BT-C: mode=$mode 连续 $fastCloses 次 iAP2 就绪前读端在 1 秒内关闭，" +
                    "等待车机回连，允许探测时每 ${delay / 1_000} 秒重试",
            )
        }
        if (prompted) return false
        prompted = true
        return true
    }

    fun reset() {
        listenerWindow = null
        nextDialAt = 0
        fastCloses = 0
        activationCloses = 0
        retrySignal = null
        lastAcl = BtAclTracker.observe(address)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val RETURN_WINDOW_MS = 3_000L
        private const val FAST_CLOSE_MS = 1_000L
        private const val SHORT_RETRIES = 2
        private const val RETRY_MS = 6_000L
        private const val SLOW_RETRY_MS = 30_000L
    }
}
