package com.mcarplay.app.carlife

import android.app.ActivityManager
import android.app.Application
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CarLifeSessionTest {
    @Test
    fun stopPreservesLastListenerFailureForReportAfterConnectorIsReleased() {
        var now = 0L
        val connector =
            CarLifeChannelConnector(
                connect = { throw ConnectException("connection refused") },
                sleep = { now += 2 },
                nowMs = { now },
            )
        org.junit.Assert.assertThrows(CarLifeListenerTimeoutException::class.java) { connector.connectAll(timeoutMs = 1) }
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
        session.autoPlay.arm(123L)
        session.stop()
        assertNull(session.autoPlay.claim())
        val summary = session.diagnosticSummary()
        assertNull(field("connector").get(session))
        assertTrue(summary, summary.contains("lastFailedPort=7240 lastFailure=REFUSED"))
        assertTrue(summary, summary.contains("timedOut=true stopped=true"))
    }

    @Test
    fun stoppingSleepingHeartbeatDoesNotReachUncaughtHandler() {
        repeat(20) {
            val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
            val running = field("running").get(session) as AtomicBoolean
            running.set(true)
            CarLifeSession::class.java
                .getDeclaredMethod("startHeartbeat")
                .apply { isAccessible = true }
                .invoke(session)
            val heartbeat = field("heartbeatThread").get(session) as Thread
            val uncaught = AtomicReference<Throwable?>()
            heartbeat.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.set(error) }
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (heartbeat.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertTrue("Heartbeat must be sleeping before cancellation", heartbeat.state == Thread.State.TIMED_WAITING)
            } finally {
                session.stop()
                heartbeat.join(2_000)
            }
            assertFalse("Stopped heartbeat must terminate", heartbeat.isAlive)
            assertFalse(session.isRunning)
            assertNull("Normal stop must not produce a FATAL exception", uncaught.get())
            assertNull(field("heartbeatThread").get(session))
            session.stop()
        }
    }

    @Test
    fun heartbeatStartedAfterStopExitsWithoutSending() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        CarLifeSession::class.java
            .getDeclaredMethod("startHeartbeat")
            .apply { isAccessible = true }
            .invoke(session)
        val heartbeat = field("heartbeatThread").get(session) as Thread
        heartbeat.join(2_000)
        assertFalse(heartbeat.isAlive)
        assertFalse(session.isRunning)
    }

    @Test
    fun blockedEntryMessageKeepsOriginalCauseAndAction() {
        val timeout = CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED")
        val message = CarLifeSession.clientFailureMessage(timeout, DiagnosticCode.CARWITH_ENTRY_BLOCKED)
        assertTrue(message.startsWith(CarLifeSession.ENTRY_BLOCKED_HINT))
        assertTrue("Original cause must stay in the report", message.contains("ECONNREFUSED"))
    }

    @Test
    fun refusedCommandMessageIdentifiesThePortAndSettingWithoutAssumingBackgroundBlocking() {
        val timeout = CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED")
        val message = CarLifeSession.clientFailureMessage(timeout, DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED)
        assertTrue("7240" in message && "连接与提示" in message)
        assertTrue("ECONNREFUSED" in message)
        assertFalse("后台弹出" in message || "通知使用权" in message)
    }

    @Test
    fun protocolSilentMessageExplainsPortsAreNotAValidSession() {
        val message =
            CarLifeSession.clientFailureMessage(
                "CarLife 关键通道 VIDEO 已断开",
                DiagnosticCode.CARWITH_PROTOCOL_SILENT,
            )
        assertTrue(message.startsWith(CarLifeSession.PROTOCOL_SILENT_HINT))
    }

    @Test
    fun genericFailureDoesNotAddCarWithEntryAdvice() {
        assertEquals(
            "CarLife 客户端失败：reset",
            CarLifeSession.clientFailureMessage(ConnectException("reset"), DiagnosticCode.CARWITH_FAILED),
        )
        assertFalse(
            CarLifeSession.clientFailureMessage(IOException("cancelled"), DiagnosticCode.CARWITH_FAILED).contains("七路"),
        )
    }

    @Test
    fun listenerTimeoutWithObservedNotificationEndsAsListenersPending() {
        var ended: String? = null
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = { ended = it },
                log = {},
                notificationSnapshot = {
                    CarWithNotificationSnapshot(
                        probeState = NotificationProbeState.CONNECTED,
                        postEvents = 1,
                        foregroundPostEvents = 1,
                        activeNotifications = 1,
                        activeForegroundNotifications = 1,
                    )
                },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeFail(session, CarLifeListenerTimeoutException("CarLife listener wait deadline: ECONNREFUSED"))

        assertEquals(DiagnosticCode.CARWITH_LISTENERS_PENDING, session.endDiagnosticCode)
        assertTrue(ended.orEmpty().startsWith(CarLifeSession.LISTENERS_PENDING_HINT))
        assertFalse(session.entryBlockedSuspected)
    }

    @Test
    fun allPortsWithoutCommandFramesEndsAsProtocolSilent() {
        val connector = CarLifeChannelConnector(connect = { java.net.Socket() })
        connector.connectAll(timeoutMs = 100)
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
        invokeFail(session, "CarLife 关键通道 VIDEO 已断开")

        assertEquals(DiagnosticCode.CARWITH_PROTOCOL_SILENT, session.endDiagnosticCode)
    }

    /** 新会话默认没有失败码：正常结束不得记成 CARWITH_FAILED（报告曾据此把正常断流标成失败）。 */
    @Test
    fun newSessionHasNoFailureCode() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        assertNull(session.endDiagnosticCode)
    }

    @Test
    fun commandFailureRetriesOnceWithFreshChannelsAndReportsOnlyFinalFailure() {
        val run = HandshakeRun()
        run.connect()
        assertEquals(2, run.requests)
        assertEquals(2, run.connections)
        assertEquals(1, run.listenersConnected)
        assertEquals(2, run.logs.count { "TX 0x18001" in it })
        assertEquals(2, run.logs.count { it == "CARLIFE: 收到 ENCRYPT_READY" })
        assertEquals(2, run.logs.count { it == "CARLIFE: 命令通道解密失败" })
        assertEquals(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, run.session.endDiagnosticCode)
        assertEquals(1, run.ended.size)
        assertTrue((run.logs + run.ended + run.session.diagnosticSummary()).none { "private-input" in it })
    }

    @Test
    fun listenersStartingOnlyAfterEntryRetryReachHandshakeWithoutAnotherLaunch() {
        for (selfTest in listOf(false, true)) {
            val run = HandshakeRun(selfTest)
            run.openAfterRetry = true
            run.connect()
            assertEquals(2, run.requests)
            assertEquals(1, run.connections)
            assertEquals(1, run.listenersConnected)
            assertEquals(1, run.logs.count { it == "CARLIFE: 收到 ENCRYPT_READY" })
            assertEquals(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, run.session.endDiagnosticCode)
            assertFalse(run.session.entryRecovery!!.checkSettings)
            assertEquals(1, run.ended.size)
        }
    }

    @Test
    fun malformedUnknownFrameWithoutReadyTimesOutWithoutDecryptionRetry() {
        val run = HandshakeRun()
        run.timeoutBeforeReady = true
        run.connect()
        assertEquals(1, run.requests)
        assertEquals(1, run.connections)
        assertEquals(DiagnosticCode.CARWITH_FAILED, run.session.endDiagnosticCode)
        assertTrue(run.logs.any { "kind=0x10099" in it && "非protobuf" in it })
        assertTrue(run.ended.single().contains("等待 ENCRYPT_READY 超时"))
        assertTrue((run.logs + run.ended).none { "解密失败" in it || "private-input" in it })
    }

    @Test
    fun attachedReadyDeadlineLeavesTimeForFirstFrameEntryRequest() {
        val run = HandshakeRun()
        run.attachExisting = true
        run.timeoutBeforeReady = true
        run.connect()
        assertEquals(0, run.requests)
        assertEquals(1, run.listenersConnected)
        assertTrue(run.readyTimeoutMs > CarLifeSession.ATTACHED_FIRST_FRAME_WAIT_MS)
        assertTrue(run.readyTimeoutMs <= CarLifeSession.ATTACHED_FIRST_FRAME_WAIT_MS + 5_000)
        assertEquals(1, run.connections)
        assertTrue(run.ended.single().contains("等待 ENCRYPT_READY 超时"))
    }

    @Test
    fun retryStillRejectsInvalidProtocolOrderAndNeverFallsBackToLegacyEntry() {
        val run = HandshakeRun()
        run.protocolErrorAt = 2
        run.connect()
        assertEquals(2, run.requests)
        assertEquals(DiagnosticCode.CARWITH_FAILED, run.session.endDiagnosticCode)
        val denied = HandshakeRun()
        denied.retryResult = CarLifeLauncher.EntryLaunchResult.PERMISSION_DENIED
        denied.connect()
        assertEquals(2, denied.requests)
        assertEquals(1, denied.connections)
        assertEquals(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, denied.session.endDiagnosticCode)
    }

    @Test
    fun commandFailureAfterVideoOrUnrelatedProtocolErrorDoesNotRetry() {
        val streaming = HandshakeRun()
        (field("stats").get(streaming.session) as CarLifeVideoStats).record(
            CarLifeVideoAccessUnit(1L, byteArrayOf(1), true, null, null),
        )
        val invalid = HandshakeRun()
        invalid.protocolErrorAt = 1
        for (run in listOf(streaming, invalid)) {
            run.connect()
            assertEquals(1, run.requests)
            assertEquals(1, run.connections)
            assertEquals(DiagnosticCode.CARWITH_FAILED, run.session.endDiagnosticCode)
        }
    }

    @Test
    fun retryRequiresCurrentForegroundFormalSessionEvenAfterOldReadersStop() {
        val replaced = HandshakeRun()
        replaced.onClose = { replaced.current = false }
        val background = HandshakeRun()
        background.foreground = false
        val noRecovery = HandshakeRun()
        noRecovery.session.entryRecovery = null
        val selfTest = HandshakeRun(selfTest = true)
        val initialized = HandshakeRun()
        CarLifeStateMachine::class.java
            .getDeclaredField("videoFormat")
            .apply { isAccessible = true }
            .set(field("stateMachine").get(initialized.session), CarLifeProtocol.VideoFormat(1280, 720, 30))
        for (run in listOf(replaced, background, noRecovery, selfTest, initialized)) {
            run.connect()
            assertEquals(1, run.requests)
            assertEquals(1, run.connections)
            assertEquals(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, run.session.endDiagnosticCode)
        }
    }

    @Test
    fun stoppingDuringPublicRetryPreventsNewSocketsAndFailureCallback() {
        val run = HandshakeRun()
        run.onRetry = { run.session.stop() }
        run.connect()
        assertEquals(2, run.requests)
        assertEquals(1, run.connections)
        assertTrue(run.ended.isEmpty())
        assertNull(run.session.endDiagnosticCode)
    }

    @Test
    fun retryShortReadsShareOneDeadlineAndRejectTheLateFinalBytes() {
        var now = 0L
        val timeouts = mutableListOf<Int>()
        val socket =
            object : Socket() {
                override fun setSoTimeout(timeout: Int) {
                    timeouts += timeout
                }
            }
        val command = CarLifeProtocol.encodeCommand(CarLifeProtocol.VIDEO_ENCODER_INIT_DONE, byteArrayOf(1, 2))
        val chunks =
            object : ByteArrayInputStream(command) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    now += 2_000L
                    return super.read(buffer, offset, minOf(length, 4))
                }
            }
        val input = CarLifeSession.RetryHandshakeInput(chunks, socket) { now }
        assertThrows(SocketTimeoutException::class.java) { readCarLifeSocket(input, CarLifeChannel.COMMAND.port) }
        assertEquals(listOf(5_000, 3_000, 1_000), timeouts)
    }

    @Test
    fun retryReadTimeoutDoesNotExposeExceptionOrStartAnotherAttempt() {
        val run = HandshakeRun()
        run.timeoutOnRetry = true
        run.connect()
        assertEquals(2, run.connections)
        assertEquals(1, run.ended.size)
        assertEquals(DiagnosticCode.CARWITH_HANDSHAKE_FAILED, run.session.endDiagnosticCode)
        assertTrue((run.logs + run.ended).none { "private-input" in it })
    }

    /** 仅用内存套接字。非命令通道一直阻塞到 close，用于检验旧读线程退出时的 EOF 隔离。 */
    private inner class HandshakeRun(
        selfTest: Boolean = false,
    ) {
        private var now = 0L
        var connections = 0
        var listenersConnected = 0
        var requests = 0
        var foreground = true
        var current = true
        var protocolErrorAt = 0
        var attachExisting = false
        var openAfterRetry = false
        var readyTimeoutMs = 0
        var timeoutBeforeReady = false
        var timeoutOnRetry = false
        var retryResult = CarLifeLauncher.EntryLaunchResult.REQUESTED
        var onClose: () -> Unit = {}
        var onRetry: () -> Unit = {}
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        private val sockets = mutableListOf<Socket>()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = { ended.add(it) },
                log = { logs.add(it) },
                isAppInForeground = { foreground },
                connectorFactory = { _, _ -> connector() },
                requestPublicEntry = {
                    requests++
                    if (requests == 1) {
                        CarLifeLauncher.EntryLaunchResult.REQUESTED
                    } else {
                        assertTrue(sockets.all { it.isClosed })
                        onRetry()
                        retryResult
                    }
                },
                requestLegacyEntry = { error("unexpected legacy entry") },
                requestSettingsEntry = { error("unexpected settings entry") },
                onListenersConnected = { listenersConnected++ },
            ).also {
                it.entryRecovery = CarWithEntryRecovery({ current }, { true }, { foreground }, {}, {}, { now }, selfTest = selfTest)
            }

        fun connect() {
            (field("running").get(session) as AtomicBoolean).set(true)
            CarLifeSession::class.java
                .getDeclaredMethod("connectAndRead")
                .apply { isAccessible = true }
                .invoke(session)
            assertFalse(session.isRunning)
            assertTrue(sockets.all { it.isClosed })
        }

        private fun connector(): CarLifeChannelConnector {
            connections++
            var refused = false
            return CarLifeChannelConnector(
                connect = { port ->
                    if (!attachExisting && (!refused || (openAfterRetry && requests < 2))) {
                        refused = true
                        throw ConnectException("connection refused")
                    }
                    MemorySocket(port).also { sockets.add(it) }
                },
                sleep = { now += it },
                nowMs = { now },
            )
        }

        private inner class MemorySocket(
            private val port: Int,
        ) : Socket() {
            private val closed = CountDownLatch(1)

            override fun close() {
                super.close()
                closed.countDown()
                onClose()
            }

            override fun getOutputStream() = ByteArrayOutputStream()

            override fun getInputStream(): InputStream {
                if (port != CarLifeChannel.COMMAND.port) {
                    return object : InputStream() {
                        override fun read(): Int {
                            closed.await(2, TimeUnit.SECONDS)
                            return -1
                        }
                    }
                }
                val machine = field("stateMachine").get(session) as CarLifeStateMachine
                assertEquals(CarLifeStateMachine.State.VERSION_SENT, machine.state)
                assertNull(machine.payloadCipher)
                if (connections == 2 && timeoutOnRetry) throw SocketTimeoutException("private-input")
                if (connections == protocolErrorAt) return CarLifeProtocol.encodeCommand(CarLifeProtocol.MD_AUTH_RESULT).inputStream()
                val originalTimeout = 20_000
                soTimeout = originalTimeout
                val match = CarLifeProtocol.encodeCommand(CarLifeProtocol.MD_PROTOCOL_MATCH)
                val unknown = CarLifeProtocol.encodeCommand(0x10099, byteArrayOf(0x0F))
                val ready = CarLifeProtocol.encodeCommand(CarLifeProtocol.MD_ENCRYPT_READY)
                val invalid = CarLifeProtocol.encodeCommand(CarLifeProtocol.MD_AUTH_RESULT, "private-input".toByteArray())
                return object : ByteArrayInputStream(match + unknown + ready + invalid) {
                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        when (pos) {
                            match.size -> stubAcceptedSeed(machine)
                            match.size + unknown.size -> {
                                readyTimeoutMs = soTimeout
                                if (!attachExisting) assertTrue(soTimeout in 1..5_000)
                                if (timeoutBeforeReady) throw SocketTimeoutException("private-input")
                            }
                            match.size + unknown.size + ready.size -> {
                                assertTrue(machine.commandDecryptionActive)
                                if (connections == 1) assertEquals(originalTimeout, soTimeout) else assertTrue(soTimeout in 1..5_000)
                            }
                        }
                        return super.read(buffer, offset, length)
                    }
                }
            }

            /** 保留协议匹配和心跳，跳过密钥交换，实际接收空 READY 和随后的损坏命令。 */
            private fun stubAcceptedSeed(machine: CarLifeStateMachine) {
                assertEquals(CarLifeStateMachine.State.PROTOCOL_MATCHED, machine.state)

                fun setField(
                    name: String,
                    value: Any,
                ) {
                    CarLifeStateMachine::class.java
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .set(machine, value)
                }
                setField("state", CarLifeStateMachine.State.RSA_PUBLISHED)
                setField("seedAccepted", true)
                setField("payloadCipher", CarLifePayloadCipher(ByteArray(16)))
            }
        }
    }

    @Test
    fun cancellationDuringEntryRequestDoesNotLaunchLegacyServiceOrSettings() {
        lateinit var session: CarLifeSession
        session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    session.stop()
                    CarLifeLauncher.EntryLaunchResult.MISSING
                },
                requestLegacyEntry = { error("must not launch after stop") },
                requestSettingsEntry = { error("must not launch after stop") },
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        CarLifeSession::class.java
            .getDeclaredMethod("requestCompatibleEntry")
            .apply { isAccessible = true }
            .invoke(session)
        assertFalse(session.isRunning)
    }

    @Test
    fun attachedSessionWithoutVideoRequestsTheEntryOnce() {
        var requests = 0
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = {
                    requests++
                    CarLifeLauncher.EntryLaunchResult.REQUESTED
                },
                requestLegacyEntry = { error("public entry succeeded") },
                requestSettingsEntry = { error("public entry succeeded") },
                attachedFirstFrameWaitMs = 10,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        repeat(2) {
            startAttachWatch(session).join(2_000)
        }
        assertEquals(1, requests)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, field("entryRoute").get(session))
    }

    @Test
    fun stoppedAttachedSessionNeverRequestsTheEntry() {
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                requestPublicEntry = { error("must not launch after stop") },
                attachedFirstFrameWaitMs = 60_000,
            )
        (field("running").get(session) as AtomicBoolean).set(true)
        val watch = startAttachWatch(session)
        session.stop()
        watch.join(2_000)
        assertFalse(watch.isAlive)
    }

    private fun startAttachWatch(session: CarLifeSession): Thread {
        CarLifeSession::class.java
            .getDeclaredMethod("startAttachedFirstFrameWatch")
            .apply { isAccessible = true }
            .invoke(session)
        return field("attachWatchThread").get(session) as Thread
    }

    private fun invokeFail(
        session: CarLifeSession,
        failure: Exception,
    ) {
        CarLifeSession::class.java
            .getDeclaredMethod("fail", Exception::class.java)
            .apply { isAccessible = true }
            .invoke(session, failure)
    }

    private fun invokeFail(
        session: CarLifeSession,
        message: String,
    ) {
        CarLifeSession::class.java
            .getDeclaredMethod("fail", String::class.java, Exception::class.java)
            .apply { isAccessible = true }
            .invoke(session, message, null)
    }

    @Test
    fun defaultLaunchStrategyAttachesBeforeRequestingAnEntry() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        assertEquals(CarLifeLaunchStrategy.COMPATIBLE, field("launchStrategy").get(session))
    }

    @Test
    fun onlyTopImportanceCountsAsForeground() {
        assertTrue(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND))
        assertTrue("Unfilled importance must not raise a false warning", CarLifeLauncher.isForegroundImportance(0))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE))
        assertFalse(CarLifeLauncher.isForegroundImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED))
    }

    @Test
    fun onlyExplicitMiuiDenialTriggersBackgroundStartGuidance() {
        assertEquals(true, CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_ALLOWED))
        assertEquals(false, CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_IGNORED))
        assertNull(
            "Unknown op on non-MIUI must not prompt",
            CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_ERRORED),
        )
        assertNull(CarLifeLauncher.isBackgroundStartModeAllowed(android.app.AppOpsManager.MODE_DEFAULT))
    }

    @Test
    fun compatibleStrategyUsesRootLegacyServiceWhenCarWithEntryIsMissing() {
        // CarWith 3.1.2 之前没有 CarlifeAdbActivity；有 uid 0 时直接启动原厂内部服务。
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.LEGACY_ROOT_SERVICE, plan.route)
    }

    @Test
    fun compatibleStrategyKeepsCarWithEntryWhenItWorks() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_ENTRY, plan.route)
    }

    @Test
    fun compatibleStrategyOpensCarWithSettingsWhenPrivilegedLaunchFails() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.PERMISSION_DENIED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.REQUESTED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.REQUESTED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.CARWITH_SETTINGS, plan.route)
    }

    @Test
    fun compatibleStrategyReportsLastFailureWhenEveryRouteFails() {
        val plan =
            CarLifeSession.planCompatibleEntry(
                carWithEntry = CarLifeLauncher.EntryLaunchResult.MISSING,
                legacyEntry = CarLifeLauncher.EntryLaunchResult.PERMISSION_DENIED,
                settingsEntry = CarLifeLauncher.EntryLaunchResult.FAILED,
            )
        assertEquals(CarLifeLauncher.EntryLaunchResult.FAILED, plan.result)
        assertEquals(CarLifeSession.EntryRoute.NONE, plan.route)
    }

    @Test
    fun legacyLaunchCommandMatchesCarWithNormalWirelessServicePath() {
        assertEquals(
            "am start-foreground-service -n com.miui.carlink/com.miui.carlink.castfwk.CarlinkService " +
                "--ei startType 4 --es carlife_wireless_type Baidu_ap " +
                "--es carlife_wireless_type_name mcarplay",
            CarLifeLauncher.legacyCarWithServiceCommand(),
        )
    }

    @Test
    fun audioFramesDroppedBeforeInitAreLoggedInsteadOfSilentlyIgnored() {
        val lines = mutableListOf<String>()
        val events = mutableListOf<CarLifeAudioEvent>()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                onAudioEvent = { _, event -> events += event },
                log = { lines += it },
            )
        val pcm = ByteArray(8) { 1 }
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        assertTrue(events.isEmpty())
        assertEquals(1, lines.count { "MEDIA 首次收到 kind=0x30006" in it })
        assertEquals(1, lines.count { "MEDIA 音频帧未解析 kind=0x30006" in it && "累计 1" in it })

        // rate=44100, channels=2, format=16（未握手时无 AES，按明文解析）
        val init = byteArrayOf(0x08, 0xC4.toByte(), 0xD8.toByte(), 0x02, 0x10, 0x02, 0x18, 0x10)
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, init))
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        assertEquals(CarLifeAudioEvent.Init(44100, 2, 16), events.first())
        assertTrue(events.last() is CarLifeAudioEvent.Pcm)
    }

    @Test
    fun mediaBeforeBridgeIsRememberedAndNavigationDoesNotCountAsMusic() {
        for (playing in listOf(true, false)) {
            val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
            val pcm = byteArrayOf(1, 2, 3, 4)
            session.handleAudio(mediaFrame(CarLifeProtocol.NAVI_TTS_INIT, audioInit()).copy(channel = CarLifeProtocol.PORT_TTS))
            session.handleAudio(mediaFrame(CarLifeProtocol.NAVI_TTS_DATA, pcm).copy(channel = CarLifeProtocol.PORT_TTS))
            session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, audioInit()))
            if (playing) session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
            session.autoPlay.arm(123L)
            assertEquals(123L, session.autoPlay.claim())
            var keys = 0
            val logs = mutableListOf<String>()
            session.autoPlay.start({ true }, {
                keys++
                session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
                true
            }, logs::add)
            assertEquals(if (playing) 0 else 1, keys)
            assertFalse(logs.any { it.contains("未能") })
        }
    }

    @Test
    fun mediaSignalSeparatesPauseFromStopAndSamplesOwnershipOnlyOnTransitions() {
        val logs = mutableListOf<String>()
        var phoneOwnsAudio = true
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = { logs += it },
                phoneOwnsMainAudio = { phoneOwnsAudio },
            )
        val pcm = byteArrayOf(1, 2, 3, 4)
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, audioInit()))
        repeat(5) { session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm)) }
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_PAUSE, byteArrayOf()))
        phoneOwnsAudio = false
        session.handleAudio(mediaFrame(CarLifeProtocol.NAVI_TTS_INIT, audioInit()).copy(channel = CarLifeProtocol.PORT_TTS))
        session.handleAudio(mediaFrame(CarLifeProtocol.NAVI_TTS_DATA, pcm).copy(channel = CarLifeProtocol.PORT_TTS))
        assertEquals(CarLifeSession.MediaSignal.PAUSE, session.lastMediaSignal)
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_DATA, pcm))
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_STOP, byteArrayOf()))
        assertEquals(
            listOf("INIT mainAudio=phone", "PCM mainAudio=phone", "PAUSE mainAudio=phone", "PCM mainAudio=car", "STOP mainAudio=car"),
            logs.filter { "mediaSignal=" in it }.map { it.substringAfter("mediaSignal=") },
        )
        assertTrue(logs.any { "MEDIA 音频暂停 0x30003" in it })
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, byteArrayOf(0x08)))
        assertEquals(CarLifeSession.MediaSignal.INVALID, session.lastMediaSignal)
    }

    @Test
    fun pauseStopOrUndecodableReplacementInitCancelsPendingPlay() {
        for (frame in listOf(
            mediaFrame(CarLifeProtocol.MEDIA_PAUSE, byteArrayOf()),
            mediaFrame(CarLifeProtocol.MEDIA_STOP, byteArrayOf()),
            mediaFrame(CarLifeProtocol.MEDIA_INIT, audioInit(3)),
            mediaFrame(CarLifeProtocol.MEDIA_INIT, byteArrayOf(0x08)),
        )) {
            val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
            session.autoPlay.arm(123L)
            session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, audioInit()))
            session.handleAudio(frame)
            assertNull(session.autoPlay.claim())
            session.autoPlay.start({ true }, { error("play cancelled") }, { error("unexpected log") })
        }
    }

    private fun audioInit(format: Int = 16) =
        CarLifeProtocol.pbInt(1, 44_100) + CarLifeProtocol.pbInt(2, 2) + CarLifeProtocol.pbInt(3, format)

    @Test
    fun malformedAudioInitLogsDecodedFields() {
        val lines = mutableListOf<String>()
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = { lines += it })
        session.handleAudio(mediaFrame(CarLifeProtocol.MEDIA_INIT, byteArrayOf(0x08, 0x05)))
        assertTrue(lines.any { "INIT 字段 rate=5 channels=null format=null" in it })
    }

    private fun mediaFrame(
        kind: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = CarLifeProtocol.PORT_MEDIA,
            kind = kind,
            timestamp = 1,
            reserved = 0,
            payload = payload,
        )

    @Test
    fun voiceCommandsAndVoiceChannelFramesAreLoggedAndSummarised() {
        val lines = CopyOnWriteArrayList<String>()
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = { lines += it })
        CarLifeSession::class.java
            .getDeclaredMethod("handleCommand", CarLifeFrame::class.java, CarLifeCommandRouter.Result::class.java)
            .apply { isAccessible = true }
            .invoke(
                session,
                CarLifeFrame(CarLifeProtocol.PORT_COMMAND, CarLifeProtocol.MD_MIC_RECOGNITION, 0, 0, ByteArray(0)),
                CarLifeCommandRouter.Result(voicePayload = ByteArray(0)),
            )
        session.handleAudio(CarLifeFrame(CarLifeProtocol.PORT_VOICE, CarLifeProtocol.VR_AUDIO_MIC_DATA, 0, 0, ByteArray(8)))
        session.handleAudio(CarLifeFrame(CarLifeProtocol.PORT_VOICE, CarLifeProtocol.VR_AUDIO_INTERRUPT, 0, 0, ByteArray(0)))
        assertTrue(lines.any { "CARLIFE-VOICE: 命令 kind=0x10024" in it })
        assertTrue(lines.any { "CARLIFE-VOICE: 9242 收到 kind=0x58001" in it })
        val summary = session.diagnosticSummary()
        assertTrue(summary, summary.contains("voice=[0x10024=1"))
        assertTrue(summary, summary.contains("0x58001=1 0x50006=1(empty=1)"))
    }

    @Test
    fun pendingHandshakeLogsVoiceCommandsWithoutTriggeringMicOrScreenCallbacks() {
        val lines = mutableListOf<String>()
        val calls = mutableListOf<Int>()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = { lines += it },
                onVoiceCommand = { kind, _ -> calls += kind },
                onReturnToCar = { calls += CarLifeProtocol.MD_RETURN_TO_CAR },
            )
        val router = field("commandRouter").get(session) as CarLifeCommandRouter
        val handle =
            CarLifeSession::class.java
                .getDeclaredMethod("handleCommand", CarLifeFrame::class.java, CarLifeCommandRouter.Result::class.java)
                .apply { isAccessible = true }
        val status = CarLifeProtocol.pbBytes(2, CarLifeProtocol.pbInt(1, 4) + CarLifeProtocol.pbInt(2, 1))
        val frames =
            listOf(
                CarLifeFrame(CarLifeProtocol.PORT_COMMAND, CarLifeProtocol.MD_MODULE_STATUS, 0, 0, status),
                CarLifeFrame(CarLifeProtocol.PORT_COMMAND, CarLifeProtocol.MD_MIC_RECOGNITION, 0, 0, ByteArray(0)),
                CarLifeFrame(CarLifeProtocol.PORT_COMMAND, CarLifeProtocol.MD_RETURN_TO_CAR, 0, 0, ByteArray(0)),
            )
        for (frame in frames) handle.invoke(session, frame, router.route(frame))
        assertTrue(calls.isEmpty())
        assertTrue(lines.any { "CARLIFE-VOICE: 命令 kind=0x10026" in it && "4(语音)=1" in it })
        assertTrue(session.diagnosticSummary().contains("voice=[0x10024=1"))
    }

    @Test
    fun voiceModuleStatusCallbackReceivesParsedModules() {
        val calls = CopyOnWriteArrayList<Pair<Int, List<CarLifeProtocol.ModuleStatus>>>()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                onVoiceCommand = { kind, modules -> calls += kind to modules },
            )
        val payload =
            CarLifeProtocol.pbBytes(
                2,
                CarLifeProtocol.pbInt(1, 4) + CarLifeProtocol.pbInt(2, 0),
            )
        CarLifeSession::class.java
            .getDeclaredMethod("handleCommand", CarLifeFrame::class.java, CarLifeCommandRouter.Result::class.java)
            .apply { isAccessible = true }
            .invoke(
                session,
                CarLifeFrame(CarLifeProtocol.PORT_COMMAND, CarLifeProtocol.MD_MODULE_STATUS, 0, 0, payload),
                CarLifeCommandRouter.Result(voicePayload = payload),
            )
        assertEquals(
            listOf(CarLifeProtocol.MD_MODULE_STATUS to listOf(CarLifeProtocol.ModuleStatus(4, 0))),
            calls.toList(),
        )
    }

    @Test
    fun voiceChannelCloseRetiresOldSocketAndKeepsOtherChannels() {
        val connector = CarLifeChannelConnector(connect = { Socket() })
        connector.connectAll(timeoutMs = 100)
        val closedCallbacks = AtomicInteger()
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                onVoiceChannelClosed = { closedCallbacks.incrementAndGet() },
            )
        field("connector").set(session, connector)
        (field("running").get(session) as AtomicBoolean).set(true)
        val voice = connector.socket(CarLifeChannel.VOICE)!!
        val media = connector.socket(CarLifeChannel.MEDIA)!!
        CarLifeSession::class.java
            .getDeclaredMethod("connectionClosed", CarLifeChannel::class.java, Socket::class.java)
            .apply { isAccessible = true }
            .invoke(session, CarLifeChannel.VOICE, voice)
        assertTrue(voice.isClosed)
        assertNull(connector.socket(CarLifeChannel.VOICE))
        assertTrue(connector.socket(CarLifeChannel.MEDIA) === media)
        assertFalse(media.isClosed)
        assertEquals(1, closedCallbacks.get())
        connector.close()
    }

    private fun field(name: String) = CarLifeSession::class.java.getDeclaredField(name).apply { isAccessible = true }
}
