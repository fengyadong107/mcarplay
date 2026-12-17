package com.mcarplay.app.bt

import com.mcarplay.app.bt.CheryProfileRetry.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheryProfileRetryTest {
    private val car = "ab:cd:ef"
    private var now = 100L
    private var incoming = 0L
    private val retry = CheryProfileRetry(car, { now }, { incoming })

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
        assertFalse(plan.waiting(car))
        assertEquals(2_000L, retry.remainingMs())
        assertFalse(retry.beginDial())
        now += 1_999
        signals.wake(automatic = false)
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
