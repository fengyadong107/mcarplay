package com.mcarplay.app.carlife

import com.mcarplay.app.carlife.CarLifeChannelConnector.Failure
import com.mcarplay.app.carlife.CarLifeChannelConnector.Progress

/**
 * 仅正式会话使用。入口已经在后台请求、首口一直被拒时，保留同一条 AirPlay 会话，
 * 让原 carlife-client 线程在解锁回到首页后补请求一次。任何部分接通都退出这一策略。
 */
internal class CarWithEntryRecovery(
    private val current: () -> Boolean,
    private val transportOpen: () -> Boolean,
    private val foreground: () -> Boolean,
    private val promptChanged: () -> Unit,
    private val log: (String) -> Unit,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    @Volatile
    var waiting = false
        private set

    @Volatile
    var firstPortRefused = false
        private set

    private var requestedAt: Long? = null
    private var retriedAt: Long? = null
    private var closed = false

    /** 首口一通即 disarm；握手重试仍须核对同一会话，且不能和回前台补请求叠加。 */
    fun handshakeRetryActive(): Boolean = retriedAt == null && !Thread.currentThread().isInterrupted && current() && transportOpen()

    private fun canResume(): Boolean {
        if (!current()) {
            disarm()
            return false
        }
        if (closed) return false
        if (!Thread.currentThread().isInterrupted && transportOpen()) return true
        // 视频线程会先停发送器再回调 onEnded。停止补入口，但让回调还能读到已发生的首口拒绝。
        closed = true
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
        if (!background || retriedAt != null) return
        val start = requestedAt ?: now().also { requestedAt = it }
        if (now() - start < PROMPT_AFTER_MS) return
        if (!foreground()) {
            if (!waiting) log("CARWITH-ENTRY waiting_foreground")
            prompt(true)
            return
        }
        prompt(false)
        val retryAt = now()
        if (!canResume()) return
        if (!foreground()) return prompt(true)
        if (!retry()) {
            if (canResume()) prompt(true)
            return
        }
        retriedAt = retryAt
        log("CARWITH-ENTRY retry_foreground elapsedMs=${retryAt - start}")
    }

    /** 原 25s 到期后不再轮询端口。回前台后先检查已有七口，仍拒绝才由 failed 补请求。 */
    fun extraListenerTime(): Long {
        if (!canResume()) return 0
        // 截止前刚补过入口，也应给 CarWith 冷启动留下时间，不能再追加整段等待。
        retriedAt?.let { return (it + STARTUP_MS - now()).coerceIn(0, STARTUP_MS) }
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
