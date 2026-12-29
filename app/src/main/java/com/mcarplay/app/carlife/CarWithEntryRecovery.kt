package com.mcarplay.app.carlife

import com.mcarplay.app.carlife.CarLifeChannelConnector.Failure
import com.mcarplay.app.carlife.CarLifeChannelConnector.Progress

/**
 * 正式会话和自检都在原 carlife-client 线程上补一次公开入口，避免旧 CarWith
 * 刚退出时吞掉新请求。只有正式后台连接才等待解锁。首口一通就退出这条恢复路径。
 */
internal class CarWithEntryRecovery(
    private val current: () -> Boolean,
    private val transportOpen: () -> Boolean,
    private val foreground: () -> Boolean,
    private val promptChanged: () -> Unit,
    private val log: (String) -> Unit,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val selfTest: Boolean = false,
) {
    @Volatile
    var waiting = false
        private set

    @Volatile
    var firstPortRefused = false
        private set

    @Volatile
    var checkSettings = false
        private set

    private var requestedAt: Long? = null
    private var retriedAt: Long? = null
    private var allowUnlockGrace = false
    private var closed = false

    /** 握手重试只属于正式会话，且不能和入口补请求叠加。 */
    fun handshakeRetryActive(): Boolean =
        !selfTest && retriedAt == null && !Thread.currentThread().isInterrupted && current() && transportOpen()

    fun canLaunchRetry(): Boolean = retriedAt == null && foreground() && canResume()

    private fun canResume(): Boolean {
        if (!current()) {
            disarm()
            return false
        }
        if (closed) return false
        if (!Thread.currentThread().isInterrupted && transportOpen()) return true
        // 视频线程会先停发送器再回调 onEnded。停止补入口，但让回调还能读到已发生的首口拒绝。
        closed = true
        checkSettings = false
        prompt(false)
        return false
    }

    private fun prompt(show: Boolean) {
        if (waiting == show) return
        waiting = show
        promptChanged()
    }

    fun failed(
        progress: Progress,
        background: Boolean,
        retry: () -> Boolean,
    ) {
        if (progress.lastFailedPort != CarLifeChannel.COMMAND.port ||
            progress.lastFailure != Failure.REFUSED ||
            progress.openedThisAttempt.isNotEmpty()
        ) {
            disarm()
            return
        }
        if (!canResume()) return
        firstPortRefused = true
        val start = requestedAt ?: now().also { requestedAt = it }
        val elapsed = now() - start
        if (elapsed >= STARTUP_MS) checkSettings = true
        if (retriedAt != null) return
        val waitForUnlock = background && !selfTest
        if (elapsed < (if (waitForUnlock) PROMPT_AFTER_MS else STARTUP_MS)) return
        if (!foreground()) {
            if (!waitForUnlock) return
            if (!waiting) log("CARWITH-ENTRY waiting_foreground")
            prompt(true)
            return
        }
        prompt(false)
        val retryAt = now()
        if (!canLaunchRetry() || !retry()) {
            if (canResume()) prompt(waitForUnlock)
            return
        }
        retriedAt = retryAt
        allowUnlockGrace = waitForUnlock
        val reason = if (waitForUnlock) "retry_foreground" else "retry_refused"
        log("CARWITH-ENTRY $reason elapsedMs=${retryAt - start} selfTest=$selfTest")
    }

    /** 原 25s 到期后不再轮询端口。回前台后先检查已有七口，仍拒绝才由 failed 补请求。 */
    fun extraListenerTime(): Long {
        if (!canResume()) return 0
        // 截止前刚补过入口，也应给 CarWith 冷启动留下时间，不能再追加整段等待。
        retriedAt?.let { return if (allowUnlockGrace) (it + STARTUP_MS - now()).coerceIn(0, STARTUP_MS) else 0 }
        if (!waiting) return 0
        val deadline = now() + UNLOCK_MS
        log("CARWITH-ENTRY await_unlock limitMs=$UNLOCK_MS")
        while (canResume()) {
            val remaining = deadline - now()
            if (remaining <= 0) return 0
            if (foreground()) return if (canResume()) STARTUP_MS else 0
            sleep(minOf(250L, remaining))
        }
        return 0
    }

    fun disarm() {
        firstPortRefused = false
        checkSettings = false
        closed = true
        prompt(false)
    }

    fun clearPrompt() = prompt(false)

    private companion object {
        const val PROMPT_AFTER_MS = 1_500L
        const val UNLOCK_MS = 20_000L
        const val STARTUP_MS = 5_000L
    }
}
