package com.mcarplay.app.carmic

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 单声道 PCM16LE 输入 → 16 kHz 单声道 PCM16LE。
 * 16 kHz 直通；24/48 kHz 先做两级二阶低通抗混叠，再按整数相位线性重采样，状态跨包保存。
 */
internal class MicPcmAdapter(
    val sourceRateHz: Int,
    val sourceChannels: Int = 1,
) {
    private val targetRate = 16_000
    private var inputFrames = 0L
    private var nextOutput = 0L
    private var previous = 0
    private val filters: List<Biquad>
    private var started = false

    init {
        require(sourceChannels in 1..2)
        require(sourceRateHz in setOf(16_000, 24_000, 48_000)) { "Unsupported microphone rate $sourceRateHz" }
        filters =
            if (sourceRateHz == targetRate) {
                emptyList()
            } else {
                listOf(Biquad.lowPass(6_000.0, sourceRateHz, 0.5412), Biquad.lowPass(6_000.0, sourceRateHz, 1.3066))
            }
    }

    fun convert(pcm: ByteArray): ByteArray {
        require(pcm.size % (sourceChannels * 2) == 0) { "Incomplete microphone PCM frame" }
        if (pcm.isEmpty()) return pcm
        val frames = pcm.size / (sourceChannels * 2)
        if (sourceRateHz == targetRate) {
            if (sourceChannels == 1) return pcm.copyOf()
            val out = ByteArray(frames * 2)
            for (index in 0 until frames) {
                val left = readS16Le(pcm, index * 4)
                writeS16Le(out, index * 2, left)
            }
            return out
        }
        val filtered = IntArray(frames)
        var offset = 0
        for (index in 0 until frames) {
            var sample = readS16Le(pcm, offset)
            for (channel in 1 until sourceChannels) {
                sample += readS16Le(pcm, offset + channel * 2)
            }
            val mono = sample / sourceChannels
            var value = mono
            for (filter in filters) value = filter.process(value)
            filtered[index] = value.coerceIn(-32768, 32767)
            offset += sourceChannels * 2
        }
        val out = ByteArray(frames * 3)
        var written = 0
        var index = 0
        while (index < frames) {
            val current = filtered[index]
            if (!started) {
                previous = current
                started = true
            }
            val currentTime = inputFrames * targetRate
            while (nextOutput <= currentTime) {
                val fraction = if (inputFrames == 0L) 0L else nextOutput - (inputFrames - 1) * targetRate
                val value = previous + ((current - previous).toDouble() * fraction / targetRate).toLong()
                if (written + 2 > out.size) return out.copyOf(written)
                writeS16Le(out, written, value.toInt().coerceIn(-32768, 32767))
                written += 2
                nextOutput += sourceRateHz
            }
            previous = current
            inputFrames++
            index++
        }
        return if (written == out.size) out else out.copyOf(written)
    }

    private fun readS16Le(
        bytes: ByteArray,
        offset: Int,
    ): Int = (((bytes[offset + 1].toInt() and 0xFF) shl 8) or (bytes[offset].toInt() and 0xFF)).toShort().toInt()

    private fun writeS16Le(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value shr 8).toByte()
    }

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(input: Int): Int {
            val x = input.toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            return y.toInt()
        }

        companion object {
            fun lowPass(
                cutoffHz: Double,
                sampleRate: Int,
                q: Double,
            ): Biquad {
                val omega = 2.0 * PI * cutoffHz / sampleRate
                val alpha = sin(omega) / (2.0 * q)
                val cosine = cos(omega)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = (1.0 - cosine) / 2.0 / a0,
                    b1 = (1.0 - cosine) / a0,
                    b2 = (1.0 - cosine) / 2.0 / a0,
                    a1 = -2.0 * cosine / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }
        }
    }
}
