package com.mcarplay.app.carmic

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

internal interface MicDecoder {
    val outputRateHz: Int

    fun decode(payload: ByteArray): ByteArray

    fun close()
}

/** 车机输入 PCM 是有符号 16 位大端单声道，转成 Android/9242 使用的小端。 */
internal class PcmMicDecoder(
    private val rateHz: Int,
) : MicDecoder {
    override val outputRateHz: Int get() = rateHz

    override fun decode(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size % 2 == 0) { "invalid PCM16 payload" }
        val out = payload.copyOf()
        var index = 0
        while (index < out.size) {
            val first = out[index]
            out[index] = out[index + 1]
            out[index + 1] = first
            index += 2
        }
        return out
    }

    override fun close() = Unit
}

/** Android MediaCodec Opus 解码：CarPlay 输入的 Opus 包为 20 ms 单声道，输出 48 kHz PCM16。 */
internal class OpusMicDecoder : MicDecoder {
    private val codec: MediaCodec
    private val bufferInfo = MediaCodec.BufferInfo()
    private var presentationTimeUs = 0L

    @Volatile
    override var outputRateHz: Int = 48_000
        private set

    private var closed = false

    init {
        codec = MediaCodec.createDecoderByType(MIME)
        val format = MediaFormat.createAudioFormat(MIME, 48_000, 1)
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead(48_000)))
        format.setByteBuffer("csd-1", littleEndianLong(0L))
        format.setByteBuffer("csd-2", littleEndianLong(80_000_000L))
        codec.configure(format, null, null, 0)
        codec.start()
    }

    override fun decode(payload: ByteArray): ByteArray {
        if (closed) return ByteArray(0)
        require(payload.isNotEmpty() && payload.size <= 4096) { "invalid Opus packet size" }
        val inputIndex = codec.dequeueInputBuffer(1_000)
        if (inputIndex < 0) return ByteArray(0)
        val input = codec.getInputBuffer(inputIndex)
        if (input == null || input.capacity() < payload.size) {
            codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
            error("Opus input buffer too small")
        }
        input.clear()
        input.put(payload)
        codec.queueInputBuffer(inputIndex, 0, payload.size, presentationTimeUs, 0)
        presentationTimeUs += 20_000
        var output: ByteArray? = null
        for (attempt in 0 until 16) {
            val index = codec.dequeueOutputBuffer(bufferInfo, 1_000)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                require(rate in 8_000..48_000 && channels == 1 && encoding == AudioFormat.ENCODING_PCM_16BIT) {
                    "unexpected Opus output format"
                }
                outputRateHz = rate
                continue
            }
            if (index < 0) error("Opus output dequeue failed ($index)")
            val size = bufferInfo.size
            val offset = bufferInfo.offset
            if (offset < 0 || size < 0 || size % 2 != 0 || size > 48_000) {
                codec.releaseOutputBuffer(index, false)
                error("Opus output bounds")
            }
            if (size > 0) {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null) {
                    val bytes = ByteArray(size)
                    buffer.position(offset)
                    buffer.get(bytes)
                    output = if (output == null) bytes else output + bytes
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
        return output ?: ByteArray(0)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS

        fun isSupported(): Boolean =
            runCatching {
                val format = MediaFormat.createAudioFormat(MIME, 48_000, 1)
                MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) != null
            }.getOrDefault(false)

        private fun littleEndianLong(value: Long): ByteBuffer =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(value)
                .also { it.flip() }

        private fun opusHead(rate: Int): ByteArray =
            byteArrayOf(
                'O'.code.toByte(),
                'p'.code.toByte(),
                'u'.code.toByte(),
                's'.code.toByte(),
                'H'.code.toByte(),
                'e'.code.toByte(),
                'a'.code.toByte(),
                'd'.code.toByte(),
                1,
                1,
                0,
                0,
            ) +
                ByteBuffer
                    .allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(rate)
                    .array() +
                byteArrayOf(0, 0, 0)
    }
}

internal object MicDecoderFactory {
    private val opusAvailability = AtomicReference<Boolean?>()

    fun create(profile: MicInputProfile): MicDecoder? =
        when (profile.codec) {
            MicInputCodec.PCM16 -> PcmMicDecoder(profile.decodeRateHz)
            MicInputCodec.OPUS -> runCatching { OpusMicDecoder() }.getOrNull()
        }

    fun opusSupported(): Boolean =
        opusAvailability.get() ?: synchronized(this) {
            opusAvailability.get() ?: OpusMicDecoder.isSupported().also { opusAvailability.set(it) }
        }
}
