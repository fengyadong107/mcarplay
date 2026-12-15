package com.mcarplay.app.audio

import java.io.IOException

/**
 * 仅供单条流的同步包线程使用。已连接 UDP 的一次 send 成功后，下一次 send 才可能报
 * ECONNREFUSED。允许两次拒绝之间夹一次成功，连续两次成功或不同错误即清除证据。
 */
internal class AudioSyncBackoff(
    backoffOnSyncRefusal: Boolean,
    codec: AudioCodec,
    streamType: Long,
    sampleRate: Int,
    private val gate: UdpSendGate = UdpSendGate(),
) {
    private val enabled = backoffOnSyncRefusal && codec == AudioCodec.AAC_LC && streamType == 102L && sampleRate == 44_100
    private var refusals = 0
    private var lastSucceeded = false

    val dropped: Int get() = gate.dropped
    val probing: Boolean get() = refusals >= REFUSAL_THRESHOLD

    /** 第 3 次明确拒绝起分别等 2、4、8 秒再试。探测发出后仍按 1 秒间隔确认能否恢复。 */
    val delayMillis: Long
        get() {
            if (lastSucceeded || !probing) return AudioSender.SYNC_INTERVAL_MILLIS
            return AudioSender.SYNC_INTERVAL_MILLIS shl (refusals - REFUSAL_THRESHOLD + 1)
        }

    fun onSuccess(): Int? {
        if (lastSucceeded) refusals = 0
        lastSucceeded = true
        return gate.onSuccess()
    }

    fun onFailure(error: IOException): Boolean {
        lastSucceeded = false
        if (enabled && (isRefusal(error) || isRefusal(error.cause))) {
            refusals = (refusals + 1).coerceAtMost(REFUSAL_THRESHOLD + 2)
        } else {
            // 退避等待不计入新出现的路由错误的 3 秒宽限。
            if (probing) gate.onSuccess()
            refusals = 0
        }
        return gate.onFailure() || probing
    }

    private fun isRefusal(error: Throwable?): Boolean = error?.message?.let(CONNECTION_REFUSED::containsMatchIn) == true

    private companion object {
        const val REFUSAL_THRESHOLD = 3
        val CONNECTION_REFUSED = Regex("""\bECONNREFUSED\b""")
    }
}
