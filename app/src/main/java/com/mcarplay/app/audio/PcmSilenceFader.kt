package com.mcarplay.app.audio

/** 仅在断流和恢复的边界原地处理一帧交错 s16 LE PCM。5ms 可放入 PCM 的 352 个或 AAC 的 1024 个样本帧。 */
internal class PcmSilenceFader(
    sampleRate: Int,
    private val channels: Int,
) {
    private val stride = channels * 2
    private val fadeFrames = sampleRate * 5 / 1_000

    init {
        require(channels > 0 && fadeFrames >= 2)
    }

    /** 已发送的最后一帧改作首个补帧，各声道从自己的末样本线性降至零。 */
    fun fadeOut(frame: ByteArray) {
        val steps = rampSteps(frame)
        for (channel in 0 until channels) {
            val offset = channel * 2
            val last = sample(frame, frame.size - stride + offset)
            for (i in 0 until steps) {
                writeSample(frame, i * stride + offset, last * (steps - i) / steps)
            }
        }
        frame.fill(0, steps * stride)
    }

    /** 恢复帧从零淡入，达到原音量的样本及其后所有字节原样保留。 */
    fun fadeIn(frame: ByteArray) {
        val steps = rampSteps(frame)
        for (i in 0 until steps) {
            for (channel in 0 until channels) {
                val offset = i * stride + channel * 2
                writeSample(frame, offset, sample(frame, offset) * i / steps)
            }
        }
    }

    private fun rampSteps(frame: ByteArray): Int {
        require(frame.size >= 2 * stride && frame.size % stride == 0)
        return minOf(fadeFrames, frame.size / stride) - 1
    }

    private fun sample(
        pcm: ByteArray,
        offset: Int,
    ): Int = (pcm[offset + 1].toInt() shl 8) or (pcm[offset].toInt() and 0xFF)

    private fun writeSample(
        pcm: ByteArray,
        offset: Int,
        value: Int,
    ) {
        pcm[offset] = value.toByte()
        pcm[offset + 1] = (value shr 8).toByte()
    }
}
