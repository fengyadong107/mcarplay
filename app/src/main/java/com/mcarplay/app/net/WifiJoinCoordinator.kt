package com.mcarplay.app.net

import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 0x5703 先入网，0x4301 可以随时接上同一次请求（包括确认框、重试和手动兜底）。
 * 登记和取消只持有短锁。系统网络、进程绑定及其清理由后台线程串行操作。
 */
internal class WifiJoinCoordinator(
    private val selectionRevision: () -> Long = { 0L },
) {
    private val workerLock = Any()
    private var active: Attempt? = null
    private val declinedByLink = mutableMapOf<Long, String>()
    private var lastBinding: Binding? = null
    private var availabilityRetried = false

    /** 只保留本次凭据任务成功绑定的网络身份，不保存密码。新任务即使同名也使旧观察失效。 */
    internal class Binding(
        val linkId: Long,
        val ssid: String,
        val networkHandle: Long,
        val joinToken: Any,
        val endpointClaimed: Boolean = false,
        val selection: Long = 0L,
    ) {
        // 仅在协调器锁内访问。替换凭据或取消本轮时，随 lastBinding 一起失效。
        internal var recoveryPeer: String? = null
        internal var emptyDiscovery = false
    }

    @Volatile
    var epoch = 0L
        private set

    internal class Attempt(
        val wifi: WifiConfiguration,
        internal var continuation: ((Boolean) -> Unit)?,
        val selection: Long,
    ) {
        private val stopped = CountDownLatch(1)
        val joinToken = Any()
        var networkHandle: Long? = null
        val cancelled: Boolean get() = stopped.count == 0L

        internal fun cancel() = stopped.countDown()

        fun awaitCancellation(millis: Long): Boolean = stopped.await(millis, TimeUnit.MILLISECONDS)
    }

    /** 只在后台观察既有 0x5703 的结果。不能注册 continuation，否则会挡住更新的真实回连。 */
    fun awaitBinding(
        linkId: Long,
        ssid: String,
        timeoutMs: Long,
    ): Binding? {
        fun matching() = lastBinding?.takeIf { !it.endpointClaimed && it.linkId == linkId && it.ssid == ssid }
        val pending =
            synchronized(this) {
                val attempt = active ?: return matching()
                if (attempt.wifi.btLinkId != linkId || attempt.wifi.ssid != ssid || attempt.continuation != null) return null
                attempt
            }
        if (!pending.awaitCancellation(timeoutMs)) return null
        return synchronized(this) { matching() }
    }

    @Synchronized
    fun joining(): Boolean = active != null

    @Synchronized
    fun ownsBinding(
        binding: Binding,
        networkHandle: Long?,
    ): Boolean = lastBinding === binding && binding.networkHandle == networkHandle

    /** NSD 回调可晚于凭据任务正常退出。只携带本次任务标识，不让回调持有热点密码。 */
    @Synchronized
    fun ownsUnclaimedJoin(token: Any): Boolean {
        active?.let { return it.joinToken === token && it.continuation == null && it.selection == selectionRevision() }
        val binding = lastBinding ?: return false
        return binding.joinToken === token && !binding.endpointClaimed && binding.selection == selectionRevision()
    }

    @Synchronized
    fun recordFailedHandoff(
        binding: Binding,
        peer: String,
        emptyDiscovery: Boolean = false,
    ) {
        if (lastBinding !== binding || binding.endpointClaimed) return
        binding.recoveryPeer = peer
        binding.emptyDiscovery = emptyDiscovery
    }

    /** 只有旧链路早断、同一热点两次空扫才允许下一条链路改变时序。换凭据不能反复重置预算。 */
    @Synchronized
    fun claimAvailabilityRetry(
        peer: String,
        ssid: String?,
        networkHandle: Long?,
    ): Boolean {
        if (availabilityRetried || lastBinding?.emptyDiscovery != true || !hasRecoveryEvidence(peer, ssid, networkHandle)) return false
        availabilityRetried = true
        return true
    }

    /** 真实 0x4301 消费了入网结果。它不能再参与早断发现，只能给同一轮的启动失败留凭据。 */
    @Synchronized
    fun endpointBinding(
        linkId: Long?,
        ssid: String,
        networkHandle: Long?,
    ): Binding? =
        lastBinding?.takeIf {
            it.endpointClaimed && it.linkId == linkId && it.ssid == ssid && it.networkHandle == networkHandle
        }

    @Synchronized
    fun recordFailedStartup(
        binding: Binding,
        peer: String,
    ): Boolean {
        if (lastBinding !== binding || !binding.endpointClaimed || binding.recoveryPeer != null) return false
        binding.recoveryPeer = peer
        return true
    }

    @Synchronized
    fun hasRecoveryEvidence(
        peer: String,
        ssid: String?,
        networkHandle: Long?,
    ): Boolean {
        val binding = lastBinding ?: return false
        return binding.selection == selectionRevision() &&
            binding.ssid == ssid &&
            binding.networkHandle == networkHandle &&
            binding.recoveryPeer.equals(peer, true)
    }

    /** 在回答弹窗时记录，不能等工作线程退出，此时另一条链路可能已开始加入。 */
    @Synchronized
    fun decline(attempt: Attempt) {
        if (active !== attempt || attempt.continuation != null) return
        val linkId = attempt.wifi.btLinkId ?: return
        declinedByLink[linkId] = attempt.wifi.ssid
    }

    /** 同一条链路的迟到端点应在取得配对互斥之前退出。 */
    @Synchronized
    fun consumeDecline(
        linkId: Long?,
        ssid: String,
    ): Boolean {
        if (linkId == null || declinedByLink[linkId] != ssid) return false
        declinedByLink.remove(linkId)
        return true
    }

    /** 返回唯一需要执行的任务。在提交到线程池之前就登记，避免旧任务排队后抢占新轮次。 */
    @Synchronized
    fun prepare(
        expectedEpoch: Long,
        wifi: WifiConfiguration,
        onBound: ((Boolean) -> Unit)? = null,
        onlyIfIdle: Boolean = false,
        join: Attempt.() -> Boolean,
    ): (() -> Boolean)? {
        if (epoch != expectedEpoch) return null
        val previous = active
        // 端点取得配对互斥到登记入网之间，用户也可能刚好取消。
        val linkId = wifi.btLinkId
        if (linkId != null && declinedByLink[linkId] == wifi.ssid) {
            if (onBound == null) return null
            declinedByLink.remove(linkId)
            return {
                if (expectedEpoch == epoch) onBound(false)
                false
            }
        }
        if (previous != null) {
            if (onlyIfIdle) return null
            val sameSsid = previous.wifi.ssid == wifi.ssid
            // 端点可以只带 SSID，不能用空密码替换已经取得的完整凭据。信道不参与入网。
            val sameCredentials = previous.wifi.passphrase == wifi.passphrase && previous.wifi.securityType == wifi.securityType
            if (sameSsid && previous.wifi.btLinkId == wifi.btLinkId && (wifi.passphrase.isEmpty() || sameCredentials)) {
                if (onBound != null) previous.continuation = onBound
                return null
            }
            // 已有端点在等待时，另一热点的凭据不能把它带到错误的网络。
            if (previous.continuation != null &&
                onBound == null &&
                (!sameSsid || previous.wifi.btLinkId != wifi.btLinkId)
            ) {
                return null
            }
            previous.cancel()
        }
        if (linkId != null) declinedByLink.remove(linkId)
        lastBinding = null
        val attempt = Attempt(wifi, onBound ?: previous?.continuation, selectionRevision())
        active = attempt
        return { execute(attempt, join) }
    }

    private fun execute(
        attempt: Attempt,
        join: Attempt.() -> Boolean,
    ): Boolean =
        synchronized(workerLock) {
            if (attempt.cancelled) return false
            var bound = false
            try {
                bound = attempt.join()
            } finally {
                // 失败或抛异常也要交还端点互斥。旧任务不得清掉替代者或唤醒已退役的端点。
                val completion =
                    synchronized(this) {
                        if (active === attempt) {
                            active = null
                            val linkId = attempt.wifi.btLinkId
                            val network = attempt.networkHandle
                            if (bound && network != null && linkId != null && linkId !in declinedByLink) {
                                lastBinding =
                                    Binding(
                                        linkId,
                                        attempt.wifi.ssid,
                                        network,
                                        attempt.joinToken,
                                        endpointClaimed = attempt.continuation != null,
                                        selection = attempt.selection,
                                    )
                            }
                            attempt.cancel()
                            attempt.continuation
                        } else {
                            null
                        }
                    }
                completion?.invoke(bound)
            }
            bound
        }

    /** 仅用于发布内存状态，不能在此锁中调系统 API 或等待网络。 */
    @Synchronized
    fun publish(
        attempt: Attempt,
        block: () -> Unit,
    ): Boolean {
        if (active !== attempt) return false
        block()
        return true
    }

    @Synchronized
    fun forgetDecline(linkId: Long) {
        declinedByLink.remove(linkId)
    }

    @Synchronized
    fun cancel() {
        ++epoch
        availabilityRetried = false
        lastBinding = null
        declinedByLink.clear()
        active?.cancel()
        active = null
    }
}

/** Android 的网络回调和 UI 对话框可能永远不回复。等待中可取消，唤醒后仍须确认归属。 */
internal fun CountDownLatch.awaitWhileActive(
    timeoutMs: Long,
    isActive: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (isActive()) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        if (await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(200)), TimeUnit.NANOSECONDS)) return isActive()
    }
    return false
}
