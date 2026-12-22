package com.mcarplay.app.bt

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.SessionController
import com.mcarplay.app.compat.ReceiverConfigurationStore
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.LinkClosedBeforeReady
import com.mcarplay.app.service.AclLossGuard
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.transport.InMemoryStreamPair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class CheryReconnectPolicyTest {
    private val car = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"
    private var now = 10_000L
    private val plan = CheryReconnect(car, manualStart = true) { now }
    private val signals = CheryReconnect.Signals()

    @After
    fun clearAcl() = BtAclTracker.clear()

    @Test
    fun onlyOneResponderAttemptAfterFastCloseForStillLearnedBondedTarget() {
        assertFalse(plan.claimResponder(car) { true })
        plan.finished(car, 1_000)
        assertFalse(plan.claimResponder(car) { true })
        plan.finished(car, 506)
        assertFalse(plan.claimResponder(other) { true })
        assertFalse(plan.claimResponder(car) { false })
        assertTrue(plan.claimResponder(car.lowercase()) { true })
        assertFalse(plan.claimResponder(car) { true })
        assertTrue(plan.finished(car, 490, signals.backoff(plan)))
        assertEquals(30_000L, plan.remainingMillis(car))
        plan.reset()
        plan.finished(car, 480)
        assertFalse(plan.claimResponder(car) { true })
    }

    @Test
    fun observerAndInboundTakeoverNeverReuseThePreviousClose() {
        val observer = CheryReconnect(car, CheryReconnect.Mode.OBSERVE_ONLY, manualStart = true) { now }
        observer.finished(car, 490)
        assertFalse(observer.claimResponder(car) { true })
        repeat(2) { observer.finished(car, 490) }
        assertEquals(0L, observer.listenerGraceMs(car, now))
        observer.confirmIfLearned(true)
        assertFalse(observer.claimResponder(car) { true })

        plan.finished(car, 490)
        val server = BtSessionGate.Inbounds()
        checkNotNull(server.accept(server.generation, car) {}).use {
            assertFalse(plan.claimResponder(car) { true })
        }
        plan.observeInbound(BtSessionGate.inboundRevision)
        assertFalse(plan.claimResponder(car) { true })
    }

    @Test(timeout = 5_000)
    fun silentResponderWaitEndsWithoutCountingAnotherCloseOrImmediatelyRedialing() {
        plan.finished(car, 500)
        assertTrue(plan.claimResponder(car) { true })
        val pair = InMemoryStreamPair()
        Iap2LinkChannel(pair.sideA, bluetoothResponder = true).use { phone ->
            val started = System.nanoTime()
            assertFalse(Iap2BluetoothClient.awaitResponderReady(phone))
            assertTrue(System.nanoTime() - started >= 1_400_000_000L)
            assertTrue(phone.isAlive)
            assertNull(phone.readClosedBeforeReadyMs)
        }
        plan.responderTimedOut(signals.backoff(plan))
        assertFalse(plan.confirmedStall)
        signals.wake(automatic = true)
        assertEquals(30_000L, plan.remainingMillis(car))
        signals.wake(automatic = false)
        assertFalse(plan.waiting(car))
        assertFalse(plan.claimResponder(car) { true })
        assertFalse(plan.finished(car, 500))
        assertFalse(plan.claimResponder(car) { true })
    }

    @Test(timeout = 5_000)
    fun responderDistinguishesPeerCloseLocalCancellationAndReadyChannel() {
        val closed = InMemoryStreamPair()
        Iap2LinkChannel(closed.sideA, bluetoothResponder = true).use { phone ->
            closed.sideB.close()
            val failure = assertThrows(LinkClosedBeforeReady::class.java) { Iap2BluetoothClient.awaitResponderReady(phone) }
            assertEquals(phone.readClosedBeforeReadyMs, failure.elapsedMs)
            assertTrue(phone.closedByPeer)
        }
        val cancelled = Iap2LinkChannel(InMemoryStreamPair().sideA, bluetoothResponder = true)
        cancelled.close()
        val failure = assertThrows(IOException::class.java) { Iap2BluetoothClient.awaitResponderReady(cancelled) }
        assertFalse(failure is LinkClosedBeforeReady)
        assertNull(cancelled.readClosedBeforeReadyMs)

        val ready = InMemoryStreamPair()
        Iap2LinkChannel(ready.sideA, bluetoothResponder = true).use { phone ->
            val initial = Iap2LinkEngine().apply { start(0L) }.takeOutput()
            ready.sideB.write(initial.copyOfRange(Iap2LinkEngine.MARKER.size, initial.size))
            val buffer = ByteArray(512)
            val echo = checkNotNull(Iap2LinkPacket.decode(buffer.copyOf(ready.sideB.read(buffer))))
            val ack = byteArrayOf(0xFF.toByte(), 0x5A, 0, 9, 0x40, echo.ack.toByte(), echo.seq.toByte(), 0, 0)
            ack[8] = Iap2LinkPacket.checksum(ack, 0, 8).toByte()
            ready.sideB.write(ack)
            assertTrue(Iap2BluetoothClient.awaitResponderReady(phone))
            assertTrue(phone.awaitReady(0))
        }
    }

    @Test
    fun onlyFirstManualBackoffIsProtectedAndNeverPastTheInitialProbeBudget() {
        val automatic = CheryReconnect(car, manualStart = false) { now }
        repeat(2) { automatic.finished(car, 500) }
        assertEquals(0L, automatic.listenerGraceMs(car, now))
        assertEquals(0L, plan.listenerGraceMs(car, now))
        now += OutboundProbePolicy.USER_WINDOW_MILLIS - 8_000L
        repeat(2) { plan.finished(car, 500, signals.backoff(plan)) }
        assertEquals(0L, plan.listenerGraceMs(other, now))
        assertEquals(0L, plan.listenerGraceMs(car, now - 1))
        assertEquals(8_000L, plan.listenerGraceMs(car.lowercase(), now))
        signals.wake(automatic = true)
        now += 4_000L
        assertEquals(4_000L, plan.listenerGraceMs(car, now))
        now += 4_000L
        assertEquals(0L, plan.listenerGraceMs(car, now))
        assertEquals(22_000L, plan.remainingMillis(car))
    }

    @Test
    fun manualWakeOrInboundRevokesTheWindowAndItCannotBeReopened() {
        for (manual in listOf(true, false)) {
            val attempt = CheryReconnect(car, manualStart = true) { now }
            repeat(2) { attempt.finished(car, 500, signals.backoff(attempt)) }
            assertEquals(30_000L, attempt.listenerGraceMs(car, now))
            if (manual) {
                signals.wake(automatic = false)
            } else {
                val server = BtSessionGate.Inbounds()
                checkNotNull(server.accept(server.generation, car) {}).close()
            }
            assertEquals(0L, attempt.listenerGraceMs(car, now))
            attempt.reset()
            repeat(2) { attempt.finished(car, 500, signals.backoff(attempt)) }
            assertEquals(0L, attempt.listenerGraceMs(car, now))
        }
    }

    private fun Iap2BluetoothClient.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun withManualListener(block: (Iap2BluetoothClient, MutableMap<String, Any>) -> Unit) {
        val store = ReceiverConfigurationStore(secret = ByteArray(32) { it.toByte() })
        val values = mutableMapOf<String, Any>("address" to car, "chery_binding" to checkNotNull(store.binding(car)), "chery_450" to true)
        val context =
            object : ContextWrapper(null) {
                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences =
                    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
                        check(method.name == "getAll")
                        values
                    } as SharedPreferences
            }
        val client = Iap2BluetoothClient(context, log = {}, canAwaitReturn = { true }, profileRecoveryAllowed = { true })
        val retry = CheryProfileRetry(car, { now }) { BtSessionGate.inboundRevision }
        val runtime = ReceiverDetectionRuntime
        val storeField = runtime.javaClass.getDeclaredField("store").apply { isAccessible = true }
        val environment = runtime.javaClass.getDeclaredField("environment").apply { isAccessible = true }
        val clientField = SessionController.javaClass.getDeclaredField("bluetoothClient").apply { isAccessible = true }
        val oldStore = storeField.get(runtime)
        val oldEnvironment = environment.get(runtime)
        val oldClient = clientField.get(SessionController)
        val oldPreset = VehiclePresetRuntime.current
        try {
            storeField.set(runtime, store)
            environment.set(runtime, "test")
            VehiclePresetRuntime.current = VehiclePreset.AUTO
            client.field("running").setBoolean(client, true)
            client.field("startupPlan").set(client, plan)
            client.field("profileRetry").set(client, retry)
            clientField.set(SessionController, client)
            block(client, values)
        } finally {
            if (client.isRunning) client.stop()
            clientField.set(SessionController, oldClient)
            VehiclePresetRuntime.current = oldPreset
            environment.set(runtime, oldEnvironment)
            storeField.set(runtime, oldStore)
        }
    }

    private fun pause(client: Iap2BluetoothClient): CheryProfileRetry {
        val wake = client.field("retrySignals").get(client) as CheryReconnect.Signals
        val retry = client.field("profileRetry").get(client) as CheryProfileRetry
        assertFalse(plan.finished(car, 509, learned450 = true))
        assertTrue(plan.finished(car, null, wake.backoff(plan), learned450 = true, brokenPipeBeforeReadyMs = 480))
        assertFalse(retry.stalled(BtSessionGate.inboundRevision, allowAutomatic = true, pauseDial = plan.activationRequired))
        return retry
    }

    @Test
    fun pausedWithoutCredentialsKeepsTheOriginalParkingGraceAndIgnoresRepeatedAclWakes() {
        withManualListener { client, _ ->
            assertFalse(client.awaitingCarPlayActivation())
            val retry = pause(client)
            assertTrue(client.awaitingCarPlayActivation())
            BtAclTracker.record(car, false, now)
            val guard = AclLossGuard(car)
            now += 4_000
            assertEquals(26_000L, guard.profileRecoveryGraceMs())
            assertFalse(client.canRetryCarLightly())
            assertFalse(client.retryCarLightly())
            assertFalse(client.canRetryCarConnection())
            now += 26_000
            assertEquals(0L, guard.profileRecoveryGraceMs())
            assertTrue(guard.shouldEndSession())
            repeat(3) {
                now += 30_000
                BtAclTracker.record(car, true, now)
                BtAclTracker.record(other, true, now)
                assertTrue(client.start(automatic = true))
                assertFalse(client.probeAllowed(car, now))
                assertTrue(client.probeAllowed(other, now))
                assertTrue(client.canRetryCarLightly())
                assertTrue(client.canRetryCarConnection())
                assertFalse(retry.beginDial())
                assertNull(retry.begin())
            }
            assertTrue(client.start(automatic = false))
            assertEquals(CheryProfileRetry.Trigger.LIGHT, retry.begin())
            assertFalse(client.retryCarLightly())
            retry.complete()
            assertFalse(client.probeAllowed(car, now))
            assertTrue(client.retryCarLightly())
            assertFalse(client.retryCarConnection())
            client.stop()
            assertNull(retry.begin())
            assertFalse(client.awaitingCarPlayActivation())
            assertFalse(client.retryCarLightly())
        }
    }

    @Test
    fun failedLightProbeHandoffOrPairingCannotRestartPeriodicDials() {
        withManualListener { client, _ ->
            val retry = pause(client)
            assertTrue(client.retryCarLightly())
            assertFalse(client.holdForActivation(retry))
            assertEquals(CheryProfileRetry.Trigger.LIGHT, retry.begin())
            val link = checkNotNull(BtSessionGate.beginOutboundHandshake(car))
            link.offer(7, now = { now }) {
                checkNotNull(BtSessionGate.takeHandoff(7, car)).use {
                    retry.complete()
                    assertTrue(BtSessionGate.dialBlocked(car))
                    assertTrue(client.holdForActivation(retry))
                    assertFalse(client.retryCarLightly())
                }
            }
            try {
                BtSessionGate.sessionActive = true
                assertTrue(client.holdForActivation(retry))
            } finally {
                BtSessionGate.sessionActive = false
            }
            now += 180_000
            assertTrue(client.holdForActivation(retry))
            assertTrue(client.canRetryCarLightly())
            assertFalse(retry.beginDial())
            client.armAfterSessionEnd()
            assertFalse(client.holdForActivation(retry))
            assertTrue(retry.beginDial())
        }
    }

    @Test
    fun awaitingActivationRequiresCurrentLearningAndYieldsEvenToBriefInboundTakeover() {
        withManualListener { client, values ->
            val retry = pause(client)
            for (preset in VehiclePreset.entries) {
                VehiclePresetRuntime.current = preset
                assertEquals(preset == VehiclePreset.AUTO || preset == VehiclePreset.CHERY, client.canRetryCarLightly())
            }
            VehiclePresetRuntime.current = VehiclePreset.CHERY
            values.remove("chery_450")
            values["chery_trial"] = true
            assertFalse(client.awaitingCarPlayActivation())
            assertFalse(client.retryCarLightly())
            values["chery_450"] = true
            assertTrue(client.retryCarLightly())
            val server = BtSessionGate.Inbounds()
            checkNotNull(server.accept(server.generation, car) {}).use {
                assertFalse(client.awaitingCarPlayActivation())
                assertFalse(client.holdForActivation(retry))
                assertFalse(client.retryCarConnection())
            }
            assertNull(retry.begin())
            assertFalse(client.retryCarLightly())
            assertTrue(retry.beginDial())
        }
    }

    @Test
    fun december22AclGuardProtectsOnlyTheCurrentManualListenerThenRechecksParking() {
        withManualListener { client, values ->
            // 08:08:10 进入退避，08:08:22 掉 ACL，08:08:26 防抖到期。只保留监听至 08:08:40，出站仍暂停。
            val probes = OutboundProbePolicy()
            probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
            repeat(2) { plan.finished(car, 500, signals.backoff(plan)) }
            now += 12_000L
            BtAclTracker.record(car, false, now)
            val guard = AclLossGuard(car)
            now += 4_000L
            assertFalse(probes.shouldProbe(BtAclTracker.observe(car), now))
            assertEquals(14_000L, guard.profileRecoveryGraceMs())
            values.remove("chery_450")
            assertEquals(0L, guard.profileRecoveryGraceMs())
            values["chery_450"] = true
            BtAclTracker.record(car, true, now)
            assertTrue(client.probeAllowed(car, now))
            assertFalse(guard.shouldEndSession())
            assertTrue(client.start(automatic = true))
            now += 3_000L
            BtAclTracker.record(car, false, now)
            val repeated = AclLossGuard(car)
            now += 4_000L
            assertEquals(7_000L, repeated.profileRecoveryGraceMs())
            now += 7_000L
            assertEquals(0L, repeated.profileRecoveryGraceMs())
            assertTrue(repeated.shouldEndSession())
        }
    }

    @Test
    fun selfLinkTailCannotTriggerADialAtTheParkingDeadline() {
        withManualListener { client, _ ->
            val probes = client.field("probePolicy").get(client) as OutboundProbePolicy
            val wake = client.field("retrySignals").get(client) as CheryReconnect.Signals
            probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
            plan.finished(car, 495)
            now += 3_000L
            probes.beginSelfLinkChange(now)
            now += 100L
            probes.endSelfLinkChange(now)
            now += 500L
            plan.finished(car, 500, wake.backoff(plan))
            now += 2_000L
            BtAclTracker.record(car, false, now)
            BtAclTracker.record(other, false, now)
            val guard = AclLossGuard(car)
            now += 4_000L
            assertTrue(client.probeAllowed(car, now))
            assertEquals(24_000L, guard.profileRecoveryGraceMs())
            assertFalse(client.probeAllowed(car, now))
            assertTrue(client.probeAllowed(other, now))
            assertTrue(client.start(automatic = true))
            now += 24_000L
            assertFalse(plan.waiting(car))
            assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
            assertFalse(client.probeAllowed(car, now))
            assertTrue(guard.shouldEndSession())
            assertTrue(client.start(automatic = false))
            assertTrue(client.probeAllowed(car, now))
        }
    }

    @Test
    fun stoppingOrLeavingAfterStreamingRevokesTheManualWindow() {
        repeat(2) { plan.finished(car, 500, signals.backoff(plan)) }
        BtAclTracker.record(car, false, now)
        val guard = AclLossGuard(car)
        now += 4_000L
        for (stop in listOf(true, false)) {
            withManualListener { client, _ ->
                assertEquals(26_000L, guard.profileRecoveryGraceMs())
                if (stop) client.stop() else client.armAfterSessionEnd()
                assertEquals(0L, guard.profileRecoveryGraceMs())
            }
        }
    }
}
