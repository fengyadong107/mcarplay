package com.mcarplay.app.carmic

import android.net.Network
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.net.NetworkBinding
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * 仅 standardDebug。单次实验与本次投屏按需收音互斥，只有 C100 允许连续使用。
 */
internal class CarMicExperimentController(
    private val log: (String) -> Unit,
    private val client: () -> AirPlayClient?,
    private val sharedSecret: () -> ByteArray?,
    private val network: () -> Network?,
    private val carLife: () -> CarLifeSession?,
    private val loadWav: (String) -> ByteArray?,
    private val onInputSetupAttempt: () -> Unit,
    private val type100Mutex: MicType100Mutex = MicType100Mutex(),
    private val isPlayback100Running: () -> Boolean = { false },
    private val callBusy: () -> Boolean = { false },
    private val gate: CarMicExperimentGate = CarMicExperimentGate(),
    private val onRunFinished: (CarMicExperiment, String) -> Unit = { _, _ -> },
    private val opusSupported: () -> Boolean = MicDecoderFactory::opusSupported,
    private val injectionDelayMs: Long = INJECTION_DELAY_MS,
    private val noInputTimeoutMs: Long = NO_INPUT_TIMEOUT_MS,
    private val callMonitorIntervalMs: Long = CALL_MONITOR_INTERVAL_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val connectionReady: () -> Boolean = { true },
    private val sessionBinding: () -> NetworkBinding.Bound<Network>? = { null },
    private val watchCallMode: (onBusy: () -> Unit) -> (() -> Unit)? = { null },
    private val onSessionMicChanged: () -> Unit = {},
    private val scheduleReplySummary: () -> Unit = {},
    private val dispatchVoiceKey: (() -> Unit) -> Unit = {},
    private val scheduleVoiceKeyTimeout: (Long, () -> Unit) -> Unit = { _, _ -> },
    private val onMicPermissionNeeded: (CarLifeSession) -> Unit = {},
) {
    private class InputContext(
        val client: AirPlayClient,
        val epoch: Long,
        val secret: ByteArray,
        val network: Network?,
        val peer: InetAddress,
        val profile: MicInputProfile,
    ) {
        var live: LiveMicUplink? = null
        var permission: SessionPermission? = null
    }

    /** 只记本次连接归属。每轮从原会话重新获取格式、密钥和输入租约。 */
    private class SessionPermission(
        val owner: CarLifeSession,
        val key: ConnectionKey,
        val binding: NetworkBinding.Bound<Network>,
    ) {
        var starting = false
        var callInterrupted = false
        var unregister: (() -> Unit)? = null
        var pendingKey: VoiceKey? = null
    }

    private class VoiceKey(
        val sequence: Long,
        val pressedAt: Long,
    ) {
        var writing = false
    }

    private data class InputPrep(
        val context: InputContext?,
        val reason: String,
    )

    private class ConnectionKey(
        val client: AirPlayClient,
        val epoch: Long,
    )

    private class InputLease(
        val key: ConnectionKey,
        val mutexLease: Long,
    )

    private class InjectionRun(
        val token: Long,
        val mode: CarMicExperiment,
        val session: CarLifeSession,
        val receivedAtMs: Long,
    ) {
        @Volatile
        var stopReason: String? = null

        @Volatile
        var normalStop: Boolean = false

        @Volatile
        var writer: MicVoiceWriter? = null

        fun stop(
            reason: String,
            normal: Boolean,
        ) {
            if (stopReason == null) {
                stopReason = reason
                normalStop = normal
            }
        }
    }

    private val lock = Any()
    private val routeToken = AtomicLong()
    private val revokeVersion = AtomicLong()

    // B0 预检时尚无 activeMode，只跟踪能撤销独立输入的停止事件。
    private var b0StartVersion = 0L

    @Volatile
    private var b0Preflights = 0

    private val random = SecureRandom()
    private val voiceModuleTracker = MicVoiceModuleTracker()

    // 轮内退出判定会在授权和开麦时复位。方向盘必须记住授权前已经活跃的助手。
    private val sessionVoiceModule = MicVoiceModuleTracker()
    private var recognitionSeen = false
    private var unarmedRequestMs: Long? = null
    private var lastPermissionHintMs: Long? = null
    private val input100Leases = HashMap<Long, InputLease>()
    val observations = CarMicObservations(log)
    val replies = MicReplyObserver(log, nowMs)

    @Volatile
    private var recognitionRound = 0L

    @Volatile
    private var sessionMic: SessionPermission? = null

    @Volatile
    private var activeMode: CarMicExperiment? = null

    @Volatile
    private var inputSession: CarMicInputSession? = null

    // 连续授权撤销后，仍需等这轮输入完成释放。普通单轮 C100 不计入。
    @Volatile
    private var sessionMicInput: CarMicInputSession? = null

    @Volatile
    private var injectionRun: InjectionRun? = null

    @Volatile
    private var preparedSent = false

    @Volatile
    private var blockedReason: String? = null

    @Volatile
    private var blockedConnection: ConnectionKey? = null

    @Volatile
    private var lastResult = "无"

    fun isSupported(): Boolean = gate.isSupported()

    private fun awaitingAnswer(): Boolean {
        if (observations.pending == null) return false
        lastResult = "请先填写上一轮结果或选择跳过"
        return true
    }

    private fun keyCurrent(key: ConnectionKey): Boolean {
        val active = client()
        return active === key.client && key.client.connectionGeneration == key.epoch
    }

    private fun reconcileConnectionState() {
        val stale = ArrayList<InputLease>()
        var clearedWarning = false
        synchronized(lock) {
            val active = client()
            val iterator = input100Leases.entries.iterator()
            while (iterator.hasNext()) {
                val lease = iterator.next().value
                val key = lease.key
                if (!(active === key.client && key.client.connectionGeneration == key.epoch)) {
                    iterator.remove()
                    stale += lease
                }
            }
            val blockedKey = blockedConnection
            if (blockedReason != null &&
                blockedKey != null &&
                !(active === blockedKey.client && blockedKey.client.connectionGeneration == blockedKey.epoch)
            ) {
                blockedReason = null
                blockedConnection = null
                clearedWarning = true
            }
        }
        stale.forEach { type100Mutex.releaseInput(it.mutexLease) }
        if (clearedWarning) onSessionMicChanged()
    }

    private fun currentBlockedReason(): String? {
        reconcileConnectionState()
        return blockedReason
    }

    private fun rejectDisabled107(
        mode: CarMicExperiment,
        entry: String,
    ): Boolean {
        lastResult = mode.disabledReason ?: return false
        log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=false reason=107-disabled")
        return true
    }

    fun onAirPlayConnectionRetired() {
        synchronized(lock) {
            if (sessionMic?.let { !isCurrent(it) } == true) stopAll("connection-retired")
        }
        reconcileConnectionState()
    }

    fun sessionMicEnabled(): Boolean = sessionMic != null

    fun releaseWarning(): Boolean {
        val key = blockedConnection ?: return false
        return blockedReason != null && keyCurrent(key)
    }

    fun sessionMicCapturing(): Boolean = sessionMic != null && sessionMicInput?.isStopping() == false

    fun sessionMicStopping(): Boolean = sessionMicInput?.let { sessionMic == null || it.isStopping() } == true

    fun onNetworkLost(lost: NetworkBinding.Bound<Network>) {
        synchronized(lock) {
            if (sessionMic?.binding === lost) stopAll("wifi-lost")
        }
    }

    // 收包和写音线程只检查内存中的原绑定，不查询系统网络或重新绑定进程。
    private fun isCurrent(permission: SessionPermission): Boolean = sessionProblem(permission) == null

    private fun sessionProblem(permission: SessionPermission): String? =
        when {
            !connectionReady() -> "connection-not-ready"
            permission.owner !== carLife() -> "session-changed"
            !permission.owner.isRunning -> "no-carlife"
            !keyCurrent(permission.key) || !permission.key.client.isConnectionCurrent(permission.key.epoch) -> "not-current"
            !permission.key.client.sessionActive -> "no-session"
            permission.key.client.controlChannelClosed -> "control-closed"
            !permission.binding.valid -> "binding-invalid"
            sessionBinding() !== permission.binding -> "binding-changed"
            else -> null
        }

    // 只接受内部固定原因。拒绝重复开启时保留已有授权及其状态。
    fun rejectSessionEnable(reason: String): Boolean {
        log("CAR-MIC: MIC_SESSION enabled=${sessionMicEnabled()} reason=$reason action=enable-rejected")
        return false
    }

    fun enableSessionMic(target: CarLifeSession? = carLife()): Boolean {
        if (!gate.isSupported()) return rejectSessionEnable("unsupported-build")
        if (target == null) return rejectSessionEnable("no-carlife")
        if (target !== carLife()) return rejectSessionEnable("session-changed")
        if (!connectionReady()) return rejectSessionEnable("connection-not-ready")
        val expected = revokeVersion.get()
        if (inProgress()) return rejectSessionEnable("in-progress")
        if (awaitingAnswer()) return rejectSessionEnable("feedback-pending")
        if (currentBlockedReason() != null) return rejectSessionEnable("blocked")
        val binding = sessionBinding() ?: return rejectSessionEnable("no-binding")
        if (!binding.valid) return rejectSessionEnable("binding-invalid")
        val prep = prepareInput(MicInputRoute.SHARED_100, formalCarLife = true, pcmOnly = true)
        val context = prep.context
        if (context?.network == null) {
            lastResult = "拒绝：${prep.reason}"
            return rejectSessionEnable(prep.reason.ifEmpty { "no-network" })
        }
        if (!java.util.Objects.equals(binding.network, context.network)) return rejectSessionEnable("network-mismatch")
        val permission = SessionPermission(target, ConnectionKey(context.client, context.epoch), binding)
        // 从确认到断开都观察通话，覆盖两次语音之间没有采集线程的待命期。
        val unregister =
            watchCallMode {
                synchronized(lock) {
                    permission.callInterrupted = true
                    if (sessionMic === permission) stopAll("call-busy")
                }
            } ?: return rejectSessionEnable("call-monitor-unavailable")
        synchronized(lock) {
            val reason =
                sessionProblem(permission) ?: when {
                    callBusy() -> "call-busy"
                    permission.callInterrupted -> "call-interrupted"
                    revokeVersion.get() != expected -> "revoked"
                    inProgress() -> "in-progress"
                    observations.pending != null -> "feedback-pending"
                    blockedReason != null -> "blocked"
                    type100Mutex.isInputBusy() -> "input-busy"
                    else -> null
                }
            if (reason != null) {
                unregister()
                return rejectSessionEnable(reason)
            }
            invalidateStartsLocked()
            gate.clear()
            voiceModuleTracker.reset()
            permission.unregister = unregister
            sessionMic = permission
            lastResult = "本次投屏已开启车机麦克风"
        }
        log("CAR-MIC: MIC_SESSION enabled=true mode=C_100")
        onSessionMicChanged()
        return true
    }

    private fun disableSessionLocked(reason: String) {
        val permission = sessionMic ?: return
        sessionMic = null
        finishKeyLocked(permission, "cancelled reason=$reason")
        permission.unregister?.invoke()
        log("CAR-MIC: MIC_SESSION enabled=false reason=$reason")
        onSessionMicChanged()
    }

    fun leaveExperimentPage() {
        synchronized(lock) {
            if (sessionMic == null) stopAll("page-left")
        }
    }

    fun arm(mode: CarMicExperiment): Boolean {
        val expected = revokeVersion.get()
        if (sessionMic != null) return false
        if (!gate.isSupported()) {
            lastResult = "不可用：仅 standardDebug"
            return false
        }
        if (mode.isImmediateInput) {
            lastResult = "B0 请直接启动"
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=arm accepted=false reason=immediate-only")
            return false
        }
        if (activeMode != null) {
            lastResult = "已有实验进行中：${activeMode?.name}"
            return false
        }
        if (awaitingAnswer()) return false
        val blocked = currentBlockedReason()
        if (mode.inputRoute != null && blocked != null) {
            lastResult = "输入流已 BLOCKED：$blocked"
            return false
        }
        if (rejectDisabled107(mode, "arm")) return false
        if (callBusy()) {
            lastResult = "拒绝：call-busy"
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=arm accepted=false reason=call-busy")
            return false
        }
        synchronized(lock) {
            if (sessionMic != null || revokeVersion.get() != expected || activeMode != null || awaitingAnswer() || !gate.arm(mode)) {
                return false
            }
            lastResult = "已授权 ${mode.name}（30s 内等待 0x10024）"
        }
        log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=arm accepted=true")
        return true
    }

    fun startImmediate(route: MicInputRoute): Boolean {
        if (!gate.isSupported()) {
            lastResult = "不可用：仅 standardDebug"
            return false
        }
        val expectedRevoke =
            synchronized(lock) {
                if (sessionMic != null) return false
                b0StartVersion
            }
        if (activeMode != null) {
            lastResult = "已有实验进行中：${activeMode?.name}"
            return false
        }
        if (awaitingAnswer()) return false
        val blocked = currentBlockedReason()
        if (blocked != null) {
            lastResult = "输入流已 BLOCKED：$blocked"
            return false
        }
        val mode =
            when (route) {
                MicInputRoute.INDEPENDENT_107 -> CarMicExperiment.B0_107
                MicInputRoute.SHARED_100 -> CarMicExperiment.B0_100
            }
        if (rejectDisabled107(mode, "user")) return false
        if (callBusy()) {
            lastResult = "拒绝：call-busy"
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=user accepted=false reason=call-busy")
            return false
        }
        synchronized(lock) {
            if (sessionMic != null || activeMode != null || b0StartVersion != expectedRevoke || !gate.armAndConsume(mode)) return false
            voiceModuleTracker.reset()
            b0Preflights++
        }
        try {
            val prep = prepareInput(route, formalCarLife = false)
            val context = prep.context
            if (context == null) {
                log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=user accepted=false reason=${prep.reason}")
                lastResult = "拒绝：${prep.reason}"
                return false
            }
            return launchInput(mode, context, entry = "user", expectedRevoke = expectedRevoke, requestedAtMs = nowMs())
        } finally {
            synchronized(lock) { b0Preflights-- }
        }
    }

    /** 只转发语音启动键。开流仍由收到的 0x10024 触发，按键等待不占用输入租约。 */
    fun onVoiceKey(
        client: AirPlayClient,
        epoch: Long,
        sequence: Long,
    ) {
        val permission = sessionMic
        if (permission == null || permission.key.client !== client || permission.key.epoch != epoch) {
            log("CAR-MIC: MIC_KEY sequence=$sequence result=ignored reason=no-matching-session")
            return
        }
        val key = VoiceKey(sequence, nowMs())
        synchronized(lock) {
            // 主线程计时回调可能迟到，不能吃掉已经过了等待窗的下一次按键。
            permission.pendingKey?.let { previous ->
                if (key.pressedAt - previous.pressedAt >= VOICE_KEY_WAIT_MS) finishKeyLocked(permission, "timeout")
            }
            if (permission.pendingKey != null || !canForwardKeyLocked(permission)) {
                log("CAR-MIC: MIC_KEY sequence=$sequence result=ignored reason=not-ready")
                return
            }
            permission.pendingKey = key
        }
        scheduleVoiceKeyTimeout(VOICE_KEY_WAIT_MS) {
            synchronized(lock) {
                if (permission.pendingKey === key) finishKeyLocked(permission, "timeout")
            }
        }
        dispatchVoiceKey {
            if (synchronized(lock) { permission.pendingKey !== key }) return@dispatchVoiceKey
            val sent =
                permission.owner.sendHardKey(CarLifeProtocol.HARD_KEY_VR_START) {
                    val busy = callBusy()
                    synchronized(lock) {
                        if (permission.pendingKey !== key || !canForwardKeyLocked(permission)) return@sendHardKey false
                        if (busy) {
                            stopAll("call-busy")
                            return@sendHardKey false
                        }
                        if (nowMs() - key.pressedAt >= VOICE_KEY_WAIT_MS) {
                            finishKeyLocked(permission, "timeout")
                            return@sendHardKey false
                        }
                        key.writing = true
                        true
                    }
                }
            synchronized(lock) {
                if (sent) {
                    log("CAR-MIC: MIC_KEY sequence=$sequence result=sent key=0x21")
                } else if (permission.pendingKey === key) {
                    finishKeyLocked(permission, "not-sent")
                }
            }
        }
    }

    private fun canForwardKeyLocked(permission: SessionPermission): Boolean =
        sessionMic === permission &&
            !permission.starting &&
            activeMode == null &&
            blockedReason == null &&
            !sessionVoiceModule.isActive() &&
            isCurrent(permission) &&
            permission.owner.isVideoRunning() &&
            permission.owner.isChannelOpen(CarLifeChannel.COMMAND) &&
            permission.owner.isChannelOpen(CarLifeChannel.VOICE) &&
            permission.owner.isChannelOpen(CarLifeChannel.TOUCH) &&
            !type100Mutex.isPlaybackBusy(isPlayback100Running)

    private fun finishKeyLocked(
        permission: SessionPermission,
        result: String,
    ) {
        val key = permission.pendingKey ?: return
        permission.pendingKey = null
        log("CAR-MIC: MIC_KEY sequence=${key.sequence} result=$result elapsedMs=${nowMs() - key.pressedAt}")
    }

    fun onVoiceCommand(
        kind: Int,
        modules: List<CarLifeProtocol.ModuleStatus> = emptyList(),
        source: CarLifeSession? = null,
    ) {
        if (kind == CarLifeProtocol.MD_MIC_RECOGNITION) return onRecognition(source)
        if (source != null && source !== carLife()) return
        when (kind) {
            CarLifeProtocol.MD_MODULE_STATUS -> onVoiceState(source, modules)
            CarLifeProtocol.MD_MIC_PREPARE -> onPrepare()
            CarLifeProtocol.MD_MIC_END -> onVoiceState(source, modules = null)
        }
    }

    private fun invalidateStartsLocked(fromVoiceModule: Boolean = false) {
        val version = revokeVersion.incrementAndGet()
        if (!fromVoiceModule) b0StartVersion = version
    }

    fun stopAll(reason: String) {
        val currentRun: InjectionRun?
        val currentInput: CarMicInputSession?
        val hadActive: Boolean
        synchronized(lock) {
            val armed = gate.armedMode()
            gate.clear()
            disableSessionLocked(reason)
            currentRun = injectionRun
            currentInput = inputSession
            hadActive = currentRun != null || currentInput != null
            currentRun?.stop(reason, normal = false)
            currentInput?.requestStop(reason)
            invalidateStartsLocked()
            if (armed != null) lastResult = "已撤销 ${armed.name} 授权"
            if (hadActive) lastResult = "停止中：$reason"
        }
        if (currentRun != null) {
            currentRun.writer?.close()
        }
    }

    fun resetForNewSession() {
        replies.reset()
        reconcileConnectionState()
        val currentRun: InjectionRun?
        val currentInput: CarMicInputSession?
        synchronized(lock) {
            gate.clear()
            disableSessionLocked("session-reset")
            currentRun = injectionRun
            currentInput = inputSession
            currentRun?.stop("session-reset", normal = false)
            currentInput?.requestStop("session-reset")
            invalidateStartsLocked()
            voiceModuleTracker.reset()
            sessionVoiceModule.reset()
            resetRecognitionLocked()
            lastPermissionHintMs = null
            if (blockedConnection == null) blockedReason = null
            lastResult = if (currentRun != null || currentInput != null) "停止中：session-reset" else "新会话已复位"
        }
        currentRun?.let {
            it.writer?.close()
        }
    }

    fun statusText(): String {
        if (!gate.isSupported()) return "supported=false（仅 standardDebug）"
        val blocked = currentBlockedReason()?.let { "$it（请断开投屏后重连）" } ?: "none"
        return "supported=true armed=${gate.armedMode()?.name ?: "none"} " +
            "active=${activeMode?.name ?: "none"} blocked=$blocked last=$lastResult"
    }

    fun inProgress(): Boolean = sessionMic != null || activeMode != null || gate.armedMode() != null

    fun panelStatus(): String {
        if (currentBlockedReason() != null) return "停麦未确认，请断开投屏并检查车机"
        if (sessionMic != null) {
            return when {
                sessionMicCapturing() -> "车机麦克风正在收音，本轮最长 30 秒"
                inputSession != null -> "正在确认车机停麦，完成后可再次点按"
                else -> "本次投屏待命中，可点屏幕语音入口或长按方向盘语音键"
            }
        }
        if (gate.armedMode() != null) return "等待触发，请在授权后 30 秒内点车机屏幕的语音入口"
        if (activeMode != null) {
            if (inputSession?.isStopping() == true) return "停止中，正在确认车机停麦"
            return lastResult
        }
        return when {
            lastResult == "拒绝：call-busy" -> "通话占用音频，请稍后再试"
            lastResult == "拒绝：BUSY" -> "车机音频通道正在播放，暂时无法收音"
            lastResult.startsWith("拒绝") -> "请检查投屏连接和车机麦克风设置"
            else -> "当前未收音，选择一项开始实验"
        }
    }

    fun expireAuthorization() {
        synchronized(lock) {
            val mode = gate.takeExpired() ?: return
            if (activeMode != null || observations.pending != null || mode !in CarMicExperiment.legacyFeedbackModes) return
            lastResult = "授权到期，未收到车机语音请求"
            observations.completed(routeToken.incrementAndGet(), mode, false, "not-triggered")
        }
    }

    private fun idleForPermissionHint(): Boolean =
        activeMode == null && b0Preflights == 0 && observations.pending == null && blockedReason == null

    private fun canHintForProjection(source: CarLifeSession): Boolean =
        source === carLife() &&
            source.isRunning &&
            source.isVideoRunning() &&
            connectionReady() &&
            source.isChannelOpen(CarLifeChannel.COMMAND) &&
            source.isChannelOpen(CarLifeChannel.VOICE)

    private fun resetRecognitionLocked() {
        recognitionRound++
        recognitionSeen = false
        unarmedRequestMs = null
    }

    private fun onRecognition(source: CarLifeSession?) {
        // 等锁前快照授权。确认弹窗或上一轮收尾过程中到达的旧请求不能借用新授权。
        val versionAtArrival = revokeVersion.get()
        val roundAtArrival = recognitionRound
        val permission = sessionMic
        val ticketId = gate.ticketId
        val unarmedAtArrival =
            source != null &&
                permission == null &&
                (gate.isUnarmedForRecognition(ticketId) || ticketId != gate.ticketId)
        val busy = permission != null && activeMode != null
        val idleAtArrival = permission == null && idleForPermissionHint()
        val previous = replies.afterStopRound
        val requestedAtMs = nowMs()
        if (source != null && source !== carLife()) return

        fun markIgnored() {
            if (previous != null && (source == null || source === carLife())) {
                replies.onIgnoredRecognition(requestedAtMs, previous)
            }
        }

        if (busy) {
            markIgnored()
            if (sessionMicStopping()) log("CAR-MIC: MIC_REQUEST mode=C_100 entry=0x10024 accepted=false reason=release-pending")
            return
        }
        val armed: CarMicExperiment?
        val expectedRevoke =
            synchronized(lock) {
                if (source != null && source !== carLife()) return
                // 等锁期间即使已发布许可、无需提示，也要记住无权首包。已结束的轮次不能影响下一轮。
                val retry = unarmedRequestMs?.let { sessionVoiceModule.isActive() || requestedAtMs - it < UNARMED_RETRY_MS } == true
                if (unarmedAtArrival && !retry && roundAtArrival == recognitionRound) unarmedRequestMs = requestedAtMs
                if (permission !== sessionMic) return markIgnored()
                if (retry && !unarmedAtArrival) return markIgnored()
                if (permission != null) {
                    if (permission.starting || activeMode != null) return markIgnored()
                    permission.pendingKey?.let { key ->
                        val result =
                            when {
                                requestedAtMs - key.pressedAt >= VOICE_KEY_WAIT_MS -> "timeout"
                                key.writing -> "request"
                                else -> "cancelled reason=recognition-first"
                            }
                        finishKeyLocked(permission, result)
                    }
                    armed = CarMicExperiment.C_100
                } else {
                    // 无票判定和计数一起完成，避免最后一项反馈或定时器在两步之间结算。
                    armed =
                        synchronized(replies) {
                            gate.takeForRecognition(ticketId).also { if (it == null) markIgnored() }
                        }
                }
                if (armed == null) {
                    if (!idleAtArrival || versionAtArrival != revokeVersion.get()) return
                    if (!idleForPermissionHint()) return
                    if (!gate.isUnarmedForRecognition(ticketId)) return
                    if (source == null || !canHintForProjection(source)) return
                    if (recognitionSeen) return
                    recognitionSeen = true
                    lastPermissionHintMs?.let { if (requestedAtMs - it < PERMISSION_HINT_INTERVAL_MS) return }
                    lastPermissionHintMs = requestedAtMs
                } else {
                    // 单轮票在预检前已经消费，期间的重复请求也属于本轮。
                    unarmedRequestMs = null
                    recognitionSeen = true
                    if (armed.isImmediateInput) {
                        log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=immediate-only")
                        return markIgnored()
                    }
                    if (rejectDisabled107(armed, "0x10024")) return markIgnored()
                    if (activeMode != null || awaitingAnswer()) {
                        log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=busy")
                        return markIgnored()
                    }
                    permission?.starting = true
                    voiceModuleTracker.reset()
                }
                revokeVersion.get()
            }
        if (armed == null) {
            if (source != null && canHintForProjection(source)) {
                log("CAR-MIC: MIC_REQUEST entry=0x10024 accepted=false reason=no-permission")
                onMicPermissionNeeded(source)
            }
            return
        }
        if (permission != null) {
            startSessionInput(permission, expectedRevoke, requestedAtMs)
        } else {
            startSingleRecognition(armed, expectedRevoke, requestedAtMs)
        }
        // 启动成功时 begin 已结算旧窗。预检失败且旧窗仍在时才记干扰。
        markIgnored()
    }

    private fun startSingleRecognition(
        armed: CarMicExperiment,
        expectedRevoke: Long,
        requestedAtMs: Long,
    ) {
        val busy = callBusy()
        if (revokeVersion.get() != expectedRevoke) {
            log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=expired")
            return
        }
        if (busy) return rejectTrigger(armed, expectedRevoke, "call-busy")
        if (armed.isInjection || armed.isNoInput) {
            startInjection(armed, expectedRevoke)
            return
        }
        val route = armed.inputRoute ?: return
        val blocked = currentBlockedReason()
        if (blocked != null) {
            log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=blocked")
            lastResult = "输入流已 BLOCKED：$blocked"
            return
        }
        val owner = carLife()
        val prep = prepareInput(route, formalCarLife = true, pcmOnly = armed == CarMicExperiment.C_100)
        val context = prep.context
        if (context == null || owner == null || carLife() !== owner) {
            return rejectTrigger(armed, expectedRevoke, prep.reason.ifEmpty { "session-invalid" })
        }
        launchInput(armed, context, "0x10024", expectedRevoke, requestedAtMs, owner)
    }

    private fun startSessionInput(
        permission: SessionPermission,
        expectedRevoke: Long,
        requestedAtMs: Long,
    ) {
        var started = false
        var reason = "session-invalid"
        try {
            val prep = prepareInput(MicInputRoute.SHARED_100, formalCarLife = true, pcmOnly = true)
            val context = prep.context
            if (context == null) {
                reason = prep.reason
                return
            }
            if (context.client !== permission.key.client ||
                context.epoch != permission.key.epoch ||
                !java.util.Objects.equals(context.network, permission.binding.network) ||
                !isCurrent(permission)
            ) {
                return
            }
            context.permission = permission
            reason = "start-rejected"
            started = launchInput(CarMicExperiment.C_100, context, "0x10024", expectedRevoke, requestedAtMs, permission.owner)
        } finally {
            synchronized(lock) {
                permission.starting = false
                if (!started && sessionMic === permission) {
                    lastResult = "拒绝：$reason"
                    disableSessionLocked(reason)
                }
            }
        }
    }

    private fun rejectTrigger(
        mode: CarMicExperiment,
        expectedRevoke: Long,
        reason: String,
    ) {
        log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=$reason")
        synchronized(lock) {
            if (activeMode != null || observations.pending != null || revokeVersion.get() != expectedRevoke) return
            lastResult = "拒绝：$reason"
            if (mode != CarMicExperiment.C_100) return
            observations.completed(routeToken.incrementAndGet(), mode, false, reason)
        }
        notifyRunFinished(mode, lastResult)
    }

    private fun onPrepare() {
        val run =
            synchronized(lock) {
                val current = injectionRun ?: return
                if (activeMode != CarMicExperiment.A1_PREPARED) return
                if (preparedSent || current.stopReason != null) return
                preparedSent = true
                current
            }
        Thread({
            val sent =
                run.session.sendVoicePrepared {
                    synchronized(lock) {
                        injectionRun === run &&
                            activeMode == CarMicExperiment.A1_PREPARED &&
                            routeToken.get() == run.token &&
                            run.stopReason == null
                    }
                }
            log("CAR-MIC: MIC_REQUEST mode=A1_PREPARED entry=0x10071 sent0x18072=$sent")
        }, "car-mic-prepared-${run.token}").apply {
            isDaemon = true
            start()
        }
    }

    /** 在同一临界区确认退出并撤销待发键，避免误取消退出之后才按下的新键。 */
    private fun onVoiceState(
        source: CarLifeSession?,
        modules: List<CarLifeProtocol.ModuleStatus>?,
    ) {
        val fromVoiceModule = modules != null
        val reason = if (fromVoiceModule) "voice-exit" else "recognition-end"
        val mode: CarMicExperiment?
        val run: InjectionRun?
        synchronized(lock) {
            if (source != null && source !== carLife()) return
            if (modules != null) {
                // 无模块起始的请求只保护 2 秒，之后首次出现的 4=1 属于新一轮。
                val waitingSince = unarmedRequestMs?.takeUnless { sessionVoiceModule.isActive() }
                if (sessionVoiceModule.onModuleStatus(modules) ||
                    (waitingSince != null && sessionVoiceModule.isActive() && nowMs() - waitingSince >= UNARMED_RETRY_MS)
                ) {
                    resetRecognitionLocked()
                }
                if (!voiceModuleTracker.onModuleStatus(modules)) return
            } else {
                // 0x10023 已明确结束，后到的 4=0 不能再次结束同一轮。
                resetRecognitionLocked()
                sessionVoiceModule.reset()
                voiceModuleTracker.reset()
            }
            mode = activeMode
            sessionMic?.let { finishKeyLocked(it, "cancelled reason=$reason") }
            if (fromVoiceModule && mode?.isImmediateInput == true) {
                log("CAR-MIC: VOICE_MODULE exit ignored active=${mode.name}")
                return
            }
            run = injectionRun
            if (mode?.isInjection == true || mode?.isNoInput == true) run?.stop(reason, normal = false)
            // 先发布结束原因并停写，再撤销代次，避免收音线程把正常退出误判为连接失效。
            if (mode?.inputRoute != null) {
                inputSession?.requestStop(reason)
                lastResult = "停止中：$reason"
            }
            invalidateStartsLocked(fromVoiceModule)
        }
        if (fromVoiceModule) log("CAR-MIC: VOICE_MODULE exit active=${mode?.name ?: "none"}")
        if (mode?.isInjection == true || mode?.isNoInput == true) {
            run?.writer?.close()
            return
        }
    }

    private fun startInjection(
        mode: CarMicExperiment,
        expectedRevoke: Long,
    ) {
        val session = carLife()
        if (session == null || !session.isRunning) {
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=no-carlife")
            lastResult = "拒绝：no-carlife"
            return
        }
        if (revokeVersion.get() != expectedRevoke) {
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=revoked")
            lastResult = "已撤销：${mode.label}"
            return
        }
        if (callBusy()) {
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=call-busy")
            lastResult = "拒绝：call-busy"
            return
        }
        val receivedAt = nowMs()
        var runToken = 0L
        var runRevoke = 0L
        val run =
            synchronized(lock) {
                if (activeMode != null || observations.pending != null) {
                    log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=busy")
                    return
                }
                if (revokeVersion.get() != expectedRevoke) {
                    log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=false reason=revoked")
                    lastResult = "已撤销：${mode.label}"
                    return
                }
                runToken = routeToken.incrementAndGet()
                runRevoke = revokeVersion.get()
                InjectionRun(runToken, mode, session, receivedAt).also {
                    activeMode = mode
                    injectionRun = it
                    preparedSent = false
                    lastResult =
                        if (mode.isNoInput) {
                            "运行中 ${mode.label}（等待语音态退出）"
                        } else {
                            "运行中 ${mode.label}（等待 ${injectionDelayMs}ms 后注入固定短句）"
                        }
                }
            }
        if (mode == CarMicExperiment.A1) replies.begin(runToken, mode)
        if (mode.isNoInput) {
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=true short=none")
        } else {
            log(
                "CAR-MIC: MIC_REQUEST mode=${mode.name} entry=0x10024 accepted=true " +
                    "short=${mode.phraseId} delayMs=$injectionDelayMs round=$runToken",
            )
        }
        Thread({ runInjection(run) }, "car-mic-a1-${mode.name.lowercase()}").apply {
            isDaemon = true
            start()
        }
        startCallMonitor(runToken, runRevoke)
    }

    private fun startCallMonitor(
        token: Long,
        revoke: Long,
    ) {
        Thread(
            {
                while (routeToken.get() == token && revokeVersion.get() == revoke && activeMode != null) {
                    try {
                        Thread.sleep(callMonitorIntervalMs)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (routeToken.get() != token || revokeVersion.get() != revoke) return@Thread
                    if (callBusy()) {
                        synchronized(lock) {
                            if (routeToken.get() != token || revokeVersion.get() != revoke || activeMode == null) return@Thread
                            log("CAR-MIC: CALL_BUSY mode=${activeMode?.name ?: "none"} action=stop")
                            stopAll("call-busy")
                        }
                        return@Thread
                    }
                }
            },
            "car-mic-call-monitor-$token",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun runInjection(run: InjectionRun) {
        var writer: MicVoiceWriter? = null
        var frames = 0
        var complete = false
        var logged = false
        try {
            if (run.mode.isNoInput) {
                val deadline = run.receivedAtMs + noInputTimeoutMs
                while (run.stopReason == null && nowMs() < deadline) {
                    try {
                        Thread.sleep(10L)
                    } catch (_: InterruptedException) {
                        run.stop("interrupted", normal = false)
                        break
                    }
                }
                val reason = run.stopReason ?: "timeout"
                log("CAR-MIC: MIC_NO_INPUT mode=${run.mode.name} stop=$reason elapsedMs=${nowMs() - run.receivedAtMs}")
                logged = true
                lastResult = "无输入结束 ${run.mode.name} stop=$reason"
                return
            }
            val phrase = run.mode.phraseId ?: return
            val bytes = loadWav(phrase)
            val pcm = bytes?.let { MicWav.pcm16Mono16k(it) }
            val frameSize = MicVoiceWriter.PCM_FRAME_BYTES
            if (pcm == null || pcm.size < frameSize) {
                log("CAR-MIC: MIC_VR_WRITE mode=${run.mode.name} round=${run.token} frames=0 reason=no-debug-wav")
                lastResult = "失败：调试 WAV 不可用"
                logged = true
                return
            }
            if (!sleepUntil(run.receivedAtMs + injectionDelayMs, run)) return
            if (run.stopReason != null) return
            val live = carLife()
            if (live !== run.session || !live.isRunning) {
                run.stop("session-invalid", normal = false)
                return
            }
            val opened = run.session.openVoiceMicWriter(authorized = { run.stopReason == null && carLife() === run.session })
            if (opened == null) {
                log("CAR-MIC: MIC_VR_WRITE mode=${run.mode.name} round=${run.token} frames=0 reason=VOICE_WRITE_FAILED")
                lastResult = "失败：VOICE 写线程未建立"
                logged = true
                return
            }
            writer = opened
            run.writer = opened
            val scheduledStart = run.receivedAtMs + injectionDelayMs
            val streamStart = maxOf(nowMs(), scheduledStart)
            val totalFrames = pcm.size / frameSize
            val deadline = streamStart + MAX_PHRASE_MS
            for (index in 0 until totalFrames) {
                if (run.stopReason != null) break
                if (carLife() !== run.session || !run.session.isRunning) {
                    run.stop("session-invalid", normal = false)
                    break
                }
                val due = streamStart + index * FRAME_INTERVAL_MS
                if (due >= deadline) {
                    run.stop("phrase-limit", normal = true)
                    break
                }
                if (!sleepUntil(due, run)) break
                if (run.stopReason != null) break
                val frame = pcm.copyOfRange(index * frameSize, (index + 1) * frameSize)
                if (!opened.offerPcm(frame)) break
                frames++
            }
            val normal = run.stopReason == null || run.normalStop
            val stats: String
            val stopped: Boolean
            if (normal) {
                stats = opened.finish(sendDone = run.mode == CarMicExperiment.A1_DONE)
                stopped = opened.awaitStopped(WRITER_STOP_WAIT_MS)
            } else {
                opened.close()
                stopped = opened.awaitStopped(WRITER_STOP_WAIT_MS)
                stats = opened.statsSummary()
            }
            run.session.clearVoiceMicWriter(opened)
            complete = stopped && run.stopReason == null && !opened.hasFailed() && opened.sentFrames() == totalFrames
            if (!stopped) {
                synchronized(lock) { if (blockedConnection == null) blockedReason = "VOICE_WRITER_STUCK" }
                log("CAR-MIC: BLOCKED mode=${run.mode.name} reason=VOICE_WRITER_STUCK")
            }
            log(
                "CAR-MIC: MIC_VR_WRITE mode=${run.mode.name} round=${run.token} offeredFrames=$frames " +
                    "stop=${run.stopReason ?: "phrase-complete"} writerStopped=$stopped $stats",
            )
            logged = true
            lastResult =
                "注入结束 ${run.mode.name} frames=$frames stop=${run.stopReason ?: "phrase-complete"}" +
                if (stopped) "" else " blocked=VOICE_WRITER_STUCK"
        } catch (error: Exception) {
            if (writer != null) {
                writer.close()
                val stopped = writer.awaitStopped(WRITER_STOP_WAIT_MS)
                run.session.clearVoiceMicWriter(writer)
                if (!stopped) {
                    synchronized(lock) { if (blockedConnection == null) blockedReason = "VOICE_WRITER_STUCK" }
                    log("CAR-MIC: BLOCKED mode=${run.mode.name} reason=VOICE_WRITER_STUCK")
                }
            }
            log("CAR-MIC: MIC_VR_WRITE mode=${run.mode.name} round=${run.token} 失败 reason=${error.javaClass.simpleName}")
            logged = true
            lastResult = "注入失败：${error.javaClass.simpleName}"
        } finally {
            if (!logged) {
                log(
                    "CAR-MIC: MIC_VR_WRITE mode=${run.mode.name} round=${run.token} offeredFrames=$frames frames=0 " +
                        "stop=${run.stopReason ?: "not-started"} writer=not-opened",
                )
            }
            run.writer = null
            if (run.mode == CarMicExperiment.A1) finishReplyWindow(run.token)
            var finishedResult: String? = null
            synchronized(lock) {
                if (injectionRun === run) {
                    injectionRun = null
                    observations.completed(
                        run.token,
                        run.mode,
                        complete,
                        run.stopReason ?: if (complete) "phrase-complete" else "injection-incomplete",
                    )
                    activeMode = null
                    voiceModuleTracker.reset()
                    if (!logged) {
                        lastResult = "停止 ${run.mode.name} stop=${run.stopReason ?: "not-started"}"
                    }
                    finishedResult = lastResult
                }
            }
            finishedResult?.let { notifyRunFinished(run.mode, it) }
        }
    }

    private fun sleepUntil(
        deadlineMs: Long,
        run: InjectionRun,
    ): Boolean {
        while (true) {
            if (run.stopReason != null) return false
            val remaining = deadlineMs - nowMs()
            if (remaining <= 0) return true
            try {
                Thread.sleep(minOf(remaining, 10L))
            } catch (_: InterruptedException) {
                run.stop("interrupted", normal = false)
                return false
            }
        }
    }

    private fun prepareInput(
        route: MicInputRoute,
        formalCarLife: Boolean,
        pcmOnly: Boolean = false,
    ): InputPrep {
        if (callBusy()) return InputPrep(null, "call-busy")
        if (route == MicInputRoute.SHARED_100 && type100Mutex.isPlaybackBusy(isPlayback100Running)) {
            return InputPrep(null, "BUSY")
        }
        val activeClient = client() ?: return InputPrep(null, "no-client")
        val epoch = activeClient.connectionGeneration
        if (!activeClient.isConnectionCurrent(epoch)) return InputPrep(null, "not-current")
        if (!activeClient.sessionActive) return InputPrep(null, "no-session")
        if (formalCarLife) {
            val session = carLife() ?: return InputPrep(null, "no-carlife")
            if (!session.isRunning) return InputPrep(null, "no-carlife")
            if (!session.isVideoRunning()) return InputPrep(null, "no-video")
            if (!session.isChannelOpen(CarLifeChannel.COMMAND)) return InputPrep(null, "no-command")
            if (!session.isChannelOpen(CarLifeChannel.VOICE)) return InputPrep(null, "no-voice")
        }
        val secret = sharedSecret()?.takeIf { it.isNotEmpty() } ?: return InputPrep(null, "no-secret")
        val activeNetwork = network() ?: return InputPrep(null, "no-network")
        val peer = activeClient.currentPeerAddress() ?: return InputPrep(null, "no-peer")
        // 已声明 100 PCM 时无需在界面或命令线程探测 Opus，C100 也不回退到未验证的编码。
        val pcm = if (route == MicInputRoute.SHARED_100) activeClient.micInputProfile(route, false) else null
        val profile = pcm ?: (if (pcmOnly) null else activeClient.micInputProfile(route, opusSupported()))
        if (profile == null) return InputPrep(null, "UNSUPPORTED")
        return InputPrep(InputContext(activeClient, epoch, secret, activeNetwork, peer, profile), "")
    }

    private fun launchInput(
        mode: CarMicExperiment,
        context: InputContext,
        entry: String,
        expectedRevoke: Long,
        requestedAtMs: Long,
        owner: CarLifeSession? = null,
    ): Boolean {
        var runToken = 0L
        var runRevoke = 0L
        lateinit var session: CarMicInputSession
        val permission = context.permission
        synchronized(lock) {
            if (sessionMic !== permission || (permission != null && (!isCurrent(permission) || blockedReason != null))) return false
            if (activeMode != null || observations.pending != null) {
                log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=false reason=busy")
                return false
            }
            if (callBusy()) {
                log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=false reason=call-busy")
                lastResult = "拒绝：call-busy"
                return false
            }
            val startVersion = if (mode.isImmediateInput) b0StartVersion else revokeVersion.get()
            if (startVersion != expectedRevoke) {
                log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=false reason=revoked")
                lastResult = "已撤销：${mode.label}"
                return false
            }
            runToken = routeToken.incrementAndGet()
            if (mode.inputRoute == MicInputRoute.SHARED_100) {
                val mutexLease = type100Mutex.tryAcquireInput(isPlayback100Running)
                if (mutexLease == null) {
                    log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=false reason=BUSY")
                    lastResult = "拒绝：BUSY"
                    return false
                }
                input100Leases[runToken] = InputLease(ConnectionKey(context.client, context.epoch), mutexLease)
            }
            runRevoke = revokeVersion.get()
            val connectionId = randomConnectionId()

            fun formalCarLifeReady(): Boolean {
                if (mode.isImmediateInput) return true
                return owner != null &&
                    owner === carLife() &&
                    owner.isRunning &&
                    owner.isVideoRunning() &&
                    owner.isChannelOpen(CarLifeChannel.COMMAND) &&
                    owner.isChannelOpen(CarLifeChannel.VOICE)
            }

            fun authorized() =
                routeToken.get() == runToken &&
                    revokeVersion.get() == runRevoke &&
                    (permission == null || (sessionMic === permission && isCurrent(permission))) &&
                    activeMode == mode &&
                    inputSession === session &&
                    !session.isStopping() &&
                    client() === context.client &&
                    context.client.isConnectionCurrent(context.epoch) &&
                    context.client.sessionActive &&
                    formalCarLifeReady()

            val live =
                if (mode == CarMicExperiment.C_100) {
                    LiveMicUplink(checkNotNull(owner), requestedAtMs, nowMs, ::authorized)
                } else {
                    null
                }
            context.live = live

            fun withinSetupWindow() = live == null || nowMs() - requestedAtMs < LiveMicUplink.FIRST_PCM_MS

            fun denied(reason: String) = MicInputSetupOutcome("denied", MicInputProfileSelector.rejected(reason), 0, false)

            session =
                CarMicInputSession(
                    profile = context.profile,
                    sharedSecret = context.secret,
                    connectionId = connectionId,
                    epoch = context.epoch,
                    peerAddress = context.peer,
                    network = context.network,
                    setup = { profile, id, port, epoch ->
                        when {
                            !authorized() || callBusy() -> denied("not-authorized")
                            live != null && !live.open() -> denied("voice-unavailable")
                            !withinSetupWindow() -> denied("first-pcm-timeout")
                            else -> {
                                onInputSetupAttempt()
                                val remaining =
                                    if (live != null) {
                                        (LiveMicUplink.FIRST_PCM_MS - (nowMs() - requestedAtMs)).coerceAtLeast(1L).toInt()
                                    } else {
                                        3_000
                                    }
                                context.client.setupMicInput(profile, id, port, epoch, remaining) {
                                    authorized() && withinSetupWindow()
                                }
                            }
                        }
                    },
                    teardown = { streamType, epoch -> context.client.teardownMicInput(streamType, epoch) },
                    isValid = ::authorized,
                    sink = { pcm ->
                        if (live != null && !live.offer(pcm)) session.requestStop("voice-write-failed")
                    },
                    log = { line -> log("$line round=$runToken experiment=${mode.name}") },
                    onFinished = { finished -> finishInput(runToken, finished, context) },
                    releaseValid = { context.client.isConnectionCurrent(context.epoch) },
                    nowMs = nowMs,
                    requestedAtMs = if (live != null) requestedAtMs else null,
                    maxDurationMs = LiveMicUplink.MAX_DURATION_MS,
                    firstPcmTimeoutMs = if (live != null) LiveMicUplink.FIRST_PCM_MS else 5_000L,
                    idleTimeoutMs = if (live != null) 1_000L else 3_000L,
                    onCaptureStopped = {
                        live?.stop()
                        if (live != null) replies.onCaptureStopped(runToken)
                        if (permission != null) onSessionMicChanged()
                    },
                )
            activeMode = mode
            inputSession = session
            sessionMicInput = session.takeIf { permission != null }
            if (live != null) replies.begin(runToken, mode)
            lastResult = "运行中 ${mode.label}"
        }
        if (permission != null) onSessionMicChanged()
        log(
            "CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=true " +
                "format=${context.profile.label} round=$runToken session=${permission != null}",
        )
        if (!session.start()) {
            finishInput(runToken, session, context)
            return false
        }
        startCallMonitor(runToken, runRevoke)
        return true
    }

    private fun finishInput(
        runToken: Long,
        session: CarMicInputSession,
        context: InputContext,
    ) {
        val info = session.endInfo
        val live = context.live
        val writerStopped = live?.finish() ?: true
        if (live != null) {
            finishReplyWindow(runToken)
            log(
                "CAR-MIC: MIC_VR_WRITE mode=C_100 round=$runToken stop=${info?.reason} writerStopped=$writerStopped " +
                    "firstPcmMs=${info?.firstPcmMs} ${live.stats()}",
            )
        }
        val key = ConnectionKey(context.client, context.epoch)
        val connectionCurrent = keyCurrent(key)
        val blocked =
            if (info == null) {
                null
            } else {
                when {
                    info.setupUncertain -> "SETUP_UNKNOWN"
                    info.releaseExpected && info.remoteRelease != "ok" -> "RELEASE_UNKNOWN"
                    info.remoteRelease == "ok" && !info.observeComplete -> "RELEASE_UNOBSERVED"
                    info.observePeerPackets > 0 -> "RTP_AFTER_TEARDOWN"
                    !writerStopped -> "VOICE_WRITER_STUCK"
                    else -> null
                }
            }
        val current = synchronized(lock) { routeToken.get() == runToken }
        if (info != null) {
            if (blocked != null) {
                if (connectionCurrent) {
                    synchronized(lock) {
                        blockedReason = blocked
                        blockedConnection = key
                    }
                    log("CAR-MIC: BLOCKED mode=${info.mode} reason=$blocked")
                } else {
                    log("CAR-MIC: BLOCKED mode=${info.mode} reason=$blocked staleConnection=true")
                }
            }
            if (current) {
                lastResult =
                    "结束 ${info.mode} reason=${info.reason} release=${info.remoteRelease} " +
                    "obsPeer=${info.observePeerPackets}" +
                    (blocked?.takeIf { connectionCurrent }?.let { " blocked=$it" } ?: "")
            }
        }
        val keepLease = blocked != null && connectionCurrent
        if (!keepLease) releaseInput100Lease(runToken)
        var finished: Pair<CarMicExperiment, String>? = null
        synchronized(lock) {
            if (current && inputSession === session) {
                inputSession = null
                sessionMicInput = null
                val mode = activeMode
                if (mode?.inputRoute != null) {
                    val reason = info?.reason ?: "start-failed"
                    val normalEnd =
                        if (mode.isImmediateInput) {
                            reason == "user-stop" || reason == "max-duration"
                        } else {
                            reason == "voice-exit" || reason == "recognition-end"
                        }
                    val usable =
                        normalEnd &&
                            connectionCurrent &&
                            info?.setupAccepted == true &&
                            info.decodedSamples > 0 &&
                            (live == null || live.hasSentAudio())
                    val permission = context.permission
                    if (permission == null) {
                        observations.completed(runToken, mode, usable, reason, releaseWarning = blocked != null)
                    } else {
                        val valid = usable && blocked == null
                        log(
                            "CAR-MIC: MIC_RESULT round=$runToken mode=C_100 valid=$valid reason=$reason " +
                                "releaseWarning=${blocked != null} session=true",
                        )
                        if (sessionMic === permission && (!valid || !isCurrent(permission))) {
                            disableSessionLocked(blocked ?: reason)
                        }
                    }
                    activeMode = null
                    finished = mode to lastResult
                }
                voiceModuleTracker.reset()
            }
        }
        // 授权可能已撤销，释放结束后仍要刷新停麦状态或警告。
        if (keepLease || (context.permission != null && finished != null)) onSessionMicChanged()
        finished?.let { (mode, result) -> notifyRunFinished(mode, result) }
    }

    private fun finishReplyWindow(round: Long) {
        replies.end(round)
        scheduleReplySummary()
    }

    private fun notifyRunFinished(
        mode: CarMicExperiment,
        result: String,
    ) {
        try {
            onRunFinished(mode, result)
        } catch (error: Exception) {
            log("CAR-MIC: 完成回调异常 mode=${mode.name} reason=${error.javaClass.simpleName}")
        }
    }

    private fun releaseInput100Lease(runToken: Long) {
        val lease = synchronized(lock) { input100Leases.remove(runToken) }
        if (lease != null) type100Mutex.releaseInput(lease.mutexLease)
    }

    private fun randomConnectionId(): Long = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)

    companion object {
        const val INJECTION_DELAY_MS = 100L
        const val NO_INPUT_TIMEOUT_MS = 8_000L
        private const val MAX_PHRASE_MS = 3_000L
        private const val FRAME_INTERVAL_MS = 32L
        private const val CALL_MONITOR_INTERVAL_MS = 250L
        private const val VOICE_KEY_WAIT_MS = 2_000L
        private const val UNARMED_RETRY_MS = 2_000L
        private const val PERMISSION_HINT_INTERVAL_MS = 5_000L
        private const val WRITER_STOP_WAIT_MS = MicVoiceWriter.WRITE_TIMEOUT_MS + 500L
    }
}
