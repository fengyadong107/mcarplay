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
        var end = pcm.size
        val remaining get() = end - offset
    }

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var bytes = 0L
    private var lastMediaAt: Long? = null
    private var lastMediaReceivedNs: Long? = null
    private var promptDeadline: Long? = null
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
                promptDeadline = null
                lastMediaReceivedNs?.let { maxSourceGap = maxOf(maxSourceGap, receivedNs - it) }
                maxBridge = maxOf(maxBridge, now - receivedNs)
                lastMediaReceivedNs = receivedNs
                lastMediaAt = now
            } else if (promptDeadline != null) {
                promptDeadline = now + ExternalAudioPacer.FILL_AFTER_NANOS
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

    fun mediaStopped(
        frameBytes: Int,
        discardMusicTail: Boolean = true,
        now: Long = System.nanoTime(),
    ) {
        lock.withLock {
            lastMediaAt = null
            lastMediaReceivedNs = null
            lastInputAt = null
            if (discardMusicTail) trimMusicTail(frameBytes)
            // STOP 后允许提示稍晚到达。PAUSE 保留音乐，仅在未满帧里仍有提示时恢复收尾宽限。
            if (discardMusicTail || tailContainsPrompt(frameBytes)) {
                promptDeadline = now + ExternalAudioPacer.FILL_AFTER_NANOS
            }
        }
    }

    fun promptEnded(frameBytes: Int) {
        lock.withLock {
            if (promptDeadline != null) padPromptTail(frameBytes)
        }
    }

    private fun tailContainsPrompt(frameBytes: Int): Boolean {
        var tail = (bytes % frameBytes).toInt()
        val iterator = chunks.descendingIterator()
        while (tail > 0) {
            val chunk = iterator.next()
            if (!chunk.musicOnly) return true
            tail -= chunk.remaining
        }
        return false
    }

    // 整帧仍按原节拍发送。只清理末尾不足一帧内的纯音乐，保留提示和混音。
    private fun trimMusicTail(frameBytes: Int) {
        var tail = (bytes % frameBytes).toInt()
        val iterator = chunks.descendingIterator()
        while (tail > 0) {
            val chunk = iterator.next()
            val size = minOf(tail, chunk.remaining)
            if (chunk.musicOnly) {
                chunk.end -= size
                bytes -= size
                if (chunk.remaining == 0) iterator.remove()
            }
            tail -= size
        }
    }

    // 停止或断流后可能没有下一块音乐。只补齐已有提示或混音的尾帧，不额外占一个队列位置。
    private fun padPromptTail(frameBytes: Int) {
        val tail = (bytes % frameBytes).toInt()
        if (tail == 0) return
        val padding = frameBytes - tail
        val last = chunks.removeLast()
        val padded = ByteArray(last.remaining + padding)
        last.pcm.copyInto(padded, 0, last.offset, last.end)
        chunks.addLast(Chunk(padded, false, last.at))
        bytes += padding
        maxBytes = maxOf(maxBytes, bytes)
        available.signal()
    }

    fun clear() {
        lock.withLock {
            chunks.clear()
            bytes = 0
            promptDeadline = null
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
            val promptWait = if (bytes > 0 && bytes < frame.size) promptDeadline?.minus(now) else null
            if (promptWait != null && promptWait <= 0) padPromptTail(frame.size)
            val wasFilling = pacer.filling
            val step = pacer.next(now, bytes >= frame.size)
            // 仅在 MEDIA 意外断流的首个补帧清旧尾音。PAUSE/STOP 已单独处理，后续补帧保留新到的片段。
            if (step == ExternalAudioPacer.Step.Fill && !wasFilling && lastMediaAt != null) {
                trimMusicTail(frame.size)
                // 同 STOP 一样允许短提示独立收尾，音乐或混音恢复时由 offer 取消宽限。
                promptDeadline = now + ExternalAudioPacer.FILL_AFTER_NANOS
            }
            if (step is ExternalAudioPacer.Step.Wait && promptWait != null && promptWait > 0 && promptWait < step.nanos) {
                return ExternalAudioPacer.Step.Wait(promptWait)
            }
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
