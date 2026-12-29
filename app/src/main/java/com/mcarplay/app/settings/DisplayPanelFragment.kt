package com.mcarplay.app.settings

import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mcarplay.app.BuildConfig
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.audio.AudioDuckingPrefs
import com.mcarplay.app.bt.AutoConnectPrefs
import com.mcarplay.app.bt.TargetDevicePrefs
import com.mcarplay.app.carmic.CarMicExperiment
import com.mcarplay.app.carmic.CarMicObservation
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.PassatReturnStrategy
import com.mcarplay.app.ui.DarkMessageDialog
import com.mcarplay.app.ui.LogExportController
import com.mcarplay.app.ui.PanelWindow
import com.mcarplay.app.ui.kit.SettingGroup
import com.mcarplay.app.ui.kit.SettingRow
import com.mcarplay.app.ui.kit.UiButtonKind
import com.mcarplay.app.ui.kit.UiButtons
import com.mcarplay.app.util.LogExporter

/**
 * 「显示」面板：流分辨率缩放（30%–160%，下次连接起效）+ 目标帧率（30/60，
 * 运行中实时切换）。英雄卡展示的是会话运行时生效值（SessionController 快照），
 * 与本页偏好值相区别。
 */
class DisplayPanelFragment : SettingsPanelFragment() {
    private var sessionCarMicRow: SettingRow? = null
    private var carMicStatusRow: SettingRow? = null
    private var carMicStopRow: SettingRow? = null
    private val carMicModeRows = mutableListOf<SettingRow>()
    private var carMicStepsDialog: AlertDialog? = null
    private var carMicObservationDialog: AlertDialog? = null
    private val carMicRefresh = Runnable { refreshCarMicStatus() }
    private var carMicResumed = false

    override fun onResume() {
        super.onResume()
        if (carMicStatusRow == null) return
        carMicResumed = true
        SessionController.setCarMicExperimentFinishedListener(::refreshCarMicStatus)
        refreshCarMicStatus()
    }

    override fun onPause() {
        clearCarMicUi()
        revokeCarMicExperiment()
        super.onPause()
    }

    override fun onStop() {
        revokeCarMicExperiment()
        super.onStop()
    }

    override fun onDestroyView() {
        clearCarMicUi()
        carMicModeRows.clear()
        sessionCarMicRow = null
        carMicStatusRow = null
        carMicStopRow = null
        revokeCarMicExperiment()
        super.onDestroyView()
    }

    private fun clearCarMicUi() {
        if (carMicResumed) SessionController.setCarMicExperimentFinishedListener(null)
        carMicResumed = false
        carMicStatusRow?.removeCallbacks(carMicRefresh)
        carMicStepsDialog?.dismiss()
        carMicStepsDialog = null
        carMicObservationDialog?.dismiss()
        carMicObservationDialog = null
    }

    private fun revokeCarMicExperiment() {
        if (BuildConfig.FLAVOR == "standard" && BuildConfig.DEBUG && SessionController.isCarMicExperimentSupported()) {
            SessionController.stopCarMicExperiment(leavingPage = true)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_panel_display, container, false)

    override fun onViewCreated(view: View) {
        val ctx = requireContext()
        val selectedText = ctx.getColor(R.color.ui_on_accent)
        val idleText = ctx.getColor(R.color.ui_text_secondary)
        val scaleSeek = view.findViewById<SeekBar>(R.id.displayScaleSeek)
        val scaleValue = view.findViewById<TextView>(R.id.displayScaleValue)
        val scaleNote = view.findViewById<TextView>(R.id.displayScaleNote)
        val fps30 = view.findViewById<TextView>(R.id.btnFps30)
        val fps60 = view.findViewById<TextView>(R.id.btnFps60)

        // 连接时真息屏（物理面板断电）：默认开；会话中切换立即生效
        val screenOffOn = view.findViewById<TextView>(R.id.btnScreenOffOn)
        val screenOffOff = view.findViewById<TextView>(R.id.btnScreenOffOff)
        var screenOffEnabled = DisplayPrefs.screenOffOnConnect(ctx)

        fun refreshScreenOff(enabled: Boolean) {
            screenOffOn.setBackgroundResource(
                if (enabled) R.drawable.bg_segment_sel else R.drawable.bg_segment,
            )
            screenOffOn.setTextColor(if (enabled) selectedText else idleText)
            screenOffOff.setBackgroundResource(
                if (enabled) R.drawable.bg_segment else R.drawable.bg_segment_sel,
            )
            screenOffOff.setTextColor(if (enabled) idleText else selectedText)
        }

        refreshScreenOff(screenOffEnabled)

        fun applyScreenOff(enabled: Boolean) {
            if (enabled == screenOffEnabled) return
            screenOffEnabled = enabled
            DisplayPrefs.setScreenOffOnConnect(ctx, enabled)
            refreshScreenOff(enabled)
            // 车机屏上就能操作：立即收放，不必等下次连接
            SessionController.applyScreenOffPreference(enabled)
            hostToast(getString(if (enabled) R.string.sf_screen_off_on else R.string.sf_screen_off_off))
        }
        screenOffOn.setOnClickListener { applyScreenOff(true) }
        screenOffOff.setOnClickListener { applyScreenOff(false) }

        // 上车自动连接（车机蓝牙 ACL 连上时自动拉起会话）：默认开
        val autoConnectOn = view.findViewById<TextView>(R.id.btnAutoConnectOn)
        val autoConnectOff = view.findViewById<TextView>(R.id.btnAutoConnectOff)
        var autoConnectEnabled = AutoConnectPrefs.enabled(ctx)

        fun refreshAutoConnect(enabled: Boolean) {
            autoConnectOn.setBackgroundResource(
                if (enabled) R.drawable.bg_segment_sel else R.drawable.bg_segment,
            )
            autoConnectOn.setTextColor(if (enabled) selectedText else idleText)
            autoConnectOff.setBackgroundResource(
                if (enabled) R.drawable.bg_segment else R.drawable.bg_segment_sel,
            )
            autoConnectOff.setTextColor(if (enabled) idleText else selectedText)
        }

        refreshAutoConnect(autoConnectEnabled)

        fun applyAutoConnect(enabled: Boolean) {
            if (enabled == autoConnectEnabled) return
            autoConnectEnabled = enabled
            AutoConnectPrefs.setEnabled(ctx, enabled)
            refreshAutoConnect(enabled)
            hostToast(getString(if (enabled) R.string.sf_auto_connect_on else R.string.sf_auto_connect_off))
        }
        autoConnectOn.setOnClickListener { applyAutoConnect(true) }
        autoConnectOff.setOnClickListener { applyAutoConnect(false) }

        // HID 原始日志（键位校准）：默认关；打开后每帧 hidSendReport 写一行 HID-RAW
        val hidRawOn = view.findViewById<TextView>(R.id.btnHidRawOn)
        val hidRawOff = view.findViewById<TextView>(R.id.btnHidRawOff)
        var hidRawEnabled = DisplayPrefs.hidRawLog(ctx)

        fun refreshHidRaw(enabled: Boolean) {
            hidRawOn.setBackgroundResource(
                if (enabled) R.drawable.bg_segment_sel else R.drawable.bg_segment,
            )
            hidRawOn.setTextColor(if (enabled) selectedText else idleText)
            hidRawOff.setBackgroundResource(
                if (enabled) R.drawable.bg_segment else R.drawable.bg_segment_sel,
            )
            hidRawOff.setTextColor(if (enabled) idleText else selectedText)
        }

        refreshHidRaw(hidRawEnabled)

        fun applyHidRaw(enabled: Boolean) {
            if (enabled == hidRawEnabled) return
            hidRawEnabled = enabled
            DisplayPrefs.setHidRawLog(ctx, enabled)
            refreshHidRaw(enabled)
            hostToast(getString(if (enabled) R.string.sf_hid_on else R.string.sf_hid_off))
        }
        hidRawOn.setOnClickListener { applyHidRaw(true) }
        hidRawOff.setOnClickListener { applyHidRaw(false) }

        // 兼容兜底开关（默认关）：恢复统一兼容策略之前的宽松行为，下次连接起效
        bindToggle(
            view.findViewById(R.id.btnPlainFallbackOn),
            view.findViewById(R.id.btnPlainFallbackOff),
            CompatibilityPrefs.plainFallback(ctx),
        ) { enabled ->
            CompatibilityPrefs.setPlainFallback(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_plain_on else R.string.sf_plain_off))
        }
        bindToggle(
            view.findViewById(R.id.btnAudioBaselineOn),
            view.findViewById(R.id.btnAudioBaselineOff),
            CompatibilityPrefs.audioBaseline(ctx),
        ) { enabled ->
            CompatibilityPrefs.setAudioBaseline(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_audio_fallback_on else R.string.sf_audio_fallback_off))
        }
        bindToggle(
            view.findViewById(R.id.btnCheryDisableBtOn),
            view.findViewById(R.id.btnCheryDisableBtOff),
            CompatibilityPrefs.cheryDisableBluetooth(ctx),
        ) { enabled ->
            CompatibilityPrefs.setCheryDisableBluetooth(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_chery_disable_bt_on else R.string.sf_chery_disable_bt_off))
        }

        // 帕萨特「回主界面再进」实验策略：四选一，默认关；仅主页「车型适配」选了大众时才执行
        val passatButtons =
            listOf(
                PassatReturnStrategy.OFF to view.findViewById<TextView>(R.id.btnPassat0),
                PassatReturnStrategy.REBUILD_RETRY to view.findViewById<TextView>(R.id.btnPassat1),
                PassatReturnStrategy.DISCONNECT_AFTER_FAILURES to view.findViewById<TextView>(R.id.btnPassat2),
                PassatReturnStrategy.NO_REBUILD to view.findViewById<TextView>(R.id.btnPassat3),
            )

        fun refreshPassat(selected: PassatReturnStrategy) {
            passatButtons.forEach { (strategy, button) ->
                val on = strategy == selected
                button.setBackgroundResource(if (on) R.drawable.bg_segment_sel else R.drawable.bg_segment)
                button.setTextColor(if (on) selectedText else idleText)
            }
        }

        var passatCurrent = CompatibilityPrefs.passatReturnStrategy(ctx)
        refreshPassat(passatCurrent)
        passatButtons.forEach { (strategy, button) ->
            button.setOnClickListener {
                if (strategy == passatCurrent) return@setOnClickListener
                passatCurrent = strategy
                CompatibilityPrefs.setPassatReturnStrategy(ctx, strategy)
                refreshPassat(strategy)
                hostToast(
                    getString(
                        when (strategy) {
                            PassatReturnStrategy.OFF -> R.string.sf_passat_off
                            PassatReturnStrategy.REBUILD_RETRY -> R.string.sf_passat_retry
                            PassatReturnStrategy.DISCONNECT_AFTER_FAILURES -> R.string.sf_passat_disconnect
                            PassatReturnStrategy.NO_REBUILD -> R.string.sf_passat_norebuild
                        },
                    ),
                )
            }
        }

        // 导航时音乐音量（ducking 幅度）：滑条 0..30 → 0..-30dB；会话中调整立即生效
        val duckSeek = view.findViewById<SeekBar>(R.id.duckLevelSeek)
        val duckValue = view.findViewById<TextView>(R.id.duckLevelValue)

        fun duckLabel(db: Int) = if (db == 0) getString(R.string.lay_duck_level_off) else getString(R.string.lay_duck_level_value, db)

        val savedDuck = AudioDuckingPrefs.duckDb(ctx)
        duckSeek.progress = AudioDuckingPrefs.progressOfDb(savedDuck)
        duckValue.text = duckLabel(savedDuck)
        duckSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (!fromUser) return
                    duckValue.text = duckLabel(AudioDuckingPrefs.dbOfProgress(progress))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val db = AudioDuckingPrefs.dbOfProgress(duckSeek.progress)
                    AudioDuckingPrefs.setDuckDb(ctx, db)
                    SessionController.applyDuckDb(db)
                    hostToast(if (db == 0) getString(R.string.sf_duck_off) else getString(R.string.sf_duck_saved, db))
                }
            },
        )

        // 滑条 progress（0..26）→ 百分比（30..160，步进 5）
        fun progressOf(percent: Int) = (percent - DisplayPrefs.SCALE_MIN) / DisplayPrefs.SCALE_STEP

        fun percentOf(progress: Int) = DisplayPrefs.SCALE_MIN + progress * DisplayPrefs.SCALE_STEP

        val saved = DisplayPrefs.scalePercent(ctx)
        scaleSeek.progress = progressOf(saved)
        scaleValue.text = "$saved%"

        fun refreshScaleNote() {
            val runningNow =
                SessionController.videoSender
                    ?.isRunning == true
            scaleNote.text =
                if (runningNow) {
                    getString(R.string.sf_scale_running, SessionController.activeScalePercent)
                } else {
                    getString(R.string.lay_next_connection)
                }
        }
        refreshScaleNote()

        scaleSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (!fromUser) return
                    scaleValue.text = "${percentOf(progress)}%"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val percent = percentOf(scaleSeek.progress)
                    DisplayPrefs.setScalePercent(ctx, percent)
                    hostToast(getString(R.string.sf_scale_saved, percent))
                    refreshScaleNote()
                }
            },
        )

        fun refreshFps(active30: Boolean) {
            // 未选中片用暗色底（与容器同色）而非 null 背景，避免背景重置内边距
            fps30.setBackgroundResource(
                if (active30) R.drawable.bg_segment_sel else R.drawable.bg_segment,
            )
            fps30.setTextColor(
                if (active30) selectedText else idleText,
            )
            fps60.setBackgroundResource(
                if (active30) R.drawable.bg_segment else R.drawable.bg_segment_sel,
            )
            fps60.setTextColor(
                if (active30) idleText else selectedText,
            )
        }

        val savedFps = DisplayPrefs.fps(ctx)
        refreshFps(savedFps < 60)

        fun applyFps(fps: Int) {
            DisplayPrefs.setFps(ctx, fps)
            refreshFps(fps < 60)
            val live =
                SessionController.videoSender
                    ?.isRunning == true
            hostToast(getString(if (live) R.string.sf_fps_live else R.string.sf_fps_set, fps))
            if (live) SessionController.activeTargetFps = fps
        }
        fps30.setOnClickListener { applyFps(30) }
        fps60.setOnClickListener { applyFps(60) }
        if (BuildConfig.FLAVOR == "standard" && BuildConfig.DEBUG) addCarMicExperimentRows(view)
    }

    private fun addCarMicExperimentRows(view: View) {
        if (!SessionController.isCarMicExperimentSupported()) return
        val ctx = requireContext()
        val root = (view as? ViewGroup)?.getChildAt(0) as? LinearLayout ?: return
        val pad = resources.getDimensionPixelSize(R.dimen.ui_space_4)
        val sessionRow = SettingRow(ctx).setTitle(getString(R.string.session_car_mic_title))
        sessionCarMicRow = sessionRow
        sessionRow.asSwitch(SessionController.sessionCarMicEnabled()) { requested ->
            // 开关只反映当前连接的授权，点「开」后先复原，确认成功才亮起。
            val enabled = SessionController.sessionCarMicEnabled()
            sessionRow.setChecked(enabled)
            if (carMicResumed && sessionCarMicRow === sessionRow && requested != enabled) {
                if (requested) {
                    showSessionCarMicConfirmation()
                } else {
                    SessionController.stopCarMicExperiment()
                    refreshCarMicStatus()
                    hostToast(getString(R.string.session_car_mic_revoked))
                }
            }
        }
        root.addView(
            SettingGroup(ctx).addRow(sessionRow),
            0,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = pad
            },
        )
        val section =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, pad * 2, 0, pad)
            }
        val title =
            TextView(ctx).apply {
                setText(R.string.car_mic_panel_title)
                setTextColor(ctx.getColor(R.color.ui_text_secondary))
                textSize = 12f
                setPadding(0, 0, 0, pad / 2)
            }
        section.addView(title)
        val group = SettingGroup(ctx)
        val statusRow = SettingRow(ctx).setTitle("实验状态").setSummary(SessionController.carMicExperimentStatus())
        carMicStatusRow = statusRow
        group.addRow(statusRow.onClick(::refreshCarMicStatus))
        CarMicExperiment.selectableModes.forEach { mode ->
            val summary =
                when (mode) {
                    CarMicExperiment.C_100 -> "主测试 · 点车机语音入口，靠近车机麦克风说一句话"
                    CarMicExperiment.A1 -> "对照 · 自动发送固定短句，无需说话"
                    CarMicExperiment.B0_100 -> "对照 · 立即独立收音，最长 30 秒，不送去识别"
                    else -> return@forEach
                }
            val row = SettingRow(ctx).setTitle(mode.label).setSummary(summary).onClick { showCarMicSteps(mode) }
            carMicModeRows.add(row)
            group.addRow(row)
        }
        val stopRow =
            SettingRow(ctx).setTitle("停止实验").setSummary("清除授权并撤销当前输入/注入").onClick {
                if (SessionController.sessionCarMicEnabled() || SessionController.carMicReleaseWarning()) return@onClick
                SessionController.stopCarMicExperiment()
                val status = SessionController.carMicExperimentStatus()
                refreshCarMicStatus()
                hostToast(if (status.contains("停止中")) "正在停止麦克风实验（释放输入流）" else "已撤销麦克风实验授权")
            }
        carMicStopRow = stopRow
        group.addRow(stopRow)
        section.addView(group, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(
            section,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun refreshCarMicStatus() {
        val row = carMicStatusRow ?: return
        if (!carMicResumed || !isAdded) return
        row.removeCallbacks(carMicRefresh)
        val pending = SessionController.pendingCarMicObservation()
        val warning = SessionController.carMicReleaseWarning()
        val enabled = SessionController.sessionCarMicEnabled()
        val canStart = !warning && !enabled && pending == null && !SessionController.carMicExperimentInProgress()
        sessionCarMicRow?.apply {
            setTitle(getString(if (warning) R.string.session_car_mic_release_warning else R.string.session_car_mic_title))
            setChecked(enabled)
            isEnabled = !warning && (enabled || canStart)
            alpha = if (warning || isEnabled) 1f else 0.5f
            setSummary(
                when {
                    warning -> getString(R.string.session_car_mic_release_action)
                    enabled -> SessionController.carMicExperimentStatus()
                    canStart -> getString(R.string.session_car_mic_hint)
                    else -> getString(R.string.session_car_mic_busy)
                },
            )
        }
        carMicStopRow?.apply {
            isEnabled = !warning && !enabled
            alpha = if (isEnabled) 1f else 0.5f
        }
        carMicModeRows.forEach {
            it.isEnabled = canStart
            it.alpha = if (canStart) 1f else 0.5f
        }
        if (pending == null) {
            row.setSummary(
                if (enabled && !warning) getString(R.string.session_car_mic_exclusive) else SessionController.carMicExperimentStatus(),
            )
            row.postDelayed(carMicRefresh, CAR_MIC_STATUS_REFRESH_MS)
            return
        }

        carMicStepsDialog?.dismiss()
        carMicStepsDialog = null
        row.setSummary("第 ${pending.round} 轮 · ${pending.summary} · 待选结果")
        val remaining = pending.readyAtMs - SystemClock.elapsedRealtime()
        if (remaining > 0) {
            row.postDelayed(carMicRefresh, remaining)
        } else if (carMicObservationDialog == null) {
            showCarMicObservation(pending)
        }
    }

    private fun showSessionCarMicConfirmation() {
        val target = SessionController.sessionCarMicTarget()
        val client = SessionController.currentClient
        val sender = SessionController.videoSender
        if (target == null || client == null || sender?.isRunning != true || SessionController.isDisconnecting()) {
            SessionController.reportSessionCarMicRejection("connection-not-ready")
            return hostToast(getString(R.string.session_car_mic_connect_first))
        }
        val generation = client.connectionGeneration
        showCarMicConfirmation(
            getString(R.string.session_car_mic_confirm_title),
            getString(R.string.session_car_mic_confirm_body),
            getString(R.string.session_car_mic_confirm_action),
            onBlocked = SessionController::reportSessionCarMicRejection,
        ) {
            // 弹窗期间可能已重连，旧确认不能授权给新的投屏连接。
            if (SessionController.isDisconnecting() ||
                SessionController.sessionCarMicTarget() !== target ||
                SessionController.videoSender !== sender ||
                !sender.isRunning ||
                SessionController.currentClient !== client ||
                !client.isConnectionCurrent(generation)
            ) {
                SessionController.reportSessionCarMicRejection("session-changed")
                hostToast(getString(R.string.session_car_mic_changed))
            } else if (SessionController.enableSessionCarMic(target)) {
                hostToast(getString(R.string.session_car_mic_enabled))
            } else {
                hostToast(getString(R.string.session_car_mic_enable_failed))
            }
            refreshCarMicStatus()
        }
    }

    private fun showCarMicSteps(mode: CarMicExperiment) {
        showCarMicConfirmation("${mode.label} 操作步骤", carMicSteps(mode), "已驻车，开始") {
            startCarMicExperiment(mode)
        }
    }

    private fun showCarMicConfirmation(
        title: String,
        message: String,
        confirm: String,
        onBlocked: ((String) -> Unit)? = null,
        onConfirm: () -> Unit,
    ) {
        val act = activity ?: return

        fun pageReady() = carMicResumed && activity === act && !act.isFinishing && !act.isDestroyed

        fun canStart(): Boolean {
            val reason =
                when {
                    SessionController.carMicReleaseWarning() -> "blocked"
                    SessionController.pendingCarMicObservation() != null -> "feedback-pending"
                    SessionController.carMicExperimentInProgress() -> "in-progress"
                    else -> return true
                }
            onBlocked?.invoke(reason)
            return false
        }

        if (!pageReady() || carMicStepsDialog?.isShowing == true) return
        if (!canStart()) return refreshCarMicStatus()
        lateinit var dialog: AlertDialog
        dialog =
            DarkMessageDialog.show(
                act,
                title = title,
                message = message,
                actions =
                    listOf(
                        DarkMessageDialog.Action(getString(R.string.action_cancel)) {},
                        DarkMessageDialog.Action(confirm, DarkMessageDialog.Emphasis.PRIMARY) {
                            if (carMicStepsDialog === dialog && dialog.isShowing && pageReady() && canStart()) onConfirm()
                        },
                    ),
            )
        carMicStepsDialog = dialog
        dialog.setOnDismissListener { if (carMicStepsDialog === dialog) carMicStepsDialog = null }
    }

    private fun carMicSteps(mode: CarMicExperiment): String {
        val steps =
            when (mode) {
                CarMicExperiment.C_100 ->
                    "2. 开始后 30 秒内，点一次车机屏幕上的语音入口。\n" +
                        "3. 靠近车机麦克风说一句临时想的短句，观察识别结果。"
                CarMicExperiment.B0_100 ->
                    "2. 开始后立即独立收音，最长 30 秒，无需点语音入口。\n" +
                        "3. 先安静 2 秒，再靠近车机麦克风说几句话。本轮不送去识别。"
                else ->
                    "2. 开始后 30 秒内，点一次车机屏幕上的语音入口。\n" +
                        "3. 自动发送「${mode.phraseText}」。请勿说话，观察屏幕约 3 秒。"
            }
        return "1. 驻车后确认 CarWith 麦克风来源为「车机」，手机附近保持安静。\n" +
            "$steps\n4. 请停留在此页，可随时点「停止实验」。结束后点选结果，自动导出报告。"
    }

    private fun showCarMicObservation(pending: CarMicObservation) {
        val act = activity as? AppCompatActivity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val index = pending.nextIndex
        val question = pending.questions[index]
        val pad = resources.getDimensionPixelSize(R.dimen.ui_space_4)
        val gap = resources.getDimensionPixelSize(R.dimen.ui_space_2)
        val content =
            LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
        val title = TextView(act, null, 0, R.style.TextAppearance_Ui_Label)
        title.text = getString(R.string.car_mic_round_summary, pending.round, pending.mode.label, pending.summary)
        content.addView(title)
        val prompt = TextView(act, null, 0, R.style.TextAppearance_Ui_Title)
        prompt.text = getString(R.string.car_mic_question_progress, index + 1, pending.questions.size, question.prompt)
        prompt.setPadding(0, pad, 0, 0)
        content.addView(prompt)
        // 问题和选项一起滚动，横屏也能点到末项「跳过」。
        val scroll =
            ScrollView(act).apply {
                setBackgroundResource(R.drawable.bg_dialog_panel)
                addView(content)
            }
        val dialog =
            AlertDialog
                .Builder(act)
                .setView(scroll)
                .setCancelable(false)
                .create()

        fun answer(code: String) {
            if (!carMicResumed || carMicObservationDialog !== dialog || act.isFinishing || act.isDestroyed) return
            carMicObservationDialog = null
            dialog.dismiss()
            val complete = SessionController.answerCarMicObservation(pending.round, index, code)
            refreshCarMicStatus()
            if (complete) autoExportCarMicReport()
        }

        val columns = if (resources.configuration.screenWidthDp >= 600) 2 else 1
        question.options.chunked(columns).forEach { options ->
            val row = LinearLayout(act)
            row.setPadding(0, gap, 0, 0)
            options.forEach { (label, code) ->
                val button = UiButtons.create(act, UiButtonKind.SECONDARY, label)
                button.setOnClickListener { answer(code) }
                val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (row.childCount > 0) params.marginStart = gap
                row.addView(button, params)
            }
            content.addView(row)
        }
        carMicObservationDialog = dialog
        dialog.setOnShowListener { PanelWindow.apply(dialog, act) }
        dialog.show()
    }

    private fun startCarMicExperiment(mode: CarMicExperiment) {
        val act = activity ?: return
        if (!carMicResumed || act.isFinishing || act.isDestroyed || SessionController.pendingCarMicObservation() != null) return
        if (SessionController.carMicExperimentInProgress()) return refreshCarMicStatus()
        val ok =
            if (mode.isImmediateInput) {
                mode.inputRoute?.let(SessionController::startCarMicB0) == true
            } else {
                SessionController.armCarMicExperiment(mode)
            }
        val status = SessionController.carMicExperimentStatus()
        refreshCarMicStatus()
        hostToast(
            if (ok) {
                "已请求：${mode.label}"
            } else {
                "未启动：${status.take(80)}"
            },
        )
    }

    private fun autoExportCarMicReport() {
        if (BuildConfig.FLAVOR != "standard" || !BuildConfig.DEBUG) return
        val act = activity as? AppCompatActivity ?: return
        if (act.isFinishing || act.isDestroyed) return
        val exporter =
            LogExportController(
                act,
                object : LogExportController.Host {
                    override fun log(message: String) = SessionController.appendLog(message)

                    override fun snack(
                        message: String,
                        durationMs: Long,
                    ) {
                        if (carMicResumed && activity === act) hostToast(message)
                    }

                    override fun diagnosticNames(): List<String> =
                        listOfNotNull(
                            SessionController.lastCarWifiSsid,
                            TargetDevicePrefs.get(act)?.name,
                        )
                },
            )
        exporter.export(LogExporter.Scope.SUPPORT)
    }

    /** 「开/关」分段开关：与上方几组相同的样式与去重逻辑。 */
    private fun bindToggle(
        on: TextView,
        off: TextView,
        initial: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        val selectedText = requireContext().getColor(R.color.ui_on_accent)
        val idleText = requireContext().getColor(R.color.ui_text_secondary)
        var current = initial

        fun refresh(enabled: Boolean) {
            on.setBackgroundResource(if (enabled) R.drawable.bg_segment_sel else R.drawable.bg_segment)
            on.setTextColor(if (enabled) selectedText else idleText)
            off.setBackgroundResource(if (enabled) R.drawable.bg_segment else R.drawable.bg_segment_sel)
            off.setTextColor(if (enabled) idleText else selectedText)
        }
        refresh(current)

        fun apply(enabled: Boolean) {
            if (enabled == current) return
            current = enabled
            refresh(enabled)
            onChange(enabled)
        }
        on.setOnClickListener { apply(true) }
        off.setOnClickListener { apply(false) }
    }

    private companion object {
        const val CAR_MIC_STATUS_REFRESH_MS = 500L
    }
}
