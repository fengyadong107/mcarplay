package com.mcarplay.app.audio

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 混音块和独立提示都需保护，只有前者说明 MEDIA 仍在供给。 */
internal enum class ExternalPcmKind { MUSIC, MIXED, PROMPT }

/**
 * 单个发送线程消费，按整帧取样。包括拼帧余量在内的 PCM 一直留到 Send，避免 Skip 后
 * 老帧绕过队龄检查。锁内只做队列操作和拷贝，不编码、不发包、不写日志。
 */
internal class ExternalPcmQueue(
    private val sampleRate: Int,
) {
    private class Chunk(
        val pcm: ByteArray,
        val musicOnly: Boolean,
        val at: Long,
    ) {
        var offset = 0
        val remaining get() = pcm.size - offset
    }

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var bytes = 0L
    private var lastMediaAt: Long? = null
    private var lastMediaReceivedNs: Long? = null
    private var maxSourceGap = 0L
    private var maxBridge = 0L
    private var lastInputAt: Long? = null
    private var maxInputGap = 0L
    private var maxAge = 0L
    private var maxBytes = 0L
    private var staleBytes = 0L
    private var overflow = 0

    fun offer(
        pcm: ByteArray,
        kind: ExternalPcmKind,
        now: Long,
        receivedNs: Long = now,
    ) {
        val chunk = Chunk(pcm.copyOf(), kind == ExternalPcmKind.MUSIC, now)
        lock.withLock {
            lastInputAt?.let { maxInputGap = maxOf(maxInputGap, now - it) }
            lastInputAt = now
            if (kind != ExternalPcmKind.PROMPT) {
                lastMediaReceivedNs?.let { maxSourceGap = maxOf(maxSourceGap, receivedNs - it) }
                maxBridge = maxOf(maxBridge, now - receivedNs)
                lastMediaReceivedNs = receivedNs
                lastMediaAt = now
            }
            if (chunks.size == CAPACITY) {
                // 极端溢出时优先淘汰纯音乐。全为提示时保留已排队的提示，拒收新块。
                overflow++
                val oldestMusic = chunks.firstOrNull { it.musicOnly } ?: return
                chunks.remove(oldestMusic)
                bytes -= oldestMusic.remaining
            }
            chunks.addLast(chunk)
            bytes += pcm.size
            maxBytes = maxOf(maxBytes, bytes)
            available.signal()
        }
    }

    fun mediaStopped() {
        lock.withLock {
            lastMediaAt = null
            lastMediaReceivedNs = null
            lastInputAt = null
        }
    }

    fun clear() {
        lock.withLock {
            chunks.clear()
            bytes = 0
            lastMediaAt = null
            lastMediaReceivedNs = null
            lastInputAt = null
            available.signalAll()
        }
    }

    fun awaitFrame(
        frameBytes: Int,
        nanos: Long,
    ): Boolean =
        lock.withLock {
            if (bytes >= frameBytes) return true
            available.awaitNanos(nanos.coerceIn(1L, ExternalAudioPacer.IDLE_WAIT_NANOS)) > 0
        }

    fun next(
        pacer: ExternalAudioPacer,
        frame: ByteArray,
        now: Long,
    ): ExternalAudioPacer.Step =
        lock.withLock {
            val step = pacer.next(now, bytes >= frame.size)
            if (step == ExternalAudioPacer.Step.Send) {
                val age = now - chunks.first.at
                maxAge = maxOf(maxAge, age)
                // Send 已占用当前帧槽。只要下一槽也已到期，旧块仍要用于追发；
                // 提前裁剪会把提示移入过去的时隙，并让后续时隙无数据可发。
                if (age >= STALE_NS && durationMs(bytes) >= STALE_MS && pacer.deadline(pacer.slots) > now) {
                    trimMusic(now, frame.size)
                }
                var copied = 0
                while (copied < frame.size) {
                    val head = chunks.first
                    val size = minOf(frame.size - copied, head.remaining)
                    head.pcm.copyInto(frame, copied, head.offset, head.offset + size)
                    head.offset += size
                    copied += size
                    bytes -= size
                    if (head.remaining == 0) chunks.removeFirst()
                }
            }
            step
        }

    // 300ms 已超过正常 120ms 抖动宽限。只在仍有新音乐到达时向实时位置靠拢，
    // 留足宽限及本帧；遇到提示、混音或 STOP 立即停，不因单次 Skip 就清空队列。
    private fun trimMusic(
        now: Long,
        frameBytes: Int,
    ) {
        val latest = lastMediaAt ?: return
        if (now - latest > ExternalAudioPacer.FILL_AFTER_NANOS) return
        while (chunks.isNotEmpty()) {
            val head = chunks.first
            if (!head.musicOnly || now - head.at <= ExternalAudioPacer.FILL_AFTER_NANOS) break
            val remaining = bytes - head.remaining
            if (remaining < frameBytes || durationMs(remaining) < RESERVE_MS) break
            chunks.removeFirst()
            staleBytes += head.remaining
            bytes = remaining
        }
    }

    private fun durationMs(size: Long) = size * 1_000 / (AudioSender.CHANNELS * 2 * sampleRate)

    fun summary(): String =
        lock.withLock {
            val result =
                "sourceGapMaxMs=${maxSourceGap / MS} bridgeMaxMs=${maxBridge / MS} " +
                    "inputGapMaxMs=${maxInputGap / MS} queueMaxMs=${durationMs(maxBytes)} ageMaxMs=${maxAge / MS} " +
                    "staleDropMs=${durationMs(staleBytes)} overflowChunks=$overflow"
            maxInputGap = 0
            maxSourceGap = 0
            maxBridge = 0
            maxBytes = bytes
            maxAge = 0
            staleBytes = 0
            overflow = 0
            result
        }

    private companion object {
        const val CAPACITY = 64
        const val MS = 1_000_000L
        const val STALE_MS = 300L
        const val STALE_NS = STALE_MS * MS
        const val RESERVE_MS = ExternalAudioPacer.FILL_AFTER_NANOS / MS
    }
}
