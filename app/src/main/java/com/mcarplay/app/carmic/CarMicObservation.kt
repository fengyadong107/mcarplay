package com.mcarplay.app.carmic

internal data class MicQuestion(
    val key: String,
    val prompt: String,
    val options: List<Pair<String, String>>,
)

internal data class CarMicObservation(
    val round: Long,
    val mode: CarMicExperiment,
    val summary: String,
    val questions: List<MicQuestion>,
    val readyAtMs: Long,
    val nextIndex: Int = 0,
)

/** 由实验控制器保留，页面重建时只恢复待答项，绝不恢复授权或收音。 */
internal class CarMicObservations(
    private val log: (String) -> Unit,
    private val elapsedMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    @Volatile
    var pending: CarMicObservation? = null
        private set

    @Synchronized
    fun completed(
        round: Long,
        mode: CarMicExperiment,
        usable: Boolean,
        reason: String,
        releaseWarning: Boolean = false,
    ) {
        if (mode !in CarMicExperiment.legacyFeedbackModes) return
        val valid = usable && !releaseWarning
        val summary =
            when {
                releaseWarning -> "未确认停麦，请断开投屏并检查车机。"
                !valid -> interruptionSummary(reason)
                mode.isImmediateInput -> "已收到车机音频并停麦。本轮只收音，不识别。"
                mode.isInjection -> "已发送「${mode.phraseText}」，请等车机响应后选择。"
                else -> "已发送车机麦克风音频并停麦，请按实际体验选择。"
            }
        val questions =
            when {
                !valid -> listOf(interruption)
                mode.isImmediateInput -> listOf(capture)
                else -> listOf(recognition, reply)
            }
        pending = CarMicObservation(round, mode, summary, questions, elapsedMs() + if (valid && mode.isInjection) 3_000L else 0L)
        log("CAR-MIC: MIC_RESULT round=$round mode=${mode.name} valid=$valid reason=$reason releaseWarning=$releaseWarning")
    }

    /** 逐项立即记入诊断日志，过期弹窗与重复点击不能写到下一题或下一轮。 */
    @Synchronized
    fun answer(
        round: Long,
        index: Int,
        code: String,
    ): Boolean {
        val current = pending ?: return false
        if (round != current.round || index != current.nextIndex) return false
        val question = current.questions.getOrNull(index) ?: return false
        if (question.options.none { it.second == code }) return false
        val done = index == current.questions.lastIndex || code == "exited" || code == "skipped"
        log("CAR-MIC: MIC_OBSERVATION round=$round mode=${current.mode.name} item=${question.key} result=$code complete=$done")
        pending = if (done) null else current.copy(nextIndex = index + 1)
        return done
    }

    private companion object {
        fun interruptionSummary(reason: String): String =
            when (reason) {
                "not-triggered" -> "30 秒内没收到车机语音请求，授权已过期。"
                "user-stop", "page-left" -> "已停止实验，本轮未完成。"
                "call-busy" -> "通话占用音频，实验已停止。"
                "BUSY" -> "车机音频通道正用于播放，本轮未开麦。"
                "UNSUPPORTED" -> "车机未提供本轮需要的麦克风格式。"
                "NO_RTP", "NO_PCM", "DECODE_FAILED", "AUTH_FAILED" -> "没能持续收到有效的车机音频。"
                "max-duration" -> "已达到 30 秒上限，本轮已停止。"
                "voice-exit", "recognition-end" -> "语音界面已结束，本轮未能完成音频上行。"
                "voice-write-failed", "setup-voice-unavailable", "injection-incomplete" -> "语音通道未能完成发送。"
                else -> "本轮未完成，请检查投屏连接。原因已写入日志。"
            }

        val exit = "投屏退出或断开" to "exited"
        val skip = "没看清，跳过本轮" to "skipped"
        val recognition =
            MicQuestion(
                "recognition",
                "车机识别得怎么样？",
                listOf(
                    "内容正确或执行正确" to "matched",
                    "开头漏字" to "clipped",
                    "识别成了别的内容" to "unexpected_result",
                    "没有结果" to "no_result",
                    "只听到回复，没看到文字" to "audio_only",
                    exit,
                    skip,
                ),
            )
        val reply =
            MicQuestion(
                "reply",
                "车机的语音回复听起来怎样？",
                listOf(
                    "清楚，只播了一次" to "once",
                    "没有听到回复" to "none",
                    "重复播报或有回声" to "echo",
                    "声音断续或不清楚" to "distorted",
                    exit,
                    "不确定或无需播报" to "skipped",
                ),
            )
        val capture =
            MicQuestion(
                "capture",
                "刚才车内的声音情况？",
                listOf(
                    "先安静，再对车机说话" to "quiet_then_speech",
                    "一直在说话" to "speech",
                    "一直安静" to "quiet",
                    "有音乐或明显噪声" to "noise",
                    exit,
                    skip,
                ),
            )
        val interruption =
            MicQuestion(
                "interruption",
                "结束前车机屏幕有什么变化？",
                listOf(
                    "语音界面已退出" to "voice_ended",
                    "仍显示正在听" to "still_listening",
                    "没出现语音界面" to "no_ui",
                    exit,
                    skip,
                ),
            )
    }
}
