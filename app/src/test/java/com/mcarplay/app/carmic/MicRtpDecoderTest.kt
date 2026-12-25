package com.mcarplay.app.carmic

import com.mcarplay.app.airplay.AirPlayCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicRtpDecoderTest {
    private val secret = ByteArray(32) { it.toByte() }
    private val connectionId = 123456L
    private val inputKey = MicRtpDecoder.deriveInputKey(secret, connectionId)
    private val outputKey =
        AirPlayCrypto.hkdfSha512(
            secret,
            "DataStream-Salt$connectionId".toByteArray(),
            "DataStream-Output-Encryption-Key".toByteArray(),
        )

    @Test
    fun opensOnlyWithInputKeyAndTracksSequence() {
        val decoder = MicRtpDecoder(107, inputKey)
        val first = decoder.open(wire(107, 10, 320L, 1L, byteArrayOf(1, 2, 3), inputKey))
        assertNotNull(first.error?.name, first.opened)
        assertArrayEquals(byteArrayOf(1, 2, 3), first.opened!!.payload)
        assertEquals(10, first.opened!!.sequence)

        val rejected = MicRtpDecoder(107, inputKey).open(wire(107, 10, 320L, 1L, byteArrayOf(1), outputKey))
        assertEquals(MicRtpDecoder.Error.AUTH_FAILED, rejected.error)
        assertNull(rejected.opened)

        val wrongType = decoder.open(wire(100, 11, 640L, 2L, byteArrayOf(1), inputKey))
        assertEquals(MicRtpDecoder.Error.MALFORMED, wrongType.error)

        val jump = decoder.open(wire(107, 14, 1280L, 2L, byteArrayOf(4), inputKey))
        assertNotNull(jump.opened)
        assertEquals(3L, decoder.lostPackets)
    }

    @Test
    fun parsesCsrcAndExtensionBeforeAuthenticatedBody() {
        val decoder = MicRtpDecoder(107, inputKey)
        val withCsrc = decoder.open(wire(107, 1, 0L, 10L, byteArrayOf(9, 8), inputKey, csrc = 2))
        assertArrayEquals(byteArrayOf(9, 8), withCsrc.opened!!.payload)
        val withExt = decoder.open(wire(107, 2, 0L, 11L, byteArrayOf(7), inputKey, extensionWords = 2))
        assertArrayEquals(byteArrayOf(7), withExt.opened!!.payload)
        val badExt = wire(107, 3, 0L, 12L, byteArrayOf(6), inputKey, extensionWords = 1)
        badExt[14] = 0x01.toByte()
        badExt[15] = 0xF4.toByte()
        assertEquals(MicRtpDecoder.Error.MALFORMED, decoder.open(badExt).error)
    }

    @Test
    fun rejectsReplayAndReorderingAfterAuthentication() {
        val decoder = MicRtpDecoder(107, inputKey)
        assertNotNull(decoder.open(wire(107, 1, 0L, 5L, byteArrayOf(1), inputKey)).opened)
        assertEquals(MicRtpDecoder.Error.DUPLICATE, decoder.open(wire(107, 1, 0L, 5L, byteArrayOf(1), inputKey)).error)
        assertEquals(MicRtpDecoder.Error.REORDERED, decoder.open(wire(107, 2, 0L, 4L, byteArrayOf(1), inputKey)).error)
        assertEquals(MicRtpDecoder.Error.REORDERED, decoder.open(wire(107, 1, 0L, 6L, byteArrayOf(1), inputKey)).error)
        assertNotNull(decoder.open(wire(107, 2, 0L, 6L, byteArrayOf(2), inputKey)).opened)
        assertEquals(0L, decoder.lostPackets)
    }

    @Test
    fun rejectsTruncatedAndInvalidFramingWithoutAdvancingState() {
        val decoder = MicRtpDecoder(107, inputKey)
        val valid = wire(107, 1, 0L, 1L, byteArrayOf(1, 2), inputKey)
        assertEquals(MicRtpDecoder.Error.MALFORMED, decoder.open(valid.copyOf(20)).error)
        assertEquals(MicRtpDecoder.Error.MALFORMED, decoder.open(ByteArray(40)).error)
        val tampered = valid.copyOf()
        tampered[12] = (tampered[12].toInt() xor 1).toByte()
        assertEquals(MicRtpDecoder.Error.AUTH_FAILED, decoder.open(tampered).error)
        assertNotNull(decoder.open(valid).opened)
    }

    @Test
    fun sequenceWrapsModulo65536() {
        val decoder = MicRtpDecoder(107, inputKey)
        assertNotNull(decoder.open(wire(107, 65535, 0L, 100L, byteArrayOf(1), inputKey)).opened)
        assertNotNull(decoder.open(wire(107, 0, 0L, 101L, byteArrayOf(2), inputKey)).opened)
        assertEquals(0L, decoder.lostPackets)
    }

    private fun wire(
        type: Int,
        sequence: Int,
        timestamp: Long,
        nonce: Long,
        payload: ByteArray,
        key: ByteArray,
        csrc: Int = 0,
        extensionWords: Int = 0,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(12)
                .order(ByteOrder.BIG_ENDIAN)
                .put(
                    (0x80 or (csrc and 0x0F) or (if (extensionWords > 0) 0x10 else 0x00)).toByte(),
                ).put((type and 0x7F).toByte())
                .putShort(sequence.toShort())
                .putInt(timestamp.toInt())
                .putInt(0x12345678)
                .array()
        val csrcBytes = ByteArray(csrc * 4) { (it + 1).toByte() }
        val extBytes =
            if (extensionWords > 0) {
                ByteBuffer
                    .allocate(4 + extensionWords * 4)
                    .putShort(0xBEDE.toShort())
                    .putShort(extensionWords.toShort())
                    .array()
            } else {
                ByteArray(0)
            }
        val aad = header.copyOfRange(4, 12)
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(nonce), payload, aad)
        val nonceLe =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(nonce)
                .array()
        return header + csrcBytes + extBytes + sealed + nonceLe
    }
}
