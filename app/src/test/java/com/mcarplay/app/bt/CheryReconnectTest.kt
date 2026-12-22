package com.mcarplay.app.bt

import com.mcarplay.app.bt.BtProfiles.ConnectResult
import com.mcarplay.app.bt.CheryReconnect.Mode
import com.mcarplay.app.compat.BluetoothBringup
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.service.AclLossGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch

class CheryReconnectTest {
    private val car = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"
    private var now = 100L
    private val plan = CheryReconnect(car) { now }
    private val logs = mutableListOf<String>()
    private val iap2 = Iap2BluetoothClient.ACCESSORY_IAP2_UUID
    private val hfp = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")
    private val a2dp = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb")

    @After
    fun clearAcl() = BtAclTracker.clear()

    @Test
    fun learned450AcceptsMixedFastClosesForPauseOnly() {
        for (firstPipe in listOf(false, true)) {
            for (secondPipe in listOf(false, true)) {
                val attempt = CheryReconnect(car) { now }

                fun closed(pipe: Boolean) =
                    attempt.finished(
                        car,
                        if (pipe) null else 999L,
                        learned450 = true,
                        brokenPipeBeforeReadyMs = if (pipe) 0L else null,
                    )

                assertFalse(closed(firstPipe))
                assertFalse(attempt.activationRequired)
                if (firstPipe) assertFalse(attempt.claimResponder(car) { true })
                assertTrue(closed(secondPipe))
                assertTrue(attempt.activationRequired)
                if (firstPipe || secondPipe) assertFalse(attempt.confirmedStall)
                attempt.reset()
                assertFalse(attempt.activationRequired)
            }
        }
    }

    @Test
    fun unlearnedTrialObserverSlowClosesAndOrdinaryFailuresDoNotAuthorizeActivationPause() {
        for (mode in Mode.entries) {
            val attempt = CheryReconnect(car, mode) { now }
            repeat(3) { assertFalse(attempt.finished(car, null, brokenPipeBeforeReadyMs = 490)) }
            repeat(3) { attempt.finished(car, 490) }
            assertFalse(attempt.activationRequired)
            assertTrue(attempt.waiting(car))
        }
        assertFalse(plan.finished(car, 490))
        assertFalse(plan.finished(car, 490, learned450 = true))
        for (duration in listOf(-1L, 1_000L, null)) {
            assertFalse(plan.finished(car, duration, learned450 = true))
            assertFalse(plan.finished(car, 499, learned450 = true))
            assertFalse(plan.finished(car, null, learned450 = true, brokenPipeBeforeReadyMs = duration))
            assertFalse(plan.finished(car, 499, learned450 = true))
        }
        assertFalse(plan.activationRequired)
        val server = BtSessionGate.Inbounds()
        checkNotNull(server.accept(server.generation, car) {}).close()
        assertFalse(plan.finished(car, 499, learned450 = true))
        plan.observeInbound(BtSessionGate.inboundRevision)
        assertFalse(plan.finished(car, 499, learned450 = true))
        assertTrue(plan.finished(car, 499, learned450 = true))
    }

    @Test
    fun onlyConfirmedOrExplicitlyApprovedCarsGetProfileRequestsAndAnInitialWait() {
        fun mode(
            preset: VehiclePreset,
            learned: Boolean?,
            services: List<UUID> = listOf(iap2, hfp, a2dp),
            trial: Boolean = true,
            detecting: Boolean = false,
            bluetooth: BluetoothBringup = BluetoothBringup.KEEP_PROFILES,
        ) = Iap2BluetoothClient.reconnectMode(preset, learned, services, trial, detecting, bluetooth)

        assertEquals(Mode.CONFIRMED, mode(VehiclePreset.AUTO, true, emptyList()))
        assertEquals(Mode.CONFIRMED, mode(VehiclePreset.CHERY, true, emptyList()))
        assertEquals(Mode.CONFIRMED, mode(VehiclePreset.CHERY, null))
        assertNull(mode(VehiclePreset.CHERY, null, trial = false))
        assertEquals(Mode.OBSERVE_ONLY, mode(VehiclePreset.AUTO, null, listOf(iap2, hfp), trial = false))
        assertEquals(Mode.OBSERVE_ONLY, mode(VehiclePreset.AUTO, null, listOf(iap2, a2dp)))
        for (services in listOf(emptyList(), listOf(hfp, a2dp), listOf(iap2))) {
            assertNull(mode(VehiclePreset.AUTO, null, services))
            assertNull(mode(VehiclePreset.CHERY, null, services))
        }
        for (preset in VehiclePreset.entries) {
            assertNull(mode(preset, false))
            for (learned in listOf(true, null)) {
                if (preset != VehiclePreset.AUTO && preset != VehiclePreset.CHERY) assertNull(mode(preset, learned))
                assertNull(mode(preset, learned, detecting = true))
                assertNull(mode(preset, learned, bluetooth = BluetoothBringup.DISCONNECT_PROFILES))
            }
        }
    }

    @Test
    fun onlyTheStillConfirmedTargetGetsAConnectDeadline() {
        val observer = CheryReconnect(car, Mode.OBSERVE_ONLY) { now }
        assertNull(observer.connectTimeoutMs(car) { true })
        assertNull(plan.connectTimeoutMs(other) { true })
        assertNull(plan.connectTimeoutMs(car) { false })
        assertEquals(8_000L, plan.connectTimeoutMs(car.lowercase()) { true })
        observer.confirmIfLearned(true)
        assertEquals(8_000L, observer.connectTimeoutMs(car) { true })
        assertFalse(observer.confirmedStall)
        assertFalse(observer.waiting(car))
    }

    @Test
    fun unknownAutoOnlyObservesThreeConsecutiveFastHandshakeClosures() {
        for (automatic in listOf(true, false)) {
            val observer = CheryReconnect(car, Mode.OBSERVE_ONLY) { now }
            observer.prepare(automatic, { true }, { error("no profile operation") }, logs::add)
            assertFalse(observer.waiting(car))
            assertFalse(observer.finished(car, 447))
            assertFalse(observer.finished(car, 543))
            assertFalse(observer.waiting(car))
            assertFalse(observer.finished(car, null))
            assertFalse(observer.finished(car, 447))
            assertFalse(observer.finished(other, 447))
            assertFalse(observer.finished(car, 543))
            assertTrue(observer.finished(car.lowercase(), 502))
            assertTrue(observer.waiting(car))
            now += 6_000
            assertFalse(observer.waiting(car))
            assertFalse(observer.finished(car, 510))
            assertTrue(observer.waiting(car))
        }
        assertTrue(logs.isEmpty())
    }

    @Test
    fun observerStillReactsToAclChangesButKeepsTheWaitAfterInboundTakeover() {
        val signals = CheryReconnect.Signals()
        val observer = CheryReconnect(car, Mode.OBSERVE_ONLY) { now }
        repeat(3) { observer.finished(car, 500, signals.backoff(observer)) }
        assertTrue(observer.waiting(car))
        BtAclTracker.record(car, true, now)
        assertFalse(observer.waiting(car))
        observer.finished(car, 500, signals.backoff(observer))
        observer.observeInbound(BtSessionGate.inboundRevision + 1)
        signals.wake(automatic = true)
        assertEquals(6_000L, observer.remainingMillis(car))
        assertNull(observer.retrySignal)
    }

    @Test
    fun missedStartupCanRecoverBackoffButNeverInitialProfileSetup() {
        for (peer in listOf(null, other, car)) {
            val session = CheryReconnect(car) { now }
            // 已有回连或配对列表暂缺、候选不符、策略或 SDP 尚未就绪。
            assertNull(session.probe(peer, if (peer == car) null else Mode.CONFIRMED) { error("not eligible") })
            assertFalse(session.firstProbe)
            assertNull(session.probe(car, null) { error("policy still loading") })
            val recovered = checkNotNull(session.probe(car.lowercase(), Mode.CONFIRMED) { error("late profile setup") })
            assertFalse(recovered.waiting(car))
            assertFalse(recovered.finished(car, 470))
            assertTrue(recovered.finished(car, 510))
            assertEquals(30_000L, recovered.remainingMillis(car))
            assertNull(session.probe(null, null))
            val restored = checkNotNull(session.probe(car, Mode.CONFIRMED) { error("duplicate profile setup") })
            assertFalse(restored.waiting(car))
            assertFalse(restored.finished(car, 470))
            assertFalse(restored.finished(car, 510)) // 本轮已经提示
            assertTrue(restored.waiting(car))
        }
    }

    @Test
    fun laterSdpEvidenceCanEnableObservationWithoutCountingEarlierFailures() {
        fun mode(services: List<UUID>) =
            Iap2BluetoothClient.reconnectMode(VehiclePreset.AUTO, null, services, false, false, BluetoothBringup.KEEP_PROFILES)

        assertNull(plan.probe(car, mode(emptyList())))
        for (index in 1..3) {
            val observer = checkNotNull(plan.probe(car, mode(listOf(iap2, hfp))) { error("no profile operation") })
            assertEquals(index == 3, observer.finished(car, 490))
        }
        assertEquals(6_000L, plan.remainingMillis(car))
    }

    @Test
    fun learning450DuringOutboundSessionPromotesTheSameObserverWithoutReusingFailuresOrPreparingAgain() {
        val signals = CheryReconnect.Signals()
        val initial =
            Iap2BluetoothClient.reconnectMode(VehiclePreset.AUTO, null, listOf(iap2, hfp), false, false, BluetoothBringup.KEEP_PROFILES)
        val active = checkNotNull(plan.probe(car, initial) { error("unconfirmed profile setup") })
        repeat(3) {
            active.confirmIfLearned(null)
            active.finished(car, 495, signals.backoff(active))
        }
        assertFalse(active.confirmedStall)
        assertEquals(6_000L, active.remainingMillis(car))
        active.confirmIfLearned(true)
        assertFalse(active.firstProbe)
        assertNull(active.retrySignal)
        assertFalse(active.waiting(car))
        active.finished(car, 495, signals.backoff(active))
        assertFalse(active.confirmedStall)
        active.confirmIfLearned(true)
        active.finished(car, 495, signals.backoff(active))
        assertTrue(active.confirmedStall)
        signals.wake(automatic = true)
        assertEquals(30_000L, active.remainingMillis(car))
    }

    @Test
    fun onlyFirstConfirmedProbePreparesProfilesEvenAfterListenerRecovery() {
        var requests = 0
        val initial =
            plan.probe(car, Mode.CONFIRMED) {
                plan.prepare(false, { true }, {
                    requests++
                    ConnectResult.REQUESTED
                }, logs::add)
            }
        assertEquals(3_000L, checkNotNull(initial).remainingMillis(car))
        assertNull(plan.probe(null, null))
        val resumed = plan.probe(car, Mode.CONFIRMED) { error("already prepared") }
        assertFalse(checkNotNull(resumed).waiting(car))
        assertEquals(1, requests)
    }

    @Test
    fun wokenLongBackoffDoesNotReuseAReleasedSignalWhenDialFails() {
        val signal = CountDownLatch(1)
        repeat(4) {
            now += plan.remainingMillis(car)
            plan.finished(car, 490, signal)
        }
        assertEquals(30_000L, plan.remainingMillis(car))
        signal.countDown()
        assertFalse(plan.waiting(car))
        assertNull(plan.retrySignal)
        plan.reset()
        assertNull(plan.retrySignal)
        assertFalse(plan.finished(car, 500))
        assertFalse(plan.waiting(car))
    }

    @Test
    fun acceptedOrExistingProfileGivesOnlyTheSelectedCarThreeSeconds() {
        for (result in listOf(ConnectResult.REQUESTED, ConnectResult.ALREADY_ACTIVE)) {
            val attempt = CheryReconnect(car) { now }
            attempt.prepare(false, { true }, { result }, logs::add)
            assertTrue(attempt.waiting(car.lowercase()))
            assertFalse(attempt.waiting(other))
            now += 2_999
            assertTrue(attempt.waiting(car))
            now++
            assertFalse(attempt.waiting(car))
            attempt.prepare(false, { true }, { error("duplicate request") }, logs::add)
            assertFalse(attempt.waiting(car))
        }
        assertEquals(2, logs.size)
    }

    @Test
    fun aclStartupSkipsProfileEvenAfterAReset() {
        plan.prepare(true, { true }, { error("already online") }, logs::add)
        assertTrue(plan.waiting(car))
        plan.reset()
        plan.prepare(false, { true }, { error("do not reconnect during a retry") }, logs::add)
        assertFalse(plan.waiting(car))
        assertEquals(1, logs.size)
    }

    @Test
    fun unavailableOrDeniedDoesNotHoldUpOutbound() {
        for (result in listOf(ConnectResult.REJECTED, ConnectResult.RESTRICTED, ConnectResult.UNAVAILABLE, ConnectResult.NOT_BONDED)) {
            val attempt = CheryReconnect(car) { now }
            attempt.prepare(false, { true }, { result }, logs::add)
            assertFalse(attempt.waiting(car))
            assertTrue(logs.last().contains(result.name))
        }
    }

    @Test
    fun cancelledOrSupersededWorkCannotPublishAWait() {
        plan.prepare(false, { false }, { error("cancelled") }, logs::add)
        var current = true
        plan.prepare(false, { current }, {
            current = false
            ConnectResult.REQUESTED
        }, logs::add)
        assertTrue(logs.isEmpty())
        assertFalse(plan.waiting(car))
        CheryReconnect(car) { now }.prepare(false, { true }, { ConnectResult.CANCELLED }, logs::add)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun inboundBreaksFastCloseStreakButKeepsStartedBackoff() {
        val server = BtSessionGate.Inbounds()
        plan.observeInbound(BtSessionGate.inboundRevision)
        assertFalse(plan.finished(car, 490))
        assertTrue(plan.finished(car, 492, CountDownLatch(1)))
        assertEquals(30_000L, plan.remainingMillis(car))
        requireNotNull(server.accept(server.generation, car) {}).use {
            assertTrue(it.isCurrent)
            assertTrue(BtSessionGate.dialBlocked(car))
        }
        plan.observeInbound(BtSessionGate.inboundRevision)
        assertFalse(plan.confirmedStall)
        assertEquals(30_000L, plan.remainingMillis(car))
        now += 30_000
        assertFalse(plan.finished(car, 490))
        assertFalse(plan.confirmedStall)
        assertFalse(plan.finished(car, 492))
        assertTrue(plan.confirmedStall)
    }

    @Test
    fun recoveryRequiresLearned450OrExplicitCheryTrial() {
        assertTrue(Iap2BluetoothClient.recoveryAllowed(VehiclePreset.AUTO, true, false))
        assertTrue(Iap2BluetoothClient.recoveryAllowed(VehiclePreset.CHERY, true, false))
        assertTrue(Iap2BluetoothClient.recoveryAllowed(VehiclePreset.CHERY, null, true))
        assertFalse(Iap2BluetoothClient.recoveryAllowed(VehiclePreset.AUTO, null, true))
        assertFalse(Iap2BluetoothClient.recoveryAllowed(VehiclePreset.CHERY, null, false))
        for (preset in listOf(VehiclePreset.AUTO, VehiclePreset.CHERY)) {
            for (trial in listOf(true, false)) {
                assertFalse(Iap2BluetoothClient.recoveryAllowed(preset, false, trial))
            }
        }
    }

    @Test
    fun confirmedCarYieldsThirtySecondsAfterSecondFastCloseAndPromptsOnlyOnce() {
        assertFalse(plan.finished(other, 510))
        assertFalse(plan.finished(car, 508))
        assertFalse(plan.waiting(car))
        now += 3_496
        assertTrue(plan.finished(car, 496))
        assertFalse(plan.waiting(other))
        repeat(4) {
            now += 29_999
            assertTrue(plan.waiting(car))
            now++
            assertFalse(plan.waiting(car))
            now += 506
            assertFalse(plan.finished(car, 506))
        }
        plan.reset()
        assertFalse(plan.waiting(car))
        assertFalse(plan.finished(car, 510))
        assertFalse(plan.finished(car, 496))
        assertTrue(plan.waiting(car))
    }

    @Test
    fun observerStillGetsTwoShortRetryIntervalsBeforeSlowProbes() {
        val observer = CheryReconnect(car, Mode.OBSERVE_ONLY) { now }
        repeat(2) { assertFalse(observer.finished(car, 500)) }
        for (delay in listOf(6_000L, 6_000L, 30_000L, 30_000L)) {
            observer.finished(car, 500, log = logs::add)
            assertEquals(delay, observer.remainingMillis(car))
            now += delay
            assertFalse(observer.waiting(car))
        }
        assertEquals(2, logs.size)
    }

    @Test
    fun rearmingWakesOnlyThePendingBackoffAndNeverRestartsProfileSetup() {
        val signal = CountDownLatch(1)
        plan.prepare(false, { true }, { ConnectResult.ALREADY_ACTIVE }, logs::add)
        assertNull(plan.retrySignal)
        now += 3_000
        assertFalse(plan.finished(car, 500))
        assertTrue(plan.finished(car, 500, signal))
        assertTrue(plan.waiting(car))
        signal.countDown()
        assertFalse(plan.waiting(car))
        assertFalse(plan.finished(car, 500, CountDownLatch(1)))
        assertTrue(plan.waiting(car))
        plan.reset()
        assertNull(plan.retrySignal)
        plan.prepare(false, { true }, { error("already requested") }, logs::add)
    }

    @Test
    fun laterFailuresSlowClosuresAndInboundTakeoverBreakTheStreak() {
        assertFalse(plan.finished(car, 500))
        assertFalse(plan.finished(car, null))
        assertFalse(plan.finished(car, 500))
        assertFalse(plan.finished(car, 1_000))
        assertFalse(plan.finished(car, 500))
        plan.reset()
        assertFalse(plan.finished(car, 500))
        assertFalse(plan.waiting(car))
    }

    @Test
    fun december17RepeatedAclFlapsCannotAdvanceTheNextDialEvenWhenProbesPause() {
        val probes = OutboundProbePolicy()
        probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
        val signals = CheryReconnect.Signals()

        // 07:45:15 起每次 RFCOMM 连上后约 495ms 快断，ACL 每隔约 8 秒恢复并自动拉起。
        fun closed(connectedAt: Long) {
            now = connectedAt
            assertFalse(plan.waiting(car))
            probes.beginSelfLinkChange(now)
            probes.endSelfLinkChange(now)
            now += 495
            plan.finished(car, 495, signals.backoff(plan))
        }

        fun flap(
            down: Long,
            up: Long,
            insideTail: Boolean,
        ) {
            now = down
            BtAclTracker.record(car, false, now)
            assertEquals(insideTail, probes.shouldProbe(BtAclTracker.observe(car), now))
            assertEquals(49_142 - now, plan.remainingMillis(car))
            val wake = signals.paused()
            now = up
            BtAclTracker.record(car, true, now)
            probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
            signals.wake(automatic = true)
            assertEquals(0L, wake.count)
            assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
            assertEquals((49_142 - now).coerceAtLeast(0), plan.remainingMillis(car))
        }

        BtAclTracker.record(car, true, now)
        closed(15_009)
        closed(18_647)
        flap(23_360, 26_790, insideTail = true)
        flap(31_650, 34_810, insideTail = false)
        flap(39_750, 42_890, insideTail = false)
        flap(47_750, 50_930, insideTail = false)
        closed(51_067)
        assertEquals(30_000L, plan.remainingMillis(car))
    }

    @Test
    fun aclLossDoesNotForceADialBeforeParkingOrKeepTheServiceAlive() {
        val probes = OutboundProbePolicy()
        probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
        BtAclTracker.record(car, true, now)
        assertFalse(plan.finished(car, 508))
        probes.beginSelfLinkChange(now)
        probes.endSelfLinkChange(now)
        now += 496
        assertTrue(plan.finished(car, 496))
        assertTrue(plan.waiting(car))
        BtAclTracker.record(car, false, now)
        val guard = AclLossGuard(car)
        now += 3_000
        assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
        assertEquals(27_000L, plan.remainingMillis(car))
        // 4 秒时若仍未恢复，原有守卫必须能结束会话。若已重连，旧守卫应失效。
        now += 1_000
        assertTrue(guard.shouldEndSession())
        BtAclTracker.record(car, true, now)
        assertFalse(guard.shouldEndSession())
        assertEquals(26_000L, plan.remainingMillis(car))
    }

    @Test
    fun handoffCoversAnImmediateRedialButNeverRearmsTheProbeOrDefersParking() {
        val probes = OutboundProbePolicy()
        probes.arm(now, 1_000)
        val link = checkNotNull(BtSessionGate.beginOutboundHandshake(car))
        link.offer(1, now = { now }) {
            checkNotNull(BtSessionGate.takeHandoff(1, car)).use { held ->
                now += 398
                assertTrue(probes.shouldProbe(null, now))
                assertTrue(BtSessionGate.handoffPending(car.lowercase()))
                assertFalse(BtSessionGate.handoffPending(other))
                BtAclTracker.record(car, false, now)
                val guard = AclLossGuard(car)
                now += 4_000
                assertTrue(guard.shouldEndSession())
                assertFalse(probes.shouldProbe(null, now))
                now += 12_000 - 4_398 - 1
                assertTrue(held.isCurrent)
                now++
                assertFalse(held.isCurrent)
                assertFalse(BtSessionGate.handoffPending(car))
                assertFalse(BtSessionGate.shouldYieldBeforeHandshake(car))
                assertFalse(probes.shouldProbe(null, now))
            }
        }
    }

    @Test
    fun reportedLossAt10884msStopsProbingOutsideTheUnextendedSelfLinkTail() {
        val probes = OutboundProbePolicy()
        val start = now
        probes.arm(start, OutboundProbePolicy.USER_WINDOW_MILLIS)
        BtAclTracker.record(car, true, start)
        assertFalse(plan.finished(car, 508))
        probes.beginSelfLinkChange(start)
        probes.endSelfLinkChange(start)
        now += 496
        assertTrue(plan.finished(car, 496))
        now += 3_000
        assertTrue(plan.waiting(car))
        now += 3_000
        assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
        assertEquals(24_000L, plan.remainingMillis(car))
        now = start + 10_884
        BtAclTracker.record(car, false, now)
        assertFalse(probes.shouldProbe(BtAclTracker.observe(car), now))
        assertEquals(19_612L, plan.remainingMillis(car))
        assertFalse(probes.shouldProbe(BtAclTracker.observe(car), start + OutboundProbePolicy.USER_WINDOW_MILLIS))
    }

    @Test
    fun december18OnlyManualWakeCanShortenTheBackoffAndOnlyOncePerTap() {
        val probes = OutboundProbePolicy()
        probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
        BtAclTracker.record(car, true, now)
        val signals = CheryReconnect.Signals()
        assertFalse(plan.finished(car, 465))
        probes.beginSelfLinkChange(now)
        probes.endSelfLinkChange(now)
        now += 537
        assertTrue(plan.finished(car, 537, signals.backoff(plan), logs::add))
        assertEquals(30_000L, plan.remainingMillis(car))
        now += 11_000
        BtAclTracker.record(car, false, now)
        assertFalse(probes.shouldProbe(BtAclTracker.observe(car), now))
        val guard = AclLossGuard(car)
        now += 2_000
        BtAclTracker.record(car, true, now)
        assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
        assertFalse(guard.shouldEndSession())
        signals.wake(automatic = true)
        assertEquals(17_000L, plan.remainingMillis(car))
        signals.wake(automatic = false)
        assertFalse(plan.waiting(car))
        now += 496
        assertFalse(plan.finished(car, 496, signals.backoff(plan), logs::add))
        assertEquals(1, logs.size)
        signals.wake(automatic = true)
        assertEquals(30_000L, plan.remainingMillis(car))
    }
}
