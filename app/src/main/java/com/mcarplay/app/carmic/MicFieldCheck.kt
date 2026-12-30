package com.mcarplay.app.carmic

import androidx.annotation.StringRes
import com.mcarplay.app.R
import com.mcarplay.app.carlife.CarLifeSessionLease

/** 只保留本次验证的进度、点选结果和重连对照。页面推进本身不改变授权。 */
internal class MicFieldCheck(
    private val log: (String) -> Unit,
) {
    enum class Step(
        @StringRes val task: Int,
        @StringRes val hint: Int,
    ) {
        UNAUTHORIZED(R.string.mic_check_prompt, R.string.mic_check_prompt_hint),
        SCREEN_WEATHER(R.string.mic_check_weather, R.string.mic_check_screen_hint),
        SCREEN_TIME(R.string.mic_check_time, R.string.mic_check_screen_hint),
        SCREEN_MATH(R.string.mic_check_math, R.string.mic_check_screen_hint),
        WHEEL_SHORT(R.string.mic_check_short, R.string.mic_check_wheel_hint),
        WHEEL_2S(R.string.mic_check_2s, R.string.mic_check_wheel_hint),
        WHEEL_4S(R.string.mic_check_4s, R.string.mic_check_wheel_hint),
        SCREEN_OFF(R.string.mic_check_off, R.string.mic_check_off_hint),
        SCREEN_ON(R.string.mic_check_on, R.string.mic_check_screen_hint),
        RECONNECT(R.string.mic_check_reconnected, R.string.mic_check_screen_hint),
    }

    enum class Answer(
        @StringRes val label: Int,
    ) {
        HINT_ONCE(R.string.mic_check_hint_once),
        NO_HINT(R.string.mic_check_no_hint),
        HINT_REPEATED(R.string.mic_check_hint_repeated),
        ENABLE_FAILED(R.string.mic_check_enable_failed),
        OK(R.string.mic_check_ok),
        NO_REPLY(R.string.mic_check_no_reply),
        NOT_RECOGNIZED(R.string.mic_check_not_recognized),
        STILL_CAPTURING(R.string.mic_check_still_capturing),
        STILL_RECOGNIZED(R.string.mic_check_still_recognized),
        NO_UI(R.string.mic_check_no_ui),
        NO_STANDBY(R.string.mic_check_no_standby),
        INTERRUPTED(R.string.mic_check_interrupted),
        MANUAL(R.string.mic_check_manual),
        UNVERIFIED(R.string.mic_check_unverified),
        RECONNECT_FAILED(R.string.mic_check_reconnect_failed),
        SKIPPED(R.string.mic_check_skip),
    }

    enum class Phase { ASK, ENABLE, DISABLE, STOPPING, WARNING, OFFLINE, RECONNECT, NOT_SAVED, UNVERIFIED, MANUAL, WAIT_AUTO, INTERRUPTED }

    class State(
        val lease: CarLifeSessionLease?,
        val binding: String? = null,
        val remembered: Boolean = false,
        val automatic: Boolean = false,
        val enabled: Boolean = false,
        val stopping: Boolean = false,
        val warning: Boolean = false,
    )

    class Page(
        val step: Step,
    ) {
        fun answers(phase: Phase): List<Answer> =
            when (phase) {
                Phase.ASK ->
                    when (step) {
                        Step.UNAUTHORIZED -> listOf(Answer.HINT_ONCE, Answer.NO_HINT, Answer.HINT_REPEATED, Answer.STILL_CAPTURING)
                        Step.SCREEN_OFF -> listOf(Answer.NOT_RECOGNIZED, Answer.STILL_CAPTURING, Answer.STILL_RECOGNIZED, Answer.NO_UI)
                        else -> listOf(Answer.OK, Answer.NO_REPLY, Answer.NOT_RECOGNIZED, Answer.NO_UI)
                    }
                Phase.ENABLE -> listOf(Answer.ENABLE_FAILED)
                Phase.WAIT_AUTO -> listOf(Answer.NO_STANDBY)
                Phase.INTERRUPTED -> listOf(Answer.INTERRUPTED)
                Phase.MANUAL -> listOf(Answer.MANUAL)
                Phase.UNVERIFIED -> listOf(Answer.UNVERIFIED)
                Phase.OFFLINE -> if (step == Step.RECONNECT) listOf(Answer.RECONNECT_FAILED) else emptyList()
                else -> emptyList()
            }
    }

    private val results = mutableListOf<Answer>()
    private var originalLease: CarLifeSessionLease? = null
    private var readyLease: CarLifeSessionLease? = null
    private var originalBinding: String? = null
    private var awaitingReturn = false
    private var nextTapMs = 0L
    var current: Page? = null
        private set
    val inProgress: Boolean get() = current != null

    // 每次恢复都换一个页面实例，旧窗口的延迟点击即使题号相同也无效。
    fun resume(): Page {
        awaitingReturn = false
        return Page(current?.step ?: Step.UNAUTHORIZED).also { current = it }
    }

    fun phase(
        page: Page,
        state: State,
    ): Phase {
        if (state.warning) return Phase.WARNING
        if (state.stopping) return Phase.STOPPING
        if (state.lease == null) return Phase.OFFLINE
        return when (page.step) {
            Step.UNAUTHORIZED, Step.SCREEN_OFF -> if (state.enabled) Phase.DISABLE else Phase.ASK
            Step.RECONNECT ->
                when {
                    originalBinding == null || originalLease == null -> Phase.NOT_SAVED
                    state.binding != originalBinding -> Phase.UNVERIFIED
                    state.lease === originalLease -> if (state.remembered) Phase.RECONNECT else Phase.NOT_SAVED
                    state.enabled && !state.automatic -> Phase.MANUAL
                    !state.remembered -> Phase.NOT_SAVED
                    !state.enabled -> if (state.automatic) Phase.INTERRUPTED else Phase.WAIT_AUTO
                    else -> Phase.ASK
                }
            else -> {
                // 试说失败或通话打断会撤销授权。保留本题曾到达待命的事实，避免要求重开才能反馈。
                if (page === current && state.enabled) readyLease = state.lease
                when {
                    state.enabled -> Phase.ASK
                    state.lease === readyLease -> Phase.INTERRUPTED
                    else -> Phase.ENABLE
                }
            }
        }
    }

    fun beginReconnect(
        page: Page,
        state: State,
    ): Boolean {
        if (page !== current || phase(page, state) != Phase.RECONNECT || awaitingReturn) return false
        awaitingReturn = true
        return true
    }

    fun shouldResume(lease: CarLifeSessionLease?): Boolean = awaitingReturn && lease != null && lease !== originalLease

    fun canAct(
        page: Page,
        nowMs: Long,
    ): Boolean = page === current && nowMs >= nextTapMs

    fun onControlsChanged(nowMs: Long) {
        nextTapMs = nowMs + 500L
    }

    fun record(
        page: Page,
        answer: Answer?,
        nowMs: Long,
        state: State,
    ): Boolean {
        if (!canAct(page, nowMs)) return false
        if (answer != null && answer != Answer.SKIPPED && answer !in page.answers(phase(page, state))) return false
        onControlsChanged(nowMs)
        readyLease = null
        if (answer != null) {
            results.add(answer)
            log("CAR-MIC: MIC_CHECK step=${results.size} item=${page.step.name.lowercase()} result=${answer.name.lowercase()}")
            if (page.step == Step.SCREEN_ON && state.enabled && state.remembered && !state.binding.isNullOrBlank()) {
                originalLease = state.lease
                originalBinding = state.binding
            }
        }
        current = if (answer == null) null else Step.entries.getOrNull(results.size)?.let(::Page)
        if (current == null) {
            // 重连可能挤掉报告开头的逐步日志。只重述固定选项，不写入车机身份。
            val skipped = results.count { it == Answer.SKIPPED }
            val event = if (answer == null) "ended" else "finished"
            val summary = results.mapIndexed { i, value -> "${Step.entries[i].name.lowercase()}=${value.name.lowercase()}" }
            log(
                "CAR-MIC: MIC_CHECK event=$event completed=${results.size} answered=${results.size - skipped} skipped=$skipped" +
                    if (summary.isEmpty()) "" else " " + summary.joinToString(" "),
            )
            originalLease = null
            originalBinding = null
            awaitingReturn = false
            results.clear()
        }
        return true
    }
}
