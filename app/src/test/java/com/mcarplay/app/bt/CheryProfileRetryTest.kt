package com.mcarplay.app.bt

import com.mcarplay.app.bt.CheryProfileRetry.Trigger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class CheryProfileRetryTest {
    private val car = "ab:cd:ef"
    private var now = 100L
    private var incoming = 0L
    private val retry = CheryProfileRetry(car, { now }, { incoming })

    @After
    fun clearAcl() = BtAclTracker.clear()

    private fun beginRecovery() {
        incoming = BtSessionGate.inboundRevision
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
    }

    @Test
    fun activationPauseOnlyAllowsOneExplicitProbeOrConfirmedRecoveryAtATime() {
        assertFalse(retry.requestLight())
        assertFalse(retry.stalled(incoming, allowAutomatic = true, pauseDial = true))
        assertTrue(retry.awaitingActivation())
        assertNull(retry.begin())
        now += 180_000
        assertFalse(retry.beginDial())
        repeat(2) {
            assertTrue(retry.requestLight())
            assertFalse(retry.requestLight())
            assertFalse(retry.request())
            assertEquals(Trigger.LIGHT, retry.begin())
            assertNull(retry.begin())
            assertFalse(retry.requestLight())
            assertFalse(retry.beginDial())
            retry.disconnectAccepted(now)
            retry.complete()
            assertEquals(0L, retry.graceMs(car, now))
            assertTrue(retry.awaitingActivation())
            assertFalse(retry.stalled(incoming, allowAutomatic = true))
            assertNull(retry.begin())
        }
        assertTrue(retry.request())
        assertFalse(retry.requestLight())
        assertEquals(Trigger.MANUAL, retry.begin())
        retry.disconnectAccepted(now)
        retry.complete()
        assertFalse(retry.requestLight())
        now += 8_000
        assertFalse(retry.beginDial())
        assertTrue(retry.requestLight())
    }

    @Test
    fun newAclLossRejectsTheLightProbeEvenIfTheExplicitRestartWasAlreadyDequeued() {
        retry.stalled(incoming, allowAutomatic = false, pauseDial = true)
        assertTrue(retry.requestLight())
        BtAclTracker.record(car, false, ++now)
        assertNull(retry.begin())
        assertFalse(retry.requestLight())
        assertTrue(retry.requestLight(restart = true))
        assertEquals(Trigger.LIGHT, retry.begin())
        assertTrue(retry.canProbeOnce())
        BtAclTracker.record("other", false, ++now)
        assertTrue(retry.canProbeOnce())
        BtAclTracker.record(car, true, ++now)
        BtAclTracker.record(car, false, ++now)
        assertFalse(retry.canProbeOnce())
        retry.complete()
        assertTrue(retry.awaitingActivation())
    }

    @Test(timeout = 5_000)
    fun simultaneousLightAndForceTapsOnlyQueueTheWinningAction() {
        retry.stalled(incoming, allowAutomatic = false, pauseDial = true)
        val start = CountDownLatch(1)
        val taps =
            listOf(Trigger.LIGHT, Trigger.MANUAL).map { trigger ->
                FutureTask {
                    start.await()
                    val accepted = if (trigger == Trigger.LIGHT) retry.requestLight() else retry.request()
                    trigger.takeIf { accepted }
                }.also { Thread(it).start() }
            }
        start.countDown()
        val winner = taps.mapNotNull { it.get(2, TimeUnit.SECONDS) }.single()
        assertEquals(winner, retry.begin())
        assertNull(retry.begin())
    }

    @Test
    fun staleExpiredCancelledOrSupersededLightProbeNeverRuns() {
        retry.stalled(incoming, allowAutomatic = false, pauseDial = true)
        assertTrue(retry.requestLight())
        now += 5_000
        assertNull(retry.begin())
        assertTrue(retry.requestLight())
        incoming++
        assertNull(retry.begin())
        assertFalse(retry.awaitingActivation())
        assertTrue(retry.beginDial())
        retry.stalled(incoming, allowAutomatic = false, pauseDial = true)
        assertTrue(retry.requestLight())
        assertEquals(Trigger.LIGHT, retry.begin())
        assertTrue(retry.isCurrent())
        incoming++
        assertFalse(retry.isCurrent())
        retry.complete()
        retry.stalled(incoming, allowAutomatic = false, pauseDial = true)
        assertTrue(retry.requestLight())
        retry.clearStall()
        assertNull(retry.begin())
        assertFalse(retry.requestLight())
    }

    @Test
    fun december18MediaRequestWithoutAclRebuildUsesOnlyTheExistingEightSecondWindow() {
        val plan = CheryReconnect(car) { now }
        plan.finished(car, 465)
        plan.finished(car, 537)
        BtAclTracker.record(car, true, now)
        beginRecovery()
        retry.disconnectAccepted(now)
        retry.complete()
        BtAclTracker.record("other", false, ++now)
        BtAclTracker.record("other", true, ++now)
        BtAclTracker.record(car, true, ++now)
        now += 7_996
        assertNull(retry.takeAclReport())
        now++
        assertEquals("BT-RECOVERY trigger=AUTO acl=NO_REBUILD_OBSERVED", retry.takeAclReport())
        assertEquals(0L, retry.remainingMs())
        assertEquals(22_000L, plan.remainingMillis(car))
        // 08:08:29–32 的真实 ACL 断连不能追认 08:07:52 的媒体操作。
        now += 29_000
        BtAclTracker.record(car, false, now)
        now += 3_000
        BtAclTracker.record(car, true, now)
        assertNull(retry.takeAclReport())
    }

    @Test
    fun quietWindowExpiringDuringCandidateSelectionReportsOnceBeforeDialOrManualRecovery() {
        incoming = BtSessionGate.inboundRevision
        for (manual in listOf(false, true)) {
            val attempt = CheryProfileRetry(car, { now }, { incoming })
            assertTrue(attempt.stalled(incoming, allowAutomatic = true))
            assertEquals(Trigger.AUTO, attempt.begin())
            attempt.disconnectAccepted(now)
            attempt.complete()
            val reports = mutableListOf<String>()
            now += 7_999
            assertNull(attempt.takeAclReport())
            assertEquals(1L, attempt.quietBeforeDial(reports::add))
            assertTrue(reports.isEmpty())
            now++
            if (manual) assertTrue(attempt.request())
            assertEquals(0L, attempt.quietBeforeDial(reports::add))
            if (manual) assertEquals(Trigger.MANUAL, attempt.begin()) else assertTrue(attempt.beginDial())
            assertEquals(listOf("BT-RECOVERY trigger=AUTO acl=NO_REBUILD_OBSERVED"), reports)
            assertNull(attempt.takeAclReport())
        }
    }

    @Test
    fun pauseDropsQueuedRequestsWithoutRearmingAutomaticRecoveryOrDiscardingAclEvidence() {
        beginRecovery()
        retry.disconnectAccepted(now)
        retry.complete()
        BtAclTracker.record(car, false, ++now)
        retry.pauseProbes(retry.queuedRequest())
        BtAclTracker.record(car, true, ++now)
        assertEquals("BT-RECOVERY trigger=AUTO acl=REBUILT", retry.takeAclReport())
        now += retry.remainingMs()
        assertFalse(retry.stalled(incoming, allowAutomatic = true))
        assertTrue(retry.request())
        val beforeProbe = retry.queuedRequest()
        BtAclTracker.record(car, false, ++now)
        BtAclTracker.record(car, true, ++now)
        retry.pauseProbes(beforeProbe)
        assertNull(retry.begin())
        assertTrue(retry.available())
        incoming++
        assertFalse(retry.available())
        assertFalse(retry.request())
    }

    @Test
    fun newRequestIsCancelledIfTheTargetHasAlreadyGoneOfflineAgain() {
        assertFalse(retry.stalled(incoming, allowAutomatic = false))
        val beforeProbe = retry.queuedRequest()
        BtAclTracker.record(car, true, now)
        assertTrue(retry.request())
        BtAclTracker.record(car, false, ++now)
        retry.pauseProbes(beforeProbe)
        assertNull(retry.begin())
        assertFalse(retry.available())
    }

    @Test
    fun targetRebuildBeforeInboundIsReportedOnceEvenWhenBothArriveBeforePolling() {
        beginRecovery()
        val commandAt = now
        BtAclTracker.record(car.uppercase(), false, ++now)
        retry.disconnectAccepted(commandAt)
        retry.complete()
        now += 3_000
        BtAclTracker.record(car, true, now)
        val server = BtSessionGate.Inbounds()
        requireNotNull(server.accept(server.generation, car) {}).use {
            incoming = BtSessionGate.inboundRevision
            assertEquals("BT-RECOVERY trigger=AUTO acl=REBUILT", retry.takeAclReport())
            assertNull(retry.takeAclReport())
            assertEquals(5_000L, retry.remainingMs())
            assertFalse(retry.available())
        }
    }

    @Test
    fun incomingBeforeAclRebuildRetiresTheOldObservation() {
        beginRecovery()
        retry.disconnectAccepted(now)
        retry.complete()
        BtAclTracker.record(car, false, ++now)
        val server = BtSessionGate.Inbounds()
        requireNotNull(server.accept(server.generation, car) {}).close()
        incoming = BtSessionGate.inboundRevision
        BtAclTracker.record(car, true, ++now)
        assertNull(retry.takeAclReport())
        now += 8_000
        assertNull(retry.takeAclReport())
    }

    @Test
    fun newerCycleAfterDeadlineCanObscureAnInWindowRebuild() {
        beginRecovery()
        retry.disconnectAccepted(now)
        retry.complete()
        now += 7_500
        BtAclTracker.record(car, false, now)
        BtAclTracker.record(car, true, ++now)
        now += 1_000
        BtAclTracker.record(car, false, now)
        BtAclTracker.record(car, true, ++now)
        assertEquals("BT-RECOVERY trigger=AUTO acl=UNKNOWN", retry.takeAclReport())
        assertNull(retry.takeAclReport())
        assertEquals(0L, retry.remainingMs())
    }

    @Test
    fun olderLossAndReconnectionAtTheDeadlineDoNotCountButTheNextManualAttemptCanReport() {
        beginRecovery()
        BtAclTracker.record(car, false, now)
        retry.disconnectAccepted(++now)
        retry.complete()
        BtAclTracker.record(car, true, ++now)
        assertNull(retry.takeAclReport())
        BtAclTracker.record(car, false, ++now)
        now += retry.remainingMs()
        BtAclTracker.record(car, true, now)
        assertEquals("BT-RECOVERY trigger=AUTO acl=UNKNOWN", retry.takeAclReport())
        assertTrue(retry.request())
        assertEquals(Trigger.MANUAL, retry.begin())
        retry.disconnectAccepted(now)
        retry.complete()
        assertNull(retry.takeAclReport())
        BtAclTracker.record(car, false, ++now)
        BtAclTracker.record(car, true, ++now)
        assertEquals("BT-RECOVERY trigger=MANUAL acl=REBUILT", retry.takeAclReport())
    }

    @Test
    fun rejectedAndRetiredOperationsPublishNoAclReport() {
        beginRecovery()
        retry.complete()
        BtAclTracker.record(car, false, now)
        BtAclTracker.record(car, true, now)
        assertNull(retry.takeAclReport())
        assertTrue(retry.request())
        assertEquals(Trigger.MANUAL, retry.begin())
        retry.disconnectAccepted(now)
        retry.complete()
        assertNull(retry.takeAclReport())
        retry.clearStall()
        BtAclTracker.record(car, false, ++now)
        BtAclTracker.record(car, true, ++now)
        assertNull(retry.takeAclReport())
    }

    @Test
    fun twoEarlyClosesArmOneAutomaticCycleAndManualRetryDoesNotRearmIt() {
        val plan = CheryReconnect(car) { now }
        assertFalse(retry.request())
        plan.finished(car, 485)
        assertFalse(plan.confirmedStall)
        plan.finished(car, 492)
        assertTrue(plan.confirmedStall)
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertFalse(retry.request())
        assertEquals(Trigger.AUTO, retry.begin())
        assertFalse(retry.request())
        assertFalse(retry.stalled(incoming, allowAutomatic = true))
        retry.disconnectAccepted(now)
        retry.complete()
        assertEquals(8000L, retry.remainingMs())
        now += 7999
        assertFalse(retry.request())
        now++
        assertEquals(0L, retry.remainingMs())
        assertTrue(retry.request())
        assertFalse(retry.request())
        assertEquals(Trigger.MANUAL, retry.begin())
        retry.complete()
        now += 30_000
        repeat(24) { assertFalse(retry.stalled(incoming, allowAutomatic = true)) }
        assertNull(retry.begin())
    }

    @Test
    fun wakingTheWorkerDuringAcceptedRecoveryNeverShortensTheReturnWindow() {
        val plan = CheryReconnect(car) { now }
        val signals = CheryReconnect.Signals()
        plan.finished(car, 490)
        plan.finished(car, 500, signals.backoff(plan))
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        retry.disconnectAccepted(now)
        retry.complete()
        now += 6_000
        signals.wake(automatic = true)
        assertEquals(24_000L, plan.remainingMillis(car))
        assertEquals(2_000L, retry.remainingMs())
        assertFalse(retry.beginDial())
        now += 1_999
        signals.wake(automatic = false)
        assertFalse(plan.waiting(car))
        assertFalse(retry.request())
        assertFalse(retry.beginDial())
        now++
        assertTrue(retry.beginDial())
    }

    @Test
    fun observeOnlyAndSlowHandshakeMustNotTriggerRecovery() {
        val observer = CheryReconnect(car, CheryReconnect.Mode.OBSERVE_ONLY) { now }
        repeat(10) { observer.finished(car, 500) }
        assertFalse(observer.confirmedStall)
        val plan = CheryReconnect(car) { now }
        plan.finished(car, 500)
        plan.finished(car, 1000)
        plan.finished(car, 500)
        assertFalse(plan.confirmedStall)
    }

    @Test
    fun evenAShortLivedInboundInvalidatesTheQueuedOrRunningOperation() {
        assertTrue(retry.stalled(0, allowAutomatic = true))
        incoming++
        assertNull(retry.begin())
        assertFalse(retry.request())
        assertFalse(retry.stalled(0, allowAutomatic = true))
        assertTrue(retry.stalled(1, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        assertTrue(retry.isCurrent())
        incoming++
        assertFalse(retry.isCurrent())
        retry.complete()
        assertFalse(retry.request())
        assertFalse(retry.stalled(2, allowAutomatic = true))
    }

    @Test
    fun withoutFailedHandoffOnlyExplicitRetryIsAllowedAndCannotRaceDial() {
        assertFalse(retry.stalled(incoming, allowAutomatic = false))
        assertTrue(retry.available())
        assertTrue(retry.beginDial())
        assertFalse(retry.request())
        assertFalse(retry.stalled(incoming, allowAutomatic = false))
        assertTrue(retry.request())
        assertFalse(retry.beginDial())
        assertEquals(Trigger.MANUAL, retry.begin())
        assertFalse(retry.needsBinding(Trigger.MANUAL))
        assertFalse(retry.beginDial())
        retry.disconnectAccepted(now)
        retry.complete()
        assertFalse(retry.beginDial())
        now += 8_000
        assertTrue(retry.beginDial())
        assertFalse(retry.stalled(incoming, allowAutomatic = true))
    }

    @Test
    fun inboundBetweenTwoDialsBreaksTheFastCloseStreakEvenIfItAlreadyFinished() {
        val plan = CheryReconnect(car) { now }
        val server = BtSessionGate.Inbounds()
        plan.observeInbound(BtSessionGate.inboundRevision)
        plan.finished(car, 490)
        requireNotNull(server.accept(server.generation, car) {}).close()
        plan.observeInbound(BtSessionGate.inboundRevision)
        plan.finished(car, 495)
        assertFalse(plan.confirmedStall)
        plan.finished(car, 480)
        assertTrue(plan.confirmedStall)
    }

    @Test
    fun oldLossOtherDeviceAndRealParkingAreNotHeldOpen() {
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        val beforeCommand = now
        now += 500
        val commandAt = now
        val lost = now + 500
        now += 1_500
        retry.disconnectAccepted(commandAt)
        retry.complete()
        now = lost + 4_000
        assertEquals(0L, retry.graceMs(car, beforeCommand))
        assertEquals(0L, retry.graceMs("other", lost))
        assertEquals(5_000L, retry.graceMs(car.uppercase(), lost))
        assertEquals(retry.remainingMs(), retry.graceMs(car, lost))
        now += 5_000
        assertEquals(0L, retry.graceMs(car, lost))
        assertEquals(0L, retry.graceMs(car, now))
    }

    @Test
    fun hotspotLossAfterAcceptedDisconnectCannotBlockRestoringMediaButInboundStillWins() {
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        val trigger = requireNotNull(retry.begin())
        assertTrue(retry.needsBinding(trigger))
        retry.disconnectAccepted(now)
        assertFalse(retry.needsBinding(trigger))
        assertTrue(retry.isCurrent())
        incoming++
        assertFalse(retry.isCurrent())
    }

    @Test
    fun skippedOrRejectedDisconnectNeverExtendsTheParkingGuard() {
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        val lost = now
        retry.complete()
        assertEquals(0L, retry.remainingMs())
        assertTrue(retry.available())
        now += 4_000
        assertEquals(0L, retry.graceMs(car, lost))
    }

    @Test
    fun queuedStateRejectsSecondStallAndQueueExpiresAtFiveSeconds() {
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertFalse(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        retry.complete()
        now += 8_000
        assertTrue(retry.request())
        now += 4_999
        assertEquals(Trigger.MANUAL, retry.begin())
        retry.complete()
        now += 8_000
        assertTrue(retry.request())
        now += 5_000
        assertNull(retry.begin())
        assertTrue(retry.available())
    }

    @Test
    fun runningRecoveryGraceIsCappedAndStrayDisconnectCallbacksAreIgnored() {
        retry.disconnectAccepted(now)
        assertEquals(0L, retry.graceMs(car, now))
        assertTrue(retry.stalled(incoming, allowAutomatic = true))
        assertEquals(Trigger.AUTO, retry.begin())
        now += 2_000
        retry.disconnectAccepted(now)
        val lost = now + 200
        now = lost + 1_000
        assertEquals(6_800L, retry.graceMs(car, lost))
        assertEquals(0L, retry.graceMs(car, lost - 1_500))
        retry.complete()
        assertEquals(8_000L, retry.graceMs(car, lost))
        now += 5_000
        assertEquals(3_000L, retry.graceMs(car, lost))
    }

    @Test
    fun cancellingOrDelayingManualRequestCannotStartLate() {
        retry.stalled(incoming, allowAutomatic = true)
        retry.begin()
        retry.complete()
        now += 30_000
        assertTrue(retry.request())
        now += 10_000
        assertNull(retry.begin())
        assertTrue(retry.request())
        retry.clearStall()
        assertNull(retry.begin())
        assertFalse(retry.request())
        assertFalse(retry.stalled(incoming, allowAutomatic = true))
    }
}
