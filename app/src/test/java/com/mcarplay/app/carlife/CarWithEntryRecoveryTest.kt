package com.mcarplay.app.carlife

import android.app.Application
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class CarWithEntryRecoveryTest {
    private var now = 0L
    private var current = true
    private var foregroundAt = Long.MAX_VALUE
    private var backgroundAt = Long.MAX_VALUE
    private var invalidAt = Long.MAX_VALUE
    private var transportClosedAt = Long.MAX_VALUE
    private var portsReadyAt = Long.MAX_VALUE
    private var afterPrompt: () -> Unit = {}
    private var onVideoPort: () -> Unit = {}
    private val prompts = mutableListOf<Long>()
    private val requests = mutableListOf<Long>()
    private val launchChecks = mutableListOf<Boolean>()
    private val probes = mutableListOf<Long>()
    private var recovery = newRecovery()

    private fun inForeground() = now in foregroundAt until backgroundAt

    private fun newRecovery(selfTest: Boolean = false) =
        CarWithEntryRecovery(
            current = { current && now < invalidAt },
            transportOpen = { now < transportClosedAt },
            foreground = ::inForeground,
            promptChanged = {
                prompts += now
                afterPrompt()
            },
            log = {},
            now = { now },
            sleep = { now += it },
            selfTest = selfTest,
        )

    private fun connector() =
        CarLifeChannelConnector(
            connect = {
                probes += now
                if (now < portsReadyAt) throw ConnectException("ECONNREFUSED")
                if (it == CarLifeChannel.VIDEO.port) onVideoPort()
                Socket()
            },
            sleep = { now += it },
            nowMs = { now },
        )

    private fun connect() {
        connector().use { connector ->
            connector.onAttemptFailed = { _, _ ->
                recovery.failed(connector.progressSnapshot(), background = true) { requests.add(now) }
            }
            try {
                val sockets =
                    connector.connectAll(
                        25_000L,
                        onCommandConnected = recovery::disarm,
                        onDeadline = recovery::extraListenerTime,
                    )
                assertEquals(7, sockets.size)
            } finally {
                recovery.clearPrompt()
            }
        }
    }

    @Test
    fun lateForegroundReusesOriginalConnectorAndProbesBeforeRequestingEntry() {
        foregroundAt = 40_000
        portsReadyAt = 41_000
        connect()
        assertEquals(listOf(40_000L), requests)
        assertTrue(probes.none { it in 25_000L until 40_000L })
        assertEquals(2, prompts.size)
        assertFalse(recovery.firstPortRefused)
        assertFalse(recovery.waiting)
        assertFalse("回前台已补请求过，不再叠加握手重试", recovery.handshakeRetryActive())
    }

    @Test
    fun alreadyStartedCarWithIsAttachedWithoutLaunchingItAgain() {
        foregroundAt = 32_000
        portsReadyAt = 31_000
        connect()
        assertTrue(requests.isEmpty())
        assertEquals(32_000L, now)
        assertEquals(2, prompts.size)
    }

    @Test
    fun lastMomentForegroundGetsAFullColdStartBudget() {
        foregroundAt = 24_800
        portsReadyAt = 29_300
        connect()
        assertEquals(listOf(24_900L), requests)
        assertTrue(now in 29_300L..29_900L)
    }

    @Test
    fun neverUnlockingDoesNotExtendTheWaitAgainOrPollPorts() {
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(45_000L, now)
        assertTrue(probes.all { it < 25_000L })
        assertTrue(requests.isEmpty())
        assertTrue(recovery.firstPortRefused)
        assertFalse(recovery.waiting)
        assertEquals(listOf(1_700L, 45_000L), prompts)
    }

    @Test
    fun cancelledOrReplacedSessionNeverConsumesLateForeground() {
        foregroundAt = 35_000
        invalidAt = 29_500
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(invalidAt, now)
        assertTrue(requests.isEmpty())
        assertFalse(recovery.waiting)
    }

    @Test
    fun openingTheCommandPortRevokesBothSignalsBeforeVideoConnects() {
        portsReadyAt = 3_000
        var duringVideo: Pair<Boolean, Boolean>? = null
        onVideoPort = { duringVideo = recovery.firstPortRefused to recovery.waiting }
        connect()
        assertEquals(false to false, duringVideo)
        assertEquals(2, prompts.size)
    }

    @Test
    fun senderClosingBeforeVideoEndKeepsEvidenceButWithdrawsThePrompt() {
        transportClosedAt = 3_000
        foregroundAt = 6_000
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(25_000L, now)
        assertTrue(prompts.last() in 3_000L..3_400L)
        assertFalse(recovery.waiting)
        assertTrue(recovery.firstPortRefused)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun controlEofDuringUnlockWaitKeepsTheRefusalAndEndsTheWaitImmediately() {
        transportClosedAt = 28_000
        foregroundAt = 32_000
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(28_000L, now)
        assertTrue(recovery.firstPortRefused)
        assertFalse(recovery.waiting)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun losingTheNetworkDuringTheInitialWindowClearsThePromptPermanently() {
        invalidAt = 3_000
        foregroundAt = 5_000
        afterPrompt = { if (prompts.size == 2) invalidAt = Long.MAX_VALUE }
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(25_000L, now)
        assertEquals(2, prompts.size)
        assertTrue(prompts.last() in 3_000L..3_400L)
        assertFalse(recovery.firstPortRefused)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun switchingCarsWhileClearingThePromptCannotLaunchTheOldEntry() {
        foregroundAt = 6_000
        afterPrompt = { if (prompts.size == 2) current = false }
        assertThrows(CarLifeListenerTimeoutException::class.java) { connect() }
        assertEquals(25_000L, now)
        assertFalse(recovery.waiting)
        assertFalse(recovery.firstPortRefused)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun settingsHintAndForegroundRetryStartAtFiveSecondsAndStopOnCommandConnect() {
        foregroundAt = 0
        val refusal =
            CarLifeChannelConnector.Progress(
                lastFailedPort = CarLifeChannel.COMMAND.port,
                lastFailure = CarLifeChannelConnector.Failure.REFUSED,
            )
        listOf(0L, 4_999L, 5_000L).forEachIndexed { index, time ->
            now = time
            val progress = refusal.copy(attempts = index + 1, commandRefusals = index + 1)
            recovery.failed(progress, background = false) { requests.add(now) }
            assertEquals(time >= 5_000L, recovery.checkSettings)
        }
        assertEquals(listOf(5_000L), requests)
        recovery.disarm()
        assertFalse(recovery.checkSettings)
    }

    @Test
    fun foregroundEntryRetriesOnceWithoutExtraWaitOrPrompt() {
        foregroundAt = 0
        val session = runSession()
        assertEquals(listOf(true, true), launchChecks)
        assertEquals(listOf(0L, 5_300L), requests)
        assertTrue("entryRetries=1 " in session.diagnosticSummary())
        assertEquals(25_000L, now)
        assertTrue(prompts.isEmpty())
        assertFalse(recovery.handshakeRetryActive())
        assertEquals(DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, session.endDiagnosticCode)
    }

    @Test
    fun selfTestRetriesOnlyInForegroundAndKeepsItsOwnDeadline() {
        foregroundAt = 0
        recovery = newRecovery(selfTest = true)
        assertFalse(recovery.handshakeRetryActive())
        val session = runSession()
        assertEquals(listOf(0L, 5_300L), requests)
        assertEquals(25_000L, now)
        assertTrue(prompts.isEmpty())
        assertEquals(DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, session.endDiagnosticCode)
    }

    @Test
    fun lockedSelfTestNeverWaitsForUnlockOrPrompts() {
        recovery = newRecovery(selfTest = true)
        val session = runSession()
        assertEquals(listOf(0L), requests)
        assertTrue(prompts.isEmpty())
        assertEquals(25_000L, now)
        assertEquals(DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, session.endDiagnosticCode)
        assertFalse(session.entryBlockedSuspected)
    }

    @Test
    fun lastMomentSelfTestRetryDoesNotGetTheFormalUnlockExtension() {
        foregroundAt = 24_800
        recovery = newRecovery(selfTest = true)
        runSession()
        assertEquals(listOf(0L, 24_900L), requests)
        assertTrue(prompts.isEmpty())
        assertEquals(25_000L, now)
    }

    @Test
    fun losingForegroundBeforeTheRetryDoesNotLaunchOrExtendTheWait() {
        foregroundAt = 0
        backgroundAt = 5_000
        runSession()
        assertEquals(listOf(0L), requests)
        assertTrue(prompts.isEmpty())
        assertEquals(25_000L, now)
    }

    @Test
    fun replacingTheSessionBeforeTheRetryPreventsAnotherLaunch() {
        foregroundAt = 0
        invalidAt = 5_000
        runSession()
        assertEquals(listOf(0L), requests)
        assertFalse(recovery.checkSettings)
    }

    @Test
    fun losingTransportBeforeTheRetryPreventsAnotherLaunch() {
        foregroundAt = 0
        transportClosedAt = 5_000
        runSession()
        assertEquals(listOf(0L), requests)
        assertFalse(recovery.checkSettings)
    }

    @Test
    fun replacingTheSessionDuringRetryComponentLookupCancelsTheLaunchWithoutCountingIt() {
        foregroundAt = 0
        val session = runSession { current = false }
        assertEquals(listOf(true, false), launchChecks)
        assertEquals(listOf(0L), requests)
        assertTrue("entryRetries=0 " in session.diagnosticSummary())
    }

    @Test
    fun losingTransportDuringRetryComponentLookupCancelsTheLaunchWithoutCountingIt() {
        foregroundAt = 0
        val session = runSession { transportClosedAt = now }
        assertEquals(listOf(true, false), launchChecks)
        assertEquals(listOf(0L), requests)
        assertTrue("entryRetries=0 " in session.diagnosticSummary())
    }

    @Test
    fun legacyEntryIsNotRetriedOrDiagnosedAsPublicEntryRefusal() {
        foregroundAt = 0
        val session = runSession(publicEntry = CarLifeLauncher.EntryLaunchResult.MISSING)
        assertEquals(listOf(0L), requests)
        assertEquals(DiagnosticCode.CARWITH_ENTRY_STATUS_UNKNOWN, session.endDiagnosticCode)
    }

    @Test
    fun commandTimeoutFollowedByRefusalsPreventsForegroundRetryAndRefusalDiagnosis() {
        foregroundAt = 0
        val connector =
            CarLifeChannelConnector(
                connect = {
                    if (now == 0L) throw SocketTimeoutException()
                    throw ConnectException("ECONNREFUSED")
                },
                sleep = { now += it },
                nowMs = { now },
            )
        val session = runSession(connector)
        assertEquals(listOf(0L), requests)
        assertFalse(recovery.checkSettings)
        assertEquals(DiagnosticCode.CARWITH_ENTRY_STATUS_UNKNOWN, session.endDiagnosticCode)
    }

    @Test
    fun partialConnectionFollowedByRefusalsPreventsForegroundRetryAndRefusalDiagnosis() {
        foregroundAt = 0
        portsReadyAt = 2_000
        onVideoPort = {
            portsReadyAt = Long.MAX_VALUE
            throw ConnectException("ECONNREFUSED")
        }
        val session = runSession()
        assertEquals(listOf(0L), requests)
        assertFalse(recovery.checkSettings)
        assertEquals(DiagnosticCode.CARWITH_ENTRY_STATUS_UNKNOWN, session.endDiagnosticCode)
    }

    @Test
    fun partialConnectionOrDifferentErrorPermanentlyDisarmsRecovery() {
        val first =
            CarLifeChannelConnector.Progress(
                lastFailedPort = CarLifeChannel.COMMAND.port,
                lastFailure = CarLifeChannelConnector.Failure.REFUSED,
            )
        val video = first.copy(openedThisAttempt = listOf(CarLifeChannel.COMMAND.port), lastFailedPort = CarLifeChannel.VIDEO.port)
        recovery.failed(first, true) { false }
        now = 2_000
        recovery.failed(first, true) { false }
        assertTrue(recovery.waiting)
        recovery.failed(video, true) { false }
        assertFalse(recovery.waiting)
        foregroundAt = now
        recovery.failed(first, true) { requests.add(now) }
        assertFalse(recovery.firstPortRefused)
        assertTrue(requests.isEmpty())
        assertEquals(0L, recovery.extraListenerTime())
    }

    @Test
    fun formalSessionIssuesOnlyOneRealRetryEvenIfThePortStaysClosed() {
        foregroundAt = 36_000
        val session = runSession()
        assertEquals(listOf(0L, 36_000L), requests)
        assertEquals(41_000L, now)
        assertFalse(recovery.waiting)
        assertEquals(DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, session.endDiagnosticCode)
    }

    private fun runSession(
        channels: CarLifeChannelConnector = connector(),
        publicEntry: CarLifeLauncher.EntryLaunchResult = CarLifeLauncher.EntryLaunchResult.REQUESTED,
        afterRetryLookup: () -> Unit = {},
    ): CarLifeSession {
        var connected = 0
        val session =
            CarLifeSession(
                Application(),
                onAccessUnit = {},
                onEnded = {},
                log = {},
                isAppInForeground = ::inForeground,
                connectorFactory = { _, _ -> channels },
                requestPublicEntry = { canLaunch ->
                    if (requests.isNotEmpty()) afterRetryLookup()
                    val allowed = canLaunch()
                    launchChecks += allowed
                    if (allowed) {
                        requests += now
                        publicEntry
                    } else {
                        CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
                    }
                },
                requestLegacyEntry = { CarLifeLauncher.EntryLaunchResult.REQUESTED },
                notificationSnapshot = { CarWithNotificationSnapshot() },
                onListenersConnected = { connected++ },
            )
        session.entryRecovery = recovery
        val type = CarLifeSession::class.java
        val running = type.getDeclaredField("running").apply { isAccessible = true }.get(session) as AtomicBoolean
        running.set(true)
        type.getDeclaredMethod("connectAndRead").apply { isAccessible = true }.invoke(session)
        assertFalse(session.isRunning)
        assertEquals(0, connected)
        return session
    }
}
