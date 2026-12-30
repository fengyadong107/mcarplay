package com.mcarplay.app.carmic

import android.app.Application
import android.net.Network
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeChannelConnector
import com.mcarplay.app.carlife.CarLifePayloadCipher
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeStateMachine
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.NetworkBinding
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class CarMicExperimentTest {
    @Test
    fun legacyFeedbackModesSeparateLiveSpeechFromInjectionAndCaptureOnly() {
        assertEquals(
            listOf(CarMicExperiment.C_100, CarMicExperiment.A1, CarMicExperiment.B0_100),
            CarMicExperiment.legacyFeedbackModes,
        )
        assertEquals(listOf("今天天气怎么样"), CarMicExperiment.legacyFeedbackModes.mapNotNull { it.phraseText })
        assertEquals(MicInputRoute.SHARED_100, CarMicExperiment.C_100.inputRoute)
        assertFalse(CarMicExperiment.C_100.isInjection)
        assertFalse(CarMicExperiment.C_100.isImmediateInput)
        assertTrue(CarMicExperiment.B0_100.isImmediateInput)
        assertNotEquals(CarMicExperiment.A1.phraseId, CarMicExperiment.A1_OTHER.phraseId)
    }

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
    fun otherPhraseModeRequestsSecondTestWav() {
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
    fun triggerBeforeDeadlineDoesNotExpireWhileCheckingForCalls() {
        var now = 0L
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { now })
        val logs = mutableListOf<String>()
        var onCheck: () -> Boolean = { false }
        val controller = newController(logs = logs, gate = gate, callBusy = { onCheck() })
        assertTrue(controller.arm(CarMicExperiment.C_100))
        now = CarMicExperimentGate.TTL_MS - 1
        onCheck = {
            now += 5
            controller.expireAuthorization()
            true
        }
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertTrue(logs.single { "MIC_RESULT" in it }.contains("reason=call-busy"))
        assertTrue(controller.observations.answer(controller.observations.pending!!.round, 0, "skipped"))

        onCheck = { false }
        assertTrue(controller.arm(CarMicExperiment.C_100))
        onCheck = {
            controller.stopAll("user-stop")
            onCheck = { false }
            assertTrue(controller.arm(CarMicExperiment.A1))
            true
        }
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertEquals(CarMicExperiment.A1, gate.armedMode())
        assertNull(controller.observations.pending)
    }

    @Test
    fun expiredRecognitionCountsBeforeConcurrentFeedbackClosesReplyWindow() {
        var gateClock: () -> Long = { 0L }
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { gateClock() })
        val logs = CopyOnWriteArrayList<String>()
        val controller = newController(logs = logs, gate = gate, nowMs = { 100L }, callBusy = { error("过期票不应预检") })
        assertTrue(gate.arm(CarMicExperiment.C_100))
        val replies = controller.replies
        replies.begin(7, CarMicExperiment.C_100)
        replies.end(7)
        val started = CountDownLatch(1)
        val feedback =
            thread(start = false, isDaemon = true, name = "feedback-during-recognition") {
                started.countDown()
                replies.feedbackComplete(7)
            }
        gateClock = {
            feedback.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            // 未持锁时让反馈先结算，稳定复现漏记。持锁时等判定结束后再等待反馈完成。
            if (!Thread.holdsLock(replies)) feedback.join(2_000)
            CarMicExperimentGate.TTL_MS
        }
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        feedback.join(2_000)
        assertFalse(feedback.isAlive)
        assertFalse(replies.observing)
        replies.feedbackComplete(7)
        val reply = logs.single { "phase=after-stop" in it }
        assertTrue(reply, "round=7 mode=C_100 phase=after-stop reason=feedback" in reply)
        assertTrue(reply, "possibleOverlap=true ignoredRequests=1 firstIgnoredRequestMs=0" in reply)
        assertFalse(logs.any { "accepted=true" in it || "MIC_VR_WRITE" in it })
    }

    @Test
    fun unarmedRecognitionHintsOncePerRoundOutsideLocksAndCountsEveryIgnoredRequest() {
        CarLifeChannelConnector(connect = { Socket() }).use { connector ->
            val session = videoSession(connector)
            var now = 0L
            val hints = mutableListOf<CarLifeSession>()
            val logs = mutableListOf<String>()
            lateinit var controller: CarMicExperimentController
            controller =
                newController(
                    carLife = { session },
                    logs = logs,
                    nowMs = { now },
                    callBusy = { error("无授权不应预检") },
                    onMicPermissionNeeded = {
                        assertFalse(Thread.holdsLock(controller.replies))
                        assertFalse(Thread.holdsLock(field(CarMicExperimentController::class.java, "lock").get(controller)))
                        hints += it
                    },
                )

            fun request() = controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)

            controller.replies.begin(1, CarMicExperiment.C_100)
            controller.replies.end(1)
            request()
            now = 4_999L
            request()
            now++
            request()
            assertEquals(listOf(session), hints)
            controller.replies.feedbackComplete(1)
            assertTrue(logs.single { "phase=after-stop" in it }.contains("ignoredRequests=2 firstIgnoredRequestMs=0"))
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), session)
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)), session)
            request()
            assertEquals(2, hints.size)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = session)
            now += 4_999L
            request()
            now++
            request()
            assertEquals(2, hints.size)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = session)
            request()
            assertEquals(3, hints.size)
            assertEquals(3, logs.count { "entry=0x10024 accepted=false reason=no-permission" in it })
            assertFalse(controller.inProgress())
            assertNull(controller.observations.pending)
        }
    }

    @Test
    fun permissionHintRequiresTheCurrentLiveProjectionAndResetsWithIt() {
        var supported = false
        LiveMicRound(gate = CarMicExperimentGate(buildSupported = { supported }), clock = { 0L }).use { round ->
            val controller = round.controller
            val first = round.session

            fun request() = controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)

            request()
            supported = true
            round.connectionReady = false
            request()
            round.connectionReady = true
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_PREPARE, source = first)
            val running = field(CarLifeSession::class.java, "running").get(first) as AtomicBoolean
            running.set(false)
            request()
            running.set(true)
            val machine = field(CarLifeSession::class.java, "stateMachine").get(first)
            val state = field(CarLifeStateMachine::class.java, "state")
            state.set(machine, CarLifeStateMachine.State.VIDEO_REQUESTED)
            request()
            state.set(machine, CarLifeStateMachine.State.VIDEO_RUNNING)
            assertTrue(round.permissionHints.isEmpty())
            request()
            assertEquals(listOf(first), round.permissionHints)
            CarLifeChannelConnector(connect = { Socket() }).use { connector ->
                controller.resetForNewSession()
                round.session = videoSession(connector)
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = first)
                request()
                assertEquals(listOf(first, round.session), round.permissionHints)
            }
            assertNull(round.loop.peer.next(100))
            assertFalse(round.mutex.isInputBusy())
        }
    }

    @Test
    fun permissionHintRequiresBothCommandAndVoiceChannels() {
        for (channel in listOf(CarLifeChannel.COMMAND, CarLifeChannel.VOICE)) {
            CarLifeChannelConnector(connect = { Socket() }).use { connector ->
                val session = videoSession(connector)
                val logs = mutableListOf<String>()
                val controller =
                    newController(
                        logs = logs,
                        carLife = { session },
                        onMicPermissionNeeded = { error("通道已关闭：$channel") },
                    )
                assertTrue(connector.closeChannel(channel, checkNotNull(connector.socket(channel))))
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
                assertFalse(logs.any { "reason=no-permission" in it })
            }
        }
    }

    @Test
    fun unarmedRetryPreservesNewSingleUseTicketAndDoesNotExtendTheWait() {
        var now = 0L
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { now })
        LiveMicRound(gate = gate, clock = { now }).use { round ->
            val controller = round.controller

            fun request() = controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)

            request()
            assertTrue(controller.arm(CarMicExperiment.C_100))
            val ticket = checkNotNull(gate.ticket())
            round.callBusy.set(true)
            now = 1_999L
            request()
            assertEquals(ticket, gate.ticket())
            assertNull(controller.observations.pending)
            now++
            request()
            assertNull(gate.ticket())
            assertTrue(round.logs.single { "MIC_RESULT" in it }.contains("reason=call-busy"))
            assertEquals(listOf(round.session), round.permissionHints)
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun firstVoiceModuleStartAfterRetryWindowDoesNotReviveAnUnarmedRequest() {
        var now = 0L
        LiveMicRound(clock = { now }).use { round ->
            val controller = round.controller
            val session = round.session
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
            assertTrue(controller.enableSessionMic())
            now = 2_000L
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), session)
            round.callBusy.set(true)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
            assertFalse(controller.sessionMicEnabled())
            assertTrue(round.logs.any { "MIC_SESSION enabled=false reason=call-busy" in it })
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun unarmedRetryCannotUseNewSessionPermissionUntilMicEndOrVoiceExit() {
        for (moduleExit in listOf(false, true)) {
            var now = 0L
            LiveMicRound(clock = { now }).use { round ->
                val controller = round.controller
                val session = round.session
                controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), session)
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
                assertTrue(controller.enableSessionMic())
                round.callBusy.set(true)
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
                assertTrue(controller.sessionMicEnabled())
                now = 5_001L
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
                assertTrue(controller.sessionMicEnabled())
                assertFalse(controller.sessionMicCapturing())
                assertFalse(controller.sessionMicStopping())
                if (moduleExit) {
                    controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)), session)
                } else {
                    controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = session)
                }
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
                assertFalse(controller.sessionMicEnabled())
                assertTrue(round.logs.any { "MIC_SESSION enabled=false reason=call-busy" in it })
                assertEquals(listOf(session), round.permissionHints)
                assertNull(round.loop.peer.next(100))
            }
        }
    }

    @Test
    fun permissionHintSkipsAnImmediateExperimentDuringPreflight() {
        LiveMicRound().use { round ->
            val controller = round.controller
            round.duringPreflight = {
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
                controller.stopAll("user-stop")
            }
            assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
            assertTrue(round.permissionHints.isEmpty())
            assertNull(round.loop.peer.next(100))
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertEquals(listOf(round.session), round.permissionHints)
        }
    }

    @Test
    fun permissionHintIgnoresReplacedRevokedAndAlreadyConsumedTickets() {
        val gate = CarMicExperimentGate(buildSupported = { true })
        LiveMicRound(gate = gate, clock = { 0L }).use { round ->
            val controller = round.controller

            fun request() = controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)

            round.onClockRead = {
                round.onClockRead = {}
                assertTrue(controller.arm(CarMicExperiment.C_100))
            }
            request()
            assertEquals(CarMicExperiment.C_100, gate.armedMode())
            val granted = checkNotNull(gate.ticket())
            round.callBusy.set(true)
            request()
            assertEquals(granted, gate.ticket())
            assertNull(controller.observations.pending)
            round.callBusy.set(false)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            round.onClockRead = {
                round.onClockRead = {}
                controller.stopAll("user-stop")
            }
            request()
            assertFalse(controller.inProgress())
            assertTrue(controller.arm(CarMicExperiment.C_100))
            round.onCallCheck = {
                round.onCallCheck = {}
                request()
                round.callBusy.set(true)
            }
            request()
            assertTrue(round.logs.single { "MIC_RESULT" in it }.contains("reason=call-busy"))
            assertTrue(round.permissionHints.isEmpty())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun unarmedRecognitionCannotConsumeASingleUseTicketGrantedAfterArrival() {
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L })
        val logs = mutableListOf<String>()
        var clock: () -> Long = { 0L }
        val controller = newController(logs = logs, gate = gate, nowMs = { clock() }, callBusy = { error("旧请求不应预检") })
        controller.replies.begin(8, CarMicExperiment.C_100)
        controller.replies.end(8)
        lateinit var granted: CarMicExperimentGate.Ticket
        clock = {
            clock = { 50L }
            assertTrue(gate.arm(CarMicExperiment.C_100))
            granted = checkNotNull(gate.ticket())
            25L
        }
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertEquals(granted, gate.ticket())
        assertNull(controller.observations.pending)
        controller.replies.feedbackComplete(8)
        val reply = logs.single { "phase=after-stop reason=feedback" in it }
        assertTrue(reply, "possibleOverlap=true ignoredRequests=1 firstIgnoredRequestMs=25" in reply)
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
                    java.lang.Boolean.TYPE,
                )

            fun reason(
                route: MicInputRoute,
                formal: Boolean,
            ): String {
                val prep = prepare.invoke(controller, route, formal, false)
                val context = field(prep.javaClass, "context").get(prep)
                return if (context != null) "ok" else field(prep.javaClass, "reason").get(prep) as String
            }
            assertEquals("no-session", reason(MicInputRoute.INDEPENDENT_107, false))
            field(AirPlayClient::class.java, "recordAccepted").set(client, true)
            assertEquals("ok", reason(MicInputRoute.INDEPENDENT_107, false))
            assertEquals("no-carlife", reason(MicInputRoute.INDEPENDENT_107, true))

            val connectors = mutableListOf<CarLifeChannelConnector>()

            fun formalSession(): CarLifeSession {
                val connector = CarLifeChannelConnector(connect = { Socket() })
                connectors += connector
                return videoSession(connector)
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

    @Test
    fun c100WritesResampledEncryptedAudioOnceAndAsksAboutRecognitionAfterVoiceExit() {
        LiveMicRound().use { round ->
            val controller = round.controller
            val writer = round.startWithPcm(packets = 2)
            var acceptedAtExit: Boolean? = null
            round.onVoiceExit = { acceptedAtExit = writer.offerPcm(ByteArray(1024)) }
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
            assertEquals("记录语音退出时应已停写", false, acceptedAtExit)
            assertFalse(controller.sessionMicStopping())
            val pending = round.checkStopped(writer, "voice-exit", valid = true)

            val wire = round.voice.toByteArray()
            val (length, _, kind) = CarLifeProtocol.decodeVideoHeader(wire.copyOfRange(0, 12))
            assertEquals(0x58001, kind)
            assertEquals(1040, length)
            assertEquals(12 + length, wire.size)
            val pcm = round.cipher.decrypt(wire.copyOfRange(12, wire.size))
            assertEquals(1024, pcm.size)
            // 两包各 20 ms，重采样后正负电平的分界应在第 320 个样本附近。
            val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            assertTrue(samples.get(300) > 15_000)
            assertTrue(samples.get(340) < -15_000)

            assertEquals(listOf("recognition", "reply"), pending.questions.map { it.key })
            assertFalse(controller.arm(CarMicExperiment.C_100))
            val stale = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = stale)
            repeat(2) { controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session) }
            assertTrue(controller.replies.observing)
            assertFalse(round.logs.any { "phase=after-stop" in it })
            assertFalse(controller.inProgress())
            assertFalse(round.mutex.isInputBusy())
            assertNull(round.loop.peer.next(100))
            assertArrayEquals(wire, round.voice.toByteArray())

            val answers = controller.observations
            assertFalse(answers.answer(pending.round, 0, "matched"))
            assertEquals(1, answers.pending!!.nextIndex)
            val lateTts = CarLifeAudioEvent.Pcm(byteArrayOf(0, 1), 16_000, 1)
            controller.replies.onAudio(CarLifeChannel.TTS, lateTts, phoneOwnsAudio = true, senderRunning = true)
            assertTrue(answers.answer(pending.round, 1, "once"))
            controller.replies.feedbackComplete(pending.round)
            assertNull(answers.pending)
            assertFalse(controller.replies.observing)
            val reply = round.logs.single { "MIC_REPLY_AUDIO" in it && "phase=after-stop" in it }
            assertTrue(reply, "round=${pending.round} mode=C_100 phase=after-stop reason=feedback" in reply)
            assertTrue(reply, "possibleOverlap=true ignoredRequests=2 " in reply)
            assertTrue(reply, "TTS{init=0 stop=0 pcm=1 nonzero=1 " in reply)
            assertTrue(controller.arm(CarMicExperiment.C_100))
        }
    }

    @Test
    fun c100DropsPartialFrameOnMicEndAndDoesNotCountItAsRecognition() {
        LiveMicRound().use { round ->
            val writer = round.startWithPcm(packets = 1)
            round.controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
            val pending = round.checkStopped(writer, "recognition-end", valid = false)
            assertEquals(0, round.voice.size())
            assertEquals("interruption", pending.questions.single().key)
            assertTrue(round.controller.observations.answer(pending.round, 0, "voice_ended"))
        }
    }

    @Test
    fun c100RevokedDuringPreflightDoesNotOpenOrReuseTheTicket() {
        LiveMicRound().use { round ->
            val controller = round.controller
            round.duringPreflight = { controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END) }
            assertTrue(controller.arm(CarMicExperiment.C_100))
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertEquals(1, round.logs.count { "entry=0x10024 accepted=false reason=revoked" in it })
            assertNull(round.loop.peer.next(100))
            assertEquals(0, round.voice.size())
            assertTrue(controller.statusText(), "armed=none active=none" in controller.statusText())
        }
    }

    @Test
    fun c100RejectsOpusOnlyWithoutOpeningAnInputStream() {
        LiveMicRound(formats100 = 0x20000000L).use { round ->
            assertTrue(round.controller.arm(CarMicExperiment.C_100))
            round.controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertTrue(round.logs.toString(), round.logs.any { "mode=C_100 valid=false reason=UNSUPPORTED" in it })
            assertNull(round.loop.peer.next(100))
            assertEquals(0, round.voice.size())
        }
    }

    @Test
    fun c100VoiceOpenFailureDoesNotSendSetupOrTeardownOrBlockTheConnection() {
        LiveMicRound(failVoiceOpen = true).use { round ->
            val controller = round.controller
            assertTrue(controller.arm(CarMicExperiment.C_100))
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertTrue(round.finished.await(2, TimeUnit.SECONDS))
            assertNull(round.loop.peer.next(100))
            assertEquals(0, round.voice.size())
            assertFalse(round.mutex.isInputBusy())
            assertTrue(controller.statusText(), "active=none blocked=none" in controller.statusText())
            val result = round.logs.single { "MIC_RESULT" in it }
            assertTrue(result, "mode=C_100 valid=false reason=setup-voice-unavailable releaseWarning=false" in result)
            val pending = checkNotNull(controller.observations.pending)
            assertTrue(controller.observations.answer(pending.round, 0, "skipped"))
            assertTrue(controller.arm(CarMicExperiment.C_100))
        }
    }

    @Test
    fun sessionMicChecksBuildFormalSessionAndPcmBeforeEnabling() {
        var supported = false
        val gate = CarMicExperimentGate(buildSupported = { supported })
        LiveMicRound(gate = gate).use { round ->
            val controller = round.controller
            round.assertEnableRejected("unsupported-build")
            supported = true
            round.assertEnableRejected("no-carlife", target = null)
            round.connectionReady = false
            round.assertEnableRejected("connection-not-ready")
            round.connectionReady = true
            round.bindingAvailable = false
            round.assertEnableRejected("no-binding")
            round.bindingAvailable = true
            val record = field(AirPlayClient::class.java, "recordAccepted")
            record.set(round.client, false)
            round.assertEnableRejected("no-session")
            record.set(round.client, true)
            round.network = null
            round.assertEnableRejected("no-network")
            round.network = testNetwork()
            round.assertEnableRejected("network-mismatch")
            round.network = round.binding.network
            round.callBusy.set(true)
            round.assertEnableRejected("call-busy")
            round.callBusy.set(false)
            val lease = checkNotNull(round.mutex.tryAcquirePlayback())
            round.assertEnableRejected("BUSY")
            assertTrue(round.mutex.releasePlayback(lease))
            round.assertSessionOff()
            assertTrue(controller.enableSessionMic())
            assertEquals("CAR-MIC: MIC_SESSION enabled=true mode=C_100", round.logs.last())
            controller.stopAll("user-stop")
            assertEquals("CAR-MIC: MIC_SESSION enabled=false reason=user-stop", round.logs.last())
            CarLifeChannelConnector(connect = { Socket() }).use { connector ->
                round.session = videoSession(connector)
                assertTrue(connector.closeChannel(CarLifeChannel.VOICE, connector.socket(CarLifeChannel.VOICE)!!))
                round.assertEnableRejected("no-voice")
                assertTrue(connector.closeChannel(CarLifeChannel.COMMAND, connector.socket(CarLifeChannel.COMMAND)!!))
                round.assertEnableRejected("no-command")
                round.assertSessionOff()
            }
        }
        LiveMicRound(formats100 = 0x20000000L).use { round ->
            round.assertEnableRejected("UNSUPPORTED")
            round.assertSessionOff()
        }
    }

    @Test
    fun sessionMicRejectsChangesDuringPreflightAndRemovesTheNewCallWatch() {
        LiveMicRound().use { round ->
            round.duringPreflight = { round.binding = NetworkBinding.Bound(round.binding.network, Any()) }
            round.assertEnableRejected("binding-changed")
            round.duringPreflight = { round.controller.stopAll("user-stop") }
            round.assertEnableRejected("revoked")
            round.duringPreflight = {}
            round.onCallCheck = { if (round.busyListeners.isNotEmpty()) round.callBusy.set(true) }
            round.assertEnableRejected("call-busy")
            round.onCallCheck = {}
            round.callBusy.set(false)
            val lease = checkNotNull(round.mutex.tryAcquireInput { false })
            round.assertEnableRejected("input-busy")
            assertTrue(round.mutex.releaseInput(lease))
            round.assertSessionOff()
            assertTrue(round.controller.enableSessionMic())
        }
    }

    @Test
    fun sessionMicAndExperimentsCannotTakeOverEachOthersAuthorization() {
        var now = 0L
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { now })
        LiveMicRound(gate = gate).use { round ->
            val controller = round.controller
            assertTrue(controller.arm(CarMicExperiment.C_100))
            round.assertEnableRejected("in-progress")
            assertEquals(CarMicExperiment.C_100, gate.armedMode())
            controller.leaveExperimentPage()
            assertFalse(controller.inProgress())
            assertTrue(controller.arm(CarMicExperiment.A1))
            now += CarMicExperimentGate.TTL_MS
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(round.permissionHints.isEmpty())
            controller.expireAuthorization()
            val pending = checkNotNull(controller.observations.pending)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(round.permissionHints.isEmpty())
            round.assertEnableRejected("feedback-pending")
            assertTrue(controller.observations.answer(pending.round, 0, "skipped"))
            assertTrue(controller.enableSessionMic())
            assertFalse(controller.arm(CarMicExperiment.C_100))
            assertFalse(controller.arm(CarMicExperiment.A1))
            assertFalse(controller.startImmediate(MicInputRoute.SHARED_100))
            now += CarMicExperimentGate.TTL_MS
            controller.expireAuthorization()
            controller.leaveExperimentPage()
            assertTrue(controller.sessionMicEnabled())
            assertTrue(controller.inProgress())
            assertFalse(controller.sessionMicCapturing())
            assertNull(gate.ticket())
            assertNull(controller.observations.pending)
            assertFalse(round.mutex.isInputBusy())
            controller.stopAll("user-stop")
            round.assertSessionOff()
            assertTrue(controller.arm(CarMicExperiment.C_100))
        }
    }

    @Test
    fun sessionMicCallWhileIdleRevokesOnlyTheMatchingAuthorization() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            val first = round.busyListeners.single()
            first()
            assertFalse(controller.sessionMicEnabled())
            first()
            round.assertSessionOff()
            assertEquals(listOf(first), round.removedListeners)

            assertTrue(controller.enableSessionMic())
            val second = round.busyListeners.single()
            first()
            assertTrue(controller.sessionMicEnabled())
            assertEquals(listOf(second), round.busyListeners)
            assertEquals(listOf(first), round.removedListeners)
            controller.stopAll("user-stop")
            second()
            round.assertSessionOff()
            assertEquals(listOf(first, second), round.removedListeners)
        }
    }

    @Test
    fun sessionMicRejectsFailedOrAlreadyBusyCallWatchAndUnregistersIt() {
        LiveMicRound().use { round ->
            val controller = round.controller
            round.failCallWatch = true
            round.assertEnableRejected("call-monitor-unavailable")
            round.assertSessionOff()
            assertTrue(round.removedListeners.isEmpty())

            round.failCallWatch = false
            round.busyOnWatch = true
            round.assertEnableRejected("call-interrupted")
            round.assertSessionOff()
            val aborted = round.removedListeners.single()

            round.busyOnWatch = false
            assertTrue(controller.enableSessionMic())
            val current = round.busyListeners.single()
            aborted()
            assertTrue(controller.sessionMicEnabled())
            current()
            round.assertSessionOff()
            assertEquals(listOf(aborted, current), round.removedListeners)
        }
    }

    @Test
    fun sessionMicStartsOncePerFreshRequestAndReleasesBetweenTwoRoundsWithoutQuestions() {
        LiveMicRound().use { round ->
            val controller = round.controller
            val stale = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertTrue(controller.enableSessionMic())
            val onCall = round.busyListeners.single()
            round.assertEnableRejected("in-progress")
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_PREPARE)
            assertFalse(controller.sessionMicCapturing())
            assertFalse(controller.sessionMicStopping())
            assertFalse(round.mutex.isInputBusy())
            assertEquals(0, round.voice.size())
            for ((index, reason) in listOf("voice-exit", "recognition-end").withIndex()) {
                val writer = round.triggerWithPcm(packets = 2)
                assertTrue(controller.sessionMicCapturing())
                assertFalse(controller.sessionMicStopping())
                assertTrue(round.mutex.isInputBusy())
                controller.leaveExperimentPage()
                assertTrue(controller.sessionMicCapturing())
                controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
                if (reason == "voice-exit") {
                    controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))
                } else {
                    controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
                }
                val teardown = round.nextTeardown(writer)
                assertFalse(controller.sessionMicCapturing())
                assertTrue(controller.sessionMicStopping())
                assertTrue(controller.inProgress())
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = stale)
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
                assertTrue(round.permissionHints.isEmpty())
                assertEquals(index, round.logs.count { "phase=after-stop" in it })
                teardown.respond(200)
                assertTrue(round.logs.toString(), round.finished.await(6, TimeUnit.SECONDS))
                assertTrue(controller.sessionMicEnabled())
                assertTrue(controller.inProgress())
                assertFalse(controller.sessionMicCapturing())
                assertFalse(controller.sessionMicStopping())
                assertFalse(controller.releaseWarning())
                assertEquals(listOf(onCall), round.busyListeners)
                assertTrue(round.removedListeners.isEmpty())
                assertFalse(round.mutex.isInputBusy())
                assertNull(controller.observations.pending)
                assertNull("释放前的重复请求不能排队重放", round.loop.peer.next(100))
                assertEquals((index + 1) * (12 + 1040), round.voice.size())
                val results = round.logs.filter { "MIC_RESULT" in it }
                assertEquals(index + 1, results.size)
                val result = results.last()
                assertTrue(result, "mode=C_100 valid=true reason=$reason releaseWarning=false" in result && "session=true" in result)
            }
            assertEquals(2, round.logs.count { "MIC_END" in it && "remoteRelease=ok observeComplete=true" in it })
            assertEquals(2, round.logs.count { "mode=C_100 entry=0x10024 accepted=true" in it })
            assertEquals(2, round.logs.count { "entry=0x10024 accepted=false reason=release-pending" in it })
            val reply = round.logs.single { "MIC_REPLY_AUDIO" in it && "phase=after-stop" in it }
            assertTrue(reply, "mode=C_100 phase=after-stop reason=next" in reply)
            assertTrue(reply, "possibleOverlap=true ignoredRequests=1 " in reply)
            onCall()
            round.assertSessionOff()
            assertEquals(listOf(onCall), round.removedListeners)
        }
    }

    @Test
    fun sessionMicDoesNotAcceptARequestAlreadyWaitingWhenPermissionIsPublished() {
        LiveMicRound(clock = { 0L }).use { round ->
            val controller = round.controller
            val checking = CountDownLatch(1)
            val arrived = CountDownLatch(1)
            val handled = CountDownLatch(1)
            val request =
                thread(isDaemon = true, name = "recognition-before-enable") {
                    if (checking.await(2, TimeUnit.SECONDS)) {
                        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
                        handled.countDown()
                    }
                }
            round.onClockRead = { if (Thread.currentThread() === request) arrived.countDown() }
            round.onCallCheck = {
                // 监听已安装，控制器正持锁做最后一次通话检查，还未发布新授权。
                if (round.busyListeners.isNotEmpty()) {
                    round.onCallCheck = {}
                    checking.countDown()
                    assertTrue("旧请求应先进入识别处理", arrived.await(2, TimeUnit.SECONDS))
                    assertFalse(controller.sessionMicEnabled())
                }
            }
            assertTrue(controller.enableSessionMic())
            assertTrue(handled.await(2, TimeUnit.SECONDS))
            round.callBusy.set(true)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(round.permissionHints.isEmpty())
            assertTrue(controller.sessionMicEnabled())
            assertFalse(controller.sessionMicCapturing())
            assertFalse(round.mutex.isInputBusy())
            assertNull(round.loop.peer.next(100))
            assertNull(controller.observations.pending)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertFalse(controller.sessionMicEnabled())
            assertTrue(round.logs.any { "MIC_SESSION enabled=false reason=call-busy" in it })
        }
    }

    @Test
    fun recognitionEndedWhileWaitingForPermissionCannotSuppressTheNextRound() {
        LiveMicRound(clock = { 0L }).use { round ->
            val controller = round.controller
            round.onClockRead = {
                round.onClockRead = {}
                assertTrue(controller.enableSessionMic())
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            }
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(controller.sessionMicEnabled())
            round.callBusy.set(true)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertFalse(controller.sessionMicEnabled())
            assertTrue(round.logs.any { "MIC_SESSION enabled=false reason=call-busy" in it })
            assertTrue(round.permissionHints.isEmpty())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun sessionMicTracksTheBindingEvenWhenAndroidReusesTheNetwork() {
        LiveMicRound().use { round ->
            val controller = round.controller
            val lost = round.binding
            assertTrue(controller.enableSessionMic())
            lost.invalidate()
            controller.onNetworkLost(lost)
            round.assertSessionOff()
            round.assertEnableRejected("binding-invalid")

            round.binding = NetworkBinding.Bound(lost.network, Any())
            assertTrue(controller.enableSessionMic())
            controller.onNetworkLost(lost)
            assertTrue(controller.sessionMicEnabled())
            assertEquals(1, round.busyListeners.size)
            round.binding = NetworkBinding.Bound(lost.network, Any())
            round.assertSessionOffAfterTrigger()
        }
    }

    @Test
    fun sessionMicIsBoundToTheOriginalNetworkCarLifeClientAndEpoch() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.binding = NetworkBinding.Bound(testNetwork(), Any())
            round.network = round.binding.network
            round.assertSessionOffAfterTrigger()
            CarLifeChannelConnector(connect = { Socket() }).use { connector ->
                assertTrue(controller.enableSessionMic())
                val original = round.session
                round.session = videoSession(connector, round.cipher)
                round.assertSessionOffAfterTrigger()
                round.assertEnableRejected("session-changed", target = original)
                LoopbackClient(recordAccepted = true).use { other ->
                    assertTrue(controller.enableSessionMic())
                    controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = original)
                    assertTrue(controller.sessionMicEnabled())
                    assertFalse(controller.sessionMicCapturing())
                    assertNull(round.loop.peer.next(100))
                    assertEquals(round.client.connectionGeneration, other.client.connectionGeneration)
                    round.client = other.client
                    round.assertSessionOffAfterTrigger()
                    assertNull(other.peer.next(100))
                    round.client = round.loop.client
                }
                assertTrue(controller.enableSessionMic())
                val epoch = round.client.connectionGeneration
                round.client.close()
                assertTrue(round.client.reconnect())
                field(AirPlayClient::class.java, "recordAccepted").set(round.client, true)
                assertNotEquals(epoch, round.client.connectionGeneration)
                round.assertSessionOffAfterTrigger()
                assertTrue(controller.enableSessionMic())
                controller.resetForNewSession()
                round.assertSessionOff()
                assertTrue(controller.enableSessionMic())
                round.client.close()
                controller.onAirPlayConnectionRetired()
                round.assertSessionOff()
                round.assertEnableRejected("not-current")
            }
        }
    }

    @Test
    fun sessionMicCannotUseAnOldTriggerAfterRevocationDuringPreflight() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.duringPreflight = {
                round.duringPreflight = {}
                controller.stopAll("user-stop")
                assertTrue(controller.enableSessionMic())
            }
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertTrue(controller.sessionMicEnabled())
            assertFalse(controller.sessionMicCapturing())
            assertNull(round.loop.peer.next(100))
            round.callBusy.set(true)
            round.assertSessionOffAfterTrigger()
            round.callBusy.set(false)
            round.assertSessionOff()
        }
    }

    @Test
    fun sessionMicLateSuccessfulReleaseCannotUndoAnExplicitStop() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            val writer = round.triggerWithPcm(packets = 2)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
            val teardown = round.nextTeardown(writer)
            val stopping = CopyOnWriteArrayList<Boolean>()
            round.onMicChanged = { stopping += controller.sessionMicStopping() }
            controller.stopAll("user-stop")
            assertFalse(controller.sessionMicEnabled())
            assertTrue(controller.sessionMicStopping())
            assertFalse(controller.sessionMicCapturing())
            round.assertEnableRejected("in-progress")
            teardown.respond(200)
            assertTrue(round.finished.await(6, TimeUnit.SECONDS))
            assertEquals(listOf(true, false), stopping)
            assertFalse(controller.releaseWarning())
            assertFalse(round.mutex.isInputBusy())
            round.assertSessionOff()
        }
    }

    @Test
    fun sessionMicWarnsOnLateTeardownFailureAfterUserStopUntilTheConnectionChanges() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            val writer = round.triggerWithPcm(packets = 2)
            controller.stopAll("user-stop")
            assertTrue(controller.sessionMicStopping())
            assertFalse(controller.sessionMicCapturing())
            val teardown = round.nextTeardown(writer)
            assertFalse(controller.sessionMicEnabled())
            assertFalse(controller.releaseWarning())
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(round.permissionHints.isEmpty())
            teardown.respond(500)
            assertTrue(round.finished.await(6, TimeUnit.SECONDS))
            assertTrue(controller.releaseWarning())
            round.assertSessionOff()
            assertTrue(round.mutex.isInputBusy())
            round.assertEnableRejected("blocked")
            controller.resetForNewSession()
            assertTrue(controller.releaseWarning())
            round.assertEnableRejected("blocked")
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = round.session)
            assertTrue(round.permissionHints.isEmpty())

            LoopbackClient(recordAccepted = true).use { next ->
                round.client = next.client
                controller.onAirPlayConnectionRetired()
                assertFalse(controller.releaseWarning())
                assertFalse(round.mutex.isInputBusy())
                assertFalse(controller.sessionMicEnabled())
                assertTrue(controller.enableSessionMic())
                assertNull(next.peer.next(100))
            }
        }
    }

    @Test
    fun sessionMicRevokesOnAnIncompleteFrameOrUnconfirmedRelease() {
        for (status in listOf(200, 500)) {
            LiveMicRound().use { round ->
                val controller = round.controller
                assertTrue(controller.enableSessionMic())
                val writer = round.triggerWithPcm(packets = if (status == 200) 1 else 2)
                controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
                round.nextTeardown(writer).respond(status)
                assertTrue(round.finished.await(6, TimeUnit.SECONDS))
                round.assertSessionOff()
                assertTrue(round.logs.single { "MIC_RESULT" in it }.contains("valid=false"))
                assertEquals(status != 200, controller.releaseWarning())
                if (status == 200) {
                    assertEquals(0, round.voice.size())
                    assertFalse(round.mutex.isInputBusy())
                    assertTrue(controller.enableSessionMic())
                } else {
                    assertEquals(12 + 1040, round.voice.size())
                    assertTrue("blocked=RELEASE_UNKNOWN" in controller.statusText())
                    assertTrue(round.mutex.isInputBusy())
                    round.assertEnableRejected("blocked")
                    round.client.close()
                    controller.onAirPlayConnectionRetired()
                    assertFalse(controller.releaseWarning())
                    assertFalse(round.mutex.isInputBusy())
                }
            }
        }
    }

    @Test
    fun voiceKeyRequiresContinuousPermissionAndTheOriginalAirPlayClientAndEpoch() {
        LiveMicRound().use { round ->
            val controller = round.controller
            round.pressVoiceKey(1)
            assertTrue(controller.arm(CarMicExperiment.C_100))
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertTrue("armed=C_100" in controller.statusText())
            controller.leaveExperimentPage()

            assertTrue(controller.enableSessionMic())
            val epoch = round.client.connectionGeneration
            LoopbackClient(recordAccepted = true).use { other ->
                assertEquals(epoch, other.client.connectionGeneration)
                controller.onVoiceKey(other.client, epoch, 3)
                controller.onVoiceKey(round.client, epoch - 1, 4)
                round.flushVoiceKeys()
                assertEquals(0, round.touch.size())
                assertNull(other.peer.next(100))
            }
            assertTrue(controller.sessionMicEnabled())
            round.callBusy.set(true)
            round.pressVoiceKey(5)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertFalse(controller.sessionMicEnabled())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun voiceKeySendsOneStartAndOnlyRecognitionOpensInput() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(1)
            round.pressVoiceKey(2)
            assertEquals(0, round.touch.size())
            round.flushVoiceKeys()
            round.pressVoiceKey(3)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            val lateTimeout = round.voiceKeyTimeouts.single()
            assertFalse(controller.sessionMicCapturing())
            assertFalse(round.mutex.isInputBusy())
            assertEquals(0, round.voice.size())

            // triggerWithPcm 先检查没有 RTSP 请求，再由当前 CarLife 会话送入 0x10024。
            val writer = round.triggerWithPcm(packets = 2)
            assertTrue(controller.sessionMicCapturing())
            assertTrue(round.logs.any { "MIC_KEY sequence=1 result=request" in it })
            round.pressVoiceKey(4)
            round.flushVoiceKeys()
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
            val teardown = round.nextTeardown(writer)
            assertTrue(controller.sessionMicStopping())
            round.pressVoiceKey(5)
            round.flushVoiceKeys()
            teardown.respond(200)
            assertTrue(round.finished.await(6, TimeUnit.SECONDS))
            assertEquals(0, round.touch.size())

            round.pressVoiceKey(6)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            lateTimeout()
            round.pressVoiceKey(7)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun voiceKeyTimeoutDoesNotRetryOrOpenInputAndAllowsANewPress() {
        LiveMicRound().use { round ->
            assertTrue(round.controller.enableSessionMic())
            round.pressVoiceKey(1)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            round.voiceKeyTimeouts.single().invoke()
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertTrue(round.logs.any { "MIC_KEY sequence=1 result=timeout" in it })
            assertTrue(round.controller.sessionMicEnabled())
            assertFalse(round.mutex.isInputBusy())
            assertNull(round.loop.peer.next(100))
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    @Test
    fun expiredVoiceKeyAllowsANewPressBeforeItsLateTimeoutCallback() {
        var now = 0L
        LiveMicRound(clock = { now }).use { round ->
            assertTrue(round.controller.enableSessionMic())
            round.pressVoiceKey(1)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            val lateTimeout = round.voiceKeyTimeouts.single()

            now += 2_001
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            lateTimeout()
            round.pressVoiceKey(3)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertEquals(2, round.voiceKeyTimeouts.size)
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun delayedVoiceKeyWriteExpiresAtTwoSecondsEvenWhenTheTimerHasNotRun() {
        var now = 0L
        LiveMicRound(clock = { now }).use { round ->
            assertTrue(round.controller.enableSessionMic())
            round.pressVoiceKey(1)
            now += 2_000
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            round.pressVoiceKey(2)
            now += 1_999
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    @Test
    fun voiceKeyHonorsCarLifeVoiceReportedBeforePermissionUntilModuleExitOrMicEnd() {
        for (end in listOf(CarLifeProtocol.MD_MODULE_STATUS, CarLifeProtocol.MD_MIC_END)) {
            LiveMicRound().use { round ->
                val controller = round.controller
                controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), round.session)
                assertTrue(controller.enableSessionMic())
                round.pressVoiceKey(1)
                round.flushVoiceKeys()
                assertEquals(0, round.touch.size())

                val modules = if (end == CarLifeProtocol.MD_MODULE_STATUS) listOf(CarLifeProtocol.ModuleStatus(4, 0)) else emptyList()
                controller.onVoiceCommand(end, modules, round.session)
                round.pressVoiceKey(2)
                round.flushVoiceKeys()
                round.assertSingleVoiceKey()
                assertNull(round.loop.peer.next(100))
            }
        }
    }

    @Test
    fun lateModuleExitAfterMicEndDoesNotCancelANewQueuedVoiceKey() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), round.session)
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END, source = round.session)
            round.pressVoiceKey(1)
            assertEquals(1, round.voiceKeys.size)
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)), round.session)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
            assertFalse(controller.sessionMicCapturing())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun voiceKeyDoesNotInheritCarLifeVoiceOccupancyAfterSessionReset() {
        LiveMicRound().use { round ->
            val controller = round.controller
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)), round.session)
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(1)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())

            controller.resetForNewSession()
            assertFalse(controller.sessionMicEnabled())
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    @Test
    fun voiceKeyYieldsToActiveCarLifeVoiceAndType100Playback() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 1)))
            round.pressVoiceKey(1)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            controller.onVoiceCommand(CarLifeProtocol.MD_MODULE_STATUS, listOf(CarLifeProtocol.ModuleStatus(4, 0)))

            round.pressVoiceKey(2)
            assertEquals(1, round.voiceKeys.size)
            val playback = checkNotNull(round.mutex.tryAcquirePlayback())
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertTrue(round.mutex.releasePlayback(playback))
            round.pressVoiceKey(3)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    @Test
    fun queuedVoiceKeyCannotUseANewPermissionOrInterruptACall() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(1)
            assertEquals(1, round.voiceKeys.size)
            controller.stopAll("user-stop")
            assertTrue(controller.enableSessionMic())
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            round.pressVoiceKey(2)
            assertEquals(1, round.voiceKeys.size)
            round.callBusy.set(true)
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            assertFalse(controller.sessionMicEnabled())
            assertNull(round.loop.peer.next(100))
        }
    }

    @Test
    fun voiceKeyWaitingForTouchSocketCannotSurviveStopAndReenable() {
        LiveMicRound(clock = { 0L }).use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(1)
            val send = round.voiceKeys.removeFirst()
            val finished = CountDownLatch(1)
            synchronized(round.touchSocket) {
                val writer =
                    thread(isDaemon = true, name = "waiting-voice-key") {
                        send()
                        finished.countDown()
                    }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (writer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(2)
                assertEquals(Thread.State.BLOCKED, writer.state)
                val reenabled = CountDownLatch(1)
                thread(isDaemon = true, name = "renew-mic-permission") {
                    controller.stopAll("user-stop")
                    if (controller.enableSessionMic()) reenabled.countDown()
                }
                assertTrue("撤销和重新授权不能等待 TOUCH 写锁", reenabled.await(1, TimeUnit.SECONDS))
            }
            assertTrue(finished.await(1, TimeUnit.SECONDS))
            assertEquals(0, round.touch.size())
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    @Test
    fun queuedVoiceKeyIsDiscardedEvenAfterScreenRecognitionFinishes() {
        LiveMicRound().use { round ->
            val controller = round.controller
            assertTrue(controller.enableSessionMic())
            round.pressVoiceKey(1)
            assertEquals(1, round.voiceKeys.size)
            val writer = round.triggerWithPcm(packets = 2)
            assertTrue(round.logs.any { "MIC_KEY sequence=1 result=cancelled reason=recognition-first" in it })
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_END)
            round.nextTeardown(writer).respond(200)
            assertTrue(round.finished.await(6, TimeUnit.SECONDS))
            assertTrue(controller.sessionMicEnabled())
            round.flushVoiceKeys()
            assertEquals(0, round.touch.size())
            round.pressVoiceKey(2)
            round.flushVoiceKeys()
            round.assertSingleVoiceKey()
        }
    }

    private inner class LiveMicRound(
        formats100: Long = 0x40L,
        failVoiceOpen: Boolean = false,
        gate: CarMicExperimentGate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L }),
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
    ) : Closeable {
        val loop = LoopbackClient(recordAccepted = true, formats100 = formats100)
        var client = loop.client
        var network: Network? = testNetwork()
        var binding = NetworkBinding.Bound(checkNotNull(network), Any())
        var bindingAvailable = true
        var connectionReady = true
        val callBusy = AtomicBoolean()
        val busyListeners = CopyOnWriteArrayList<() -> Unit>()
        val removedListeners = CopyOnWriteArrayList<() -> Unit>()
        var failCallWatch = false
        var busyOnWatch = false
        var onCallCheck: () -> Unit = {}
        var onClockRead: () -> Unit = {}
        var onMicChanged: () -> Unit = {}
        val logs = CopyOnWriteArrayList<String>()
        val permissionHints = CopyOnWriteArrayList<CarLifeSession>()
        val voice = ByteArrayOutputStream()
        val touch = ByteArrayOutputStream()
        val voiceKeys = ArrayDeque<() -> Unit>()
        val voiceKeyTimeouts = mutableListOf<() -> Unit>()
        val cipher = CarLifePayloadCipher(ByteArray(16) { it.toByte() })
        var duringPreflight: () -> Unit = {}
        var onVoiceExit: () -> Unit = {}
        private val voiceSocket =
            object : Socket() {
                override fun getOutputStream(): ByteArrayOutputStream {
                    if (failVoiceOpen) throw IOException("VOICE closed")
                    return voice
                }
            }
        val touchSocket =
            object : Socket() {
                override fun getOutputStream() = touch
            }
        private val connector =
            CarLifeChannelConnector(
                connect = {
                    when (it) {
                        CarLifeChannel.VOICE.port -> voiceSocket
                        CarLifeChannel.TOUCH.port -> touchSocket
                        else -> Socket()
                    }
                },
            )
        var session = videoSession(connector, cipher)
        private val secret = ByteArray(32) { (it * 3).toByte() }
        val mutex = MicType100Mutex()
        var finished = CountDownLatch(1)
            private set
        val controller =
            newController(
                log = { line ->
                    logs += line
                    if ("VOICE_MODULE exit active=C_100" in line) onVoiceExit()
                },
                client = { client },
                sharedSecret = { secret },
                network = {
                    duringPreflight()
                    network
                },
                carLife = { session },
                type100Mutex = mutex,
                callBusy = {
                    onCallCheck()
                    callBusy.get()
                },
                nowMs = {
                    onClockRead()
                    clock()
                },
                watchCallMode = ::watchCalls,
                sessionBinding = { binding.takeIf { bindingAvailable } },
                connectionReady = { connectionReady },
                gate = gate,
                opusSupported = { true },
                onSessionMicChanged = { onMicChanged() },
                onMicPermissionNeeded = { permissionHints += it },
                dispatchVoiceKey = { voiceKeys.addLast(it) },
                scheduleVoiceKeyTimeout = { delay, timeout ->
                    assertEquals(2_000L, delay)
                    voiceKeyTimeouts += timeout
                },
                onRunFinished = { mode, _ -> if (mode == CarMicExperiment.C_100) finished.countDown() },
            )

        fun pressVoiceKey(sequence: Long) = controller.onVoiceKey(client, client.connectionGeneration, sequence)

        fun flushVoiceKeys() {
            repeat(voiceKeys.size) { voiceKeys.removeFirst().invoke() }
            assertTrue(voiceKeys.isEmpty())
        }

        fun assertSingleVoiceKey() {
            val wire = touch.toByteArray()
            val (length, kind) = CarLifeProtocol.decodeCommandHeader(wire.copyOfRange(0, 8))
            assertEquals(0x68008, kind)
            assertEquals(8 + length, wire.size)
            assertArrayEquals(byteArrayOf(0x08, 0x21), cipher.decrypt(wire.copyOfRange(8, wire.size)))
            touch.reset()
        }

        private fun watchCalls(onBusy: () -> Unit): (() -> Unit)? {
            if (failCallWatch) return null
            busyListeners += onBusy
            if (busyOnWatch) onBusy()
            return {
                busyListeners.remove(onBusy)
                removedListeners += onBusy
            }
        }

        fun assertEnableRejected(
            reason: String,
            target: CarLifeSession? = session,
        ) {
            val before = logs.size
            val enabled = controller.sessionMicEnabled()
            val listeners = busyListeners.toList()
            assertFalse(controller.enableSessionMic(target))
            assertEquals(enabled, controller.sessionMicEnabled())
            assertEquals(listeners, busyListeners)
            assertEquals(
                listOf("CAR-MIC: MIC_SESSION enabled=$enabled reason=$reason action=enable-rejected"),
                logs.drop(before).filter { "MIC_SESSION" in it },
            )
        }

        fun assertSessionOffAfterTrigger() {
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertSessionOff()
        }

        fun assertSessionOff() {
            assertFalse(controller.sessionMicEnabled())
            assertFalse(controller.sessionMicCapturing())
            assertFalse(controller.sessionMicStopping())
            assertFalse(controller.inProgress())
            assertTrue(busyListeners.isEmpty())
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
            assertNull(controller.observations.pending)
            assertNull(loop.peer.next(100))
        }

        fun startWithPcm(packets: Int): MicVoiceWriter {
            assertTrue(controller.arm(CarMicExperiment.C_100))
            return triggerWithPcm(packets)
        }

        fun triggerWithPcm(packets: Int): MicVoiceWriter {
            loop.peer.reply = {}
            finished = CountDownLatch(1)
            assertNull(loop.peer.next(100))
            controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION, source = session)
            val setup = checkNotNull(loop.peer.next()) { logs.toString() }
            assertEquals("SETUP", setup.method)
            val root = BinaryPlist.parse(setup.body) as Map<*, *>
            val stream = (root["streams"] as List<*>).single() as Map<*, *>
            assertEquals(100L, stream["type"])
            assertEquals("speechRecognition", stream["audioType"])
            assertEquals(true, stream["input"])
            assertEquals(0x40L, stream["audioFormat"])
            assertEquals(480L, stream["spf"])
            val port = (stream["dataPort"] as Long).toInt()
            val key = MicRtpDecoder.deriveInputKey(secret, stream["streamConnectionID"] as Long)
            val writer =
                synchronized(checkNotNull(field(CarLifeSession::class.java, "voiceMicLock").get(session))) {
                    field(CarLifeSession::class.java, "voiceMicWriter").get(session) as MicVoiceWriter
                }
            setup.respond(200, setup.body)
            DatagramSocket().use { udp ->
                val peer = InetAddress.getByName("127.0.0.1")
                for (sequence in 1..packets) {
                    val wire = pcmPacket(key, sequence)
                    udp.send(DatagramPacket(wire, wire.size, peer, port))
                }
            }
            // 等待计数更新后再撤销，避免在 output.write 返回前中止，误判为未成功写入。
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            val expectedFrames = packets * 320 / 512
            while (System.nanoTime() < deadline) {
                if (logs.any { "首个有效 PCM" in it } && writer.sentFrames() == expectedFrames) return writer
                Thread.sleep(5)
            }
            error("未完成收音或写入 ${writer.statsSummary()} $logs")
        }

        fun nextTeardown(writer: MicVoiceWriter): AirPlayRecordLifecycleTest.Request {
            assertFalse(writer.offerPcm(ByteArray(1024)))
            val teardown = checkNotNull(loop.peer.next()) { logs.toString() }
            assertEquals("TEARDOWN", teardown.method)
            assertEquals(mapOf("streams" to listOf(mapOf("type" to 100L))), BinaryPlist.parse(teardown.body))
            assertTrue(writer.awaitStopped(500))
            assertNull(controller.observations.pending)
            assertTrue(mutex.isInputBusy())
            return teardown
        }

        fun checkStopped(
            writer: MicVoiceWriter,
            reason: String,
            valid: Boolean,
        ): CarMicObservation {
            nextTeardown(writer).respond(200)
            assertTrue(finished.await(6, TimeUnit.SECONDS))
            assertFalse(mutex.isInputBusy())
            assertNull(loop.peer.next(100))
            assertEquals(1, logs.count { "mode=C_100 entry=0x10024 accepted=true" in it })
            val rx = logs.single { "MIC_RX" in it }
            assertTrue(rx, "timingOrigin=request srcRate=24000 dstRate=16000" in rx)
            assertTrue(rx, "authenticated=${if (valid) 2 else 1} " in rx)
            val end = logs.single { "MIC_END" in it }
            assertTrue(end, "remoteRelease=ok observeComplete=true" in end && "observePeerPackets=0" in end)
            assertTrue(end, end.substringAfter("observeMs=").substringBefore(' ').toLong() >= 3_000L)
            val pending = checkNotNull(controller.observations.pending) { logs.toString() }
            assertEquals(CarMicExperiment.C_100, pending.mode)
            val result = logs.single { "MIC_RESULT" in it }
            assertTrue(result, "round=${pending.round} mode=C_100 valid=$valid reason=$reason releaseWarning=false" in result)
            return pending
        }

        override fun close() {
            controller.stopAll("cleanup")
            connector.close()
            loop.close()
        }
    }

    private fun pcmPacket(
        key: ByteArray,
        sequence: Int,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(12)
                .put(0x80.toByte())
                .put(100)
                .putShort(sequence.toShort())
                .putInt(sequence * 480)
                .putInt(0x12345678)
                .array()
        val highByte = if (sequence == 1) 0x40 else 0xC0
        val pcm = ByteArray(960) { if (it % 2 == 0) highByte.toByte() else 0 }
        val nonce = AirPlayCrypto.nonce64(sequence.toLong())
        val sealed = AirPlayCrypto.chachaSeal(key, nonce, pcm, header.copyOfRange(4, 12))
        return header + sealed + nonce.copyOfRange(4, 12)
    }

    private fun videoSession(
        connector: CarLifeChannelConnector,
        cipher: CarLifePayloadCipher? = null,
    ): CarLifeSession {
        val session = CarLifeSession(Application(), onAccessUnit = {}, onEnded = {}, log = {})
        connector.connectAll(timeoutMs = 100)
        field(CarLifeSession::class.java, "connector").set(session, connector)
        (field(CarLifeSession::class.java, "running").get(session) as AtomicBoolean).set(true)
        val stateMachine = field(CarLifeSession::class.java, "stateMachine").get(session)
        field(CarLifeStateMachine::class.java, "state").set(stateMachine, CarLifeStateMachine.State.VIDEO_RUNNING)
        field(CarLifeStateMachine::class.java, "payloadCipher").set(stateMachine, cipher)
        return session
    }

    private fun newController(
        logs: MutableList<String> = mutableListOf(),
        log: (String) -> Unit = { logs += it },
        client: () -> AirPlayClient? = { null },
        sharedSecret: () -> ByteArray? = { null },
        network: () -> Network? = { null },
        carLife: () -> CarLifeSession? = { null },
        loadWav: (String) -> ByteArray? = { null },
        type100Mutex: MicType100Mutex = MicType100Mutex(),
        playbackRunning: () -> Boolean = { false },
        callBusy: () -> Boolean = { false },
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        watchCallMode: (onBusy: () -> Unit) -> (() -> Unit)? = { null },
        sessionBinding: () -> NetworkBinding.Bound<Network>? = { null },
        connectionReady: () -> Boolean = { true },
        gate: CarMicExperimentGate = CarMicExperimentGate(buildSupported = { true }, clock = { 0L }),
        opusSupported: () -> Boolean = { false },
        noInputTimeoutMs: Long = CarMicExperimentController.NO_INPUT_TIMEOUT_MS,
        dispatchVoiceKey: (() -> Unit) -> Unit = { it() },
        scheduleVoiceKeyTimeout: (Long, () -> Unit) -> Unit = { _, _ -> },
        onRunFinished: (CarMicExperiment, String) -> Unit = { _, _ -> },
        onSessionMicChanged: () -> Unit = {},
        onMicPermissionNeeded: (CarLifeSession) -> Unit = {},
    ) = CarMicExperimentController(
        log = log,
        client = client,
        sharedSecret = sharedSecret,
        network = network,
        carLife = carLife,
        loadWav = loadWav,
        onInputSetupAttempt = {},
        type100Mutex = type100Mutex,
        isPlayback100Running = playbackRunning,
        callBusy = callBusy,
        nowMs = nowMs,
        watchCallMode = watchCallMode,
        sessionBinding = sessionBinding,
        connectionReady = connectionReady,
        gate = gate,
        opusSupported = opusSupported,
        noInputTimeoutMs = noInputTimeoutMs,
        dispatchVoiceKey = dispatchVoiceKey,
        scheduleVoiceKeyTimeout = scheduleVoiceKeyTimeout,
        onRunFinished = onRunFinished,
        onSessionMicChanged = onSessionMicChanged,
        onMicPermissionNeeded = onMicPermissionNeeded,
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
        formats100: Long = 0x40L,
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
                                "audioInputFormats" to formats100,
                                "audioOutputFormats" to formats100,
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
