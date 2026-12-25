package com.mcarplay.app.carmic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class MicPcmAdapterTest {
    @Test
    fun sixteenKilohertzPassesThroughAndKeepsLeftChannel() {
        val mono = samples(-32768, 32767, -1, 1, 1234)
        assertArrayEquals(mono, MicPcmAdapter(16_000).convert(mono))
        val stereo =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort(100)
                .putShort(999)
                .putShort(-200)
                .putShort(-999)
                .array()
        assertArrayEquals(samples(100, -200), MicPcmAdapter(16_000, sourceChannels = 2).convert(stereo))
    }

    @Test
    fun downsamplingOutputIsContinuousAcrossChunkBoundaries() {
        for (rate in listOf(24_000, 48_000)) {
            val frames = rate / 2
            val pcm = sineSamples(rate, frames)
            val whole = MicPcmAdapter(rate).convert(pcm)
            val streaming = MicPcmAdapter(rate)
            val out = java.io.ByteArrayOutputStream()
            var offset = 0
            while (offset < pcm.size) {
                val end = minOf(pcm.size, offset + 1486)
                out.write(streaming.convert(pcm.copyOfRange(offset, end)))
                offset = end
            }
            val streamed = out.toByteArray()
            assertArrayEquals("rate=$rate", whole, streamed)
            assertEquals("rate=$rate", frames * 16_000 / rate, whole.size / 2)
        }
    }

    @Test
    fun lowPassAttenuatesHighFrequencyBeforeDecimation() {
        val rate = 48_000
        val frames = rate / 2
        val high = sineSamples(rate, frames, frequency = 12_000.0)
        val low = sineSamples(rate, frames, frequency = 1_000.0)
        val highOut = MicPcmAdapter(rate).convert(high)
        val lowOut = MicPcmAdapter(rate).convert(low)
        val highRms = rms(highOut)
        val lowRms = rms(lowOut)
        assertTrue("low=$lowRms high=$highRms", highRms < lowRms * 0.45)
    }

    private fun sineSamples(
        rate: Int,
        frames: Int,
        frequency: Double = 440.0,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until frames) {
            val value = (sin(2.0 * PI * frequency * index / rate) * 20_000.0).toInt()
            buffer.putShort(value.toShort())
        }
        return buffer.array()
    }

    private fun rms(pcm: ByteArray): Double {
        var sum = 0.0
        val samples = pcm.size / 2
        for (index in 0 until samples) {
            val offset = index * 2
            val value = (((pcm[offset + 1].toInt() and 0xFF) shl 8) or (pcm[offset].toInt() and 0xFF)).toShort().toInt()
            sum += value.toDouble() * value
        }
        return kotlin.math.sqrt(sum / samples)
    }

    private fun samples(vararg values: Int): ByteArray =
        ByteBuffer
            .allocate(values.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putShort(it.toShort()) } }
            .array()
}
