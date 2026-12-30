package com.mcarplay.app.carmic

import android.os.SystemClock
import android.view.View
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
import com.mcarplay.app.carmic.MicFieldCheck.Answer
import com.mcarplay.app.carmic.MicFieldCheck.Page
import com.mcarplay.app.carmic.MicFieldCheck.Phase
import com.mcarplay.app.carmic.MicFieldCheck.State
import com.mcarplay.app.carmic.MicFieldCheck.Step
import com.mcarplay.app.ui.PanelWindow
import com.mcarplay.app.ui.SessionMicDialog
import com.mcarplay.app.ui.kit.UiButtonKind
import com.mcarplay.app.ui.kit.UiButtons

/** 每个窗口只负责展示和用户操作。跨窗口的进度由主页 ViewModel 保存。 */
internal class MicFieldCheckDialog(
    private val activity: AppCompatActivity,
    private val check: MicFieldCheck,
) {
    private val pad = activity.resources.getDimensionPixelSize(R.dimen.ui_space_4)
    private val gap = activity.resources.getDimensionPixelSize(R.dimen.ui_space_2)
    private val status = TextView(activity, null, 0, R.style.TextAppearance_Ui_Body)
    private val notice = TextView(activity, null, 0, R.style.TextAppearance_Ui_Body)
    private val content = LinearLayout(activity)
    private val scroll = ScrollView(activity)
    private val panel = LinearLayout(activity)
    private val dialog = AlertDialog.Builder(activity).setView(panel).create()
    private var child: AlertDialog? = null
    private var shownPage: Page? = null
    private var shownPhase: Phase? = null
    private var shownState: State? = null
    private var hints = 0

    private fun active(): Boolean =
        dialog.isShowing &&
            panel.isShown &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            activity.lifecycle.currentState == Lifecycle.State.RESUMED

    private fun visible() = active() && panel.hasWindowFocus()

    private fun message(text: String) {
        notice.text = text
        notice.visibility = View.VISIBLE
    }

    fun show(
        disconnect: (() -> Boolean) -> AlertDialog,
        onReconnect: () -> Unit,
        onComplete: () -> Unit,
    ): AlertDialog {
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(pad, gap, pad, pad)
        scroll.addView(content)
        status.setPadding(pad, pad, pad, 0)
        notice.setPadding(pad, gap, pad, 0)
        notice.visibility = View.GONE
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundResource(R.drawable.bg_dialog_panel)
        panel.addView(status)
        panel.addView(notice)
        panel.addView(scroll)
        check.resume()

        fun update() {
            val page = check.current ?: return
            val state = SessionController.micCheckState()
            val phase = check.phase(page, state)
            val capturing = SessionController.sessionCarMicCapturing()
            val label =
                when {
                    state.warning -> R.string.mic_check_state_warning
                    state.stopping -> R.string.mic_check_state_stopping
                    capturing -> R.string.mic_check_state_active
                    state.lease == null -> R.string.mic_check_state_disconnected
                    state.enabled -> R.string.mic_check_state_ready
                    else -> R.string.mic_check_state_off
                }
            status.setText(label)
            status.setTextColor(activity.getColor(if (state.warning) R.color.ui_error_text else R.color.ui_text))
            val changed = shownPage !== page || shownState?.lease !== state.lease || shownState?.binding != state.binding
            if (!changed && shownPhase == phase) return
            // 同一题开关切换后，原按钮下方可能正好是新答案。
            if (shownPage === page) check.onControlsChanged(SystemClock.uptimeMillis())
            notice.visibility = View.GONE
            if (changed) hints = 0
            shownState = state
            shownPage = page
            shownPhase = phase
            render(page, phase, state, disconnect, onReconnect, onComplete, ::update)
        }

        val refresh =
            object : Runnable {
                override fun run() {
                    if (!visible()) return
                    update()
                    status.postDelayed(this, 500L)
                }
            }
        // 主页提示条位于模态窗口背后。只在真正收到未授权回调时显示，不预填观察结果。
        val hint = {
            if (visible()) {
                message(activity.getString(R.string.mic_check_hint_received, ++hints))
                true
            } else {
                false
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
            SessionController.parkedMicHint = hint
            refresh.run()
            status.doOnDetach {
                if (SessionController.parkedMicHint === hint) SessionController.parkedMicHint = null
                status.removeCallbacks(refresh)
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(focus)
                child?.dismiss()
            }
        }
        update()
        dialog.setOnShowListener { PanelWindow.apply(dialog, activity) }
        dialog.show()
        return dialog
    }

    private fun button(
        @StringRes label: Int,
        kind: UiButtonKind,
        action: () -> Unit,
    ) {
        val button = UiButtons.create(activity, kind, activity.getString(label))
        val page = check.current ?: return
        button.setOnClickListener {
            if (visible() && it.isAttachedToWindow && check.canAct(page, SystemClock.uptimeMillis())) action()
        }
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = gap
        content.addView(button, params)
    }

    private fun render(
        page: Page,
        phase: Phase,
        state: State,
        disconnect: (() -> Boolean) -> AlertDialog,
        onReconnect: () -> Unit,
        onComplete: () -> Unit,
        renderNext: () -> Unit,
    ) {
        fun stillCurrent(now: State): Boolean =
            page === check.current && state.lease === now.lease && state.binding == now.binding && phase == check.phase(page, now)

        fun select(answer: Answer?) {
            val now = SessionController.micCheckState()
            if (!stillCurrent(now) || !check.record(page, answer, SystemClock.uptimeMillis(), now)) return
            if (check.current == null) {
                dialog.dismiss()
                onComplete()
            } else {
                renderNext()
            }
        }

        content.removeAllViews()
        val progress = TextView(activity, null, 0, R.style.TextAppearance_Ui_Label)
        progress.text = activity.getString(R.string.mic_check_progress, page.step.ordinal + 1, Step.entries.size)
        content.addView(progress)
        val (title, detail) = instructions(page, phase, state)
        val task = TextView(activity, null, 0, R.style.TextAppearance_Ui_Title)
        task.setPadding(0, gap, 0, gap)
        task.setText(title)
        content.addView(task)
        val hint = TextView(activity, null, 0, R.style.TextAppearance_Ui_Body)
        hint.setText(detail)
        content.addView(hint)

        when (phase) {
            Phase.ENABLE ->
                button(R.string.session_car_mic_start, UiButtonKind.PRIMARY) {
                    if (child?.isShowing != true && stillCurrent(SessionController.micCheckState())) {
                        child =
                            SessionMicDialog.show(
                                activity,
                                message = {
                                    renderNext()
                                    message(it)
                                },
                                refresh = renderNext,
                            )
                    }
                }
            Phase.DISABLE ->
                button(R.string.mic_check_disable, UiButtonKind.DANGER) {
                    if (stillCurrent(SessionController.micCheckState())) {
                        SessionController.disableSessionCarMic()
                        renderNext()
                    }
                }
            Phase.RECONNECT ->
                button(R.string.ma_cta_disconnect, UiButtonKind.PRIMARY) {
                    if (child?.isShowing == true || !stillCurrent(SessionController.micCheckState())) return@button
                    child =
                        disconnect {
                            if (!active() || !check.beginReconnect(page, SessionController.micCheckState())) {
                                false
                            } else {
                                dialog.dismiss()
                                onReconnect()
                                true
                            }
                        }
                }
            else -> Unit
        }
        page.answers(phase).forEach { answer ->
            val label =
                if (page.step == Step.SCREEN_OFF && answer == Answer.NOT_RECOGNIZED) {
                    R.string.mic_check_off_expected
                } else {
                    answer.label
                }
            button(label, UiButtonKind.SECONDARY) { select(answer) }
        }
        if (phase != Phase.WARNING) {
            val skip = if (page.step == Step.RECONNECT) R.string.mic_check_skip_finish else R.string.mic_check_skip
            button(skip, UiButtonKind.SECONDARY) { select(Answer.SKIPPED) }
        }
        button(R.string.mic_check_pause, UiButtonKind.SECONDARY) { dialog.dismiss() }
        button(R.string.mic_check_end, UiButtonKind.DANGER) { select(null) }
        scroll.scrollTo(0, 0)
    }

    private fun instructions(
        page: Page,
        phase: Phase,
        state: State,
    ): Pair<Int, Int> =
        when (phase) {
            Phase.ASK -> page.step.task to page.step.hint
            Phase.ENABLE -> {
                val hint =
                    when {
                        page.step != Step.SCREEN_ON -> R.string.mic_check_enable_hint
                        state.binding == null -> R.string.mic_check_no_binding
                        else -> R.string.mic_check_remember_hint
                    }
                R.string.mic_check_enable to hint
            }
            Phase.DISABLE -> R.string.mic_check_turn_off to R.string.mic_check_disable_hint
            Phase.OFFLINE -> R.string.mic_check_state_disconnected to R.string.mic_check_return
            Phase.STOPPING -> R.string.mic_check_state_stopping to R.string.mic_check_wait
            Phase.WARNING -> R.string.session_car_mic_release_warning to R.string.session_car_mic_release_action
            Phase.RECONNECT -> R.string.mic_check_reconnect to R.string.mic_check_reconnect_hint
            Phase.WAIT_AUTO -> R.string.mic_check_wait_auto to R.string.mic_check_wait_auto_hint
            Phase.INTERRUPTED -> R.string.mic_check_interrupted_title to R.string.mic_check_interrupted_hint
            Phase.MANUAL -> R.string.mic_check_manual to R.string.mic_check_no_test
            Phase.NOT_SAVED -> R.string.mic_check_not_saved to R.string.mic_check_no_test
            Phase.UNVERIFIED -> R.string.mic_check_unverified to R.string.mic_check_no_test
        }
}
