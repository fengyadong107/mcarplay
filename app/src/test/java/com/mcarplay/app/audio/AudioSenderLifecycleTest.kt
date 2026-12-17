package com.mcarplay.app.audio

import com.mcarplay.app.airplay.AirPlayCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class AudioSenderLifecycleTest {
    private val key = ByteArray(32) { it.toByte() }
    private val pcm = ByteArray(AacLcEncoder.pcmBytes(AudioSender.CHANNELS))

    private fun sender(port: Int = 5000) = AudioSender("127.0.0.1", port, key, {}, codec = AudioCodec.AAC_LC, streamType = 102L)

    private class FakeEncoder(
        val onStart: () -> Boolean = { true },
        override val failureReason: String? = null,
        val onEncode: () -> List<ByteArray> = { emptyList() },
    ) : AacEncoder {
        override val inputDrops = 0L
        val stopped = CountDownLatch(1)
        val stops = AtomicInteger()
        var releasedBy: Thread? = null
        var encodedBy: Thread? = null

        override fun start() = onStart()

        override fun encode(
            pcm: ByteArray,
            size: Int,
        ): List<ByteArray> {
            encodedBy = Thread.currentThread()
            return onEncode()
        }

        override fun stop() {
            releasedBy = Thread.currentThread()
            stops.incrementAndGet()
            stopped.countDown()
        }
    }

    @Test
    fun disconnectDuringEncodeDoesNotWaitOrReleaseTheBuffer() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val encoder =
            FakeEncoder {
                entered.countDown()
                // 模拟未返回的原生调用，interrupt 不能让缓冲区提前失效。
                while (resume.count > 0) {
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        continue
                    }
                }
                listOf(byteArrayOf(7))
            }
        val sender = sender()
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertTrue(sender.startExternalSource())
            sender.submitExternalPcm(pcm)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val stop = FutureTask { sender.stop() }
            thread(isDaemon = true) { stop.run() }
            stop.get(2, TimeUnit.SECONDS)
            sender.stop()
            assertFalse(sender.isRunning)
            assertFalse(sender.startExternalSource())
            assertEquals(0, encoder.stops.get())
        } finally {
            resume.countDown()
            sender.stop()
        }
        assertTrue(encoder.stopped.await(2, TimeUnit.SECONDS))
        assertSame(encoder.encodedBy, encoder.releasedBy)
        assertEquals(1, encoder.stops.get())
    }

    @Test
    fun disconnectWhileStartingLeavesCleanupToInitializer() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val encoder =
            FakeEncoder(onStart = {
                entered.countDown()
                resume.await(5, TimeUnit.SECONDS)
            })
        val sender = sender()
        val start = FutureTask { sender.startStream(null) { encoder } }
        val initializer = thread(isDaemon = true) { start.run() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            sender.stopExternalSource()
            assertEquals(0, encoder.stops.get())
        } finally {
            resume.countDown()
        }
        assertFalse(start.get(2, TimeUnit.SECONDS))
        assertFalse(sender.isRunning)
        assertFalse(sender.startExternalSource())
        assertSame(initializer, encoder.releasedBy)
        assertEquals(1, encoder.stops.get())
    }

    @Test
    fun stoppedSenderCannotStartAndFailedStartupReleasesOnce() {
        val stopped = sender()
        stopped.stop()
        assertFalse(stopped.startStream(null) { error("must not allocate") })
        val failed = sender()
        val encoder = FakeEncoder(onStart = { false })
        assertFalse(failed.startStream(null) { encoder })
        failed.stop()
        assertFalse(failed.isRunning)
        assertSame(Thread.currentThread(), encoder.releasedBy)
        assertEquals(1, encoder.stops.get())
    }

    @Test
    fun closedBridgeCannotReviveWhenInitializationFinishesLate() {
        val sender = sender()
        val bridge = CarLifeAudioBridge(sender, 48000) {}
        val encoder = FakeEncoder()
        bridge.stop()
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertFalse(bridge.start())
        } finally {
            sender.stop()
        }
        assertTrue(encoder.stopped.await(2, TimeUnit.SECONDS))
        assertEquals(1, encoder.stops.get())
    }

    @Test
    fun encoderExceptionStillReleasesOnWorker() {
        val sender = sender()
        val bridge = CarLifeAudioBridge(sender, 48000) {}
        val encoder = FakeEncoder { error("failed native encode") }
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertTrue(bridge.start())
            assertTrue(bridge.isRunning)
            sender.submitExternalPcm(pcm)
            assertTrue(encoder.stopped.await(2, TimeUnit.SECONDS))
            assertFalse(sender.isRunning)
            assertFalse(bridge.isRunning)
            assertSame(encoder.encodedBy, encoder.releasedBy)
        } finally {
            bridge.stop()
            sender.stop()
        }
        assertEquals(1, encoder.stops.get())
    }

    @Test
    fun abnormalExitRecordsLivedTimeAndReason() {
        val sender = sender()
        val bridge = CarLifeAudioBridge(sender, 48000) {}
        val encoder = FakeEncoder { error("failed native encode") }
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertTrue(bridge.start())
            sender.submitExternalPcm(pcm)
            assertTrue(encoder.stopped.await(2, TimeUnit.SECONDS))
            assertFalse(sender.isRunning)
            assertTrue("应记录实际存活时长", sender.livedMillis() >= 0)
            assertEquals("音频线程退出 - failed native encode", sender.abnormalStopReason)
        } finally {
            bridge.stop()
            sender.stop()
        }
    }

    @Test
    fun encoderReportedFailureMarksAbnormalAndStopsWorker() {
        val sender = sender()
        val bridge = CarLifeAudioBridge(sender, 48000) {}
        val encoder = FakeEncoder(failureReason = "failed native encode") { emptyList() }
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertTrue(bridge.start())
            sender.submitExternalPcm(pcm)
            assertTrue(encoder.stopped.await(2, TimeUnit.SECONDS))
            assertFalse(sender.isRunning)
            assertTrue(sender.livedMillis() >= 0)
            assertEquals("AAC 编码异常 - failed native encode", sender.abnormalStopReason)
        } finally {
            bridge.stop()
            sender.stop()
        }
    }

    @Test
    fun blockedFirstSendExpiresTheRestOfAnAacBatch() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 5000
            var sent = 0
            val sender =
                AudioSender(
                    "127.0.0.1",
                    receiver.localPort,
                    key,
                    {},
                    codec = AudioCodec.AAC_LC,
                    streamType = 102L,
                    onPacketSent = { if (++sent == 1) Thread.sleep(1150) },
                )
            var input = 0
            val encoder =
                FakeEncoder {
                    when (++input) {
                        1 -> emptyList()
                        2 -> listOf(byteArrayOf(1), byteArrayOf(2))
                        else -> listOf(byteArrayOf(3))
                    }
                }
            try {
                assertTrue(sender.startStream(null) { encoder })
                sender.submitExternalPcm(pcm + pcm + pcm)
                repeat(2) { index ->
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    receiver.receive(packet)
                    val wire = packet.data.copyOf(packet.length)
                    val seq = ByteBuffer.wrap(wire).getShort(2).toInt() and 0xffff
                    if (index == 0) assertEquals(0, seq) else assertTrue(seq > 2)
                    val nonce = AirPlayCrypto.nonce64(index.toLong())
                    val raw = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
                    assertArrayEquals(if (index == 0) byteArrayOf(1) else byteArrayOf(3), raw)
                }
            } finally {
                sender.stop()
            }
        }
    }

    @Test
    fun expiredAacPayloadDoesNotConsumeFirstPacketMarkerOrNonce() {
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 5000
            val sender = sender(receiver.localPort)
            var first = true
            val encoder =
                FakeEncoder {
                    if (first) {
                        first = false
                        Thread.sleep(1150) // 超过下一槽截止时刻 + 1s
                        listOf(byteArrayOf(1))
                    } else {
                        listOf(byteArrayOf(2))
                    }
                }
            try {
                assertTrue(sender.startStream(null) { encoder })
                sender.submitExternalPcm(pcm + pcm)
                val packet = DatagramPacket(ByteArray(4096), 4096)
                receiver.receive(packet)
                val wire = packet.data.copyOf(packet.length)
                val fields = ByteBuffer.wrap(wire)
                val seq = fields.getShort(2).toInt() and 0xffff
                assertTrue(seq > 1)
                assertEquals(seq * 1024, fields.getInt(4))
                assertEquals(0x80 or 102, wire[1].toInt() and 0xff)
                assertEquals(0L, fields.getLong(wire.size - 8))
                val raw = AirPlayCrypto.chachaOpen(key, ByteArray(12), wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
                assertArrayEquals(byteArrayOf(2), raw)
            } finally {
                sender.stop()
            }
        }
    }
}
