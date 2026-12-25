package com.mcarplay.app.carmic

/** 读取随调试包内置的固定短句 WAV（16 kHz 单声道 PCM16），不读取外部文件。 */
internal object MicWav {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_PHRASE_BYTES = 3 * 16000 * 2

    fun pcm16Mono16k(
        bytes: ByteArray,
        maxBytes: Int = MAX_PHRASE_BYTES,
    ): ByteArray? {
        if (bytes.size < 44 || bytes.size > MAX_BYTES || !tag(bytes, 0, "RIFF") || !tag(bytes, 8, "WAVE")) return null
        var offset = 12
        var formatOk = false
        var pcm: ByteArray? = null
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = readU32Le(bytes, offset + 4)
            val body = offset + 8
            if (size < 0 || body + size > bytes.size) return null
            when (id) {
                "fmt " -> {
                    if (size < 16) return null
                    val audioFormat = readU16Le(bytes, body)
                    val channels = readU16Le(bytes, body + 2)
                    val sampleRate = readU32Le(bytes, body + 4)
                    val bits = readU16Le(bytes, body + 14)
                    if (audioFormat != 1 || channels != 1 || sampleRate != 16_000 || bits != 16) return null
                    formatOk = true
                }

                "data" -> pcm = bytes.copyOfRange(body, body + size)
            }
            offset = body + size + (size and 1)
        }
        if (!formatOk) return null
        val data = pcm ?: return null
        val limit = minOf(data.size, maxBytes) and 1.inv()
        return if (limit <= 0) null else data.copyOf(limit)
    }

    private fun tag(
        bytes: ByteArray,
        offset: Int,
        value: String,
    ): Boolean = offset + value.length <= bytes.size && String(bytes, offset, value.length, Charsets.US_ASCII) == value

    private fun readU16Le(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
