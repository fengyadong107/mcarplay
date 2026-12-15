package com.mcarplay.app.bt

import com.mcarplay.app.compat.BluetoothBringup
import com.mcarplay.app.compat.VehiclePreset

/**
 * 奇瑞的出站 RFCOMM 会连上，但 iAP2 协商约 500 ms 即结束。给已选车机留出反向连接的机会。
 * 每个客户端工作线程持有一份，不延长 ACL 生命周期或探测预算，也不持有蓝牙资源。
 */
internal class CheryReconnect(
    private val address: String,
    private val now: () -> Long,
) {
    private var attempted = false
    private var fastCloses = 0
    private var nextDialAt = 0L
    private var prompted = false

    /** ACL 自动启动时链路已经建立，只等回连。普通蓝牙请求仅随用户点击发起一次。 */
    fun prepare(
        automatic: Boolean,
        isCurrent: () -> Boolean,
        request: () -> BtProfiles.ConnectResult,
        log: (String) -> Unit,
    ) {
        if (attempted || !isCurrent()) return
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

    fun waiting(peer: String): Boolean {
        if (!address.equals(peer, true) || now() >= nextDialAt) return false
        // ACL 一起掉线时仍按原 3 秒重试，不能让 12 秒退避挡住下车防抖（4 秒）前的探测。
        // 若一直未恢复，照常结束会话，不向下车逻辑申请额外宽限。
        return fastCloses < 2 || BtAclTracker.observe(peer)?.connected != false
    }

    /** 只统计本轮目标真正开始协商后的快速关链。拨通 RFCOMM 不能清空这个计数。 */
    fun finished(
        peer: String,
        readClosedBeforeReadyMs: Long?,
    ): Boolean {
        if (!address.equals(peer, true)) return false
        if (readClosedBeforeReadyMs == null || readClosedBeforeReadyMs !in 0 until FAST_CLOSE_MS) {
            reset()
            return false
        }
        if (++fastCloses < 2) return false
        nextDialAt = now() + RETRY_MS
        if (prompted) return false
        prompted = true
        return true
    }

    fun reset() {
        nextDialAt = 0
        fastCloses = 0
    }

    companion object {
        private const val RETURN_WINDOW_MS = 3_000L
        private const val FAST_CLOSE_MS = 1_000L
        const val RETRY_MS = 12_000L

        /** 未学习过时，只有显式选择奇瑞且具备相应车载蓝牙服务的目标可以试用。 */
        fun eligible(
            preset: VehiclePreset,
            learned: Boolean?,
            confirmedCarTrial: Boolean,
            detecting: Boolean,
            bluetooth: BluetoothBringup,
        ): Boolean {
            if (detecting || bluetooth != BluetoothBringup.KEEP_PROFILES) return false
            return when (preset) {
                VehiclePreset.AUTO -> learned == true
                VehiclePreset.CHERY -> learned ?: confirmedCarTrial
                else -> false
            }
        }
    }
}
