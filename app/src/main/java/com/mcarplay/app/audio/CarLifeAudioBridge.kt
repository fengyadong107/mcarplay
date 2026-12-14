package com.mcarplay.app.audio

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges CarLife's native PCM into an already-negotiated CarPlay audio
 * stream. The queue decouples CarLife's socket thread from RTP pacing.
 */
class CarLifeAudioBridge(
    private val sender: AudioSender,
    private val targetSampleRate: Int,
    private val ducking: AudioDuckingConfig = AudioDuckingConfig(),
    private val log: (String) -> Unit,
) {
    private class Pending(
        val channel: CarLifeChannel,
        val event: CarLifeAudioEvent,
        val receivedNs: Long = System.nanoTime(),
    )

    private val queue = LinkedBlockingQueue<Pending>(QUEUE_LIMIT)
    private val running = AtomicBoolean(false)
    private var stopped = false
    private var thread: Thread? = null
    private var accepted = 0L
    private var dropped = 0L

    /** 最近一次收到 CarWith 媒体 PCM 的时刻（uptimeMillis）；0 = 本次会话尚未播放。 */
    @Volatile
    var lastMediaPcmAtMs: Long = 0L
        private set

    /**
     * 最近一次收到 MEDIA 通道 INIT 的时刻（uptimeMillis）；0 = 本次会话尚未初始化。
     * 媒体开始硬按键在 INIT 之前会被 CarWith 静默拒绝（2026-11-27 07:43 实测），自动起播据此等待。
     */
    @Volatile
    var mediaInitAtMs: Long = 0L
        private set

    /** 发送端由会话在启动桥之前初始化。初始化期间若已断开，不再启动消费线程。 */
    @Synchronized
    fun start(): Boolean {
        if (stopped || !sender.isRunning) return false
        if (!running.compareAndSet(false, true)) return true
        val worker =
            Thread(
                {
                    try {
                        while (running.get() && sender.isRunning) {
                            val next = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                            if (next == null) {
                                // 音乐停发但没有 STOP 时，靠空闲轮询把等待中的提示放出去。
                                flushPrompts()
                                continue
                            }
                            route(next.channel, next.event, next.receivedNs)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } finally {
                        running.set(false)
                        mixer.reset()
                        sender.stopExternalSource()
                    }
                },
                "carlife-audio-bridge",
            )
        worker.isDaemon = true
        thread = worker
        worker.start()
        return true
    }

    /** 会话中调整提示期间的音乐压低幅度；由工作线程在下一次处理时应用。 */
    fun setDuckDb(duckDb: Float) {
        pendingDuckDb.set(duckDb)
    }

    fun submit(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
    ) {
        if (!running.get()) return
        val pending = Pending(channel, event)
        if (!queue.offer(pending)) {
            queue.poll()
            dropped++
            queue.offer(pending)
        }
    }

    private val converters = mutableMapOf<CarLifeChannel, PcmResampler>()
    private val mixer = AudioDuckingMixer<CarLifeChannel>(targetSampleRate, ducking)
    private var duckingLogged = false

    private val pendingDuckDb = AtomicReference<Float?>()

    /**
     * 9240 音乐直接混音输出；9241 导航 TTS、9242 语音提示进入提示缓存，由 [AudioDuckingMixer]
     * 在音乐淡到目标增益后叠加，或在音乐静止时单独输出。旧实现在提示后 500ms 内整段丢弃
     * 音乐 PCM，听感是「导航一来音乐就断」，且提示结束后的音乐片段被截掉。
     */
    private fun route(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
        receivedNs: Long,
    ) {
        applyPendingDuckDb()
        if (event !is CarLifeAudioEvent.Pcm) {
            converters.remove(channel)
            if (channel == CarLifeChannel.MEDIA && event is CarLifeAudioEvent.Init) {
                mediaInitAtMs = android.os.SystemClock.uptimeMillis()
            }
            if (event is CarLifeAudioEvent.Stop && channel == CarLifeChannel.MEDIA) {
                mixer.mediaStopped()
                sender.externalMediaStopped()
            }
            flushPrompts()
            return
        }
        if (channel == CarLifeChannel.MEDIA) lastMediaPcmAtMs = android.os.SystemClock.uptimeMillis()
        val converter =
            converters[channel]?.takeIf { it.sourceRate == event.sampleRate && it.sourceChannels == event.channels }
                ?: PcmResampler(event.sampleRate, event.channels, targetSampleRate).also {
                    converters[channel] = it
                    log("AUDIO: ${channel.name} PCM ${event.sampleRate}Hz/${event.channels}ch → ${targetSampleRate}Hz/2ch")
                }
        val pcm = converter.convert(event.littleEndian)
        if (pcm.isEmpty()) return
        if (channel == CarLifeChannel.MEDIA) {
            val output = mixer.media(pcm)
            sender.submitExternalPcm(output, mixer.lastMediaKind, receivedNs)
            logDuckingChange()
        } else {
            mixer.prompt(channel, pcm)
            flushPrompts()
        }
        accepted++
        if (accepted == 1L || accepted % LOG_EVERY == 0L) {
            log(
                "AUDIO: CarWith 原生 PCM 接入 #$accepted ${pcm.size}B nonzero=${pcm.any { it != 0.toByte() }} dropped=$dropped " +
                    "promptDropped=${mixer.droppedPromptFrames} clipped=${mixer.clippedSamples}",
            )
        }
    }

    /** 音乐未在播放时把缓存的提示单独发出；同时记录压低状态的切换。 */
    private fun flushPrompts() {
        applyPendingDuckDb()
        sender.submitExternalPcm(mixer.drain())
        logDuckingChange()
    }

    private fun applyPendingDuckDb() {
        val duckDb = pendingDuckDb.getAndSet(null) ?: return
        if (duckDb == mixer.config.duckDb) return
        mixer.setDuckDb(duckDb)
        log("AUDIO: 导航时音乐音量改为 ${duckDb}dB（会话中生效）")
    }

    private fun logDuckingChange() {
        val active = mixer.ducking
        if (active == duckingLogged) return
        duckingLogged = active
        log(
            if (active) {
                "AUDIO: 提示音开始，音乐压低到 ${mixer.config.duckDb}dB（淡出 ${ducking.attackMs}ms）"
            } else {
                "AUDIO: 提示音结束，音乐淡回原音量（${ducking.releaseMs}ms）"
            },
        )
    }

    @Synchronized
    fun stop() {
        stopped = true
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    private companion object {
        const val QUEUE_LIMIT = 64
        const val POLL_MILLIS = 20L
        const val LOG_EVERY = 2_000L
    }
}
