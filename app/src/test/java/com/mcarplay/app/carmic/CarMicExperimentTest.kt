package com.mcarplay.app.carmic

import android.app.Application
import android.net.Network
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeChannelConnector
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeStateMachine
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class CarMicExperimentTest {
    @Test
    fun gateOnlyAllowsSupportedBuildsAndSingleUseWithinTtl() {
        var now = 1_000L
        var supported = false
        val gate = CarMicExperimentGate(buildSupported = { supported }, clock = { now })
        assertFalse(gate.arm(CarMicExperiment.A1))
        supported = true
        assertTrue(gate.arm(CarMicExperiment.A1))
        assertEquals(CarMicExperiment.A1, gate.armedMode())
        assertFalse(gate.consume(CarMicExperiment.A1_PREPARED))
        assertTrue(gate.consume(CarMicExperiment.A1))
        assertNull(gate.armedMode())
        assertFalse(gate.consume(CarMicExperiment.A1))

        assertTrue(gate.arm(CarMicExperiment.B0_107))
        now += CarMicExperimentGate.TTL_MS
        assertNull(gate.armedMode())
        assertFalse(gate.consume(CarMicExperiment.B0_107))
    }

    @Test
    fun gateClearRemovesArmedTicket() {
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L })
        assertTrue(gate.arm(CarMicExperiment.B1_100))
        gate.clear()
        assertNull(gate.armedMode())
        assertFalse(gate.consume(CarMicExperiment.B1_100))
    }

    @Test
    fun controllerConsumesTicketOnlyOnTriggerAndRejectsMissingSession() {
        val logs = mutableListOf<String>()
        val controller = newController(logs = logs)
        assertTrue(controller.statusText().startsWith("supported=true"))
        assertTrue(controller.arm(CarMicExperiment.A1))
        assertTrue(logs.any { it.contains("MIC_REQUEST") && it.contains("entry=arm") })
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertTrue(logs.any { it.contains("reason=no-carlife") })
        assertFalse(controller.statusText().contains("armed=A1"))
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertEquals(1, logs.count { it.contains("reason=no-carlife") })
        controller.stopAll("test")
        assertTrue(controller.arm(CarMicExperiment.A1))
        assertTrue(controller.statusText().contains("armed=A1"))
    }

    @Test
    fun unsupportedControllerRejectsArmAndImmediateStart() {
        val controller =
            CarMicExperimentController(
                log = {},
                client = { null },
                sharedSecret = { null },
                network = { null },
                carLife = { null },
                loadWav = { null },
                onInputSetupAttempt = {},
                gate = CarMicExperimentGate(buildSupported = { false }, clock = { 0L }),
            )
        assertFalse(controller.isSupported())
        assertFalse(controller.arm(CarMicExperiment.B0_107))
        assertFalse(controller.startImmediate(MicInputRoute.INDEPENDENT_107))
        assertTrue(controller.statusText().startsWith("supported=false"))
    }

    @Test
    fun voiceModuleTrackerOnlyExitsAfterActiveSeen() {
        val tracker = MicVoiceModuleTracker()
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 0))))
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 1))))
        assertTrue(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 0), CarLifeProtocol.ModuleStatus(4, 0))))
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 0))))
        tracker.reset()
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 0))))
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(6, 0))))
        assertFalse(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 1))))
        assertTrue(tracker.onModuleStatus(listOf(CarLifeProtocol.ModuleStatus(4, 0))))
    }

    @Test
    fun type100MutexSerializesInputAndPlaybackWithMatchingLeaseTokens() {
        val mutex = MicType100Mutex()
        assertFalse(mutex.isInputBusy())
        val playback = mutex.tryAcquirePlayback()
        assertTrue(playback != null)
        assertNull(mutex.tryAcquirePlayback())
        assertNull(mutex.tryAcquireInput { false })
        assertFalse(mutex.isInputBusy())
        assertFalse(mutex.releasePlayback(playback!! + 100))
        assertTrue(mutex.releasePlayback(playback))
        assertFalse(mutex.releasePlayback(playback))
        val input = mutex.tryAcquireInput { false }
        assertTrue(input != null)
        assertTrue(mutex.isInputBusy())
        assertNull(mutex.tryAcquireInput { false })
        assertNull(mutex.tryAcquirePlayback())
        assertFalse(mutex.isPlaybackBusy { false })
        assertFalse(mutex.releaseInput(input!! + 100))
        assertTrue(mutex.releaseInput(input))
        assertFalse(mutex.isInputBusy())
        assertTrue(mutex.isPlaybackBusy { true })
        assertFalse(mutex.isPlaybackBusy { false })
    }

    @Test
    fun callBusyRejectsArmAndImmediateInput() {
        var busy = true
        val logs = mutableListOf<String>()
        val controller = newController(logs = logs, callBusy = { busy })
        assertFalse(controller.arm(CarMicExperiment.A1))
        assertTrue(logs.any { it.contains("entry=arm accepted=false reason=call-busy") })
        assertTrue(controller.statusText().contains("call-busy"))
        busy = false
        assertTrue(controller.arm(CarMicExperiment.A1))
        busy = true
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertTrue(logs.any { it.contains("entry=0x10024 accepted=false reason=call-busy") })
        assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
        assertTrue(logs.any { it.contains("entry=user accepted=false reason=call-busy") })
    }

    @Test
    fun shared100InputRejectedWhilePlaybackBusyOrRunning() {
        val mutex = MicType100Mutex()
        val playback = mutex.tryAcquirePlayback()
        assertTrue(playback != null)
        val logs = mutableListOf<String>()
        val controller = newController(logs = logs, type100Mutex = mutex)
        assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
        assertTrue(logs.any { it.contains("reason=BUSY") })
        assertTrue(mutex.releasePlayback(playback!!))
        var running = true
        val runningController = newController(logs = logs, type100Mutex = MicType100Mutex(), playbackRunning = { running })
        assertFalse(runningController.startImmediate(MicInputRoute.SHARED_100))
        running = false
        assertTrue(logs.count { it.contains("reason=BUSY") } >= 2)
    }

    @Test
    fun immediateModesUseSingleImmediateConsumeAndRecognitionIgnoresThem() {
        val logs = mutableListOf<String>()
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L })
        val controller = newController(logs = logs, gate = gate)
        assertFalse(controller.arm(CarMicExperiment.B0_107))
        assertTrue(logs.any { it.contains("entry=arm accepted=false reason=immediate-only") })
        assertNull(gate.armedMode())
        assertFalse(controller.startImmediate(MicInputRoute.INDEPENDENT_107))
        assertNull(gate.armedMode())
        assertTrue(logs.any { it.contains("mode=B0_107 entry=user accepted=false reason=107-disabled") })
        assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
        assertTrue(logs.any { it.contains("mode=B0_100 entry=user accepted=false reason=no-client") })
        assertTrue(gate.arm(CarMicExperiment.B0_100))
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertEquals(CarMicExperiment.B0_100, gate.armedMode())
        assertTrue(logs.any { it.contains("mode=B0_100 entry=0x10024 accepted=false reason=immediate-only") })
        assertTrue(controller.statusText().contains("active=none"))
    }

    @Test
    fun staleAuthorizationVersionIsRejectedBeforeInjectionRegistration() {
        val logs = mutableListOf<String>()
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        field(CarLifeSession::class.java, "running").get(session).let { (it as AtomicBoolean).set(true) }
        val controller = newController(logs = logs, carLife = { session })
        val revoke =
            field(CarMicExperimentController::class.java, "revokeVersion")
                .get(controller) as AtomicLong
        val expected = revoke.get()
        controller.stopAll("user-stop")
        method(
            CarMicExperimentController::class.java,
            "startInjection",
            CarMicExperiment::class.java,
            java.lang.Long.TYPE,
        ).invoke(controller, CarMicExperiment.A1, expected)
        assertTrue(logs.any { it.contains("entry=0x10024 accepted=false reason=revoked") })
        assertTrue(controller.statusText().contains("active=none"))
        assertTrue(controller.statusText().contains("已撤销"))
    }

    @Test
    fun micEndRevokesCurrentInjectionAndClosesWriterImmediately() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        val controller = newController(carLife = { session })
        val runClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InjectionRun")
        val ctor =
            runClass
                .getDeclaredConstructor(
                    java.lang.Long.TYPE,
                    CarMicExperiment::class.java,
                    CarLifeSession::class.java,
                    java.lang.Long.TYPE,
                ).apply { isAccessible = true }
        val run = ctor.newInstance(1L, CarMicExperiment.A1, session, 0L)
        val writer = MicVoiceWriter(output = ByteArrayOutputStream(), encrypt = { it })
        field(runClass, "writer").set(run, writer)
        field(CarMicExperimentController::class.java, "activeMode").set(controller, CarMicExperiment.A1)
        field(CarMicExperimentController::class.java, "injectionRun").set(controller, run)
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
        assertEquals("recognition-end", field(runClass, "stopReason").get(run))
        assertEquals(false, field(runClass, "normalStop").get(run))
        assertFalse(writer.offerPcm(ByteArray(1024)))
        assertTrue(writer.awaitStopped(2_000))
    }

    @Test
    fun voiceTrackerCacheDoesNotCarryAcrossAuthorizationRounds() {
        val logs = mutableListOf<String>()
        val controller = newController(logs = logs)
        assertTrue(controller.arm(CarMicExperiment.A1))
        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
        assertFalse(logs.any { it.contains("VOICE_MODULE exit") })
        assertTrue(logs.any { it.contains("entry=0x10024 accepted=false reason=no-carlife") })
    }

    @Test
    fun disabled107RouteRejectsImmediateAndArmedStarts() {
        val logs = mutableListOf<String>()
        val controller = newController(logs = logs)
        assertFalse(controller.startImmediate(MicInputRoute.INDEPENDENT_107))
        assertFalse(controller.arm(CarMicExperiment.B1_107))
        assertTrue(logs.any { it.contains("mode=B0_107 entry=user accepted=false reason=107-disabled") })
        assertTrue(logs.any { it.contains("mode=B1_107 entry=arm accepted=false reason=107-disabled") })
        assertTrue(controller.statusText().contains("107 会拉断投屏"))
        assertTrue(controller.statusText().contains("已禁用"))
        assertTrue(controller.arm(CarMicExperiment.B1_100))
    }

    @Test
    fun b0IgnoresVoiceExitDuringPreflightAndSendsOneSetup() {
        LoopbackClient(recordAccepted = true).use { loop ->
            loop.peer.reply = { it.respond(400) }
            val finished = CountDownLatch(1)
            lateinit var controller: CarMicExperimentController
            controller =
                newController(
                    client = { loop.client },
                    sharedSecret = { ByteArray(32) },
                    network = {
                        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
                        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
                        testNetwork()
                    },
                    onRunFinished = { _, _ -> finished.countDown() },
                )
            assertTrue(controller.startImmediate(MicInputRoute.SHARED_100))
            assertEquals("SETUP", loop.peer.next()?.method)
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertTrue(controller.statusText(), controller.statusText().contains("blocked=none"))
            assertNull("明确拒绝不补偿、不重试", loop.peer.next(100))
        }
    }

    @Test
    fun b0StillHonorsExplicitStopsAndCallsDuringPreflight() {
        LoopbackClient(recordAccepted = true).use { loop ->
            var busy = false
            lateinit var interrupt: () -> Unit
            val controller =
                newController(
                    client = { loop.client },
                    sharedSecret = { ByteArray(32) },
                    network = {
                        interrupt()
                        testNetwork()
                    },
                    callBusy = { busy },
                )
            val stops =
                listOf<() -> Unit>(
                    { controller.stopAll("user-stop") },
                    { controller.stopAll("control-channel-closed") },
                    { controller.resetForNewSession() },
                    { controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END) },
                    { busy = true },
                )
            for (stop in stops) {
                interrupt = stop
                assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
                assertTrue(controller.statusText(), controller.statusText().contains("active=none"))
            }
            assertNull(loop.peer.next(100))
        }
    }

    @Test
    fun ambiguousSetup200TearsDownOnly100AndKeepsItsLeaseUntilDisconnect() {
        LoopbackClient(recordAccepted = true).use { loop ->
            val mutex = MicType100Mutex()
            val finished = CountDownLatch(1)
            val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
            loop.peer.reply = { request ->
                if (request.method == "SETUP") {
                    request.respond(200, BinaryPlist.encode(mapOf("status" to 0L, "streams" to emptyList<Any>())))
                } else {
                    request.respond(200)
                }
            }
            val controller =
                newController(
                    logs = logs,
                    client = { loop.client },
                    sharedSecret = { ByteArray(32) },
                    network = { testNetwork() },
                    type100Mutex = mutex,
                    onRunFinished = { _, _ -> finished.countDown() },
                )
            assertTrue(controller.startImmediate(MicInputRoute.SHARED_100))
            assertEquals("SETUP", loop.peer.next()?.method)
            assertTrue(finished.await(6, TimeUnit.SECONDS))
            val teardown = loop.peer.next(100)
            assertEquals("TEARDOWN", teardown?.method)
            assertArrayEquals(MicInputProfileSelector.teardownBody(100L), teardown!!.body)
            assertTrue(logs.any { "MIC_END" in it && "remoteRelease=ok" in it && "observeComplete=true" in it })
            assertTrue(controller.statusText(), controller.statusText().contains("blocked=SETUP_UNKNOWN"))
            assertNull(mutex.tryAcquirePlayback())
            assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
            assertNull("不重复释放或重新建流", loop.peer.next(100))
            loop.client.close()
            controller.onAirPlayConnectionRetired()
            assertFalse(mutex.isInputBusy())
        }
    }

    @Test
    fun b0IgnoresVoiceModuleExitButB1Stops() {
        LoopbackClient().use { loop ->
            val client = loop.client
            val epoch = client.connectionGeneration
            val b0Logs = mutableListOf<String>()
            val b0 = newController(logs = b0Logs, client = { client })
            val b0Session = idleInputSession(pcm100(), epoch, null, log = { b0Logs += it })
            field(CarMicExperimentController::class.java, "activeMode").set(b0, CarMicExperiment.B0_100)
            field(CarMicExperimentController::class.java, "inputSession").set(b0, b0Session)
            b0.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
            b0.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
            assertTrue(b0Logs.any { it.contains("VOICE_MODULE exit ignored active=B0_100") })
            assertFalse(b0Logs.any { it.contains("停止请求") && it.contains("voice-exit") })
            assertTrue(b0.statusText().contains("active=B0_100"))
            b0.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
            assertTrue(b0Logs.any { it.contains("停止请求") && it.contains("recognition-end") })

            val b1Logs = mutableListOf<String>()
            val b1 = newController(logs = b1Logs, client = { client })
            val b1Session = idleInputSession(pcm100(), epoch, null, log = { b1Logs += it })
            field(CarMicExperimentController::class.java, "activeMode").set(b1, CarMicExperiment.B1_100)
            field(CarMicExperimentController::class.java, "inputSession").set(b1, b1Session)
            b1.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
            b1.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
            assertTrue(b1Logs.any { it.contains("停止请求") && it.contains("voice-exit") })
        }
    }

    @Test
    fun releaseFailureKeepsType100LeaseUntilOriginalConnectionRetires() {
        LoopbackClient().use { loop ->
            val client = loop.client
            val epoch = client.connectionGeneration
            val mutex = MicType100Mutex()
            val controller = newController(client = { client }, type100Mutex = mutex)
            val profile = pcm107()
            val session = idleInputSession(profile, epoch, failedEndInfo())
            primeInputLease(controller, 11L, client, epoch, session, mutex)
            invokeFinishInput(controller, 11L, session, inputContext(client, epoch, profile))
            assertTrue(controller.statusText(), controller.statusText().contains("blocked=RELEASE_UNKNOWN"))
            assertTrue(mutex.isInputBusy())
            assertNull(mutex.tryAcquirePlayback())
            assertFalse(controller.arm(CarMicExperiment.B1_100))
            controller.resetForNewSession()
            assertTrue(controller.statusText().contains("blocked=RELEASE_UNKNOWN"))
            assertTrue(mutex.isInputBusy())
            client.close()
            controller.onAirPlayConnectionRetired()
            assertTrue(controller.statusText(), controller.statusText().contains("blocked=none"))
            assertFalse(mutex.isInputBusy())
            val playback = mutex.tryAcquirePlayback()
            assertTrue(playback != null)
            assertTrue(mutex.releasePlayback(playback!!))
        }
    }

    @Test
    fun oldConnectionFinishReleaseFailureDoesNotBlockNewConnection() {
        LoopbackClient().use { oldLoop ->
            LoopbackClient().use { newLoop ->
                val oldClient = oldLoop.client
                val newClient = newLoop.client
                val oldEpoch = oldClient.connectionGeneration
                val mutex = MicType100Mutex()
                var active: AirPlayClient = oldClient
                val logs = mutableListOf<String>()
                val controller = newController(logs = logs, client = { active }, type100Mutex = mutex)
                val profile = pcm107()
                val session = idleInputSession(profile, oldEpoch, failedEndInfo())
                primeInputLease(controller, 21L, oldClient, oldEpoch, session, mutex)
                active = newClient
                invokeFinishInput(controller, 21L, session, inputContext(oldClient, oldEpoch, profile))
                assertTrue(logs.any { it.contains("staleConnection=true") })
                assertFalse(controller.statusText().contains("RELEASE_UNKNOWN"))
                assertFalse(mutex.isInputBusy())
                val playback = mutex.tryAcquirePlayback()
                assertTrue(playback != null)
                assertTrue(mutex.releasePlayback(playback!!))
                val input = mutex.tryAcquireInput { false }
                assertTrue(input != null)
                assertTrue(mutex.releaseInput(input!!))
            }
        }
    }

    @Test
    fun resetForNewSessionKeepsActiveSessionAndConnectionBlockUntilRelease() {
        LoopbackClient().use { loop ->
            val client = loop.client
            val epoch = client.connectionGeneration
            val mutex = MicType100Mutex()
            val sessionLogs = mutableListOf<String>()
            val controller = newController(client = { client }, type100Mutex = mutex)
            val profile = pcm107()
            val session = idleInputSession(profile, epoch, null, log = { sessionLogs += it })
            val lease = primeInputLease(controller, 31L, client, epoch, session, mutex)
            field(CarMicExperimentController::class.java, "blockedReason").set(controller, "RELEASE_UNKNOWN")
            field(CarMicExperimentController::class.java, "blockedConnection")
                .set(controller, connectionKey(client, epoch))
            controller.resetForNewSession()
            assertTrue(controller.statusText().contains("active=B0_107"))
            assertTrue(controller.statusText().contains("blocked=RELEASE_UNKNOWN"))
            assertTrue(sessionLogs.any { it.contains("reason=session-reset") })
            assertTrue(mutex.isInputBusy())
            assertTrue(mutex.releaseInput(lease))
        }
    }

    @Test
    fun runFinishNotifiesListenerOnceForInjectionAndInput() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        val finished = java.util.Collections.synchronizedList(mutableListOf<Pair<CarMicExperiment, String>>())
        val injectionController =
            newController(
                carLife = { session },
                onRunFinished = { mode, result -> finished += mode to result },
            )
        val runClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InjectionRun")
        val ctor =
            runClass
                .getDeclaredConstructor(
                    java.lang.Long.TYPE,
                    CarMicExperiment::class.java,
                    CarLifeSession::class.java,
                    java.lang.Long.TYPE,
                ).apply { isAccessible = true }
        val run = ctor.newInstance(7L, CarMicExperiment.A1, session, 0L)
        field(CarMicExperimentController::class.java, "activeMode").set(injectionController, CarMicExperiment.A1)
        field(CarMicExperimentController::class.java, "injectionRun").set(injectionController, run)
        method(CarMicExperimentController::class.java, "runInjection", runClass).invoke(injectionController, run)
        assertEquals(listOf(CarMicExperiment.A1 to "失败：调试 WAV 不可用"), finished)
        assertTrue(injectionController.statusText().contains("active=none"))

        LoopbackClient().use { loop ->
            val client = loop.client
            val epoch = client.connectionGeneration
            val mutex = MicType100Mutex()
            val inputController =
                newController(
                    client = { client },
                    type100Mutex = mutex,
                    onRunFinished = { mode, result -> finished += mode to result },
                )
            val profile = pcm107()
            val inputSession = idleInputSession(profile, epoch, failedEndInfo())
            primeInputLease(inputController, 11L, client, epoch, inputSession, mutex)
            val context = inputContext(client, epoch, profile)
            invokeFinishInput(inputController, 11L, inputSession, context)
            assertTrue(finished.any { it.first == CarMicExperiment.B0_107 && it.second.contains("结束 107") })
            val count = finished.size
            invokeFinishInput(inputController, 11L, inputSession, context)
            assertEquals(count, finished.size)
        }
    }

    @Test
    fun otherPhraseModeLoadsSecondBundledWav() {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        val phrases = mutableListOf<String>()
        val finished = java.util.Collections.synchronizedList(mutableListOf<Pair<CarMicExperiment, String>>())
        val controller =
            newController(
                carLife = { session },
                loadWav = { phrase ->
                    phrases += phrase
                    null
                },
                onRunFinished = { mode, result -> finished += mode to result },
            )
        val runClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InjectionRun")
        val ctor =
            runClass
                .getDeclaredConstructor(
                    java.lang.Long.TYPE,
                    CarMicExperiment::class.java,
                    CarLifeSession::class.java,
                    java.lang.Long.TYPE,
                ).apply { isAccessible = true }
        val run = ctor.newInstance(8L, CarMicExperiment.A1_OTHER, session, 0L)
        field(CarMicExperimentController::class.java, "activeMode").set(controller, CarMicExperiment.A1_OTHER)
        field(CarMicExperimentController::class.java, "injectionRun").set(controller, run)
        method(CarMicExperimentController::class.java, "runInjection", runClass).invoke(controller, run)
        assertEquals(listOf("a1_other"), phrases)
        assertEquals(listOf(CarMicExperiment.A1_OTHER to "失败：调试 WAV 不可用"), finished)
        assertEquals("a1_phrase", CarMicExperiment.A1.phraseId)
        assertEquals("a1_other", CarMicExperiment.A1_OTHER.phraseId)
        assertEquals("现在几点了", CarMicExperiment.A1_OTHER.phraseText)
        assertFalse(CarMicExperiment.A1_NO_INPUT.isInjection)
    }

    @Test
    fun noInputModeWaitsForVoiceExitWithoutInjecting() {
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val finished = java.util.Collections.synchronizedList(mutableListOf<Pair<CarMicExperiment, String>>())
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
        val controller =
            newController(
                logs = logs,
                carLife = { session },
                loadWav = { error("no-input must not load a wav: $it") },
                onRunFinished = { mode, result -> finished += mode to result },
            )
        assertTrue(controller.arm(CarMicExperiment.A1_NO_INPUT))
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertTrue(logs.toString(), logs.any { it.contains("mode=A1_NO_INPUT entry=0x10024 accepted=true short=none") })
        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
        assertTrue(controller.statusText().contains("active=A1_NO_INPUT"))
        controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && finished.isEmpty()) Thread.sleep(10)
        assertEquals(1, finished.size)
        assertEquals(CarMicExperiment.A1_NO_INPUT, finished.single().first)
        assertTrue(
            logs.toString(),
            logs.any { it.contains("MIC_NO_INPUT mode=A1_NO_INPUT stop=voice-exit") },
        )
        assertTrue(controller.statusText(), controller.statusText().contains("active=none"))
        controller.stopAll("cleanup")
    }

    @Test
    fun noInputModeFinishesOnTimeoutWhenVoiceExitIsMissing() {
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val finished = java.util.Collections.synchronizedList(mutableListOf<Pair<CarMicExperiment, String>>())
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
        val controller =
            newController(
                logs = logs,
                carLife = { session },
                noInputTimeoutMs = 150L,
                onRunFinished = { mode, result -> finished += mode to result },
            )
        assertTrue(controller.arm(CarMicExperiment.A1_NO_INPUT))
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && finished.isEmpty()) Thread.sleep(10)
        assertEquals(1, finished.size)
        assertEquals(CarMicExperiment.A1_NO_INPUT, finished.single().first)
        assertTrue(
            logs.toString(),
            logs.any { it.contains("MIC_NO_INPUT mode=A1_NO_INPUT stop=timeout") },
        )
        controller.stopAll("cleanup")
    }

    @Test
    fun gateTicketChangesOnRearmAndOldTicketCannotConsumeNewAuthorization() {
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L })
        assertTrue(gate.arm(CarMicExperiment.A1))
        val first = gate.ticket()!!
        assertTrue(gate.arm(CarMicExperiment.A1))
        val second = gate.ticket()!!
        assertNotEquals(first.id, second.id)
        assertFalse(gate.consume(first))
        assertEquals(CarMicExperiment.A1, gate.armedMode())
        assertTrue(gate.consume(second))
        assertNull(gate.ticket())
    }

    @Test
    fun oldRecognitionCannotConsumeNewAuthorizationAfterStopAndRearm() {
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val blockCallBusy = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
        val controller =
            newController(
                logs = logs,
                carLife = { session },
                callBusy = {
                    if (blockCallBusy.compareAndSet(true, false)) {
                        entered.countDown()
                        release.await(2, TimeUnit.SECONDS)
                    }
                    false
                },
            )
        assertTrue(controller.arm(CarMicExperiment.A1))
        blockCallBusy.set(true)
        val worker =
            thread(isDaemon = true, name = "old-recognition") {
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        controller.stopAll("user-stop")
        assertTrue(controller.arm(CarMicExperiment.A1))
        release.countDown()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        assertTrue(controller.statusText(), controller.statusText().contains("armed=A1"))
        assertTrue(controller.statusText(), controller.statusText().contains("active=none"))
        assertFalse(logs.any { it.contains("entry=0x10024 accepted=true") })
        assertTrue(logs.any { it.contains("entry=0x10024 accepted=false reason=expired") })
    }

    @Test
    fun prepareReplyIsAsyncAndSuppressedWhenRevokedWhileWaitingForSocketLock() {
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        val connector = CarLifeChannelConnector(connect = { Socket() })
        connector.connectAll(timeoutMs = 100)
        try {
            field(CarLifeSession::class.java, "connector").set(session, connector)
            (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
            val commandSocket = connector.socket(CarLifeChannel.COMMAND)!!
            val controller = newController(logs = logs, carLife = { session })
            val runClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InjectionRun")
            val ctor =
                runClass
                    .getDeclaredConstructor(
                        java.lang.Long.TYPE,
                        CarMicExperiment::class.java,
                        CarLifeSession::class.java,
                        java.lang.Long.TYPE,
                    ).apply { isAccessible = true }
            val run = ctor.newInstance(5L, CarMicExperiment.A1_PREPARED, session, 0L)
            field(CarMicExperimentController::class.java, "activeMode").set(controller, CarMicExperiment.A1_PREPARED)
            field(CarMicExperimentController::class.java, "injectionRun").set(controller, run)
            (field(CarMicExperimentController::class.java, "routeToken").get(controller) as AtomicLong).set(5L)
            val locked = CountDownLatch(1)
            val releaseSocket = CountDownLatch(1)
            val holder =
                thread(isDaemon = true, name = "hold-command-socket") {
                    synchronized(commandSocket) {
                        locked.countDown()
                        releaseSocket.await(2, TimeUnit.SECONDS)
                    }
                }
            assertTrue(locked.await(2, TimeUnit.SECONDS))
            val prepareReturned = CountDownLatch(1)
            val caller =
                thread(isDaemon = true, name = "prepare-caller") {
                    controller.onVoiceCommand(CarLifeProtocol.MD_MIC_PREPARE)
                    prepareReturned.countDown()
                }
            assertTrue("onPrepare must not block command reader", prepareReturned.await(500, TimeUnit.MILLISECONDS))
            controller.stopAll("user-stop")
            releaseSocket.countDown()
            holder.join(1_000)
            caller.join(1_000)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && !logs.any { it.contains("sent0x18072=") }) {
                Thread.sleep(10)
            }
            assertTrue(logs.toString(), logs.any { it.contains("sent0x18072=false") })
            assertFalse(logs.any { it.contains("CARLIFE: TX 0x18072") })
        } finally {
            connector.close()
        }
    }

    @Test
    fun inputPreflightRequiresActiveSessionAndB1FormalVideoAndChannels() {
        LoopbackClient().use { loop ->
            val client = loop.client
            var carLifeSession: CarLifeSession? = null
            val controller =
                newController(
                    client = { client },
                    sharedSecret = { ByteArray(32) },
                    network = { testNetwork() },
                    carLife = { carLifeSession },
                )
            val prepare =
                method(
                    CarMicExperimentController::class.java,
                    "prepareInput",
                    MicInputRoute::class.java,
                    java.lang.Boolean.TYPE,
                )

            fun reason(
                route: MicInputRoute,
                formal: Boolean,
            ): String {
                val prep = prepare.invoke(controller, route, formal)
                val context = field(prep.javaClass, "context").get(prep)
                return if (context != null) "ok" else field(prep.javaClass, "reason").get(prep) as String
            }
            assertEquals("no-session", reason(MicInputRoute.INDEPENDENT_107, false))
            field(AirPlayClient::class.java, "recordAccepted").set(client, true)
            assertEquals("ok", reason(MicInputRoute.INDEPENDENT_107, false))
            assertEquals("no-carlife", reason(MicInputRoute.INDEPENDENT_107, true))

            val connectors = mutableListOf<CarLifeChannelConnector>()

            fun formalSession(): CarLifeSession {
                val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
                val connector = CarLifeChannelConnector(connect = { Socket() })
                connector.connectAll(timeoutMs = 100)
                connectors += connector
                field(CarLifeSession::class.java, "connector").set(session, connector)
                (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
                val stateMachine = field(CarLifeSession::class.java, "stateMachine").get(session)
                field(CarLifeStateMachine::class.java, "state").set(stateMachine, CarLifeStateMachine.State.VIDEO_RUNNING)
                return session
            }
            try {
                val session = formalSession()
                carLifeSession = session
                assertEquals("ok", reason(MicInputRoute.SHARED_100, true))
                val sessionConnector = connectors.last()
                val voice = sessionConnector.socket(CarLifeChannel.VOICE)!!
                assertTrue(sessionConnector.closeChannel(CarLifeChannel.VOICE, voice))
                assertEquals("no-voice", reason(MicInputRoute.SHARED_100, true))

                val second = formalSession()
                carLifeSession = second
                val secondConnector = connectors.last()
                val command = secondConnector.socket(CarLifeChannel.COMMAND)!!
                assertTrue(secondConnector.closeChannel(CarLifeChannel.COMMAND, command))
                assertEquals("no-command", reason(MicInputRoute.SHARED_100, true))
            } finally {
                connectors.forEach { it.close() }
            }
        }
    }

    private fun newController(
        logs: MutableList<String> = mutableListOf(),
        client: () -> AirPlayClient? = { null },
        sharedSecret: () -> ByteArray? = { null },
        network: () -> Network? = { null },
        carLife: () -> CarLifeSession? = { null },
        loadWav: (String) -> ByteArray? = { null },
        type100Mutex: MicType100Mutex = MicType100Mutex(),
        playbackRunning: () -> Boolean = { false },
        callBusy: () -> Boolean = { false },
        gate: CarMicExperimentGate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L }),
        opusSupported: () -> Boolean = { false },
        noInputTimeoutMs: Long = CarMicExperimentController.NO_INPUT_TIMEOUT_MS,
        onRunFinished: (CarMicExperiment, String) -> Unit = { _, _ -> },
    ) = CarMicExperimentController(
        log = { logs += it },
        client = client,
        sharedSecret = sharedSecret,
        network = network,
        carLife = carLife,
        loadWav = loadWav,
        onInputSetupAttempt = {},
        type100Mutex = type100Mutex,
        isPlayback100Running = playbackRunning,
        callBusy = callBusy,
        gate = gate,
        opusSupported = opusSupported,
        noInputTimeoutMs = noInputTimeoutMs,
        onRunFinished = onRunFinished,
    )

    private fun field(
        clazz: Class<*>,
        name: String,
    ) = clazz.getDeclaredField(name).apply { isAccessible = true }

    private fun method(
        clazz: Class<*>,
        name: String,
        vararg params: Class<*>,
    ) = clazz.getDeclaredMethod(name, *params).apply { isAccessible = true }

    private fun pcm107() =
        MicInputProfile(
            route = MicInputRoute.INDEPENDENT_107,
            audioType = "speechRecognition",
            formatBit = 0x10L,
            codec = MicInputCodec.PCM16,
            clockRateHz = 16_000,
            decodeRateHz = 16_000,
        )

    private fun pcm100() =
        MicInputProfile(
            route = MicInputRoute.SHARED_100,
            audioType = "speechRecognition",
            formatBit = 0x40L,
            codec = MicInputCodec.PCM16,
            clockRateHz = 24_000,
            decodeRateHz = 24_000,
        )

    private fun failedEndInfo() =
        MicInputEndInfo(
            mode = "107",
            reason = "stop",
            setupAccepted = true,
            setupUncertain = false,
            remoteRelease = "failed",
            observePackets = 0,
            observePeerPackets = 0,
            stats = "",
            releaseExpected = true,
            observeComplete = true,
        )

    private fun idleInputSession(
        profile: MicInputProfile,
        epoch: Long,
        endInfo: MicInputEndInfo?,
        log: (String) -> Unit = {},
    ): CarMicInputSession {
        val session =
            CarMicInputSession(
                profile = profile,
                sharedSecret = ByteArray(32),
                connectionId = 1L,
                epoch = epoch,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ -> MicInputSetupOutcome("200", null, 0, false) },
                teardown = { _, _ -> false },
                isValid = { true },
                log = log,
                onFinished = {},
            )
        if (endInfo != null) {
            field(CarMicInputSession::class.java, "endInfo").set(session, endInfo)
        }
        return session
    }

    private fun inputContext(
        client: AirPlayClient,
        epoch: Long,
        profile: MicInputProfile,
    ): Any {
        val contextClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InputContext")
        val ctor = contextClass.declaredConstructors.single().apply { isAccessible = true }
        return ctor.newInstance(client, epoch, ByteArray(32), null, InetAddress.getByName("127.0.0.1"), profile)
    }

    private fun connectionKey(
        client: AirPlayClient,
        epoch: Long,
    ): Any {
        val keyClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$ConnectionKey")
        val ctor = keyClass.declaredConstructors.single().apply { isAccessible = true }
        return ctor.newInstance(client, epoch)
    }

    private fun primeInputLease(
        controller: CarMicExperimentController,
        token: Long,
        client: AirPlayClient,
        epoch: Long,
        session: CarMicInputSession,
        mutex: MicType100Mutex,
    ): Long {
        val lease = mutex.tryAcquireInput { false } ?: error("input lease not acquired")
        val leaseClass = Class.forName("com.mcarplay.app.carmic.CarMicExperimentController\$InputLease")
        val ctor = leaseClass.declaredConstructors.single().apply { isAccessible = true }
        val entry = ctor.newInstance(connectionKey(client, epoch), lease)
        val leases =
            field(CarMicExperimentController::class.java, "input100Leases")
                .get(controller) as MutableMap<Long, Any>
        leases[token] = entry
        (field(CarMicExperimentController::class.java, "routeToken").get(controller) as AtomicLong).set(token)
        field(CarMicExperimentController::class.java, "activeMode").set(controller, CarMicExperiment.B0_107)
        field(CarMicExperimentController::class.java, "inputSession").set(controller, session)
        return lease
    }

    private fun invokeFinishInput(
        controller: CarMicExperimentController,
        token: Long,
        session: CarMicInputSession,
        context: Any,
    ) {
        method(
            CarMicExperimentController::class.java,
            "finishInput",
            java.lang.Long.TYPE,
            CarMicInputSession::class.java,
            context.javaClass,
        ).invoke(controller, token, session, context)
    }

    private fun testNetwork(): Network {
        val ctor = android.net.Network::class.java.getDeclaredConstructor().apply { isAccessible = true }
        return ctor.newInstance()
    }

    private inner class LoopbackClient(
        recordAccepted: Boolean = false,
    ) : Closeable {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val client: AirPlayClient

        init {
            val endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                )
            client = AirPlayClient(endpoint, log = {})
            check(client.reconnect()) { "loopback reconnect failed" }
            field(AirPlayClient::class.java, "recordAccepted").set(client, recordAccepted)
            field(AirPlayClient::class.java, "negotiatedInfo").set(
                client,
                mapOf(
                    "audioFormats" to
                        listOf(
                            mapOf(
                                "type" to 107L,
                                "audioType" to "speechRecognition",
                                "audioInputFormats" to 0x10L,
                                "audioOutputFormats" to 0L,
                            ),
                            mapOf(
                                "type" to 100L,
                                "audioType" to "speechRecognition",
                                "audioInputFormats" to 0x40L,
                                "audioOutputFormats" to 0x40L,
                            ),
                        ),
                ),
            )
        }

        override fun close() {
            runCatching { client.close() }
            peer.close()
        }
    }
}
