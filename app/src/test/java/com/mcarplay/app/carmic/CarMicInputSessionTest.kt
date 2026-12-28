package com.mcarplay.app.carmic

import com.mcarplay.app.airplay.AirPlayCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CarMicInputSessionTest {
    private val secret = ByteArray(32) { (it * 3).toByte() }
    private val connectionId = 777L
    private val inputKey = MicRtpDecoder.deriveInputKey(secret, connectionId)

    @Test
    fun receivesAuthenticatedPcmAndTearsDownAfterStop() {
        val profile = pcm107()
        val port = AtomicInteger()
        val setupLatch = CountDownLatch(1)
        val sinkLatch = CountDownLatch(1)
        val teardownLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val received = AtomicReference<ByteArray>()
        val teardownCount = AtomicInteger()
        val logs = mutableListOf<String>()
        val session =
            CarMicInputSession(
                profile = profile,
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, dataPort, _ ->
                    port.set(dataPort)
                    setupLatch.countDown()
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    teardownCount.incrementAndGet()
                    teardownLatch.countDown()
                    true
                },
                isValid = { true },
                sink = {
                    received.set(it)
                    sinkLatch.countDown()
                },
                log = { synchronized(logs) { logs += it } },
                onFinished = { finished.countDown() },
                observeMs = 50L,
            )
        assertTrue(session.start())
        assertTrue(setupLatch.await(2, TimeUnit.SECONDS))
        sendPacket(port.get(), wire(107, 1, 1L, byteArrayOf(0x01, 0x02, 0x03, 0x04)))
        assertTrue(sinkLatch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0x04, 0x03), received.get())
        session.requestStop("test-stop")
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertTrue(teardownCount.get() == 1)
        val info = session.endInfo
        assertNotNull(info)
        assertEquals("test-stop", info!!.reason)
        assertTrue(info.setupAccepted)
        assertFalse(info.setupUncertain)
        assertEquals("ok", info.remoteRelease)
        assertTrue(info.stats, info.stats.contains("authenticated=1"))
        assertTrue(info.stats, info.stats.contains("samples=2"))
        assertTrue(logs.any { it.contains("MIC_SETUP") })
        assertTrue(logs.any { it.contains("MIC_RX") })
        assertTrue(logs.any { it.contains("MIC_END") })
    }

    @Test
    fun observeWindowCountsExtraRtpButDoesNotDeliverAgain() {
        val profile = pcm107()
        val port = AtomicInteger()
        val setupLatch = CountDownLatch(1)
        val sinkCalls = AtomicInteger()
        val firstSink = CountDownLatch(1)
        val teardownLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = profile,
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, dataPort, _ ->
                    port.set(dataPort)
                    setupLatch.countDown()
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    teardownLatch.countDown()
                    true
                },
                isValid = { true },
                sink = {
                    sinkCalls.incrementAndGet()
                    firstSink.countDown()
                },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 400L,
            )
        assertTrue(session.start())
        assertTrue(setupLatch.await(2, TimeUnit.SECONDS))
        sendPacket(port.get(), wire(107, 1, 1L, byteArrayOf(1, 2)))
        assertTrue(firstSink.await(2, TimeUnit.SECONDS))
        session.requestStop("stop")
        assertTrue(teardownLatch.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)
        sendPacket(port.get(), wire(107, 2, 2L, byteArrayOf(3, 4)))
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(1, sinkCalls.get())
        val info = session.endInfo!!
        assertEquals("ok", info.remoteRelease)
        assertTrue("observePeer=${info.observePeerPackets}", info.observePeerPackets >= 1)
    }

    @Test
    fun clearRejectionSkipsTeardownButUncertainRejectionCompensatesOnce() {
        for (uncertain in listOf(false, true)) {
            val events = mutableListOf<String>()
            val teardownCount = AtomicInteger()
            val finished = CountDownLatch(1)
            val session =
                CarMicInputSession(
                    profile = pcm107(),
                    sharedSecret = secret,
                    connectionId = connectionId,
                    epoch = 5L,
                    peerAddress = InetAddress.getByName("127.0.0.1"),
                    network = null,
                    setup = { _, _, _, _ ->
                        val assessment = MicInputProfileSelector.rejected("http-400", allocated = uncertain)
                        MicInputSetupOutcome("http-400", assessment, 1, uncertain)
                    },
                    teardown = { _, _ ->
                        events += "teardown"
                        teardownCount.incrementAndGet()
                        true
                    },
                    isValid = { true },
                    log = {},
                    onFinished = { finished.countDown() },
                    observeMs = 20L,
                    onCaptureStopped = {
                        events += "stopped"
                        error("stop callback failed")
                    },
                )
            assertTrue(session.start())
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            val info = session.endInfo!!
            assertFalse(info.setupAccepted)
            assertEquals(if (uncertain) listOf("stopped", "teardown") else listOf("stopped"), events)
            assertEquals(if (uncertain) 1 else 0, teardownCount.get())
            assertEquals(if (uncertain) "ok" else "skipped", info.remoteRelease)
            assertEquals(uncertain, info.setupUncertain)
        }
    }

    @Test
    fun captureInvalidSessionStillTearsDownWithReleaseValid() {
        val teardownCount = AtomicInteger()
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ -> MicInputSetupOutcome("200", accepted(), 1, false) },
                teardown = { _, _ ->
                    teardownCount.incrementAndGet()
                    true
                },
                isValid = { false },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 20L,
                releaseValid = { true },
            )
        assertTrue(session.start())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.releaseExpected)
        assertEquals(1, teardownCount.get())
        assertEquals("ok", info.remoteRelease)
        assertTrue(info.observeComplete)
    }

    @Test
    fun replacedConnectionMarksReleaseStaleWithoutSendingTeardown() {
        val teardownCount = AtomicInteger()
        val setupLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ ->
                    setupLatch.countDown()
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    teardownCount.incrementAndGet()
                    true
                },
                isValid = { true },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 20L,
                releaseValid = { false },
            )
        assertTrue(session.start())
        assertTrue(setupLatch.await(2, TimeUnit.SECONDS))
        session.requestStop("stop")
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.releaseExpected)
        assertEquals(0, teardownCount.get())
        assertEquals("stale", info.remoteRelease)
        assertFalse(info.observeComplete)
    }

    @Test
    fun teardownFailureIsReportedAndStillObserved() {
        val setupLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ ->
                    setupLatch.countDown()
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ -> false },
                isValid = { true },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 20L,
            )
        assertTrue(session.start())
        assertTrue(setupLatch.await(2, TimeUnit.SECONDS))
        session.requestStop("stop")
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.releaseExpected)
        assertEquals("failed", info.remoteRelease)
        assertTrue(info.observeComplete)
    }

    @Test
    fun exceptionAfterSetupStillTearsDownAndBoundsRelease() {
        val teardownCount = AtomicInteger()
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ -> MicInputSetupOutcome("200", accepted(), 1, false) },
                teardown = { _, _ ->
                    teardownCount.incrementAndGet()
                    true
                },
                isValid = { true },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 20L,
                decoderFactory = { throw IllegalStateException("decoder-boom") },
            )
        assertTrue(session.start())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.reason, info.reason.contains("error-IllegalStateException"))
        assertTrue(info.releaseExpected)
        assertEquals(1, teardownCount.get())
        assertEquals("ok", info.remoteRelease)
    }

    @Test
    fun zeroObserveWindowIsNotReleaseConfirmation() {
        val setupLatch = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ ->
                    setupLatch.countDown()
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ -> true },
                isValid = { true },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 0L,
            )
        assertTrue(session.start())
        assertTrue(setupLatch.await(2, TimeUnit.SECONDS))
        session.requestStop("stop")
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.releaseExpected)
        assertEquals("ok", info.remoteRelease)
        assertFalse(info.observeComplete)
        assertEquals(0L, info.observeActualMs)
    }

    @Test
    fun packetsQueuedDuringTeardownAreDrainedBeforeObserveWindow() {
        val port = AtomicInteger()
        val teardownEntered = CountDownLatch(1)
        val releaseTeardown = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val sinkCalls = AtomicInteger()
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, dataPort, _ ->
                    port.set(dataPort)
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    teardownEntered.countDown()
                    releaseTeardown.await(2, TimeUnit.SECONDS)
                    true
                },
                isValid = { true },
                sink = { sinkCalls.incrementAndGet() },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 120L,
                maxDurationMs = 0L,
            )
        assertTrue(session.start())
        assertTrue(teardownEntered.await(2, TimeUnit.SECONDS))
        repeat(5) { index ->
            sendPacket(port.get(), wire(107, index + 1, (index + 1).toLong(), byteArrayOf(1, 2)))
        }
        Thread.sleep(50)
        releaseTeardown.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val info = session.endInfo!!
        assertTrue(info.observeDrained >= 5L)
        assertEquals(0L, info.observePeerPackets)
        assertEquals(0, sinkCalls.get())
        assertTrue(info.observeComplete)
    }

    @Test
    fun maxDurationBudgetCoversSetupAndDecoderInitialization() {
        for (delayInSetup in listOf(true, false)) {
            val teardownCount = AtomicInteger()
            val finished = CountDownLatch(1)
            val session =
                CarMicInputSession(
                    profile = pcm107(),
                    sharedSecret = secret,
                    connectionId = connectionId,
                    epoch = 5L,
                    peerAddress = InetAddress.getByName("127.0.0.1"),
                    network = null,
                    setup = { _, _, _, _ ->
                        if (delayInSetup) Thread.sleep(150)
                        MicInputSetupOutcome("200", accepted(), 1, false)
                    },
                    teardown = { _, _ ->
                        teardownCount.incrementAndGet()
                        true
                    },
                    isValid = { true },
                    log = {},
                    onFinished = { finished.countDown() },
                    observeMs = 20L,
                    maxDurationMs = 60L,
                    decoderFactory = {
                        if (!delayInSetup) Thread.sleep(150)
                        PcmMicDecoder(16_000)
                    },
                )
            assertTrue(session.start())
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            val info = session.endInfo!!
            assertEquals("delayInSetup=$delayInSetup ${info.reason}", "max-duration", info.reason)
            assertEquals(1, teardownCount.get())
            assertEquals("ok", info.remoteRelease)
        }
    }

    @Test
    fun stopDuringSetupSkipsDecoderAndReleasesImmediately() {
        val setupEntered = CountDownLatch(1)
        val releaseSetup = CountDownLatch(1)
        val events = mutableListOf<String>()
        val decoderCalls = AtomicInteger()
        val teardownCount = AtomicInteger()
        val finished = CountDownLatch(1)
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ ->
                    setupEntered.countDown()
                    releaseSetup.await(2, TimeUnit.SECONDS)
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    events += "teardown"
                    teardownCount.incrementAndGet()
                    true
                },
                isValid = { true },
                log = { if ("停止请求" in it) events += "stop-log" },
                onFinished = { finished.countDown() },
                observeMs = 20L,
                maxDurationMs = 5_000L,
                decoderFactory = {
                    decoderCalls.incrementAndGet()
                    PcmMicDecoder(16_000)
                },
                onCaptureStopped = { events += "stopped" },
            )
        assertTrue(session.start())
        assertTrue(setupEntered.await(2, TimeUnit.SECONDS))
        session.requestStop("user-stop")
        session.requestStop("duplicate")
        assertEquals(listOf("stopped", "stop-log"), events)
        releaseSetup.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("stopped", "stop-log", "teardown"), events)
        assertEquals(0, decoderCalls.get())
        assertEquals(1, teardownCount.get())
        val info = session.endInfo!!
        assertEquals("user-stop", info.reason)
        assertEquals("ok", info.remoteRelease)
        assertTrue(info.observeComplete)
    }

    @Test
    fun decoderCloseDoesNotDelayTeardownOrFinishCallback() {
        val decoderCreated = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val teardownEntered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val decoder =
            object : MicDecoder {
                override val outputRateHz: Int = 16_000

                override fun decode(payload: ByteArray): ByteArray = payload

                override fun close() {
                    closeEntered.countDown()
                    releaseClose.await(2, TimeUnit.SECONDS)
                }
            }
        val session =
            CarMicInputSession(
                profile = pcm107(),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, _, _ -> MicInputSetupOutcome("200", accepted(), 1, false) },
                teardown = { _, _ ->
                    teardownEntered.countDown()
                    true
                },
                isValid = { true },
                log = {},
                onFinished = { finished.countDown() },
                observeMs = 20L,
                decoderFactory = {
                    decoderCreated.countDown()
                    decoder
                },
            )
        try {
            assertTrue(session.start())
            assertTrue(decoderCreated.await(2, TimeUnit.SECONDS))
            session.requestStop("user-stop")
            assertTrue("TEARDOWN must not wait for decoder.close()", teardownEntered.await(1, TimeUnit.SECONDS))
            assertTrue("controller callback must not wait for decoder.close()", finished.await(1, TimeUnit.SECONDS))
            assertTrue(closeEntered.await(1, TimeUnit.SECONDS))
        } finally {
            releaseClose.countDown()
        }
    }

    @Test
    fun noValidPcmReasonDistinguishesAuthDecodeAndEmptyOutput() {
        val cases =
            listOf(
                Triple<String, () -> MicDecoder, Boolean>(
                    "DECODE_FAILED",
                    {
                        object : MicDecoder {
                            override val outputRateHz: Int = 16_000

                            override fun decode(payload: ByteArray): ByteArray = error("decode-boom")

                            override fun close() = Unit
                        }
                    },
                    true,
                ),
                Triple<String, () -> MicDecoder, Boolean>(
                    "NO_PCM",
                    {
                        object : MicDecoder {
                            override val outputRateHz: Int = 16_000

                            override fun decode(payload: ByteArray): ByteArray = ByteArray(0)

                            override fun close() = Unit
                        }
                    },
                    true,
                ),
                Triple<String, () -> MicDecoder, Boolean>(
                    "NO_RTP",
                    { PcmMicDecoder(16_000) },
                    false,
                ),
            )
        for ((expectedReason, decoderFactory, sendOne) in cases) {
            val port = AtomicInteger()
            val setupDone = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val session =
                CarMicInputSession(
                    profile = pcm107(),
                    sharedSecret = secret,
                    connectionId = connectionId,
                    epoch = 5L,
                    peerAddress = InetAddress.getByName("127.0.0.1"),
                    network = null,
                    setup = { _, _, dataPort, _ ->
                        port.set(dataPort)
                        setupDone.countDown()
                        MicInputSetupOutcome("200", accepted(), 1, false)
                    },
                    teardown = { _, _ -> true },
                    isValid = { true },
                    log = {},
                    onFinished = { finished.countDown() },
                    maxDurationMs = 5_000L,
                    firstPcmTimeoutMs = 120L,
                    observeMs = 20L,
                    decoderFactory = { decoderFactory() },
                )
            assertTrue(session.start())
            assertTrue(setupDone.await(2, TimeUnit.SECONDS))
            if (sendOne) {
                sendPacket(port.get(), wire(107, 1, 1L, byteArrayOf(1, 2, 3, 4)))
            }
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            val info = session.endInfo!!
            assertEquals(expectedReason, info.reason)
            if (sendOne) {
                assertTrue(info.stats, info.stats.contains("authenticated=1"))
            } else {
                assertTrue(info.stats, info.stats.contains("datagrams=0"))
            }
        }
    }

    @Test
    fun requestTimeIncludesSetupAndDefaultTimeBeginsAtReceive() {
        for (request in listOf(0L, null)) {
            val result = timedInput(1_499L, 2_000L, 2_499L, 3_000L, 3_499L, requestedAtMs = request)
            assertEquals("done", result.info.reason)
            assertEquals(5, result.deliveries)
            assertEquals(1_600L, result.info.decodedSamples)
            assertEquals(if (request == null) 999L else 1_499L, result.info.firstPcmMs)
            val origin = if (request == null) "receive" else "request"
            assertTrue(result.info.stats, "timingOrigin=$origin" in result.info.stats)
            assertEquals(2, result.levels.size)
            assertEquals("CAR-MIC: MIC_LEVEL samples=960 peakPct=0 rmsPct=0", result.levels.first())
            val active = Regex("CAR-MIC: MIC_LEVEL samples=640 peakPct=[1-9][0-9] rmsPct=[1-9][0-9]")
            assertTrue(result.levels.last(), active.matches(result.levels.last()))
        }
    }

    @Test
    fun expiredDuringSetupOrFirstDecodeNeverPublishesPcm() {
        val setup = timedInput(1_501L, setupAtMs = 1_500L)
        assertEquals("NO_RTP", setup.info.reason)
        val decode = timedInput(1_500L)
        assertEquals("NO_PCM", decode.info.reason)
        for (result in listOf(setup, decode)) {
            assertEquals(0, result.deliveries)
            assertEquals(-1L, result.info.firstPcmMs)
            assertEquals(0L, result.info.decodedSamples)
            assertEquals("ok", result.info.remoteRelease)
        }
    }

    @Test
    fun lateSecondDecodeCannotRestartIdleOrExtendTotalBudget() {
        val idle = timedInput(1_499L, 2_499L)
        assertEquals("NO_RTP", idle.info.reason)
        val total = timedInput(1_499L, 2_000L, maxDurationMs = 2_000L)
        assertEquals("max-duration", total.info.reason)
        for (result in listOf(idle, total)) {
            assertEquals(1, result.deliveries)
            assertEquals(1_499L, result.info.firstPcmMs)
            assertEquals(320L, result.info.decodedSamples)
        }
    }

    private data class TimedInput(
        val info: MicInputEndInfo,
        val deliveries: Int,
        val levels: List<String>,
    )

    private fun timedInput(
        vararg decodedAtMs: Long,
        requestedAtMs: Long? = 0L,
        setupAtMs: Long = 500L,
        maxDurationMs: Long = 30_000L,
    ): TimedInput {
        var now = 100L
        var deliveries = 0
        val levels = mutableListOf<String>()
        val events = mutableListOf<String>()
        val finished = CountDownLatch(1)
        val pcm = PcmMicDecoder(24_000)
        val decoder =
            object : MicDecoder by pcm {
                private var index = 0

                override fun decode(payload: ByteArray): ByteArray {
                    now = decodedAtMs[index++]
                    return pcm.decode(payload)
                }
            }
        lateinit var session: CarMicInputSession
        session =
            CarMicInputSession(
                profile = MicInputProfile(MicInputRoute.SHARED_100, "speechRecognition", 0x40L, MicInputCodec.PCM16, 24_000, 24_000),
                sharedSecret = secret,
                connectionId = connectionId,
                epoch = 5L,
                peerAddress = InetAddress.getByName("127.0.0.1"),
                network = null,
                setup = { _, _, port, _ ->
                    now = setupAtMs
                    // 每包 20 ms，前 3 包静音，后续为半量程 PCM16 大端样本。
                    repeat(decodedAtMs.size) { index ->
                        val payload = ByteArray(960) { if (index >= 3 && it % 2 == 0) 0x40 else 0 }
                        sendPacket(port, wire(100, index + 1, index + 1L, payload))
                    }
                    MicInputSetupOutcome("200", accepted(), 1, false)
                },
                teardown = { _, _ ->
                    events += "teardown"
                    true
                },
                isValid = { true },
                sink = {
                    deliveries++
                    if (deliveries == decodedAtMs.size) session.requestStop("done")
                },
                log = {
                    if ("MIC_LEVEL" in it) levels += it
                    if ("MIC_RX" in it) events += "rx-log"
                },
                onFinished = { finished.countDown() },
                maxDurationMs = maxDurationMs,
                firstPcmTimeoutMs = 1_500L,
                idleTimeoutMs = 1_000L,
                observeMs = 0L,
                nowMs = { now },
                decoderFactory = { decoder },
                requestedAtMs = requestedAtMs,
                onCaptureStopped = { events += "stopped" },
            )
        try {
            assertTrue(session.start())
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            val info = session.endInfo!!
            val expected = if (info.stats.isEmpty()) listOf("stopped", "teardown") else listOf("stopped", "rx-log", "teardown")
            assertEquals(expected, events)
            return TimedInput(info, deliveries, levels)
        } finally {
            session.close()
        }
    }

    private fun pcm107() =
        MicInputProfile(
            route = MicInputRoute.INDEPENDENT_107,
            audioType = "speechRecognition",
            formatBit = 0x10L,
            codec = MicInputCodec.PCM16,
            clockRateHz = 16_000,
            decodeRateHz = 16_000,
        )

    private fun accepted() =
        MicSetupAssessment(
            accepted = true,
            reason = "accepted",
            allocated = true,
            streamId = 1L,
            peerDataPort = 5000,
            echoType = true,
            echoInput = true,
            echoFormat = true,
            echoConnectionId = true,
            echoStreamId = true,
            echoDataPort = true,
        )

    private fun sendPacket(
        port: Int,
        wire: ByteArray,
    ) {
        DatagramSocket().use { socket ->
            val address = InetAddress.getByName("127.0.0.1")
            socket.send(DatagramPacket(wire, wire.size, address, port))
        }
    }

    private fun wire(
        type: Int,
        sequence: Int,
        nonce: Long,
        payload: ByteArray,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(12)
                .order(ByteOrder.BIG_ENDIAN)
                .put(0x80.toByte())
                .put(type.toByte())
                .putShort(sequence.toShort())
                .putInt(sequence * 320)
                .putInt(0x12345678)
                .array()
        val sealed = AirPlayCrypto.chachaSeal(inputKey, AirPlayCrypto.nonce64(nonce), payload, header.copyOfRange(4, 12))
        val nonceLe =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(nonce)
                .array()
        return header + sealed + nonceLe
    }
}
