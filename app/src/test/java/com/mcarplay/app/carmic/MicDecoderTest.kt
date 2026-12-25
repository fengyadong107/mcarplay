package com.mcarplay.app.carmic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MicDecoderTest {
    @Test
    fun pcmDecoderSwapsSignedBigEndianToLittleEndian() {
        val decoder = PcmMicDecoder(16_000)
        val input = byteArrayOf(0x01, 0x02, 0xFF.toByte(), 0xFE.toByte())
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xFE.toByte(), 0xFF.toByte()), decoder.decode(input))
        assertEquals(16_000, decoder.outputRateHz)
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(byteArrayOf(1, 2, 3)) }
        decoder.close()
    }

    @Test
    fun factoryCreatesPcmDecoderForKnownRate() {
        val profile =
            MicInputProfile(
                route = MicInputRoute.INDEPENDENT_107,
                audioType = "speechRecognition",
                formatBit = 0x10L,
                codec = MicInputCodec.PCM16,
                clockRateHz = 16_000,
                decodeRateHz = 16_000,
            )
        val decoder = MicDecoderFactory.create(profile)
        assertEquals(16_000, decoder?.outputRateHz)
        decoder?.close()
    }
}
