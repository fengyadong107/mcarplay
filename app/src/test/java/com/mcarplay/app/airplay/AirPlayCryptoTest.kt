package com.mcarplay.app.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AirPlayCryptoTest {
    private val key = ByteArray(32) { (it * 13).toByte() }

    @Test
    fun sealingIntoReusedStorageMatchesIndependentFramesWithoutTouchingTheTail() {
        val output = ByteArray(8_192 + 16)
        for ((index, size) in listOf(8_192, 1, 65, 0, 64, 63).withIndex()) {
            val nonce = AirPlayCrypto.nonce64(index.toLong())
            val aad = ByteArray(128) { (index + it).toByte() }
            val plain = ByteArray(size) { (index - it).toByte() }
            val original = plain.copyOf()
            val expected = AirPlayCrypto.chachaSeal(key, nonce, plain, aad)
            val before = output.copyOf()
            val count = AirPlayCrypto.chachaSealInto(key, nonce, plain, aad, output)
            assertEquals(size + 16, count)
            assertArrayEquals(expected, output.copyOf(count))
            assertArrayEquals(before.copyOfRange(count, before.size), output.copyOfRange(count, output.size))
            assertArrayEquals(original, plain)
        }
    }

    @Test
    fun shortOrAliasedStorageFailsBeforeAnyWrite() {
        val output = ByteArray(128) { 0x55 }
        val before = output.copyOf()
        val nonce = AirPlayCrypto.nonce64(0)
        assertThrows(IllegalArgumentException::class.java) {
            AirPlayCrypto.chachaSealInto(key, nonce, ByteArray(113), ByteArray(128), output)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AirPlayCrypto.chachaSealInto(key, nonce, ByteArray(16), output, output)
        }
        assertArrayEquals(before, output)
    }
}
