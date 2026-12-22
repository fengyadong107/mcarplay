package com.mcarplay.app.net

import android.os.SystemClock
import com.mcarplay.app.bt.CheryExperiments

/** 奇瑞早断交接沿用同一绑定。仅首轮正常扫满仍无服务时才考虑用独立监听器补扫。 */
internal object CheryDiscovery {
    private const val RETRY_MS = 1_500L
    private const val POLL_MS = 100L

    /** 邀请和公告的时钟是 uptime。这里只判断是否补发，任何邀请都不能代替 mDNS 端点。 */
    class Ctrl(
        private val lastInviteAtMillis: () -> Long,
        private val advertisedAtMillis: () -> Long,
        private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
        val reannounce: (() -> Boolean) -> Boolean,
    ) {
        private val startedAt = uptimeMillis()

        fun due(): Boolean =
            CtrlInviteGate.decide(
                nowMillis = uptimeMillis(),
                waitStartedAtMillis = startedAt,
                lastInviteAtMillis = lastInviteAtMillis(),
                mdnsEndpointFound = false,
                advertisedAtMillis = advertisedAtMillis(),
            ) == CtrlInviteGate.Decision.REANNOUNCE
    }

    fun discover(
        linkId: Long,
        firstWaitMs: Long,
        current: () -> Boolean,
        log: (String) -> Unit,
        ctrl: Ctrl?,
        learnedChery450: Boolean,
        onBothScansEmpty: () -> Unit,
        newBrowser: () -> CarPlayServiceBrowser,
    ): CarPlayServiceBrowser? =
        run(linkId, firstWaitMs, current, log, SystemClock::elapsedRealtime, Thread::sleep, ctrl, learnedChery450, onBothScansEmpty) {
            val browser = newBrowser()
            Scan(
                browser,
                start = { browser.start() },
                matched = { browser.awaitEndpoint(0) != null },
                scanningWithoutService = browser::scanningWithoutService,
                stopAndCheckNoService = browser::stopAndCheckNoService,
                summary = browser::discoverySummary,
            )
        }

    class Scan<T>(
        val browser: T,
        val start: () -> Unit,
        val matched: () -> Boolean,
        val scanningWithoutService: () -> Boolean,
        val stopAndCheckNoService: () -> Boolean,
        val summary: () -> String,
    )

    fun <T> run(
        linkId: Long,
        firstWaitMs: Long,
        current: () -> Boolean,
        log: (String) -> Unit,
        nowMs: () -> Long,
        sleep: (Long) -> Unit,
        ctrl: Ctrl?,
        learnedChery450: Boolean,
        onBothScansEmpty: () -> Unit,
        ctrlReannounce: Boolean = CheryExperiments.CTRL_REANNOUNCE,
        earlyTransport: Boolean = CheryExperiments.EARLY_TRANSPORT,
        newScan: () -> Scan<T>,
    ): T? {
        fun active() = !Thread.currentThread().isInterrupted && current()

        // 已学习的 450.14 默认只扫首轮。补发公告和提前通知实验都依赖真实的第二轮。
        val retryEmpty = !learnedChery450 || ctrlReannounce || earlyTransport
        for (round in 1..2) {
            if (!active()) return null
            val scan =
                try {
                    newScan()
                } catch (error: RuntimeException) {
                    log("HANDOFF: link=$linkId nsd=start_exception round=$round error=${error.javaClass.simpleName}")
                    return null
                }
            if (!active()) return null
            var timedOut = false
            val empty: Boolean
            try {
                scan.start()
                val deadline = nowMs() + if (round == 1) firstWaitMs else RETRY_MS
                var mayReannounce = round == 2 && ctrlReannounce
                while (!scan.matched()) {
                    if (!active()) return null
                    val remaining = deadline - nowMs()
                    if (remaining <= 0) {
                        timedOut = true
                        break
                    }
                    if (mayReannounce && ctrl != null && scan.scanningWithoutService() && ctrl.due()) {
                        mayReannounce = false
                        // 在广播器锁内再核对一次。注册失败也照常补扫，耗时计入本轮截止时间。
                        val requested =
                            try {
                                ctrl.reannounce { active() && nowMs() < deadline && scan.scanningWithoutService() && ctrl.due() }
                            } catch (_: RuntimeException) {
                                false
                            }
                        log("HANDOFF: link=$linkId ctrl=${if (requested) "requested" else "not_sent"} round=$round")
                        continue
                    }
                    sleep(minOf(POLL_MS, remaining))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (error: RuntimeException) {
                log("WIFI: 车机服务发现失败（${error.javaClass.simpleName}），继续等待蓝牙回连")
            } finally {
                // 先冻结再读最终结果，保留截止瞬间刚通过验收的端点。
                empty = scan.stopAndCheckNoService()
                log("HANDOFF: link=$linkId ${scan.summary()} round=$round")
            }
            if (!active()) return null
            if (!timedOut || !empty || !retryEmpty) return scan.browser
            if (round == 2) {
                onBothScansEmpty()
                return scan.browser
            }
        }
        return null
    }
}
