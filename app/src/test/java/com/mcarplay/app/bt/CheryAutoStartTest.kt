package com.mcarplay.app.bt

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.SessionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        for (delay in listOf(6_000L, 6_000L, 30_000L)) {
            plan.finished("car", 510, signals.backoff(plan))
            observer.finished("unknown", 510, signals.backoff(observer))
            val paused = signals.paused()
            assertTrue(observer.waiting("unknown"))
            repeat(2) { assertTrue(client.start(automatic = true)) }
            assertEquals(0L, paused.count)
            assertFalse(observer.waiting("unknown"))
            assertEquals(delay, plan.remainingMillis("car"))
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

    private class StartupContext : ContextWrapper(null) {
        var carLifeReads = 0

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            if (name == "carlife_session") carLifeReads++
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
                when (method.name) {
                    "getString" -> null
                    "contains", "getBoolean" -> false
                    else -> error(method.name)
                }
            } as SharedPreferences
        }
    }
}
