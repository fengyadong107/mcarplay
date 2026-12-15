package com.mcarplay.app.media

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 每个 CarLife 会话独立等待一次起播。只有 MEDIA 可以确认播放，导航提示不能唤醒起播。 */
internal class CarWithAutoPlay(
    private val mediaTimeoutMs: Long = 60_000L,
    private val naturalStartMs: Long = 100L,
    private val retryMs: Long = 5_000L,
) {
    private val videoReady = CountDownLatch(1)
    private val mediaReady = CountDownLatch(1)
    private val playing = CountDownLatch(1)

    @Volatile
    private var stopped = false

    private var deadlineMs: Long? = null
    private var claimed = false

    val needsStart: Boolean get() = !stopped && playing.count != 0L

    @Synchronized
    fun arm(deadlineMs: Long) {
        if (!claimed && !stopped) this.deadlineMs = deadlineMs
    }

    /** 连接时、用户中途开声和仲裁重试共用。音频桥启动成功后最多消费一次。 */
    @Synchronized
    fun claim(): Long? {
        val deadline = deadlineMs ?: return null
        if (claimed || stopped) return null
        claimed = true
        return deadline
    }

    fun onVideoReady() = videoReady.countDown()

    fun awaitVideoReady(timeoutMs: Long): Boolean = videoReady.await(timeoutMs, TimeUnit.MILLISECONDS) && !stopped

    fun onMediaInit() = mediaReady.countDown()

    fun onMediaPcm() {
        if (playing.count == 0L) return
        playing.countDown()
        mediaReady.countDown()
    }

    @Synchronized
    fun stop() {
        stopped = true
        videoReady.countDown()
        mediaReady.countDown()
        playing.countDown()
    }

    /** 仅在后台调用。冷启动时视频就绪后曾等 37 秒才见 MEDIA INIT，期间发键无效。 */
    fun start(
        isCurrent: () -> Boolean,
        sendStartKey: () -> Boolean,
        log: (String) -> Unit,
    ) {
        fun active(): Boolean = isCurrent() && !stopped
        if (!active()) return
        val ready = mediaReady.await(mediaTimeoutMs, TimeUnit.MILLISECONDS)
        if (!active()) return
        if (!ready && playing.count != 0L) {
            log("AUTO-PLAY: CarWith MEDIA 通道未就绪，跳过自动起播")
            return
        }
        // 12 月 15 日四轮 INIT 后 6–12ms 已有原生 PCM。留一点时间给 CarWith 自行恢复。
        playing.await(naturalStartMs, TimeUnit.MILLISECONDS)
        var attempts = 0
        while (attempts < 3 && active() && needsStart) {
            if (!sendStartKey()) break
            attempts++
            log("AUTO-PLAY: 已发送 CarWith 媒体开始键，等待媒体 PCM（第 $attempts 次）")
            playing.await(retryMs, TimeUnit.MILLISECONDS)
        }
        if (!active()) return
        when {
            playing.count != 0L -> log("AUTO-PLAY: 未能自动起播（可在车机上手动点播放键）")
            attempts == 0 -> log("AUTO-PLAY: CarWith 媒体已在播放，跳过")
            else -> log("AUTO-PLAY: CarWith 媒体已起播（媒体开始键）")
        }
    }
}
