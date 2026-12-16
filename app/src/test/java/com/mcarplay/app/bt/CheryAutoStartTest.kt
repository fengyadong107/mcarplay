package com.mcarplay.app.bt

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.SessionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class CheryAutoStartTest {
    @Test
    fun manualTapAndRepeatedAclWakeThePendingRetryWithoutStartingAnotherWorker() {
        val logs = mutableListOf<String>()
        val client = Iap2BluetoothClient(StartupContext(), log = logs::add)
        val signal =
            client.javaClass
                .getDeclaredField("retrySignal")
                .apply { isAccessible = true }
                .get(client) as AtomicReference<*>
        client.javaClass
            .getDeclaredField("running")
            .apply { isAccessible = true }
            .setBoolean(client, true)
        val plan = CheryReconnect("car") { 100L }
        assertFalse(plan.finished("car", 490))
        for (automatic in listOf(true, false)) {
            plan.finished("car", 510, signal.get() as CountDownLatch)
            assertTrue(plan.waiting("car"))
            assertTrue(client.start(automatic))
            assertFalse(plan.waiting("car"))
        }
        assertTrue(logs.isEmpty())
        val pending = signal.get() as CountDownLatch
        plan.finished("car", 510, pending)
        assertEquals(30_000L, plan.remainingMillis("car"))
        client.stop()
        assertFalse(client.isRunning)
        assertEquals(0L, pending.count)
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
