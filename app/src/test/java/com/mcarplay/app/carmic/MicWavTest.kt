package com.mcarplay.app.carmic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicWavTest {
    @Test
    fun legacyPhrasesAreReadableFromTestResources() {
        for (mode in listOf(CarMicExperiment.A1, CarMicExperiment.A1_OTHER)) {
            val bytes = checkNotNull(javaClass.getResourceAsStream("/carmic/${mode.phraseId}.wav")).use { it.readBytes() }
            assertTrue(checkNotNull(MicWav.pcm16Mono16k(bytes)).isNotEmpty())
        }
    }

    @Test
    fun parsesPcm16Mono16kWavAndSkipsOddChunkPadding() {
        val pcm = ByteArray(16) { it.toByte() }
        val wav = wav(pcm, sampleRate = 16_000, channels = 1, bits = 16, format = 1)
        assertArrayEquals(pcm, MicWav.pcm16Mono16k(wav))
    }

    @Test
    fun capsPhraseLengthAndRejectsUnsupportedOrTruncated() {
        val pcm = ByteArray(32) { it.toByte() }
        val wav = wav(pcm, sampleRate = 16_000, channels = 1, bits = 16, format = 1)
        assertArrayEquals(pcm.copyOf(10), MicWav.pcm16Mono16k(wav, maxBytes = 10))
        assertNull(MicWav.pcm16Mono16k(wav, maxBytes = 1))
        assertNull(MicWav.pcm16Mono16k(wav(pcm, sampleRate = 48_000, channels = 1, bits = 16, format = 1)))
        assertNull(MicWav.pcm16Mono16k(wav(pcm, sampleRate = 16_000, channels = 2, bits = 16, format = 1)))
        assertNull(MicWav.pcm16Mono16k(wav(pcm, sampleRate = 16_000, channels = 1, bits = 8, format = 1)))
        assertNull(MicWav.pcm16Mono16k(wav(pcm, sampleRate = 16_000, channels = 1, bits = 16, format = 3)))
        assertNull(MicWav.pcm16Mono16k(wav.copyOf(wav.size - 1)))
    }

    private fun wav(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        bits: Int,
        format: Int,
    ): ByteArray {
        val pad = pcm.size and 1
        val buffer = ByteBuffer.allocate(44 + pcm.size + pad).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray())
        buffer.putInt(36 + pcm.size + pad)
        buffer.put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray())
        buffer.putInt(16)
        buffer.putShort(format.toShort())
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * channels * bits / 8)
        buffer.putShort((channels * bits / 8).toShort())
        buffer.putShort(bits.toShort())
        buffer.put("data".toByteArray())
        buffer.putInt(pcm.size)
        buffer.put(pcm)
        buffer.put(ByteArray(pad))
        return buffer.array()
    }
}
