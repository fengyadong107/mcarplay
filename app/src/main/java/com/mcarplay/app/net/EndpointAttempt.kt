package com.mcarplay.app.net

import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint

/** 一轮端点交接。主控锁内更新，发现线程在等待期间只轮询绑定是否有效。 */
internal class EndpointAttempt {
    var pending: CarPlayEndpoint? = null

    private enum class Phase { WAITING, DISCOVERY, PUBLISHED }

    private var phase = Phase.WAITING
    private var binding: NetworkBinding.Bound<*>? = null

    val discovering: Boolean get() = phase == Phase.DISCOVERY
    val networkLost: Boolean get() = discovering && binding?.valid != true

    /** 已释放建立互斥后蓝牙才断开，未发布客户端的观察和补投也必须撤销。 */
    fun afterIdleLinkClosed(): EndpointAttempt? = takeIf { phase == Phase.PUBLISHED }

    fun discover(bound: NetworkBinding.Bound<*>?) {
        binding = bound
        phase = Phase.DISCOVERY
    }

    /** 真实 0x4301 只有在首个客户端发布成功后才算消费。换网或丢网时保留原帧供重新入网。 */
    fun publish(
        merged: CarPlayEndpoint?,
        commit: () -> Unit,
    ): Boolean {
        if (!discovering) {
            phase = Phase.PUBLISHED
            commit()
            return true
        }
        return binding?.publishIfValid {
            phase = Phase.PUBLISHED
            binding = null
            if (pending === merged) pending = null
            commit()
        } == true
    }

    fun takePending(cancelled: Boolean = false): CarPlayEndpoint? {
        val latest = pending
        pending = null
        return if (cancelled) null else latest
    }
}
