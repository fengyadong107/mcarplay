package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeSession
import java.util.concurrent.atomic.AtomicBoolean

/** 单轮 C100。先占用原 VOICE 写线程，再请求车机开麦。撤销不等待网络释放。 */
internal class LiveMicUplink(
    private val owner: CarLifeSession,
    private val requestedAtMs: Long,
    private val nowMs: () -> Long,
    private val authorized: () -> Boolean,
) {
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var writer: MicVoiceWriter? = null

    @Volatile
    private var firstWriteMs = -1L

    private fun canSend(): Boolean = !stopped.get() && nowMs() - requestedAtMs < MAX_DURATION_MS && authorized()

    fun open(): Boolean {
        if (!canSend()) return false
        // 此处仍是本地准备，原 VOICE 已关时不能让上层误以为车机可能已接受 SETUP。
        val opened =
            try {
                owner.openVoiceMicWriter(
                    authorized = ::canSend,
                    onFirstPcmSent = { firstWriteMs = nowMs() - requestedAtMs },
                ) ?: return false
            } catch (_: Exception) {
                return false
            }
        writer = opened
        // 打开期间也允许用户停麦，此时 stop() 可能尚未看到 writer。
        if (canSend()) return true
        stop()
        return false
    }

    fun offer(pcm: ByteArray): Boolean = canSend() && writer?.offerPcm(pcm) == true

    fun stop() {
        stopped.set(true)
        writer?.close()
    }

    fun finish(): Boolean {
        stop()
        val opened = writer ?: return true
        val done = runCatching { opened.awaitStopped(MicVoiceWriter.WRITE_TIMEOUT_MS + 500L) }.getOrDefault(false)
        owner.clearVoiceMicWriter(opened)
        return done
    }

    fun hasSentAudio(): Boolean = writer?.let { it.sentFrames() > 0 && !it.hasFailed() } == true

    fun stats(): String = "firstWriteMs=$firstWriteMs " + (writer?.statsSummary() ?: "frames=0 writer=not-opened")

    companion object {
        const val MAX_DURATION_MS = 30_000L
        const val FIRST_PCM_MS = 1_500L
    }
}
