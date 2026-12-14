package com.mcarplay.app.video

/** avcC 读取 SPS 的前三个负载字节，PPS 不能只有 NAL 头，两者长度均为 16 位。任一重复参数异常都拒绝整组。 */
internal fun hasInvalidAvcCParameter(nals: List<ByteArray>): Boolean =
    nals.any { nal ->
        if (nal.isEmpty()) return@any true
        when (nal[0].toInt() and 0x1F) {
            7 -> nal.size !in 4..0xFFFF
            8 -> nal.size !in 2..0xFFFF
            else -> false
        }
    }

/**
 * One Annex B H.264 access unit supplied by a non-MediaCodec source.
 *
 * [sps]/[pps] 是源解析器缓存的最近参数集（不含起始码，可能未内联在 [data] 里）：
 * 中途切到转码时，后续 IDR 不一定再带 PPS，解码器只能靠它们起步。
 */
data class ExternalVideoFrame(
    val data: ByteArray,
    val keyFrame: Boolean,
    val timestampUs: Long,
    val sps: ByteArray? = null,
    val pps: ByteArray? = null,
) {
    // 只有解析器确认过的单个 type 1 NAL（4 字节起始码）可跳过切分。手工构造和 copy 均回退到完整切分。
    internal var singleNonIdrSlice = false
}

/**
 * Control interface for a video producer that does not expose a Surface.
 *
 * [requestKeyFrame] is invoked when the CarPlay receiver asks for an
 * immediate IDR. Implementations may return false when the source has no
 * equivalent control channel.
 */
interface ExternalVideoSource {
    fun requestKeyFrame(): Boolean
}
