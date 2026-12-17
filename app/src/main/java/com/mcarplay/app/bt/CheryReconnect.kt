package com.mcarplay.app.bt

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * 奇瑞的出站 RFCOMM 会连上，但 iAP2 协商约 500 ms 即结束。给已选车机留出反向连接的机会。
 * 每个客户端工作线程持有一份，不延长 ACL 生命周期或探测预算，也不持有蓝牙资源。
 */
internal class CheryReconnect(
    private val address: String,
    private var mode: Mode = Mode.CONFIRMED,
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

    private var attempted = false
    private var fastCloses = 0
    private var resumedEarly = false
    private var lastInbound = BtSessionGate.inboundRevision
    private var nextDialAt = 0L
    private var prompted = false
    private var lastAcl = BtAclTracker.observe(address)

    val confirmedStall: Boolean get() = mode == Mode.CONFIRMED && fastCloses >= mode.threshold

    /** 退避休眠期间一条回连可能已完整地开始又结束，不能跨过它累计快断；已开始的退避照常等完。 */
    fun observeInbound(revision: Long) {
        if (revision != lastInbound) {
            fastCloses = 0
            resumedEarly = false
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

    fun remainingMillis(
        peer: String,
        probeResumed: Boolean = false,
    ): Long {
        if (!address.equals(peer, true)) return 0
        val remaining = nextDialAt - now()
        val acl = BtAclTracker.observe(peer)
        if (remaining > 0 && retrySignal?.count != 0L) {
            if (fastCloses < mode.threshold) return remaining
            if (mode == Mode.CONFIRMED) {
                // 出站后常伴随 ACL 断开又上线。只有实际暂停过探测再恢复在线才允许提前拨一次，
                // 连续快断期间后续抖动都要等到原定时刻，不能每次 ACL 广播都抢先连入。
                if (!probeResumed || acl?.connected != true || resumedEarly) return remaining
                resumedEarly = true
            } else if (acl === lastAcl) {
                return remaining
            }
        }
        if (fastCloses >= mode.threshold) lastAcl = acl
        nextDialAt = 0
        retrySignal = null
        return 0
    }

    /** 只统计本轮目标真正开始协商后的快速关链。拨通 RFCOMM 不能清空这个计数。 */
    fun finished(
        peer: String,
        readClosedBeforeReadyMs: Long?,
        signal: CountDownLatch? = null,
        log: (String) -> Unit = {},
    ): Boolean {
        if (!address.equals(peer, true)) return false
        if (readClosedBeforeReadyMs == null || readClosedBeforeReadyMs !in 0 until FAST_CLOSE_MS) {
            reset()
            return false
        }
        if (++fastCloses < mode.threshold) return false
        // 先给两次短重试，避免首轮等待跨过出站操作的 10 秒 ACL 尾窗。持续快断则让出 RFCOMM。
        val retries = fastCloses - mode.threshold
        val delay = if (retries < SHORT_RETRIES) RETRY_MS else SLOW_RETRY_MS
        nextDialAt = now() + delay
        retrySignal = signal
        // 观察模式保留原 ACL 唤醒逻辑，拨号本身拉起的 ACL 不算新的唤醒事件。
        BtAclTracker.observe(peer)?.takeIf { it.connected }?.let { lastAcl = it }
        if (retries == 0 || retries == SHORT_RETRIES) {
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
        nextDialAt = 0
        fastCloses = 0
        resumedEarly = false
        retrySignal = null
        lastAcl = BtAclTracker.observe(address)
    }

    companion object {
        private const val RETURN_WINDOW_MS = 3_000L
        private const val FAST_CLOSE_MS = 1_000L
        private const val SHORT_RETRIES = 2
        private const val RETRY_MS = 6_000L
        private const val SLOW_RETRY_MS = 30_000L
    }
}
