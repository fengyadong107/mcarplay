package com.mcarplay.app.audio

import java.util.ArrayDeque

/**
 * AAC-LC 每个已接收的 1024 样本输入对应一个按序输出。编码可能延迟或批量吐包，
 * 所以拒收形成的 RTP 缺口必须排在所有较早输入的输出之后。只为缺口记录位置，
 * 连续拒收共用一项，待处理项数至多为编码器里尚未吐出的输入帧数。
 */
internal class AacOutputTimeline {
    private class Gap(
        val after: Long,
        var frames: Long = 1,
    )

    private val gaps = ArrayDeque<Gap>()
    private var accepted = 0L
    private var emitted = 0L

    /** 编码调用返回后、遍历输出之前调用。返回无需等待旧包即可跳过的帧数。 */
    fun onInput(wasAccepted: Boolean): Long {
        if (wasAccepted) {
            accepted++
            return 0
        }
        if (accepted == emitted) return 1
        val last = gaps.peekLast()
        if (last != null && last.after == accepted) {
            last.frames++
        } else {
            gaps.addLast(Gap(accepted))
        }
        return 0
    }

    /** 每个 AAC 包已消耗一个 RTP 序号之后调用，返回紧接其后要跳过的帧数。 */
    fun onOutput(): Long {
        if (emitted < accepted) emitted++
        val next = gaps.peekFirst() ?: return 0
        return if (next.after == emitted) gaps.removeFirst().frames else 0
    }
}
