package com.mcarplay.app.ui

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import com.mcarplay.app.R
import com.mcarplay.app.SessionController

/** 主页与设置页共用同一确认流程。授权只对打开弹窗时的投屏连接生效。 */
internal object SessionMicDialog {
    fun show(
        activity: AppCompatActivity,
        message: (String) -> Unit,
        refresh: () -> Unit,
    ): AlertDialog? {
        val target = SessionController.sessionCarMicTarget()
        val client = SessionController.currentClient
        val sender = SessionController.videoSender
        if (target == null || client == null || sender?.isRunning != true) {
            SessionController.reportSessionCarMicRejection("connection-not-ready")
            message(activity.getString(R.string.session_car_mic_connect_first))
            return null
        }
        val generation = client.connectionGeneration
        // 弹窗出现后由用户决定，迟到的启动任务不能在用户取消或确认前启用麦克风。
        SessionController.beginCarMicConfirmation()
        val binding = SessionController.carMicBinding()
        val canRemember = !binding.isNullOrBlank()
        lateinit var dialog: AlertDialog

        fun confirm(remember: Boolean) {
            if (!dialog.isShowing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                activity.isFinishing || activity.isDestroyed
            ) {
                return
            }
            if (SessionController.sessionCarMicTarget() !== target || SessionController.videoSender !== sender ||
                SessionController.currentClient !== client || !client.isConnectionCurrent(generation) ||
                SessionController.carMicBinding() != binding
            ) {
                SessionController.reportSessionCarMicRejection("session-changed")
                message(activity.getString(R.string.session_car_mic_changed))
            } else if (SessionController.enableSessionCarMic(target, binding, remember)) {
                message(activity.getString(if (remember) R.string.session_car_mic_saved else R.string.session_car_mic_enabled))
            } else {
                message(activity.getString(R.string.session_car_mic_enable_failed))
            }
            refresh()
        }

        val note = if (canRemember) R.string.session_car_mic_remember_note else R.string.session_car_mic_once_note
        dialog =
            DarkMessageDialog.show(
                activity,
                activity.getString(R.string.session_car_mic_confirm_title),
                activity.getString(R.string.session_car_mic_confirm_body) + "\n\n" + activity.getString(note),
                actions =
                    buildList {
                        add(DarkMessageDialog.Action(activity.getString(R.string.action_cancel)) {})
                        if (canRemember) {
                            add(DarkMessageDialog.Action(activity.getString(R.string.session_car_mic_remember)) { confirm(true) })
                        }
                        val once = activity.getString(R.string.session_car_mic_confirm_action)
                        add(DarkMessageDialog.Action(once, DarkMessageDialog.Emphasis.PRIMARY) { confirm(false) })
                    },
            )
        return dialog
    }
}
