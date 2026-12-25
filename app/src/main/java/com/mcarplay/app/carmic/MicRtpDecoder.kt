package com.mcarplay.app.carmic

import com.mcarplay.app.airplay.AirPlayCrypto

/**
 * 车机麦克风输入 RTP 包的认证与防重放。密钥必须用 Input 方向派生，AAD 为 RTP 头 [4,12)。
 * 只接受按序到达的有效包；认证通过后才推进序号与 nonce 状态。
 */
internal class MicRtpDecoder(
    private val streamType: Int,
    private val inputKey: ByteArray,
) {
    enum class Error { MALFORMED, AUTH_FAILED, DUPLICATE, REORDERED }

    class Opened(
        val sequence: Int,
        val timestamp: Long,
        val nonce: Long,
        val payload: ByteArray,
    )

    data class Result(
        val opened: Opened?,
        val error: Error?,
    )

    private var lastNonce: Long? = null
    private var lastSequence: Int? = null
    private var lost = 0L

    val lostPackets: Long get() = lost

    @Synchronized
    fun open(wire: ByteArray): Result {
        val header = headerLength(wire) ?: return Result(null, Error.MALFORMED)
        val end = wire.size - NONCE_LEN
        val cipherLength = end - header
        if (cipherLength < TAG_LEN || cipherLength > MAX_PAYLOAD) return Result(null, Error.MALFORMED)
        val nonce = readU64Le(wire, end)
        val aad = wire.copyOfRange(4, 12)
        val payload =
            runCatching {
                AirPlayCrypto.chachaOpen(
                    inputKey,
                    AirPlayCrypto.nonce64(nonce),
                    wire.copyOfRange(header, end),
                    aad,
                )
            }.getOrElse { return Result(null, Error.AUTH_FAILED) }
        val previousNonce = lastNonce
        if (previousNonce != null && java.lang.Long.compareUnsigned(nonce, previousNonce) <= 0) {
            return Result(null, if (nonce == previousNonce) Error.DUPLICATE else Error.REORDERED)
        }
        val sequence = ((wire[2].toInt() and 0xFF) shl 8) or (wire[3].toInt() and 0xFF)
        val previousSequence = lastSequence
        if (previousSequence != null) {
            val delta = (sequence - previousSequence) and 0xFFFF
            if (delta == 0 || delta >= 0x8000) return Result(null, Error.REORDERED)
            lost += delta - 1
        }
        lastNonce = nonce
        lastSequence = sequence
        val timestamp =
            ((wire[4].toLong() and 0xFF) shl 24) or
                ((wire[5].toLong() and 0xFF) shl 16) or
                ((wire[6].toLong() and 0xFF) shl 8) or
                (wire[7].toLong() and 0xFF)
        return Result(Opened(sequence, timestamp, nonce, payload), null)
    }

    private fun headerLength(wire: ByteArray): Int? {
        if (wire.size < RTP_HEADER_LEN + TAG_LEN + NONCE_LEN || wire.size > MAX_WIRE) return null
        if ((wire[0].toInt() and 0xE0) != 0x80) return null
        if ((wire[1].toInt() and 0x7F) != streamType) return null
        var header = RTP_HEADER_LEN + (wire[0].toInt() and 0x0F) * 4
        if (header > wire.size) return null
        if ((wire[0].toInt() and 0x10) != 0) {
            if (header + 4 > wire.size) return null
            val words = ((wire[header + 2].toInt() and 0xFF) shl 8) or (wire[header + 3].toInt() and 0xFF)
            header += 4 + words * 4
            if (header > wire.size) return null
        }
        return header
    }

    private fun readU64Le(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
        }
        return value
    }

    companion object {
        private const val RTP_HEADER_LEN = 12
        private const val TAG_LEN = 16
        private const val NONCE_LEN = 8
        private const val MAX_WIRE = 8192
        private const val MAX_PAYLOAD = 4112

        fun deriveInputKey(
            sharedSecret: ByteArray,
            connectionId: Long,
        ): ByteArray =
            AirPlayCrypto.hkdfSha512(
                sharedSecret,
                "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
                "DataStream-Input-Encryption-Key".toByteArray(Charsets.US_ASCII),
                32,
            )
    }
}
