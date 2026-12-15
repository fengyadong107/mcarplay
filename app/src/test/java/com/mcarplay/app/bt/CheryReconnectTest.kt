package com.mcarplay.app.bt

import com.mcarplay.app.bt.BtProfiles.ConnectResult
import com.mcarplay.app.compat.BluetoothBringup
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.service.AclLossGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheryReconnectTest {
    private val car = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"
    private var now = 100L
    private val plan = CheryReconnect(car) { now }
    private val logs = mutableListOf<String>()

    @After
    fun clearAcl() = BtAclTracker.clear()

    @Test
    fun onlyConfirmedCarOrExplicitCheryWithCarServicesCanStart() {
        fun eligible(
            preset: VehiclePreset,
            learned: Boolean?,
            services: Boolean = true,
        ) = CheryReconnect.eligible(preset, learned, services, false, BluetoothBringup.KEEP_PROFILES)

        assertTrue(eligible(VehiclePreset.AUTO, true, services = false))
        assertFalse(eligible(VehiclePreset.AUTO, null))
        assertTrue(eligible(VehiclePreset.CHERY, null))
        assertFalse(eligible(VehiclePreset.CHERY, null, services = false))
        assertTrue(eligible(VehiclePreset.CHERY, true, services = false))
        for (preset in VehiclePreset.entries) {
            assertFalse(eligible(preset, false))
            if (preset != VehiclePreset.AUTO && preset != VehiclePreset.CHERY) assertFalse(eligible(preset, true))
            assertFalse(CheryReconnect.eligible(preset, true, true, true, BluetoothBringup.KEEP_PROFILES))
            assertFalse(CheryReconnect.eligible(preset, true, true, false, BluetoothBringup.DISCONNECT_PROFILES))
        }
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
    fun twoRapidClosuresFromTheReportGiveTwelveSecondsAndOnlyOnePrompt() {
        assertFalse(plan.finished(other, 510))
        assertFalse(plan.finished(car, 508))
        assertFalse(plan.waiting(car))
        now += 3_496
        assertTrue(plan.finished(car, 496))
        assertFalse(plan.waiting(other))
        now += 11_999
        assertTrue(plan.waiting(car))
        now++
        assertFalse(plan.waiting(car))
        assertFalse(plan.finished(car, 506))
        assertTrue(plan.waiting(car))
        plan.reset()
        assertFalse(plan.waiting(car))
        assertFalse(plan.finished(car, 510))
        assertFalse(plan.finished(car, 496))
        assertTrue(plan.waiting(car))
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
    fun aclLossDuringBackoffAllowsOriginalProbeBeforeParkingGuardAndDoesNotKeepServiceAlive() {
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
        assertFalse(plan.waiting(car))
        // 4 秒时若仍未恢复，原有守卫必须能结束会话。若已重连，旧守卫应失效。
        now += 1_000
        assertTrue(guard.shouldEndSession())
        BtAclTracker.record(car, true, now)
        assertFalse(guard.shouldEndSession())
    }
}
