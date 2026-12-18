package com.mcarplay.app.bt

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.SessionController
import com.mcarplay.app.compat.ReceiverConfigurationStore
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class CheryAutoStartTest {
    @Test
    fun repeatedAclWakesPausedProbesAndObserversButOnlyManualTapInterruptsConfirmedBackoff() {
        val logs = mutableListOf<String>()
        val client = Iap2BluetoothClient(StartupContext(), log = logs::add)
        val signals =
            client.javaClass
                .getDeclaredField("retrySignals")
                .apply { isAccessible = true }
                .get(client) as CheryReconnect.Signals
        client.javaClass
            .getDeclaredField("running")
            .apply { isAccessible = true }
            .setBoolean(client, true)
        val plan = CheryReconnect("car") { 100L }
        val observer = CheryReconnect("unknown", CheryReconnect.Mode.OBSERVE_ONLY) { 100L }
        repeat(2) { observer.finished("unknown", 490) }
        assertFalse(plan.finished("car", 490))
        for (observerDelay in listOf(6_000L, 6_000L, 30_000L)) {
            plan.finished("car", 510, signals.backoff(plan))
            observer.finished("unknown", 510, signals.backoff(observer))
            val paused = signals.paused()
            assertEquals(observerDelay, observer.remainingMillis("unknown"))
            repeat(2) { assertTrue(client.start(automatic = true)) }
            assertEquals(0L, paused.count)
            assertFalse(observer.waiting("unknown"))
            assertEquals(30_000L, plan.remainingMillis("car"))
            assertTrue(client.start(automatic = false))
            assertFalse(plan.waiting("car"))
        }
        assertTrue(logs.isEmpty())
        val pending = signals.backoff(plan)
        val paused = signals.paused()
        plan.finished("car", 510, pending)
        assertEquals(30_000L, plan.remainingMillis("car"))
        client.stop()
        assertFalse(client.isRunning)
        assertEquals(0L, pending.count)
        assertEquals(0L, paused.count)
    }

    @Test
    fun aclPauseKeepsTheManualButtonAfterReconnectionWithoutAdvancingTheDial() {
        val car = "A0:B1:C2:D3:E4:F5"
        val context = StartupContext(mapOf("address" to car, "chery_trial" to true))
        val client = Iap2BluetoothClient(context, log = {}, canAwaitReturn = { true }, profileRecoveryAllowed = { true })
        val store = ReceiverDetectionRuntime::class.java.getDeclaredField("store").apply { isAccessible = true }
        val environment = ReceiverDetectionRuntime::class.java.getDeclaredField("environment").apply { isAccessible = true }
        val previousStore = store.get(ReceiverDetectionRuntime)
        val previousEnvironment = environment.get(ReceiverDetectionRuntime)
        val previousPreset = VehiclePresetRuntime.current
        val signals =
            client.javaClass
                .getDeclaredField("retrySignals")
                .apply { isAccessible = true }
                .get(client) as CheryReconnect.Signals
        val probes =
            client.javaClass
                .getDeclaredField("probePolicy")
                .apply { isAccessible = true }
                .get(client) as OutboundProbePolicy
        var now = 0L
        val plan = CheryReconnect(car) { now }
        val retry = CheryProfileRetry(car, { now }) { BtSessionGate.inboundRevision }
        try {
            store.set(ReceiverDetectionRuntime, ReceiverConfigurationStore(secret = ByteArray(32) { it.toByte() }))
            environment.set(ReceiverDetectionRuntime, "test")
            VehiclePresetRuntime.current = VehiclePreset.CHERY
            client.javaClass
                .getDeclaredField("running")
                .apply { isAccessible = true }
                .setBoolean(client, true)
            client.javaClass
                .getDeclaredField("profileRetry")
                .apply { isAccessible = true }
                .set(client, retry)
            BtAclTracker.record(car, true, now)
            probes.arm(now, OutboundProbePolicy.USER_WINDOW_MILLIS)
            probes.beginSelfLinkChange(now)
            probes.endSelfLinkChange(now)
            plan.finished(car, 465)
            plan.finished(car, 537, signals.backoff(plan))
            assertTrue(plan.confirmedStall)
            assertFalse(retry.stalled(BtSessionGate.inboundRevision, allowAutomatic = false))
            assertTrue(client.canRetryCarConnection())
            BtAclTracker.record(car, false, 11_000)
            now = 12_000
            val beforeProbe = retry.queuedRequest()
            assertFalse(probes.shouldProbe(BtAclTracker.observe(car), now))
            retry.pauseProbes(beforeProbe)
            assertFalse(client.canRetryCarConnection())
            assertFalse(client.retryCarConnection())
            val beforeNextProbe = retry.queuedRequest()
            assertFalse(probes.shouldProbe(BtAclTracker.observe(car), now))
            now = 13_000
            BtAclTracker.record(car, true, now)
            assertTrue(client.start(automatic = true))
            assertTrue(probes.shouldProbe(BtAclTracker.observe(car), now))
            assertNull(retry.begin())
            assertEquals(17_000L, plan.remainingMillis(car))
            assertTrue(client.canRetryCarConnection())
            assertTrue(client.retryCarConnection())
            // 空候选快照晚于手动请求处理，不应把已接受的新请求清掉。
            retry.pauseProbes(beforeNextProbe)
            assertFalse(retry.beginDial())
            assertEquals(CheryProfileRetry.Trigger.MANUAL, retry.begin())
            assertFalse(plan.waiting(car))
        } finally {
            store.set(ReceiverDetectionRuntime, previousStore)
            environment.set(ReceiverDetectionRuntime, previousEnvironment)
            VehiclePresetRuntime.current = previousPreset
            BtAclTracker.clear()
            client.stop()
        }
    }

    @Test
    fun repeatedAclRearmsProbesWithoutConsumingTheManualSession() {
        val context = StartupContext()
        val client = Iap2BluetoothClient(context, log = { error("Client must not restart") })
        val controller = SessionController
        val clientField = controller.javaClass.getDeclaredField("bluetoothClient").apply { isAccessible = true }
        val oldClient = clientField.get(controller)
        val oldAudio = controller.audioEnabledForSession
        val oldHint = controller.phaseHint
        val oldCancellation = controller.connectCancelled
        val probes =
            client.javaClass
                .getDeclaredField("probePolicy")
                .apply { isAccessible = true }
                .get(client) as OutboundProbePolicy
        try {
            client.javaClass
                .getDeclaredField("running")
                .apply { isAccessible = true }
                .setBoolean(client, true)
            clientField.set(controller, client)
            controller.audioEnabledForSession = false
            controller.phaseHint = "Connecting"
            controller.connectCancelled = true
            assertFalse(probes.shouldProbe(null, 1))
            repeat(2) { controller.startConnection(context, automatic = true, automaticAudio = true) }
            assertTrue(probes.shouldProbe(null, 1))
            assertFalse(controller.audioEnabledForSession)
            assertTrue(controller.connectCancelled)
            assertEquals("Connecting", controller.phaseHint)
            assertEquals(0, context.carLifeReads)
        } finally {
            clientField.set(controller, oldClient)
            controller.audioEnabledForSession = oldAudio
            controller.phaseHint = oldHint
            controller.connectCancelled = oldCancellation
        }
    }

    private class StartupContext(
        private val target: Map<String, Any> = emptyMap(),
    ) : ContextWrapper(null) {
        var carLifeReads = 0

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            if (name == "carlife_session") carLifeReads++
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
                when (method.name) {
                    "getAll" -> target
                    "getString" -> null
                    "contains", "getBoolean" -> false
                    else -> error(method.name)
                }
            } as SharedPreferences
        }
    }
}
