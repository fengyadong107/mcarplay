package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MicVoiceWriterTest {
    private class Frame(
        val timestamp: Int,
        val kind: Int,
        val body: ByteArray,
    )

    @Test
    fun collectsCompleteFramesAndOptionalDoneAfterDrain() {
        val output = ByteArrayOutputStream()
        val writer = MicVoiceWriter(output = output, encrypt = { it }, nowMs = { 1234L })
        val pcm = ByteArray(1024 * 2 + 100) { (it % 100).toByte() }
        assertTrue(writer.offerPcm(pcm))
        val summary = writer.finish(sendDone = true)
        val frames = parse(output.toByteArray())
        assertEquals(3, frames.size)
        assertTrue(frames[0].kind == CarLifeProtocol.VR_AUDIO_MIC_DATA && frames[0].body.size == 1024)
        assertTrue(frames[1].kind == CarLifeProtocol.VR_AUDIO_MIC_DATA && frames[1].body.size == 1024)
        assertEquals(CarLifeProtocol.VR_AUDIO_DONE, frames[2].kind)
        assertEquals(0, frames[2].body.size)
        assertTrue(summary, summary.contains("frames=2"))
        assertTrue(summary, summary.contains("done=true"))
        assertTrue(summary, summary.contains("tail=written"))
    }

    @Test
    fun encryptsMicBodyAndKeepsEmptyDoneBody() {
        val output = ByteArrayOutputStream()
        val writer = MicVoiceWriter(output = output, encrypt = { ByteArray(16) { 7 } }, nowMs = { 99L })
        writer.offerPcm(ByteArray(1024))
        writer.finish(sendDone = true)
        val frames = parse(output.toByteArray())
        assertEquals(2, frames.size)
        assertEquals(16, frames[0].body.size)
        assertEquals(0, frames[1].body.size)
    }

    @Test
    fun queueDropsOldestWholeFrameWhileWriterBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val output =
            object : OutputStream() {
                private val sink = ByteArrayOutputStream()
                private var blocked = false

                override fun write(b: Int) {
                    sink.write(b)
                    if (!blocked) {
                        blocked = true
                        entered.countDown()
                        release.await(2, TimeUnit.SECONDS)
                    }
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    sink.write(b, off, len)
                    count.incrementAndGet()
                    if (!blocked) {
                        blocked = true
                        entered.countDown()
                        release.await(2, TimeUnit.SECONDS)
                    }
                }
            }
        val writer = MicVoiceWriter(output = output, encrypt = { it }, queueCapacity = 2)
        writer.offerPcm(ByteArray(1024))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        writer.offerPcm(ByteArray(1024))
        writer.offerPcm(ByteArray(1024))
        writer.offerPcm(ByteArray(1024))
        release.countDown()
        val summary = writer.finish(sendDone = false)
        assertTrue(summary, summary.contains("frames=3"))
        assertTrue(summary, summary.contains("droppedQueue=1"))
    }

    @Test
    fun staleQueuedFrameIsDroppedByMonotonicAge() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val now = AtomicLong(0L)
        val output =
            object : OutputStream() {
                private var blocked = false

                override fun write(b: Int) = Unit

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    if (!blocked) {
                        blocked = true
                        entered.countDown()
                        release.await(2, TimeUnit.SECONDS)
                    }
                }
            }
        val writer = MicVoiceWriter(output = output, encrypt = { it }, nowMs = { now.get() }, staleMs = 200L)
        writer.offerPcm(ByteArray(1024))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        writer.offerPcm(ByteArray(1024))
        now.set(201L)
        release.countDown()
        val summary = writer.finish(sendDone = false)
        assertTrue(summary, summary.contains("frames=1"))
        assertTrue(summary, summary.contains("droppedStale=1"))
    }

    @Test
    fun writeFailureAndTimeoutEachNotifyOnce() {
        val failed = CountDownLatch(1)
        val failureReason =
            java.util.concurrent.atomic
                .AtomicReference<String>()
        val failureWriter =
            MicVoiceWriter(
                output =
                    object : OutputStream() {
                        override fun write(b: Int) = throw IOException("broken")

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) = throw IOException("broken")
                    },
                encrypt = { it },
                onWriteFailed = { reason ->
                    failureReason.set(reason)
                    failed.countDown()
                },
            )
        failureWriter.offerPcm(ByteArray(1024))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertNotNull(failureReason.get())

        val timedOut = CountDownLatch(1)
        val timeoutWriter =
            MicVoiceWriter(
                output =
                    object : OutputStream() {
                        override fun write(b: Int) = Unit

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            try {
                                Thread.sleep(2_000)
                            } catch (_: InterruptedException) {
                            }
                        }
                    },
                encrypt = { it },
                writeTimeoutMs = 30L,
                onWriteTimeout = { timedOut.countDown() },
            )
        timeoutWriter.offerPcm(ByteArray(1024))
        assertTrue(timedOut.await(2, TimeUnit.SECONDS))
        timeoutWriter.close()
    }

    @Test
    fun closeDuringEncryptSuppressesWriteAndWaitsForWorkerExit() {
        val encryptEntered = CountDownLatch(1)
        val releaseEncrypt = CountDownLatch(1)
        val output = ByteArrayOutputStream()
        val writer =
            MicVoiceWriter(
                output = output,
                encrypt = {
                    encryptEntered.countDown()
                    while (releaseEncrypt.count > 0) {
                        try {
                            releaseEncrypt.await(100, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                        }
                    }
                    it
                },
            )
        assertTrue(writer.offerPcm(ByteArray(1024)))
        assertTrue(encryptEntered.await(2, TimeUnit.SECONDS))
        writer.close()
        assertFalse(writer.awaitStopped(50))
        assertTrue(writer.isWorkerAlive())
        releaseEncrypt.countDown()
        assertTrue(writer.awaitStopped(2_000))
        assertFalse(writer.isWorkerAlive())
        assertEquals(0, output.size())
        assertTrue(writer.statsSummary().contains("frames=0"))
    }

    @Test
    fun closeDuringBlockedWriteStillFiresTimeoutOnce() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val timeout = CountDownLatch(1)
        val timeoutCount = AtomicInteger()
        val writer =
            MicVoiceWriter(
                output =
                    object : OutputStream() {
                        private var blocked = false

                        override fun write(b: Int) = Unit

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            if (blocked) return
                            blocked = true
                            writeEntered.countDown()
                            while (releaseWrite.count > 0) {
                                try {
                                    releaseWrite.await(100, TimeUnit.MILLISECONDS)
                                } catch (_: InterruptedException) {
                                }
                            }
                        }
                    },
                encrypt = { it },
                writeTimeoutMs = 30L,
                onWriteTimeout = {
                    timeoutCount.incrementAndGet()
                    timeout.countDown()
                },
            )
        assertTrue(writer.offerPcm(ByteArray(1024)))
        assertTrue(writeEntered.await(2, TimeUnit.SECONDS))
        writer.close()
        assertTrue(timeout.await(2, TimeUnit.SECONDS))
        assertEquals(1, timeoutCount.get())
        releaseWrite.countDown()
        assertTrue(writer.awaitStopped(2_000))
    }

    @Test
    fun cancelledQueuedFramesAreNotWrittenAfterClose() {
        val output = ByteArrayOutputStream()
        val writer = MicVoiceWriter(output = output, encrypt = { it })
        writer.close()
        assertFalse(writer.offerPcm(ByteArray(1024)))
        assertTrue(writer.awaitStopped(2_000))
        assertEquals(0, output.size())
    }

    @Test
    fun closeDropsQueuedFramesAndOnlyInFlightWriteCanFinish() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val writes = AtomicInteger()
        val writer =
            MicVoiceWriter(
                output =
                    object : OutputStream() {
                        override fun write(b: Int) = Unit

                        override fun write(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ) {
                            if (writes.incrementAndGet() == 1) {
                                writeEntered.countDown()
                                while (releaseWrite.count > 0) {
                                    try {
                                        releaseWrite.await(100, TimeUnit.MILLISECONDS)
                                    } catch (_: InterruptedException) {
                                    }
                                }
                            }
                        }
                    },
                encrypt = { it },
            )
        assertTrue(writer.offerPcm(ByteArray(1024)))
        assertTrue(writeEntered.await(2, TimeUnit.SECONDS))
        repeat(3) { assertTrue(writer.offerPcm(ByteArray(1024))) }
        writer.close()
        releaseWrite.countDown()
        assertTrue(writer.awaitStopped(2_000))
        assertEquals(1, writes.get())
        assertFalse(writer.isWorkerAlive())
    }

    private fun parse(bytes: ByteArray): List<Frame> {
        val frames = mutableListOf<Frame>()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var offset = 0
        while (offset + 12 <= bytes.size) {
            val length = buffer.getInt(offset)
            val timestamp = buffer.getInt(offset + 4)
            val kind = buffer.getInt(offset + 8)
            val body = bytes.copyOfRange(offset + 12, offset + 12 + length)
            frames += Frame(timestamp, kind, body)
            offset += 12 + length
        }
        assertEquals(bytes.size, offset)
        return frames
    }
}
