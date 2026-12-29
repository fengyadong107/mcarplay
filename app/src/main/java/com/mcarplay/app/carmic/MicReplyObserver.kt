package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel

/** 只统计识别请求和停麦后的音频活动。非零 PCM 可能是音乐，UDP 包也可能是补静音，均不能证明车机播出了回复。 */
internal class MicReplyObserver(
    private val log: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile
    private var active: Phase? = null

    val observing: Boolean get() = active != null
    val afterStopRound: Long? get() = active?.takeIf { it.afterStop }?.round

    fun begin(
        round: Long,
        mode: CarMicExperiment,
    ) {
        val now = nowMs()
        val next = if (mode.isInjection || mode == CarMicExperiment.C_100) Phase(round, mode, now) else null
        val previous = synchronized(this) { active.also { active = next } }
        previous?.report(now, "next")
    }

    fun onAudio(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
        phoneOwnsAudio: Boolean?,
        senderRunning: Boolean,
    ) {
        val phase = active ?: return
        val counts = phase.channels[channel] ?: return
        val now = nowMs()
        val nonzero = event is CarLifeAudioEvent.Pcm && event.littleEndian.any { it != 0.toByte() }
        synchronized(this) {
            if (active !== phase || now >= phase.deadline) return
            when (event) {
                is CarLifeAudioEvent.Init -> counts.init++
                is CarLifeAudioEvent.Stop -> counts.stop++
                is CarLifeAudioEvent.Pcm -> {
                    if (counts.pcm++ == 0) counts.firstPcmMs = now - phase.start
                    when (phoneOwnsAudio) {
                        true -> counts.phone++
                        false -> counts.car++
                        null -> counts.unknown++
                    }
                    if (senderRunning) counts.running++
                    if (nonzero) {
                        if (counts.nonzero++ == 0) counts.firstNonzeroMs = now - phase.start
                        if (phoneOwnsAudio == true && senderRunning) counts.nonzeroPhoneRunning++
                    }
                }
            }
        }
    }

    fun onPacketSent() {
        val phase = active ?: return
        val now = nowMs()
        synchronized(this) {
            if (active !== phase || now >= phase.deadline) return
            if (phase.packets++ == 0) phase.firstUdpMs = now - phase.start
        }
    }

    fun onIgnoredRecognition(
        atMs: Long,
        round: Long,
    ) {
        synchronized(this) {
            val phase = active ?: return
            if (!phase.afterStop || phase.round != round || atMs < phase.start || atMs >= phase.deadline) return
            val elapsed = atMs - phase.start
            if (phase.ignoredRequests++ == 0 || elapsed < phase.firstIgnoredRequestMs) phase.firstIgnoredRequestMs = elapsed
        }
    }

    fun onCaptureStopped(round: Long) = markStop(round, finished = false)

    /** C100 停麦至释放完成期间的事件也属于停麦后。A1 写完时直接以结束作为分界。 */
    fun end(round: Long) = markStop(round, finished = true)

    private fun markStop(
        round: Long,
        finished: Boolean,
    ) {
        val now = nowMs()
        val previous =
            synchronized(this) {
                val current = active?.takeIf { it.round == round } ?: return
                if (!current.afterStop) active = Phase(round, current.mode, now, afterStop = true)
                if (finished) active?.let { it.deadline = minOf(it.deadline, now + WINDOW_MS) }
                current.takeUnless { it.afterStop }
            }
        previous?.report(now, "stop")
    }

    fun tick() = close(onlyExpired = true)

    /** 最后一项反馈可能立即触发报告导出，先结算该轮已观察到的停麦后音频。 */
    fun feedbackComplete(round: Long) = close(feedbackRound = round)

    fun reset() = close()

    private fun close(
        onlyExpired: Boolean = false,
        feedbackRound: Long? = null,
    ) {
        val now = nowMs()
        val previous =
            synchronized(this) {
                val current = active ?: return
                if (onlyExpired && now < current.deadline) return
                if (feedbackRound != null && (current.round != feedbackRound || !current.afterStop)) return
                active = null
                current
            }
        val reason =
            when {
                now >= previous.deadline -> "window"
                feedbackRound != null -> "feedback"
                else -> "reset"
            }
        previous.report(now, reason)
    }

    private fun Phase.report(
        now: Long,
        reason: String,
    ) {
        val summary = channels.entries.joinToString(" ") { (channel, counts) -> "$channel{$counts}" }
        val overlap =
            if (afterStop) {
                " possibleOverlap=${ignoredRequests > 0} ignoredRequests=$ignoredRequests firstIgnoredRequestMs=$firstIgnoredRequestMs"
            } else {
                ""
            }
        log(
            "CAR-MIC: MIC_REPLY_AUDIO round=$round mode=$mode phase=${if (afterStop) "after-stop" else "request"} " +
                "reason=$reason elapsedMs=${minOf(now, deadline) - start} udpPackets=$packets firstUdpMs=$firstUdpMs $summary$overlap",
        )
    }

    private class Phase(
        val round: Long,
        val mode: CarMicExperiment,
        val start: Long,
        val afterStop: Boolean = false,
    ) {
        var deadline = Long.MAX_VALUE
        var packets = 0
        var firstUdpMs = -1L
        var ignoredRequests = 0
        var firstIgnoredRequestMs = -1L
        val channels = mapOf(CarLifeChannel.MEDIA to Counts(), CarLifeChannel.TTS to Counts(), CarLifeChannel.VOICE to Counts())
    }

    private class Counts {
        var init = 0
        var stop = 0
        var pcm = 0
        var nonzero = 0
        var firstPcmMs = -1L
        var firstNonzeroMs = -1L
        var phone = 0
        var car = 0
        var unknown = 0
        var running = 0
        var nonzeroPhoneRunning = 0

        override fun toString(): String =
            "init=$init stop=$stop pcm=$pcm nonzero=$nonzero firstPcmMs=$firstPcmMs firstNonzeroMs=$firstNonzeroMs " +
                "phone=$phone car=$car unknown=$unknown running=$running nonzeroPhoneRunning=$nonzeroPhoneRunning"
    }

    companion object {
        const val WINDOW_MS = 5_000L
    }
}
