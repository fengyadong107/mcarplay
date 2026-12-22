package com.mcarplay.app.bt

import android.os.SystemClock
import java.io.Closeable

/**
 * 瑞虎 8Plus 可能在手机拨号期间回连，且仅回连能完成握手。不能因出站拨号拒收回连
 * （2026-12-03 回退上游 8217081），也不能持锁等 connect() 或从监听线程关客户端的 socket。
 */
object BtSessionGate {
    /** 任一路径拿到端点后暂停所有新探测，由 SessionController 在会话结束时清除。 */
    @Volatile
    var sessionActive: Boolean = false

    /** 每条回连独立持有当前阶段的退役动作，锁内只移交所有权，不做 I/O。 */
    private val incoming = mutableMapOf<Inbound, (String?) -> Unit>()

    @Volatile
    internal var inboundRevision = 0L
        private set

    // 只保留每个地址最新链路的恢复资格。登记本身不影响出站，直到该链路确认早断。
    private val handoffs = mutableMapOf<String, Handoff>()

    /** 绑定、发现（含空扫补试）、连接与验证共享 12 秒。不得重置出站预算或下车守卫。 */
    private const val HANDOFF_LIMIT_MS = 12_000L

    internal class Handoff(
        private val address: String?,
        val owner: Inbounds?,
    ) : Closeable {
        private var linkId: Long? = null
        private var taken = false
        private var clock: () -> Long = SystemClock::elapsedRealtime
        private var deadline = 0L

        val isCurrent: Boolean
            get() =
                synchronized(BtSessionGate) {
                    if (linkId == null || handoffs[address] !== this) return false
                    if (clock() < deadline) return true
                    close()
                    false
                }

        /** 仅最新同车握手能消费上一条链路留下的时序试验。锁内只做内存判断，不查偏好或收发数据。 */
        fun claimIfLatest(claim: () -> Boolean): Boolean =
            synchronized(BtSessionGate) {
                linkId == null && handoffs[address] === this && !sessionActive && claim()
            }

        /** 在撤销入站登记前保护同车出站。控制器同步认领后，异步任务负责最终释放。 */
        fun offer(
            id: Long,
            now: () -> Long = SystemClock::elapsedRealtime,
            deliver: () -> Unit,
        ) {
            synchronized(BtSessionGate) {
                if (handoffs[address] !== this || linkId != null) return
                linkId = id
                clock = now
                deadline = now() + HANDOFF_LIMIT_MS
            }
            var delivered = false
            try {
                deliver()
                delivered = true
            } finally {
                synchronized(BtSessionGate) {
                    if (!delivered || !taken) close()
                }
            }
        }

        fun take(id: Long?): Handoff? =
            synchronized(BtSessionGate) {
                if (taken || id != linkId || !isCurrent) return null
                taken = true
                this
            }

        fun releaseIfIdle() {
            synchronized(BtSessionGate) {
                if (linkId == null) close()
            }
        }

        override fun close() {
            synchronized(BtSessionGate) {
                if (address != null && handoffs[address] === this) handoffs.remove(address)
            }
        }
    }

    private fun track(
        address: String?,
        owner: Inbounds?,
    ): Handoff {
        val key = address?.takeIf { it.isNotBlank() }?.uppercase()
        return Handoff(key, owner).also { if (key != null) handoffs[key] = it }
    }

    @Synchronized
    internal fun takeHandoff(
        linkId: Long?,
        address: String,
    ): Handoff? = handoffs[address.uppercase()]?.take(linkId)

    @Synchronized
    internal fun cancelHandoffs() = handoffs.clear()

    @Synchronized
    internal fun handoffPending(address: String?): Boolean = handoffs[address?.uppercase()]?.isCurrent == true

    /** 在同一把锁下复核，不能在回连结束和恢复接手之间误放行。 */
    @Synchronized
    internal fun dialBlocked(address: String): Boolean = outboundPaused || handoffPending(address)

    @Synchronized
    internal fun beginOutboundHandshake(address: String?): Handoff? =
        if (sessionActive || shouldYieldBeforeHandshake(address)) null else track(address, null)

    internal class Inbounds {
        @Volatile
        var generation = 0L
            private set

        /** accept 返回就记住世代，避免过目标过滤期间用户已断开，旧 socket 却登记到新一轮。 */
        fun accept(
            expectedGeneration: Long,
            address: String?,
            closeSocket: () -> Unit,
        ): Inbound? =
            synchronized(BtSessionGate) {
                if (generation != expectedGeneration) return null
                inboundRevision++
                Inbound(this, address).also { incoming[it] = { closeSocket() } }
            }

        /** 一次取走该监听器的全部退役动作，包含尚未派发到工作线程的 socket。 */
        fun detach(): List<(String?) -> Unit> =
            synchronized(BtSessionGate) {
                generation++
                handoffs.values.removeAll { it.owner === this }
                incoming.keys.filter { it.owner === this }.mapNotNull { incoming.remove(it) }
            }
    }

    internal class Inbound(
        val owner: Inbounds,
        val address: String?,
    ) : Closeable {
        val handoff = track(address, owner)
        val isCurrent: Boolean get() = synchronized(BtSessionGate) { this in incoming }

        /** 通道和会话依次就绪时更新退役动作。退役后迟到的发布不能复活旧条目。 */
        fun publish(retire: (String?) -> Unit): Boolean =
            synchronized(BtSessionGate) {
                if (this !in incoming) return false
                incoming[this] = retire
                true
            }

        /** 已断链的会话须在通知热点恢复前撤销自己的登记，防止快速发现误判为已有回连。 */
        fun finish(): Boolean {
            // detach 已接手时，不能抢在异步 0xEA01 冲刷之前关闭通道。
            val retire =
                synchronized(BtSessionGate) {
                    incoming.remove(this)?.also { handoff.releaseIfIdle() }
                } ?: return false
            retire(null)
            return true
        }

        override fun close() {
            finish()
        }
    }

    /** 未拨号时沿用全局静默策略，避免在会话期间探测其它设备。 */
    val outboundPaused: Boolean
        @Synchronized get() = sessionActive || incoming.isNotEmpty()

    /** 真实回连和早断恢复都只让同车握手退让，恢复不计入 outboundPaused，避免拦住自身验证。 */
    @Synchronized
    internal fun shouldYieldBeforeHandshake(address: String?): Boolean =
        !address.isNullOrBlank() && (handoffPending(address) || incoming.keys.any { address.equals(it.address, ignoreCase = true) })
}
