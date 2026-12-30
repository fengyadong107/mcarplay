package com.mcarplay.app.carmic

import android.os.SystemClock
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.lifecycle.Lifecycle
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.ui.PanelWindow
import com.mcarplay.app.ui.kit.UiButtonKind
import com.mcarplay.app.ui.kit.UiButtons

/** 只记录驻车时人工点选的结果。暂停保留当前题，不持有窗口，也不操作麦克风。 */
internal class MicFieldCheck(
    private val log: (String) -> Unit,
) {
    enum class Step(
        @StringRes val task: Int,
        @StringRes val hint: Int,
    ) {
        SCREEN_WEATHER(R.string.mic_check_weather, R.string.mic_check_screen_hint),
        SCREEN_TIME(R.string.mic_check_time, R.string.mic_check_screen_hint),
        SCREEN_MATH(R.string.mic_check_math, R.string.mic_check_screen_hint),
        WHEEL_SHORT(R.string.mic_check_short, R.string.mic_check_wheel_hint),
        WHEEL_2S(R.string.mic_check_2s, R.string.mic_check_wheel_hint),
        WHEEL_4S(R.string.mic_check_4s, R.string.mic_check_wheel_hint),
        SCREEN_OFF(R.string.mic_check_off, R.string.mic_check_off_hint),
        SCREEN_ON(R.string.mic_check_on, R.string.mic_check_switch_hint),
    }

    enum class Answer(
        @StringRes val label: Int,
    ) {
        OK(R.string.mic_check_ok),
        NO_REPLY(R.string.mic_check_no_reply),
        NOT_RECOGNIZED(R.string.mic_check_not_recognized),
        STILL_CAPTURING(R.string.mic_check_still_capturing),
        STILL_RECOGNIZED(R.string.mic_check_still_recognized),
        NO_UI(R.string.mic_check_no_ui),
        SKIPPED(R.string.mic_check_skip),
    }

    class Page(
        val step: Step,
    ) {
        val answers =
            if (step == Step.SCREEN_OFF) {
                listOf(Answer.NOT_RECOGNIZED, Answer.STILL_CAPTURING, Answer.STILL_RECOGNIZED, Answer.NO_UI, Answer.SKIPPED)
            } else {
                listOf(Answer.OK, Answer.NO_REPLY, Answer.NOT_RECOGNIZED, Answer.NO_UI, Answer.SKIPPED)
            }
    }

    private var current: Page? = null
    private var skipped = 0
    private var nextTapMs = 0L
    val inProgress: Boolean get() = current != null

    // 每次恢复都换一个页面实例，旧窗口的延迟点击即使题号相同也无效。
    fun resume(): Page = Page(current?.step ?: Step.SCREEN_WEATHER).also { current = it }

    fun record(
        page: Page,
        answer: Answer?,
        nowMs: Long,
    ): Boolean {
        if (page !== current || nowMs < nextTapMs || (answer != null && answer !in page.answers)) return false
        nextTapMs = nowMs + 500L
        val index = page.step.ordinal
        if (answer == null) {
            current = null
            log("CAR-MIC: MIC_CHECK event=ended completed=$index answered=${index - skipped} skipped=$skipped")
        } else {
            if (answer == Answer.SKIPPED) skipped++
            current = Step.entries.getOrNull(index + 1)?.let(::Page)
            log("CAR-MIC: MIC_CHECK step=${index + 1} item=${page.step.name.lowercase()} result=${answer.name.lowercase()}")
        }
        if (current == null) skipped = 0
        return true
    }

    @StringRes
    private fun micStatus(): Int =
        when {
            SessionController.carMicReleaseWarning() -> R.string.mic_check_state_warning
            SessionController.sessionCarMicStopping() -> R.string.mic_check_state_stopping
            SessionController.sessionCarMicCapturing() -> R.string.mic_check_state_active
            SessionController.sessionCarMicTarget() == null -> R.string.mic_check_state_disconnected
            SessionController.sessionCarMicEnabled() -> R.string.mic_check_state_ready
            else -> R.string.mic_check_state_off
        }

    fun show(
        activity: AppCompatActivity,
        onComplete: () -> Unit,
    ): AlertDialog {
        val pad = activity.resources.getDimensionPixelSize(R.dimen.ui_space_4)
        val gap = activity.resources.getDimensionPixelSize(R.dimen.ui_space_2)
        val content =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, gap, pad, pad)
            }
        val scroll = ScrollView(activity).apply { addView(content) }
        val status = TextView(activity, null, 0, R.style.TextAppearance_Ui_Body)
        status.setPadding(pad, pad, pad, 0)
        val panel =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_dialog_panel)
                addView(status)
                addView(scroll)
            }
        val dialog = AlertDialog.Builder(activity).setView(panel).create()

        fun visible(): Boolean =
            dialog.isShowing && panel.isShown && panel.hasWindowFocus() &&
                !activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState == Lifecycle.State.RESUMED

        val refresh =
            object : Runnable {
                override fun run() {
                    if (!visible()) return
                    val state = micStatus()
                    val text = activity.getString(state)
                    if (status.text != text) {
                        status.text = text
                        val color = if (state == R.string.mic_check_state_warning) R.color.ui_error_text else R.color.ui_text
                        status.setTextColor(activity.getColor(color))
                    }
                    status.postDelayed(this, 500L)
                }
            }
        status.doOnAttach {
            val observer = status.viewTreeObserver
            val focus =
                ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                    status.removeCallbacks(refresh)
                    if (focused) refresh.run()
                }
            observer.addOnWindowFocusChangeListener(focus)
            refresh.run()
            status.doOnDetach {
                status.removeCallbacks(refresh)
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(focus)
            }
        }

        fun button(
            @StringRes label: Int,
            kind: UiButtonKind,
            action: () -> Unit,
        ) {
            val button = UiButtons.create(activity, kind, activity.getString(label))
            button.setOnClickListener { action() }
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.topMargin = gap
            content.addView(button, params)
        }

        fun render(page: Page) {
            fun select(answer: Answer?) {
                if (!visible() || !record(page, answer, SystemClock.uptimeMillis())) return
                val next = current
                if (next == null) {
                    dialog.dismiss()
                    onComplete()
                } else {
                    render(next)
                }
            }

            content.removeAllViews()
            val progress = TextView(activity, null, 0, R.style.TextAppearance_Ui_Label)
            progress.text = activity.getString(R.string.mic_check_progress, page.step.ordinal + 1, Step.entries.size)
            content.addView(progress)
            val task = TextView(activity, null, 0, R.style.TextAppearance_Ui_Title)
            task.setPadding(0, gap, 0, gap)
            task.setText(page.step.task)
            content.addView(task)
            val hint = TextView(activity, null, 0, R.style.TextAppearance_Ui_Body)
            hint.setText(page.step.hint)
            content.addView(hint)
            page.answers.forEach { answer ->
                val label =
                    if (page.step == Step.SCREEN_OFF && answer == Answer.NOT_RECOGNIZED) {
                        R.string.mic_check_off_expected
                    } else {
                        answer.label
                    }
                button(label, UiButtonKind.SECONDARY) { select(answer) }
            }
            button(R.string.mic_check_pause, UiButtonKind.PRIMARY) { dialog.dismiss() }
            button(R.string.mic_check_end, UiButtonKind.DANGER) { select(null) }
            scroll.scrollTo(0, 0)
        }

        render(resume())
        dialog.setOnShowListener { PanelWindow.apply(dialog, activity) }
        dialog.show()
        return dialog
    }
}
