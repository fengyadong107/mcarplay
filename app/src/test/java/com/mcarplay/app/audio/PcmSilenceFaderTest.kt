package com.mcarplay.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmSilenceFaderTest {
    @Test
    fun fadeOutUsesLastStereoSamplesThenClearsTheRestOfThePacket() {
        for ((rate, length) in listOf(48_000 to 240, 44_100 to 220)) {
            val frame = ByteArray(AudioSender.PACKET_BYTES) { 0x55 }
            val samples = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            samples.put(samples.capacity() - 2, ((length - 1) * 100).toShort())
            samples.put(samples.capacity() - 1, ((length - 1) * -73).toShort())

            PcmSilenceFader(rate, 2).fadeOut(frame)

            for (i in 0 until AudioSender.SAMPLES_PER_PACKET) {
                val remaining = maxOf(0, length - 1 - i)
                assertEquals(remaining * 100, samples[2 * i].toInt())
                assertEquals(remaining * -73, samples[2 * i + 1].toInt())
            }
        }
    }

    @Test
    fun fadeInScalesEachIncomingSampleAndPreservesTheAacFrameTail() {
        for ((rate, length) in listOf(48_000 to 240, 44_100 to 220)) {
            val frame = ByteArray(AacLcEncoder.pcmBytes(2)) { (it * 37).toByte() }
            val samples = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until length) {
                samples.put(2 * i, ((length - 1) * (i % 101)).toShort())
                samples.put(2 * i + 1, ((length - 1) * -(i % 71 + 1)).toShort())
            }
            val tail = frame.copyOfRange(length * 4, frame.size)

            PcmSilenceFader(rate, 2).fadeIn(frame)

            for (i in 0 until length) {
                assertEquals(i * (i % 101), samples[2 * i].toInt())
                assertEquals(i * -(i % 71 + 1), samples[2 * i + 1].toInt())
            }
            assertArrayEquals(tail, frame.copyOfRange(length * 4, frame.size))
        }
    }

    @Test
    fun shortFramesKeepSignedExtremesAndChannelsSeparate() {
        val fader = PcmSilenceFader(48_000, 2)
        val frame = samples(1, 2, 3, 4, -32768, 32767)
        fader.fadeOut(frame)
        assertArrayEquals(samples(-32768, 32767, -16384, 16383, 0, 0), frame)
        val resumed = samples(1, 2, 32767, -32768, 5, -6)
        fader.fadeIn(resumed)
        assertArrayEquals(samples(0, 0, 16383, -16384, 5, -6), resumed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIncompleteStereoFrame() {
        PcmSilenceFader(48_000, 2).fadeOut(ByteArray(10))
    }

    private fun samples(vararg values: Int): ByteArray =
        ByteBuffer
            .allocate(values.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putShort(it.toShort()) } }
            .array()
}
