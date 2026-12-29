package com.mcarplay.app.carlife

import android.app.Application
import android.os.SystemClock
import com.mcarplay.app.audio.requestAudioThreadPriority
import com.mcarplay.app.carmic.MicVoiceWriter
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.diagnostics.DiagnosticExportPolicy
import com.mcarplay.app.media.CarWithAutoPlay
import com.mcarplay.app.util.Bg
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Bridges a live CarWith/CarLife session into the CarPlay sender.
 *
 * CarWith owns the seven TCP listeners. mcarplay opens its exported entry with
 * an ordinary app intent, waits until
 * every channel is connected, then starts the authenticated handshake. Any
 * command/video disconnect tears down the media session so stale frames are
 * never submitted.
 */
class CarLifeSession(
    application: Application,
    private val onAccessUnit: (CarLifeVideoAccessUnit) -> Unit,
    private val onAudioEvent: (CarLifeChannel, CarLifeAudioEvent) -> Unit = { _, _ -> },
    private val onEnded: (String) -> Unit,
    private val log: (String) -> Unit,
    private val launchStrategy: CarLifeLaunchStrategy = CarLifeLaunchStrategy.COMPATIBLE,
    /** 向 CarWith 请求的编码尺寸；null 时沿用协议默认值。CarWith 可能不采纳。 */
    private val requestedVideoSize: Pair<Int, Int>? = null,
    private val isAppInForeground: () -> Boolean = CarLifeLauncher::isAppInForeground,
    private val connectorFactory: (String, (Int) -> Socket) -> CarLifeChannelConnector =
        { _, connect ->
            CarLifeChannelConnector(connect, log = log)
        },
    private val requestPublicEntry: (canLaunch: () -> Boolean) -> CarLifeLauncher.EntryLaunchResult =
        { canLaunch -> CarLifeLauncher.requestPublicEntry(application, canLaunch) },
    private val requestLegacyEntry: () -> CarLifeLauncher.EntryLaunchResult = { CarLifeLauncher.requestLegacyCarWithService(application) },
    private val requestSettingsEntry: () -> CarLifeLauncher.EntryLaunchResult = { CarLifeLauncher.requestCarWithSettings(application) },
    private val attachedFirstFrameWaitMs: Long = ATTACHED_FIRST_FRAME_WAIT_MS,
    private val notificationSnapshot: () -> CarWithNotificationSnapshot = CarWithNotificationProbe::snapshot,
    /** 只在媒体状态变化时读取主音频归属，诊断自检没有 AirPlay 会话。 */
    private val phoneOwnsMainAudio: () -> Boolean? = { null },
    /** CarWith 发来「返回车机」时回调（命令读取线程）。 */
    private val onReturnToCar: () -> Unit = {},
    private val onVoiceCommand: (Int, List<CarLifeProtocol.ModuleStatus>) -> Unit = { _, _ -> },
    private val onVoiceChannelClosed: () -> Unit = {},
    private val onListenersConnected: () -> Unit = {},
) {
    private val appContext: Application = application
    internal val lease = CarLifeSessionLease()
    internal val autoPlay = CarWithAutoPlay()

    internal enum class MediaSignal { WAITING, INIT, PCM, PAUSE, STOP, INVALID }

    @Volatile
    internal var lastMediaSignal = MediaSignal.WAITING
        private set

    private val running = AtomicBoolean(false)
    private val sourceRun = UUID.randomUUID().toString().take(8)

    @Volatile
    private var stateMachine = newStateMachine()
    private var commandRouter = CarLifeCommandRouter(stateMachine)
    private var videoParser = CarLifeVideoParser()
    private val audioParsers =
        listOf(CarLifeChannel.MEDIA, CarLifeChannel.TTS, CarLifeChannel.VOICE)
            .associateWith { CarLifeAudioParser() }
    private val voiceObserver = CarLifeVoiceObserver()

    /** 每个通道已见过的帧类型：首帧各记一行，区分「CarWith 没发」与「发了被丢」。 */
    private val seenAudioKinds = java.util.Collections.synchronizedSet(mutableSetOf<Pair<CarLifeChannel, Int>>())
    private val unparsedAudio = java.util.concurrent.ConcurrentHashMap<CarLifeChannel, Long>()
    private val touchState = CarLifeTouchState()
    private val multiTouchState = CarLifeMultiTouchState()
    private val touchDelivery = TouchDeliveryStats()
    private var multiTouchWireLogCount = 0

    @Volatile
    private var endReported = false

    @Volatile
    private var entryResult = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED

    @Volatile
    private var entryRoute = EntryRoute.NONE

    private val entryRequestLock = Any()

    @Volatile
    private var compatibleEntryRequested = false

    /** 最近一次入口请求的本机时刻（uptimeMillis）；前台重试的冷却判断用。 */
    @Volatile
    private var lastEntryRequestAtMs = 0L

    /** 入口补请求次数（首次请求不计）。 */
    @Volatile
    private var entryRetryCount = 0

    @Volatile
    private var lastChannelSummary = "not_started"

    @Volatile
    private var startedAtMs: Long? = null

    @Volatile
    private var endedAtMs: Long? = null
    private var sourceThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var attachWatchThread: Thread? = null
    private val channelReaders = mutableListOf<Thread>()

    @Volatile
    private var connector: CarLifeChannelConnector? = null

    private val voiceMicLock = Any()
    private var voiceMicWriter: MicVoiceWriter? = null

    /** 在 start 前设置。自检不持有 AirPlay 会话，沿用原超时。 */
    internal var entryRecovery: CarWithEntryRecovery? = null

    @Volatile
    private var notificationBaseline: CarWithNotificationSnapshot? = null

    @Volatile
    private var commandFramesReceived: Long = 0L

    /** 入口请求发出时本应用不在前台；七口超时时据此提示系统可能拦截了入口。 */
    @Volatile
    var entryLaunchedInBackground: Boolean = false
        private set

    /** 仅在没有更明确的端口证据时提示可能的后台启动限制。 */
    @Volatile
    var entryBlockedSuspected: Boolean = false
        private set

    /** 仅在本轮确有归类失败时写入；正常结束为 null，报告里不能记成 CARWITH_FAILED。 */
    @Volatile
    var endDiagnosticCode: DiagnosticCode? = null
        private set

    @Volatile
    var videoWidth: Int = CarLifeProtocol.DEFAULT_WIDTH
        private set

    @Volatile
    var videoHeight: Int = CarLifeProtocol.DEFAULT_HEIGHT
        private set

    private val stats = CarLifeVideoStats()

    /** 视频包尺寸统计的下一次打点时刻（用于判断 CarWith 是否把一帧拆成很多小包）。 */
    private var nextParserStatsAtMs = 0L

    val isRunning: Boolean get() = running.get()

    internal fun isChannelOpen(channel: CarLifeChannel): Boolean = running.get() && connector?.socket(channel) != null

    val state: CarLifeStateMachine.State get() = stateMachine.state

    val accessUnitCount: Long get() = stats.snapshot().frames

    val keyFrameCount: Long get() = stats.snapshot().keyFrames

    val receivedVideoBytes: Long get() = stats.snapshot().bytes

    val videoStats: String get() = stats.snapshot().summary()

    /** 固定状态和计数；可在阻塞 connectAll() 时由报告/remote 只读观察。 */
    fun diagnosticSummary(): String {
        val elapsed = startedAtMs?.let { ((endedAtMs ?: monotonicMs()) - it).coerceAtLeast(0) } ?: 0
        return "schema=1 run=$sourceRun running=${running.get() && !endReported} failed=$endReported " +
            "elapsedMs=$elapsed state=${state.name} " +
            "entry=$entryResult route=$entryRoute background=$entryLaunchedInBackground entryRetries=$entryRetryCount " +
            "entryBlockedSuspected=$entryBlockedSuspected code=${endDiagnosticCode?.name ?: "NONE"} " +
            "commandFrames=$commandFramesReceived carwithNotification=[${notificationProbeSummary()}] " +
            "listeners=[${connector?.diagnosticSummary() ?: lastChannelSummary}] video=${videoInfo()} ${stats.snapshot().summary()} " +
            "voice=[${voiceObserver.summary()}] touch=[${touchDelivery.summary()}]"
    }

    private fun elapsedMs(): Long = startedAtMs?.let { (monotonicMs() - it).coerceAtLeast(0) } ?: 0L

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        startedAtMs = monotonicMs()
        notificationBaseline = notificationSnapshot()
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=NOTIFICATION_BASELINE ${notificationProbeSummary()}",
        )
        Bg.run("carlife-source-environment") {
            val fields = CarLifeSourceEnvironment.snapshot(appContext).entries.joinToString(" ") { "${it.key}=${it.value}" }
            ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG run=$sourceRun event=ENV $fields")
        }
        if (!CarLifeLauncher.isAvailable(appContext)) {
            fail("未找到 CarWith（${CarLifeLauncher.CARWITH_PACKAGE}）或 CarLife 组件")
            return false
        }
        when (launchStrategy) {
            CarLifeLaunchStrategy.EXPORTED_ENTRY -> {
                entryLaunchedInBackground = !isAppInForeground()
                entryResult = requestPublicEntry(::canRequestEntry)
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult background=$entryLaunchedInBackground",
                )
                if (entryResult != CarLifeLauncher.EntryLaunchResult.REQUESTED) {
                    fail("当前 CarWith 版本不允许打开兼容入口，请检查 CarWith 设置")
                    return false
                }
                log("CARLIFE: 已通过应用 Intent 请求 CarWith 公开入口，等待七路端口")
                if (entryLaunchedInBackground) {
                    log("CARLIFE: 本应用当前不在前台，系统可能拦截 CarWith 入口（小米需允许「后台弹出界面」）")
                }
            }

            CarLifeLaunchStrategy.COMPATIBLE -> {
                entryLaunchedInBackground = !isAppInForeground()
                log("CARLIFE: 先附着已有 CarWith 会话；七口未就绪时再请求入口")
            }

            CarLifeLaunchStrategy.ATTACH_EXISTING -> {
                log("CARLIFE: 附着已有 CarWith 会话，等待七路端口")
            }
        }
        sourceThread =
            thread(name = "carlife-client", isDaemon = true) {
                connectAndRead()
            }
        return true
    }

    fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean {
        val action =
            touchState.onContact(
                x = x,
                y = y,
                down = down,
                width = videoWidth,
                height = videoHeight,
            ) ?: return false
        return sendTouchAction(action, x, y)
    }

    /** HID 多槽触点（已映射到视频坐标）→ 单点或 0x68001 复合动作。 */
    fun sendHidContacts(
        contacts: List<CarLifeMultiTouchState.Contact>,
        received: Int = contacts.size,
    ): Boolean {
        touchDelivery.report(received, contacts.size)
        if (contacts.isEmpty()) return false
        val commands = multiTouchState.onFrame(contacts, videoWidth, videoHeight)
        if (commands.isEmpty()) return false
        var any = false
        for (command in commands) {
            if (command.serviceType == CarLifeProtocol.TOUCH_ACTION && multiTouchWireLogCount < 40) {
                multiTouchWireLogCount++
                log(
                    "CARLIFE: 多指线 " +
                        "action=0x${"%X".format(command.action)} (${command.x},${command.y}) " +
                        "#$multiTouchWireLogCount",
                )
            }
            if (writeWireTouch(command, touchDelivery)) any = true
        }
        return any
    }

    /** CarWith 的硬按键/触摸在进入 VIDEO_RUNNING 之前会被静默拒绝。 */
    fun isVideoRunning(): Boolean = stateMachine.state == CarLifeStateMachine.State.VIDEO_RUNNING

    fun requestKeyFrame(): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return false
        return sendCommand(
            CarLifeProtocol.VIDEO_ENCODER_RESET,
            ByteArray(0),
        )
    }

    fun videoInfo(): String = "${videoWidth}x$videoHeight"

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        entryRecovery?.clearPrompt()
        autoPlay.stop()
        if (endedAtMs == null) endedAtMs = monotonicMs()
        releaseActiveTouch()
        closeVoiceMicWriter()
        connector?.let {
            it.close()
            lastChannelSummary = it.diagnosticSummary()
        }
        connector = null
        sourceThread?.interrupt()
        sourceThread = null
        heartbeatThread?.interrupt()
        heartbeatThread = null
        attachWatchThread?.interrupt()
        attachWatchThread = null
        stateMachine.close()
        ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG event=STOP ${diagnosticSummary()}")
        log("CARLIFE-VOICE: 本轮汇总 run=$sourceRun ${voiceObserver.summary()}")
        log("CARLIFE: 七路连接已关闭")
    }

    private fun connectAndRead() {
        var retrying = false
        try {
            var failure = connectAndReadOnce(retrying) ?: return
            if (failure.commandDecryptionFailed && prepareHandshakeRetry()) {
                retrying = true
                failure = connectAndReadOnce(retrying) ?: return
            }
            if (!running.get()) return
            if (failure.commandDecryptionFailed && accessUnitCount == 0L) {
                failHandshake()
            } else {
                fail("CarLife 握手失败（未发送伪造成功结果）")
            }
        } catch (error: Exception) {
            if (!running.get()) return
            if (retrying && stateMachine.videoFormat == null && accessUnitCount == 0L) {
                log("CARLIFE: 重试握手未完成（${error.javaClass.simpleName}）")
                failHandshake()
            } else {
                DiagnosticExportPolicy.exception("CARLIFE_CONNECT_AND_READ", error)
                fail(error)
            }
        }
    }

    private fun prepareHandshakeRetry(): Boolean {
        if (launchStrategy != CarLifeLaunchStrategy.COMPATIBLE ||
            entryRoute != EntryRoute.CARWITH_ENTRY ||
            entryResult != CarLifeLauncher.EntryLaunchResult.REQUESTED ||
            attachWatchThread != null ||
            entryRetryCount != 0 ||
            stateMachine.videoFormat != null ||
            !canRetryHandshake() ||
            !isAppInForeground()
        ) {
            return false
        }
        // 先撤销旧七路的所有权，再关闭并等待读取线程退出。旧帧、旧心跳不能跨到新握手。
        val previous = connector ?: return false
        connector = null
        previous.close()
        lastChannelSummary = previous.diagnosticSummary()
        heartbeatThread?.interrupt()
        val deadline = monotonicMs() + RETRY_DRAIN_MS
        for (worker in channelReaders + listOfNotNull(heartbeatThread)) {
            val remaining = deadline - monotonicMs()
            if (remaining <= 0) return false
            worker.join(remaining)
            if (worker.isAlive) return false
        }
        channelReaders.clear()
        heartbeatThread = null
        if (!isAppInForeground() || !canRetryHandshake()) return false
        entryResult = requestPublicEntry { isAppInForeground() && canRetryHandshake() }
        entryLaunchedInBackground = false
        ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG run=$sourceRun event=HANDSHAKE_RETRY result=$entryResult")
        if (entryResult != CarLifeLauncher.EntryLaunchResult.REQUESTED || !canRetryHandshake()) return false
        stateMachine.close()
        stateMachine = newStateMachine()
        commandRouter = CarLifeCommandRouter(stateMachine)
        videoParser = CarLifeVideoParser()
        audioParsers.values.forEach { it.reset() }
        commandFramesReceived = 0
        return true
    }

    private fun canRetryHandshake(): Boolean =
        running.get() && !endReported && accessUnitCount == 0L && entryRecovery?.handshakeRetryActive() == true

    private fun canRequestEntry(): Boolean = running.get() && !endReported && !Thread.currentThread().isInterrupted

    private fun connectAndReadOnce(retrying: Boolean): CarLifeCommandRouter.Result? {
        val host = "127.0.0.1"
        val activeConnector =
            connectorFactory(host) { port ->
                connectCarLifeSocket(host, port, CONNECT_TIMEOUT_MS)
            }
        activeConnector.onAttemptFailed = { attempt, _ ->
            if (retrying) {
                if (!canRetryHandshake()) activeConnector.close()
            } else if (launchStrategy == CarLifeLaunchStrategy.COMPATIBLE) {
                if (attempt == 1) requestCompatibleEntry()
                val recovery = entryRecovery
                if (recovery != null && entryRoute == EntryRoute.CARWITH_ENTRY) {
                    recovery.failed(activeConnector.progressSnapshot(), entryLaunchedInBackground) {
                        // 已确认公开入口可用。补请求不再转去旧版服务或设置页。
                        val result =
                            requestPublicEntry {
                                isAppInForeground() &&
                                    recovery.canLaunchRetry() &&
                                    canRequestEntry() &&
                                    connector === activeConnector &&
                                    entryRetryCount == 0
                            }
                        if (result == CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) return@failed false
                        entryRetryCount++
                        entryResult = result
                        entryLaunchedInBackground = false
                        ConnectionDiagnostics.runtimeLog(
                            "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult route=$entryRoute background=false retry=true",
                        )
                        true
                    }
                } else if (attempt > 1) {
                    requestCompatibleEntryAfterForegroundRetry()
                }
            }
        }
        connector = activeConnector
        if (!running.get() || (retrying && !canRetryHandshake())) {
            activeConnector.close()
            if (running.get()) failHandshake()
            return null
        }
        val recovery = entryRecovery.takeUnless { retrying }
        try {
            activeConnector.connectAll(
                if (retrying) RETRY_HANDSHAKE_MS else LISTENER_WAIT_MS,
                onCommandConnected = recovery?.let { it::disarm },
                onDeadline = recovery?.let { it::extraListenerTime },
            )
        } finally {
            recovery?.clearPrompt()
        }
        if (!running.get()) return null
        if (retrying && !canRetryHandshake()) {
            failHandshake()
            return null
        }
        if (!retrying) onListenersConnected()
        if (entryResult == CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
            entryResult = CarLifeLauncher.EntryLaunchResult.ATTACHED
            entryRoute = EntryRoute.ATTACHED
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult route=$entryRoute",
            )
            log("CARLIFE: 已附着现有 CarWith 七口会话，无需再打开入口")
            if (launchStrategy == CarLifeLaunchStrategy.COMPATIBLE) startAttachedFirstFrameWatch()
        }
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=LISTENERS_CONNECTED ${activeConnector.diagnosticSummary()} " +
                "notification=[${notificationProbeSummary()}]",
        )
        log("CARLIFE: 七路连接完成，开始协议握手")
        stateMachine.onConnected().forEach(::sendAction)
        startChannelReader(CarLifeChannel.VIDEO)
        startChannelReader(CarLifeChannel.MEDIA)
        startChannelReader(CarLifeChannel.TTS)
        startChannelReader(CarLifeChannel.VOICE)
        startChannelReader(CarLifeChannel.DATA)
        return readCommandLoop(activeConnector, retrying)
    }

    /**
     * 重试入口：重置一次性闸门后走同一条请求路径（入口被系统静默拦截后的补救）。
     */
    private fun requestCompatibleEntryForRetry() {
        synchronized(entryRequestLock) {
            if (!running.get()) return
            compatibleEntryRequested = false
        }
        requestCompatibleEntry()
    }

    /**
     * 第一次连接失败才请求入口。旧版没有公开入口时依次尝试 root 服务和设置页；
     * 不打开百度 CarLife 首页，因为它只启动七口，不能创建 CarWith 编码器。
     */
    private fun requestCompatibleEntry() {
        synchronized(entryRequestLock) {
            if (compatibleEntryRequested || !running.get()) return
            compatibleEntryRequested = true
            lastEntryRequestAtMs = SystemClock.uptimeMillis()
        }
        entryLaunchedInBackground = !isAppInForeground()
        val carWithEntry = requestPublicEntry(::canRequestEntry)
        if (!canRequestEntry() || carWithEntry == CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) return
        val legacyEntry =
            if (carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED) {
                CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
            } else {
                requestLegacyEntry()
            }
        if (!running.get() || Thread.currentThread().isInterrupted) return
        val settingsEntry =
            if (
                carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ||
                legacyEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED
            ) {
                CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
            } else {
                requestSettingsEntry()
            }
        if (legacyEntry != CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY_LEGACY result=$legacyEntry " +
                    "from=$carWithEntry background=$entryLaunchedInBackground",
            )
        }
        if (settingsEntry != CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY_SETTINGS result=$settingsEntry " +
                    "from=$carWithEntry legacy=$legacyEntry background=$entryLaunchedInBackground",
            )
        }
        val plan = planCompatibleEntry(carWithEntry, legacyEntry, settingsEntry)
        entryResult = plan.result
        entryRoute = plan.route
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult route=$entryRoute " +
                "background=$entryLaunchedInBackground notification=[${notificationProbeSummary()}]",
        )
        when (plan.route) {
            EntryRoute.CARWITH_ENTRY ->
                log("CARLIFE: 已请求 CarWith 公开入口，等待七路端口")
            EntryRoute.LEGACY_ROOT_SERVICE ->
                log("CARLIFE: 已通过 root 启动旧版 CarWith CarLife 服务，等待七路端口")
            EntryRoute.CARWITH_SETTINGS ->
                log("CARLIFE: 当前版本需要原厂设置页启动连接；请在 CarWith 中选择百度 CarLife 无线连接")
            EntryRoute.ATTACHED, EntryRoute.NONE ->
                log("CARLIFE: 无法自动打开 CarWith 入口，继续等待已有七口")
        }
        if (entryLaunchedInBackground && plan.route != EntryRoute.LEGACY_ROOT_SERVICE) {
            log("CARLIFE: 本应用当前不在前台，系统可能拦截 CarWith 入口（小米需允许「后台弹出界面」）")
        }
    }

    /**
     * 入口请求发出时应用在后台、随后被系统静默拦截的补救：等待窗口内一旦应用回到前台，
     * 冷却过后允许再请求一次（最多 [ENTRY_RETRY_LIMIT] 次）。
     *
     * 2026-11-25 22:10 实测：后台发起入口后 7240 端口 61 次 REFUSED，用户 22:10:27 解锁手机后
     * App 从不补请求，一直耗到 25 秒超时（CARWITH_ENTRY_BLOCKED），两轮合计 108 秒零视频。
     */
    private fun requestCompatibleEntryAfterForegroundRetry() {
        if (!compatibleEntryRequested || !entryLaunchedInBackground) return
        if (entryRetryCount >= ENTRY_RETRY_LIMIT) return
        if (!isAppInForeground()) return
        if (SystemClock.uptimeMillis() - lastEntryRequestAtMs < ENTRY_RETRY_COOLDOWN_MS) return
        entryRetryCount++
        log("CARLIFE: 应用已回前台，重试打开 CarWith 入口（第 $entryRetryCount 次）")
        requestCompatibleEntryForRetry()
    }

    /**
     * 七口就绪不代表 CarWith 已建虚拟屏和编码器（例如只开了百度 CarLife 首页，见
     * [CarLifeLauncher.requestCarWithSettings]）。附着后限时内没有视频帧，就按兼容顺序补请求一次入口。
     */
    private fun startAttachedFirstFrameWatch() {
        attachWatchThread =
            thread(name = "carlife-attach-watch", isDaemon = true) {
                try {
                    Thread.sleep(attachedFirstFrameWaitMs)
                } catch (_: InterruptedException) {
                    return@thread
                }
                if (!running.get() || stats.snapshot().frames > 0) return@thread
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ATTACHED_NO_VIDEO waitMs=$attachedFirstFrameWaitMs",
                )
                log("CARLIFE: 已附着七口但 ${attachedFirstFrameWaitMs / 1000} s 内无视频帧，CarWith 投射可能未就绪，补请求入口")
                requestCompatibleEntry()
            }
    }

    /** 命令头和包体都可能短读，限时握手期间所有 read 共用一个截止时刻。 */
    internal class RetryHandshakeInput(
        input: InputStream,
        private val socket: Socket,
        extraWaitMs: Long = 0,
        private val now: () -> Long,
    ) : FilterInputStream(input) {
        private val deadline = now() + RETRY_HANDSHAKE_MS + extraWaitMs
        private val originalTimeout = socket.soTimeout

        fun restoreTimeout() {
            socket.soTimeout = originalTimeout
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            val remaining = deadline - now()
            if (remaining <= 0) throw SocketTimeoutException()
            socket.soTimeout = remaining.toInt()
            val count = super.read(buffer, offset, length)
            if (now() >= deadline) throw SocketTimeoutException()
            return count
        }
    }

    private fun readCommandLoop(
        activeConnector: CarLifeChannelConnector,
        retrying: Boolean,
    ): CarLifeCommandRouter.Result? {
        val socket =
            activeConnector.socket(CarLifeChannel.COMMAND)
                ?: throw EOFException("CarLife command channel is missing")
        val input = socket.getInputStream()
        var handshake = if (retrying) RetryHandshakeInput(input, socket, now = ::monotonicMs) else null
        while (running.get()) {
            val frame =
                try {
                    readCarLifeSocket(handshake ?: input, CarLifeChannel.COMMAND.port)
                } catch (error: SocketTimeoutException) {
                    if (retrying || handshake == null) throw error
                    fail("CarLife 等待 ENCRYPT_READY 超时")
                    return null
                }
            if (!running.get()) return null
            if (retrying && handshake != null && entryRecovery?.handshakeRetryActive() != true) {
                failHandshake()
                return null
            }
            commandFramesReceived++
            val awaitingReady = stateMachine.awaitingEncryptReady
            val result = commandRouter.route(frame)
            handleCommand(frame, result)
            if (stateMachine.state == CarLifeStateMachine.State.FAILED) return result
            if (handshake != null) {
                val complete = if (retrying) stateMachine.videoFormat != null else stateMachine.commandDecryptionActive
                if (complete) {
                    handshake.restoreTimeout()
                    handshake = null
                }
            } else if (!retrying && awaitingReady && frame.payload.isNotEmpty()) {
                // 首轮只在种子后收到额外明文时开始计时。附着会话须给无首帧补入口留出时间。
                val extraWaitMs = if (attachWatchThread != null) attachedFirstFrameWaitMs else 0L
                handshake = RetryHandshakeInput(input, socket, extraWaitMs, ::monotonicMs)
            }
        }
        return null
    }

    private fun handleCommand(
        frame: CarLifeFrame,
        result: CarLifeCommandRouter.Result,
    ) {
        result.log?.let { message -> log(message) }
        val voicePayload = result.voicePayload
        if (voicePayload != null) {
            log(voiceObserver.onCommand(frame.kind, voicePayload, elapsedMs()))
            if (!result.voiceObservationOnly) {
                val modules =
                    if (frame.kind == CarLifeProtocol.MD_MODULE_STATUS) {
                        CarLifeProtocol.parseModuleStatus(voicePayload)
                    } else {
                        emptyList()
                    }
                runCatching { onVoiceCommand(frame.kind, modules) }
            }
        }
        result.actions.forEach(::sendAction)
        if (result.returnToCar) onReturnToCar()
        if (frame.kind == CarLifeProtocol.MD_PROTOCOL_MATCH && !result.failed) startHeartbeat()
        if (result.encryptionReady) {
            log("CARLIFE: AES 已就绪，请求视频初始化")
            val (width, height) = requestedVideoSize ?: (CarLifeProtocol.DEFAULT_WIDTH to CarLifeProtocol.DEFAULT_HEIGHT)
            log("CARLIFE: 请求编码尺寸 ${width}x$height（以 VIDEO_INIT_DONE 返回为准）")
            stateMachine.requestVideoInit(width, height).forEach(::sendAction)
            startHeartbeat()
        }
        if (frame.kind == CarLifeProtocol.VIDEO_ENCODER_INIT_DONE &&
            stateMachine.state != CarLifeStateMachine.State.FAILED
        ) {
            // The router already decrypted and validated the negotiated format.
            val format = stateMachine.videoFormat ?: return
            releaseActiveTouch()
            videoWidth = format.width
            videoHeight = format.height
            autoPlay.onVideoReady()
        }
    }

    private fun startChannelReader(channel: CarLifeChannel) {
        val activeConnector = connector ?: return
        thread(name = "carlife-read-${channel.name.lowercase()}", isDaemon = true) {
            // MEDIA 读线程直接决定音频 PCM 供给，重负载下需与系统音频线程同级，
            // 否则读入抖动会传导成补静音/跳帧（2026-12-12 微信场景实测）
            if (channel == CarLifeChannel.MEDIA) {
                requestAudioThreadPriority(log)
            }
            val socket = activeConnector.socket(channel) ?: return@thread
            try {
                val input = socket.getInputStream()
                while (running.get()) {
                    val frame = readCarLifeSocket(input, channel.port)
                    if (connector !== activeConnector) return@thread
                    if (channel == CarLifeChannel.VIDEO) {
                        handleVideo(frame)
                    } else if (channel != CarLifeChannel.COMMAND) {
                        handleAudio(frame)
                    }
                }
            } catch (_: EOFException) {
                if (connector === activeConnector) connectionClosed(channel, socket)
            } catch (error: Exception) {
                if (connector !== activeConnector) return@thread
                if (running.get()) {
                    DiagnosticExportPolicy.exception("CARLIFE_READ_${channel.name}", error)
                    log("CARLIFE: ${channel.name} 读取失败：${error.message}")
                }
                connectionClosed(channel, socket)
            }
        }.also { channelReaders.add(it) }
    }

    internal fun handleVideo(frame: CarLifeFrame) {
        if (frame.kind != CarLifeProtocol.VIDEO_FRAME) return
        val cipher = stateMachine.payloadCipher
        val payload =
            if (cipher != null && frame.payload.isNotEmpty()) {
                runCatching { cipher.decrypt(frame.payload) }
                    .getOrElse {
                        fail("CarLife 视频解密失败")
                        return
                    }
            } else {
                frame.payload
            }
        val accessUnits =
            videoParser.push(frame.timestamp.toLong() and 0xFFFF_FFFFL, payload)
        val now = SystemClock.uptimeMillis()
        if (now >= nextParserStatsAtMs) {
            nextParserStatsAtMs = now + VIDEO_PACKET_STATS_INTERVAL_MS
            val packetStats = videoParser.takeStats()
            if (packetStats.packets > 0L) log("CARLIFE: 视频包统计 ${packetStats.describe()}")
        }
        accessUnits.forEach { accessUnit ->
            stats.record(accessUnit)
            accessUnit.dimensions()?.let { (width, height) ->
                videoWidth = width
                videoHeight = height
            }
            val snapshot = stats.snapshot()
            if (snapshot.frames == 1L || accessUnit.keyFrame) {
                log("CARLIFE: 视频帧 #${snapshot.frames} ${videoInfo()} ${snapshot.summary()}")
            }
            onAccessUnit(accessUnit)
        }
    }

    internal fun handleAudio(frame: CarLifeFrame) {
        val channel = CarLifeChannel.fromPort(frame.channel) ?: return
        val parser = audioParsers[channel] ?: return
        if (channel == CarLifeChannel.VOICE) {
            voiceObserver.onVoiceFrame(frame.kind, frame.payload.size, elapsedMs())?.let { log(it) }
        }
        if (seenAudioKinds.add(channel to frame.kind)) {
            log("CARLIFE: ${channel.name} 首次收到 kind=0x${frame.kind.toString(16)} ${frame.payload.size}B")
        }
        val payload =
            runCatching {
                // This session connects specifically to com.baidu.carlife.xiaomi.
                CarLifeAudioPayload.decode(frame, stateMachine.payloadCipher, CarLifeAudioPayload.Mode.XIAOMI_MIX)
            }.getOrElse {
                parser.reset()
                if (channel == CarLifeChannel.MEDIA) {
                    lastMediaSignal = MediaSignal.INVALID
                    autoPlay.stop()
                }
                log("CARLIFE: ${channel.name} 音频解密失败")
                return
            }
        val event = parser.parse(channel, frame.copy(payload = payload))
        if (event == null) {
            if (channel == CarLifeChannel.MEDIA && frame.kind == CarLifeProtocol.MEDIA_INIT) {
                lastMediaSignal = MediaSignal.INVALID
                autoPlay.stop()
            }
            // PCM 在没有有效 INIT 时、INIT 字段不合法时、未知 kind 时都会被静默丢弃。
            val count = unparsedAudio.merge(channel, 1L, Long::plus) ?: 1L
            if (count == 1L || count % UNPARSED_AUDIO_LOG_EVERY == 0L) {
                log(
                    "CARLIFE: ${channel.name} 音频帧未解析 kind=0x${frame.kind.toString(16)} ${payload.size}B" +
                        "（累计 $count；PCM 须先有有效 INIT）${initFieldsSummary(frame.kind, payload)}",
                )
            }
            return
        }
        when (event) {
            is CarLifeAudioEvent.Init ->
                log(
                    "CARLIFE: ${channel.name} 音频初始化 " +
                        "${event.sampleRate}Hz ${event.channels}ch ${event.bitsPerSample}bit",
                )

            is CarLifeAudioEvent.Pcm -> Unit
            is CarLifeAudioEvent.Stop -> {
                val action = if (event.kind == CarLifeProtocol.MEDIA_PAUSE) "暂停" else "停止"
                log("CARLIFE: ${channel.name} 音频$action 0x${frame.kind.toString(16)}")
            }
        }
        if (channel == CarLifeChannel.MEDIA && event is CarLifeAudioEvent.Init) {
            voiceObserver.onMediaInit(elapsedMs())?.let { log(it) }
        }
        // 原生 MEDIA INIT/首包可能早于 AirPlay 音频 SETUP 完成，不能依赖尚未启动的混音队列。
        if (channel == CarLifeChannel.MEDIA) {
            recordMediaSignal(event)
            when (event) {
                is CarLifeAudioEvent.Init -> if (event.bitsPerSample == 16) autoPlay.onMediaInit() else autoPlay.stop()
                is CarLifeAudioEvent.Pcm -> autoPlay.onMediaPcm()
                is CarLifeAudioEvent.Stop -> autoPlay.stop()
            }
        }
        onAudioEvent(channel, event)
    }

    /** 记录最近收到的 MEDIA 信号。连续 PCM 不重复写日志，导航与语音通道不计入。 */
    private fun recordMediaSignal(event: CarLifeAudioEvent) {
        val signal =
            when (event) {
                is CarLifeAudioEvent.Init -> MediaSignal.INIT
                is CarLifeAudioEvent.Pcm -> MediaSignal.PCM
                is CarLifeAudioEvent.Stop -> if (event.kind == CarLifeProtocol.MEDIA_PAUSE) MediaSignal.PAUSE else MediaSignal.STOP
            }
        if (lastMediaSignal == signal) return
        lastMediaSignal = signal
        val owner =
            when (phoneOwnsMainAudio()) {
                true -> "phone"
                false -> "car"
                null -> "unknown"
            }
        log("AUDIO: mediaSignal=$signal mainAudio=$owner")
    }

    private fun sendAction(action: CarLifeStateMachine.Action) {
        val socket = connector?.socket(CarLifeChannel.COMMAND)
        if (socket == null) {
            fail("CarLife 命令通道未连接")
            return
        }
        try {
            val cipher = stateMachine.payloadCipher
            val body =
                if (cipher != null) {
                    cipher.encrypt(action.payload)
                } else {
                    action.payload
                }
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(action.kind, body))
                    flush()
                }
            }
            log("CARLIFE: TX 0x${action.kind.toString(16)} ${action.payload.size}B")
        } catch (error: Exception) {
            DiagnosticExportPolicy.exception("CARLIFE_SEND_COMMAND", error)
            fail("CarLife 命令发送失败：${error.message}")
        }
    }

    private fun sendCommand(
        kind: Int,
        payload: ByteArray,
    ): Boolean {
        val socket = connector?.socket(CarLifeChannel.COMMAND) ?: return false
        return runCatching {
            val cipher = stateMachine.payloadCipher
            val body = if (cipher != null) cipher.encrypt(payload) else payload
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(kind, body))
                    flush()
                }
            }
            true
        }.getOrElse {
            connectionClosed(CarLifeChannel.COMMAND, socket)
            false
        }
    }

    internal fun openVoiceMicWriter(
        authorized: () -> Boolean = { true },
        onFirstPcmSent: () -> Unit = {},
    ): MicVoiceWriter? {
        if (!running.get()) return null
        val activeConnector = connector ?: return null
        val socket = activeConnector.socket(CarLifeChannel.VOICE) ?: return null
        val cipher = stateMachine.payloadCipher ?: return null
        synchronized(voiceMicLock) {
            val existing = voiceMicWriter
            if (existing != null) {
                if (existing.isWorkerAlive()) return null
                voiceMicWriter = null
            }
            var firstPcm = true
            val writer =
                MicVoiceWriter(
                    output = socket.getOutputStream(),
                    encrypt = { cipher.encrypt(it) },
                    isValid = {
                        authorized() &&
                            running.get() &&
                            connector === activeConnector &&
                            activeConnector.socket(CarLifeChannel.VOICE) === socket &&
                            !socket.isClosed
                    },
                    onSent = { kind ->
                        voiceObserver.onSent(kind)
                        if (firstPcm && kind == CarLifeProtocol.VR_AUDIO_MIC_DATA) {
                            firstPcm = false
                            onFirstPcmSent()
                        }
                    },
                    onWriteFailed = { reason -> onVoiceMicWriteFailed(activeConnector, socket, reason, timeout = false) },
                    onWriteTimeout = { reason -> onVoiceMicWriteFailed(activeConnector, socket, reason, timeout = true) },
                )
            voiceMicWriter = writer
            return writer
        }
    }

    internal fun clearVoiceMicWriter(writer: MicVoiceWriter): Boolean =
        synchronized(voiceMicLock) {
            if (voiceMicWriter !== writer) return false
            if (writer.isWorkerAlive()) return false
            voiceMicWriter = null
            true
        }

    private fun closeVoiceMicWriter() {
        val writer = synchronized(voiceMicLock) { voiceMicWriter.also { voiceMicWriter = null } } ?: return
        writer.close()
    }

    private fun onVoiceMicWriteFailed(
        activeConnector: CarLifeChannelConnector,
        socket: Socket,
        reason: String,
        timeout: Boolean,
    ) {
        log("CARLIFE: VOICE 麦克风写入${if (timeout) "超时" else "失败"}（$reason）——按原 socket 只废弃 VOICE")
        val retired = activeConnector.closeChannel(CarLifeChannel.VOICE, socket)
        if (retired) runCatching { onVoiceChannelClosed() }
    }

    internal fun sendVoicePrepared(authorize: () -> Boolean = { true }): Boolean {
        if (!running.get()) return false
        val socket = connector?.socket(CarLifeChannel.COMMAND) ?: return false
        val sent =
            runCatching {
                val cipher = stateMachine.payloadCipher
                val body = if (cipher != null) cipher.encrypt(ByteArray(0)) else ByteArray(0)
                synchronized(socket) {
                    if (!running.get() || !authorize()) return@runCatching false
                    socket.getOutputStream().apply {
                        write(CarLifeProtocol.encodeCommand(CarLifeProtocol.HU_MIC_PREPARED, body))
                        flush()
                    }
                    true
                }
            }.getOrElse {
                connectionClosed(CarLifeChannel.COMMAND, socket)
                false
            }
        if (sent) {
            voiceObserver.onSent(CarLifeProtocol.HU_MIC_PREPARED)
            log("CARLIFE: TX 0x18072 0B（麦克风准备应答，实验）")
        }
        return sent
    }

    private fun startHeartbeat() {
        if (heartbeatThread != null) return
        heartbeatThread =
            thread(name = "carlife-video-heartbeat", isDaemon = true) {
                try {
                    while (running.get()) {
                        Thread.sleep(VIDEO_HEARTBEAT_INTERVAL_MS)
                        if (!running.get()) break
                        sendVideoHeartbeat()
                    }
                } catch (_: InterruptedException) {
                    // stop() interrupts the sleeping worker; cancellation is not a session failure.
                    Thread.currentThread().interrupt()
                }
            }
    }

    private fun sendVideoHeartbeat() {
        val activeConnector = connector ?: return
        val socket = activeConnector.socket(CarLifeChannel.VIDEO) ?: return
        val timestamp = (System.currentTimeMillis() / 1000L).toInt()
        val cipher = stateMachine.payloadCipher
        val payload =
            if (cipher == null) {
                ByteArray(0)
            } else {
                cipher.encrypt(ByteArray(0))
            }
        runCatching {
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeVideo(CarLifeProtocol.VIDEO_HEARTBEAT, timestamp, payload))
                    flush()
                }
            }
        }.onFailure { if (connector === activeConnector) connectionClosed(CarLifeChannel.VIDEO, socket) }
    }

    private fun sendTouchAction(
        action: CarLifeTouchAction,
        x: Int,
        y: Int,
    ): Boolean {
        val kind =
            when (action) {
                CarLifeTouchAction.DOWN -> CarLifeProtocol.TOUCH_DOWN
                CarLifeTouchAction.MOVE -> CarLifeProtocol.TOUCH_MOVE
                CarLifeTouchAction.UP -> CarLifeProtocol.TOUCH_UP
            }
        return writeWireTouch(CarLifeWireTouch(kind, x, y))
    }

    private fun writeWireTouch(
        command: CarLifeWireTouch,
        delivery: TouchDeliveryStats? = null,
    ): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) {
            delivery?.notReady()
            return false
        }
        val socket = connector?.socket(CarLifeChannel.TOUCH)
        if (socket == null) {
            delivery?.noSocket()
            return false
        }
        val started = System.nanoTime()
        val result =
            runCatching {
                val cipher = stateMachine.payloadCipher
                val payload =
                    if (command.serviceType == CarLifeProtocol.TOUCH_ACTION) {
                        CarLifeProtocol.touchActionPayload(
                            command.action,
                            command.x,
                            command.y,
                            command.pointerX,
                            command.pointerY,
                        )
                    } else {
                        CarLifeProtocol.touchPayload(command.x, command.y)
                    }
                val body = if (cipher != null) cipher.encrypt(payload) else payload
                synchronized(socket) {
                    socket.getOutputStream().apply {
                        write(CarLifeProtocol.encodeCommand(command.serviceType, body))
                        flush()
                    }
                }
                true
            }
        delivery?.wrote(command, result.isSuccess, System.nanoTime() - started)
        if (result.isFailure) connectionClosed(CarLifeChannel.TOUCH, socket)
        return result.isSuccess
    }

    /** 车机硬按键 → CarWith（0x68008）；未进入视频阶段或发送失败返回 false。 */
    fun sendHardKey(
        keyCode: Int,
        authorize: () -> Boolean = { true },
    ): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return false
        val socket = connector?.socket(CarLifeChannel.TOUCH) ?: return false
        return runCatching {
            val payload = CarLifeProtocol.hardKeyPayload(keyCode)
            val body = stateMachine.payloadCipher?.encrypt(payload) ?: payload
            synchronized(socket) {
                // 等待触摸通道期间可能已切换会话、撤销授权，或 CarWith 已自行发起识别。
                if (connector?.socket(CarLifeChannel.TOUCH) !== socket || !isVideoRunning() || !authorize()) {
                    return@runCatching false
                }
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(CarLifeProtocol.TOUCH_CAR_HARD_KEY_CODE, body))
                    flush()
                }
            }
            true
        }.getOrElse {
            connectionClosed(CarLifeChannel.TOUCH, socket)
            false
        }
    }

    private fun releaseActiveTouch() {
        for (command in multiTouchState.releaseAll()) {
            writeWireTouch(command, touchDelivery)
        }
        val (x, y) = touchState.releasePoint() ?: return
        sendTouchAction(CarLifeTouchAction.UP, x, y)
    }

    /** INIT 解析失败时附上三个 protobuf 字段，便于判断是格式不合法还是解密不对。 */
    private fun initFieldsSummary(
        kind: Int,
        payload: ByteArray,
    ): String {
        if (kind != CarLifeProtocol.MEDIA_INIT && kind != CarLifeProtocol.NAVI_TTS_INIT && kind != CarLifeProtocol.VR_AUDIO_INIT) return ""
        val fields = (1..3).map { field -> runCatching { CarLifeAudioParser.firstIntField(payload, field) }.getOrNull() }
        return " INIT 字段 rate=${fields[0]} channels=${fields[1]} format=${fields[2]}"
    }

    private fun connectionClosed(
        channel: CarLifeChannel,
        socket: Socket? = null,
    ) {
        if (!running.get()) return
        if (channel == CarLifeChannel.COMMAND || channel == CarLifeChannel.VIDEO) {
            fail("CarLife 关键通道 ${channel.name} 已断开")
        } else {
            log("CARLIFE: 非关键通道 ${channel.name} 已断开")
            if (channel == CarLifeChannel.VOICE) {
                if (socket != null) connector?.closeChannel(CarLifeChannel.VOICE, socket)
                closeVoiceMicWriter()
                runCatching { onVoiceChannelClosed() }
            }
        }
    }

    private fun fail(error: Exception) {
        fail("CarLife 客户端失败", error)
    }

    private fun fail(
        message: String,
        error: Exception? = null,
    ) {
        val code = classifyTerminalFailure(error)
        reportFailure(code, if (error == null) clientFailureMessage(message, code) else clientFailureMessage(error, code))
    }

    private fun failHandshake() {
        reportFailure(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, "CarLife 首帧前握手失败（命令通道解密失败）")
    }

    private fun reportFailure(
        code: DiagnosticCode,
        finalMessage: String,
    ) {
        synchronized(running) {
            if (!running.get() || endReported) return
            endDiagnosticCode = code
            entryBlockedSuspected = code == DiagnosticCode.CARWITH_ENTRY_BLOCKED
            endReported = true
            if (endedAtMs == null) endedAtMs = monotonicMs()
        }
        ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG event=FAILED ${diagnosticSummary()}")
        log("CARLIFE: $finalMessage")
        onEnded(finalMessage)
        stop()
    }

    private fun classifyTerminalFailure(error: Exception?): DiagnosticCode {
        val listenerProgress = connector?.progressSnapshot()
        return CarWithEntryDiagnosis.classify(
            CarWithEntryDiagnosis.Evidence(
                listenersTimedOut = error is CarLifeListenerTimeoutException,
                listenersConnectedOnce = listenerProgress?.allConnectedOnce == true,
                commandFramesReceived = commandFramesReceived,
                entryLaunchedInBackground = entryLaunchedInBackground,
                notification = notificationSnapshot(),
                notificationBaseline = notificationBaseline,
                commandPortRefusedThroughout =
                    entryRoute == EntryRoute.CARWITH_ENTRY && listenerProgress?.refusedCommandOnly == true,
            ),
        )
    }

    private fun notificationProbeSummary(): String =
        runCatching {
            notificationSnapshot().diagnosticSummary(SystemClock.elapsedRealtime(), notificationBaseline)
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }

    /** 连接前已有七口，或实际请求到的入口及回退层级。 */
    enum class EntryRoute { NONE, ATTACHED, CARWITH_ENTRY, LEGACY_ROOT_SERVICE, CARWITH_SETTINGS }

    internal companion object {
        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000

        private fun newStateMachine() = CarLifeStateMachine(CarLifeAuthVerifier.xiaomi(), CarLifeSeedExchange())

        private const val RETRY_DRAIN_MS = 500L
        private const val RETRY_HANDSHAKE_MS = 5_000L

        const val UNPARSED_AUDIO_LOG_EVERY = 2_000L

        /** 视频包尺寸统计的打点间隔。 */
        const val VIDEO_PACKET_STATS_INTERVAL_MS = 30_000L

        /** 入口被系统拦截后，「回前台补请求」的最大次数。 */
        const val ENTRY_RETRY_LIMIT = 3

        /** 两次入口请求之间的最小冷却（覆盖 25 s 等待窗口内最多 3 次重试）。 */
        const val ENTRY_RETRY_COOLDOWN_MS = 5_000L

        data class EntryPlan(
            val result: CarLifeLauncher.EntryLaunchResult,
            val route: EntryRoute,
        )

        /**
         * 选入口：CarWith 自己的公开入口优先，其次 root 启动旧版内部服务，
         * 最后打开原厂设置页让用户完成无线连接。百度 CarLife 首页不在此列。
         */
        fun planCompatibleEntry(
            carWithEntry: CarLifeLauncher.EntryLaunchResult,
            legacyEntry: CarLifeLauncher.EntryLaunchResult,
            settingsEntry: CarLifeLauncher.EntryLaunchResult,
        ): EntryPlan =
            when {
                carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(carWithEntry, EntryRoute.CARWITH_ENTRY)
                legacyEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(legacyEntry, EntryRoute.LEGACY_ROOT_SERVICE)
                settingsEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(settingsEntry, EntryRoute.CARWITH_SETTINGS)
                else -> EntryPlan(settingsEntry, EntryRoute.NONE)
            }

        fun clientFailureMessage(
            error: Exception,
            code: DiagnosticCode,
        ): String = clientFailureMessage("CarLife 客户端失败：${error.message ?: error.javaClass.simpleName}", code)

        fun clientFailureMessage(
            base: String,
            code: DiagnosticCode,
        ): String =
            when (code) {
                DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED ->
                    "${code.advice}。$base"
                DiagnosticCode.CARWITH_ENTRY_BLOCKED ->
                    "$ENTRY_BLOCKED_HINT。请保持 mcarplay 在前台后重连。$base"
                DiagnosticCode.CARWITH_ENTRY_NOT_OBSERVED ->
                    "$ENTRY_NOT_OBSERVED_HINT；$base"
                DiagnosticCode.CARWITH_ENTRY_STATUS_UNKNOWN ->
                    "$ENTRY_STATUS_UNKNOWN_HINT；$base"
                DiagnosticCode.CARWITH_LISTENERS_PENDING ->
                    "$LISTENERS_PENDING_HINT；$base"
                DiagnosticCode.CARWITH_PROTOCOL_SILENT ->
                    "$PROTOCOL_SILENT_HINT；$base"
                else -> base
            }

        const val ENTRY_BLOCKED_HINT = "后台请求 CarWith 后监听端口未就绪"
        const val ENTRY_NOT_OBSERVED_HINT = "七路未就绪，且通知使用权开启时未观察到 CarWith 通知"
        const val ENTRY_STATUS_UNKNOWN_HINT = "七路未就绪，无法判断 CarWith 入口是否执行。请检查 CarWith「连接与提示」"
        const val LISTENERS_PENDING_HINT = "已观察到 CarWith 通知，但七路端口未就绪"
        const val PROTOCOL_SILENT_HINT =
            "七路已连接，但未收到 CarLife 协议响应（CarWith 可能残留异常会话，请在最近任务划掉 CarWith 后重连）"

        const val CONNECT_TIMEOUT_MS = 800
        const val LISTENER_WAIT_MS = 25_000L

        /** 附着已有七口后等待首个视频帧的时长；超时才补请求入口。 */
        const val ATTACHED_FIRST_FRAME_WAIT_MS = 8_000L
        const val VIDEO_HEARTBEAT_INTERVAL_MS = 1_000L
    }
}
