package com.mcarplay.app.carmic

import android.net.Network
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * 仅 standardDebug 可单次授权。C100 将车机音频送入原 9242，A1 只注入固定短句，B 族只收音。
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
    private val random = SecureRandom()
    private val voiceModuleTracker = MicVoiceModuleTracker()
    private val input100Leases = HashMap<Long, InputLease>()
    val observations = CarMicObservations(log)

    @Volatile
    private var activeMode: CarMicExperiment? = null

    @Volatile
    private var inputSession: CarMicInputSession? = null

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
        val active = client()
        val stale = ArrayList<InputLease>()
        synchronized(lock) {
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
            }
        }
        stale.forEach { type100Mutex.releaseInput(it.mutexLease) }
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
        reconcileConnectionState()
    }

    fun arm(mode: CarMicExperiment): Boolean {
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
            if (activeMode != null || awaitingAnswer() || !gate.arm(mode)) return false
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
        val expectedRevoke = synchronized(lock) { b0StartVersion }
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
        voiceModuleTracker.reset()
        if (!gate.armAndConsume(mode)) return false
        val prep = prepareInput(route, formalCarLife = false)
        val context = prep.context
        if (context == null) {
            log("CAR-MIC: MIC_REQUEST mode=${mode.name} entry=user accepted=false reason=${prep.reason}")
            lastResult = "拒绝：${prep.reason}"
            return false
        }
        return launchInput(mode, context, entry = "user", expectedRevoke = expectedRevoke, requestedAtMs = nowMs())
    }

    fun onVoiceCommand(
        kind: Int,
        modules: List<CarLifeProtocol.ModuleStatus> = emptyList(),
    ) {
        when (kind) {
            CarLifeProtocol.MD_MODULE_STATUS -> onModuleStatus(modules)
            CarLifeProtocol.MD_MIC_RECOGNITION -> onRecognition()
            CarLifeProtocol.MD_MIC_PREPARE -> onPrepare()
            CarLifeProtocol.MD_MIC_END -> onMicEnd()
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
        reconcileConnectionState()
        val currentRun: InjectionRun?
        val currentInput: CarMicInputSession?
        synchronized(lock) {
            gate.clear()
            currentRun = injectionRun
            currentInput = inputSession
            currentRun?.stop("session-reset", normal = false)
            currentInput?.requestStop("session-reset")
            invalidateStartsLocked()
            voiceModuleTracker.reset()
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

    fun inProgress(): Boolean = activeMode != null || gate.armedMode() != null

    fun panelStatus(): String {
        if (currentBlockedReason() != null) return "停麦未确认，请断开投屏并检查车机"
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
            if (activeMode != null || observations.pending != null || mode !in CarMicExperiment.selectableModes) return
            lastResult = "授权到期，未收到车机语音请求"
            observations.completed(routeToken.incrementAndGet(), mode, false, "not-triggered")
        }
    }

    private fun onModuleStatus(modules: List<CarLifeProtocol.ModuleStatus>) {
        if (voiceModuleTracker.onModuleStatus(modules)) revokeCurrent("voice-exit", fromVoiceModule = true)
    }

    private fun onRecognition() {
        val requestedAtMs = nowMs()
        val armed: CarMicExperiment
        val expectedRevoke =
            synchronized(lock) {
                armed = gate.takeForRecognition() ?: return
                if (armed.isImmediateInput) {
                    log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=immediate-only")
                    return
                }
                if (rejectDisabled107(armed, "0x10024")) return
                if (activeMode != null || awaitingAnswer()) {
                    log("CAR-MIC: MIC_REQUEST mode=${armed.name} entry=0x10024 accepted=false reason=busy")
                    return
                }
                voiceModuleTracker.reset()
                revokeVersion.get()
            }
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

    private fun onMicEnd() {
        revokeCurrent("recognition-end")
    }

    private fun revokeCurrent(
        reason: String,
        fromVoiceModule: Boolean = false,
    ) {
        val mode: CarMicExperiment?
        val run: InjectionRun?
        synchronized(lock) {
            mode = activeMode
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
                        log("CAR-MIC: CALL_BUSY mode=${activeMode?.name ?: "none"} action=stop")
                        stopAll("call-busy")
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
        synchronized(lock) {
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
                    onCaptureStopped = { live?.stop() },
                )
            activeMode = mode
            inputSession = session
            lastResult = "运行中 ${mode.label}"
        }
        log(
            "CAR-MIC: MIC_REQUEST mode=${mode.name} entry=$entry accepted=true " +
                "format=${context.profile.label} round=$runToken",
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
                    observations.completed(runToken, mode, usable, reason, releaseWarning = blocked != null)
                    activeMode = null
                    finished = mode to lastResult
                }
                voiceModuleTracker.reset()
            }
        }
        finished?.let { (mode, result) -> notifyRunFinished(mode, result) }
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
        private const val WRITER_STOP_WAIT_MS = MicVoiceWriter.WRITE_TIMEOUT_MS + 500L
    }
}
