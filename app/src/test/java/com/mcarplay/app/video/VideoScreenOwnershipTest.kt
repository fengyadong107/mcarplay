package com.mcarplay.app.video

import com.mcarplay.app.airplay.StreamFrameCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VideoScreenOwnershipTest {
    @Test
    fun startingOrAdmittingANewIdrDoesNotYetProveItWasWritten() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val owner = AtomicBoolean(true)
            val states = CopyOnWriteArrayList<Boolean>()
            val sentAtNotification = CopyOnWriteArrayList<Long>()
            lateinit var sender: VideoSender
            sender =
                VideoSender(
                    "127.0.0.1",
                    receiver.localPort,
                    StreamFrameCipher.ChaCha(ByteArray(32)),
                    640,
                    480,
                    log = {},
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame() = true
                        },
                    phoneOwnsScreen = { owner.get() },
                    screenOwnershipEvents = true,
                    onScreenOutputSuspended = { suspended ->
                        if (!suspended) sentAtNotification.add(sender.framesSentTotal)
                        states.add(suspended)
                    },
                )
            try {
                assertTrue(sender.start {})
                receiver.accept().use {
                    assertTrue(states.isEmpty())
                    assertFalse(sender.hasCurrentScreenOutput())
                    assertTrue(sender.submitExternalFrame(keyFrame(1)))
                    awaitCondition { states == listOf(false) }
                    assertTrue(sender.hasCurrentScreenOutput())
                    // 编码输出写入期间车机取走再归还主屏，原来的 IDR 完成不能解除下一轮暂停。
                    assertTrue(sender.admitScreenFrame(keyFrame = true, passthrough = false))
                    owner.set(false)
                    assertFalse(sender.hasCurrentScreenOutput())
                    sender.onScreenOwnershipChanged()
                    owner.set(true)
                    sender.onScreenOwnershipChanged(requestKeyFrame = false)
                    assertTrue(sender.admitScreenFrame(keyFrame = true, passthrough = false))
                    sender.onIdrSent(epoch = 0L)
                    assertEquals(listOf(false, true), states)
                    assertFalse(sender.hasCurrentScreenOutput())
                    assertTrue(sender.submitExternalFrame(keyFrame(2)))
                    awaitCondition { states == listOf(false, true, false) }
                    assertTrue(sender.hasCurrentScreenOutput())
                    assertEquals(listOf(1L, 2L), sentAtNotification)
                }
            } finally {
                sender.stop()
            }
        }
    }

    @Test
    fun requestUiWaitsForNotificationAndRetriesOnlyAfterTheModesRequestWindow() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val owner = AtomicBoolean(false)
            val now = AtomicLong(10)
            val requests = AtomicInteger()
            val sender =
                eventSender(receiver, now, ownsScreen = { owner.get() }) {
                    requests.incrementAndGet()
                    true
                }
            try {
                assertTrue(sender.start {})
                receiver.accept().use {
                    // 主屏启动时已经被拿走。仲裁先更新，在通知到达前旧 IDR 不能打开门控。
                    owner.set(true)
                    assertTrue(sender.submitExternalFrame(keyFrame(1)))
                    awaitSkipped(sender, 1)
                    assertEquals(0L, sender.framesSentTotal)
                    sender.onScreenOwnershipChanged(requestKeyFrame = false)
                    assertFalse(sender.isScreenRequestInFlight)
                    assertTrue(sender.submitExternalFrame(pFrame(2)))
                    awaitSkipped(sender, 2)
                    assertEquals(0, requests.get())
                    now.addAndGet(ScreenOutputGate.DEFAULT_KEY_FRAME_RETRY_MS)
                    assertTrue(sender.submitExternalFrame(pFrame(3)))
                    awaitCondition { requests.get() == 1 && !sender.isScreenRequestInFlight }
                    assertEquals(0L, sender.framesSentTotal)
                    assertTrue(sender.submitExternalFrame(keyFrame(4)))
                    awaitFrames(sender, 1)
                }
            } finally {
                sender.stop()
            }
        }
    }

    @Test
    fun secondPauseAndOrderlyShutdownCancelUndispatchedRequests() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val owner = AtomicBoolean(false)
            val requests = AtomicInteger()
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sender =
                eventSender(
                    receiver,
                    AtomicLong(10),
                    ownsScreen = {
                        if (Thread.currentThread().name == "app-bg-screen-idr") {
                            checking.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        owner.get()
                    },
                ) {
                    requests.incrementAndGet()
                    true
                }
            try {
                assertTrue(sender.start {})
                receiver.accept().use {
                    owner.set(true)
                    sender.onScreenOwnershipChanged()
                    assertTrue(checking.await(2, TimeUnit.SECONDS))
                    // 旧任务检查归属时，主屏已再次让出。新归还请求也因有序退出作废。
                    owner.set(false)
                    sender.onScreenOwnershipChanged()
                    owner.set(true)
                    sender.onScreenOwnershipChanged()
                    sender.quiesceForOrderlyStop()
                    release.countDown()
                    awaitCondition { !sender.isScreenRequestInFlight }
                    assertEquals(0, requests.get())
                    sender.stop()
                    sender.onScreenOwnershipChanged()
                    assertFalse(sender.isScreenRequestInFlight)
                }
            } finally {
                release.countDown()
                sender.stop()
            }
        }
    }

    @Test
    fun returnRequestsBeforeAnyNewFrameAndIgnoresQueuedIdrsWhileCommandIsBlocked() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val owner = AtomicBoolean(true)
            val now = AtomicLong(100)
            val drainEntered = CountDownLatch(1)
            val releaseDrain = CountDownLatch(1)
            val requestEntered = CountDownLatch(1)
            val releaseRequest = CountDownLatch(1)
            val requestThreads = CopyOnWriteArrayList<Thread>()
            val states = CopyOnWriteArrayList<Boolean>()
            val sender =
                VideoSender(
                    "127.0.0.1",
                    receiver.localPort,
                    StreamFrameCipher.ChaCha(ByteArray(32)),
                    640,
                    480,
                    log = {},
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame(): Boolean {
                                requestThreads.add(Thread.currentThread())
                                requestEntered.countDown()
                                return releaseRequest.await(5, TimeUnit.SECONDS)
                            }
                        },
                    onExternalFrameSent = {
                        drainEntered.countDown()
                        releaseDrain.await(5, TimeUnit.SECONDS)
                    },
                    phoneOwnsScreen = { owner.get() },
                    onScreenOutputSuspended = { states.add(it) },
                    uptimeMs = { now.get() },
                    screenOwnershipEvents = true,
                )
            try {
                assertTrue(sender.start {})
                receiver.accept().use {
                    assertTrue(sender.submitExternalFrame(keyFrame(1)))
                    assertTrue(drainEntered.await(2, TimeUnit.SECONDS))
                    assertTrue(sender.submitExternalFrame(keyFrame(2)))
                    owner.set(false)
                    sender.onScreenOwnershipChanged()
                    assertTrue(sender.submitExternalFrame(keyFrame(3)))
                    owner.set(true)
                    sender.onScreenOwnershipChanged()
                    assertTrue(requestEntered.await(2, TimeUnit.SECONDS))
                    assertFalse(requestThreads.contains(Thread.currentThread()))
                    assertTrue(sender.isPassthroughReprimePending)
                    repeat(5) { sender.onScreenOwnershipChanged() }
                    // 所有旧 IDR 和新 P 帧的入队时刻完全相同，释放后只有新 P 帧能走到恢复门控。
                    assertTrue(sender.submitExternalFrame(pFrame(4)))
                    now.addAndGet(2_000L)
                    releaseDrain.countDown()
                    awaitSkipped(sender, 1)
                    assertEquals(1L, sender.framesSentTotal)
                    assertEquals(listOf(false, true), states)
                    assertTrue(sender.submitExternalFrame(keyFrame(5)))
                    assertTrue(sender.submitExternalFrame(pFrame(6)))
                    awaitFrames(sender, 3)
                    assertEquals(1, requestThreads.size)
                    assertEquals(listOf(false, true, false), states)
                    assertFalse(sender.isPassthroughReprimePending)
                }
            } finally {
                releaseDrain.countDown()
                releaseRequest.countDown()
                sender.stop()
            }
        }
    }

    @Test
    fun senderPausesWhileCarOwnsScreenAndRetriesTheIdrRequest() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val phoneOwnsScreen = AtomicBoolean(true)
            val nowMs = AtomicLong()
            val keyFrameRequestCount = AtomicInteger()
            val firstRequestFailed = CountDownLatch(1)
            val secondRequestSucceeded = CountDownLatch(1)
            val screenPaused = CountDownLatch(1)
            val screenResumed = CountDownLatch(1)
            val screenStates = CopyOnWriteArrayList<Boolean>()
            val ended = CountDownLatch(1)
            val sender =
                VideoSender(
                    "127.0.0.1",
                    receiver.localPort,
                    StreamFrameCipher.ChaCha(ByteArray(32)),
                    640,
                    480,
                    log = {},
                    onEnded = { ended.countDown() },
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame(): Boolean =
                                when (keyFrameRequestCount.incrementAndGet()) {
                                    1 -> {
                                        firstRequestFailed.countDown()
                                        false
                                    }

                                    2 -> {
                                        secondRequestSucceeded.countDown()
                                        true
                                    }

                                    else -> true
                                }
                        },
                    phoneOwnsScreen = { phoneOwnsScreen.get() },
                    onScreenOutputSuspended = { suspended ->
                        screenStates.add(suspended)
                        if (suspended) {
                            screenPaused.countDown()
                        } else if (screenPaused.count == 0L) {
                            screenResumed.countDown()
                        }
                    },
                    uptimeMs = { nowMs.get() },
                )
            try {
                assertTrue(sender.start {})
                receiver.accept().use {
                    assertTrue(sender.submitExternalFrame(keyFrame(0)))
                    awaitFrames(sender, 1)

                    phoneOwnsScreen.set(false)
                    assertTrue(sender.submitExternalFrame(pFrame(1)))
                    assertTrue(sender.submitExternalFrame(keyFrame(2)))
                    awaitSkipped(sender, 2)
                    assertTrue(screenPaused.await(2, TimeUnit.SECONDS))
                    assertEquals("No video frame may reach the car while it owns the screen", 1L, sender.framesSentTotal)

                    phoneOwnsScreen.set(true)
                    nowMs.set(1_000)
                    assertTrue(sender.submitExternalFrame(pFrame(3)))
                    assertTrue(firstRequestFailed.await(2, TimeUnit.SECONDS))
                    awaitCondition { !sender.isScreenRequestInFlight }
                    awaitSkipped(sender, 3)
                    assertEquals("A P frame after screen return must wait for a new IDR", 1L, sender.framesSentTotal)

                    nowMs.addAndGet(ScreenOutputGate.DEFAULT_KEY_FRAME_RETRY_MS)
                    assertTrue(sender.submitExternalFrame(pFrame(4)))
                    assertTrue("A failed IDR request must be retried", secondRequestSucceeded.await(2, TimeUnit.SECONDS))
                    awaitSkipped(sender, 4)
                    assertEquals("Retrying the IDR request must not leak video frames", 1L, sender.framesSentTotal)

                    assertTrue(sender.submitExternalFrame(keyFrame(5)))
                    awaitFrames(sender, 2)
                    assertTrue("Screen diagnostics must resume only after the fresh IDR", screenResumed.await(2, TimeUnit.SECONDS))
                    assertTrue(screenStates.contains(true))
                    assertFalse(screenStates.last())
                    assertTrue("P frames may resume after the first new IDR", sender.submitExternalFrame(pFrame(6)))
                    awaitFrames(sender, 3)
                }
            } finally {
                sender.stop()
                assertTrue(ended.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun encoderPathResumesWithAFreshVideoConfig() {
        val ownsScreen = AtomicBoolean(false)
        val sender = admissionOnlySender(ownsScreen)

        assertFalse(sender.admitScreenFrame(keyFrame = true, passthrough = false))
        assertFalse("Pausing must not arm a resume reprime", sender.isEncoderReprimePending)

        ownsScreen.set(true)
        assertFalse("P frames after return must wait for a fresh IDR", sender.admitScreenFrame(keyFrame = false, passthrough = false))
        assertTrue("Encoder path must re-send VideoConfig when output resumes", sender.isEncoderReprimePending)
        assertFalse("Encoder path must not arm the passthrough parameter-set reprime", sender.isPassthroughReprimePending)

        assertTrue(sender.admitScreenFrame(keyFrame = true, passthrough = false))
    }

    private fun eventSender(
        receiver: ServerSocket,
        now: AtomicLong,
        ownsScreen: () -> Boolean,
        request: () -> Boolean,
    ): VideoSender =
        VideoSender(
            "127.0.0.1",
            receiver.localPort,
            StreamFrameCipher.ChaCha(ByteArray(32)),
            640,
            480,
            log = {},
            externalVideoSource =
                object : ExternalVideoSource {
                    override fun requestKeyFrame(): Boolean = request()
                },
            phoneOwnsScreen = ownsScreen,
            uptimeMs = { now.get() },
            screenOwnershipEvents = true,
        )

    private fun admissionOnlySender(phoneOwnsScreen: AtomicBoolean): VideoSender =
        VideoSender(
            "127.0.0.1",
            1,
            StreamFrameCipher.ChaCha(ByteArray(32)),
            640,
            480,
            log = {},
            externalVideoSource =
                object : ExternalVideoSource {
                    override fun requestKeyFrame(): Boolean = true
                },
            phoneOwnsScreen = { phoneOwnsScreen.get() },
            uptimeMs = { 0 },
        )

    private fun awaitSkipped(
        sender: VideoSender,
        expected: Long,
    ) {
        awaitCondition { sender.screenFramesSkippedTotal >= expected }
        assertEquals(expected, sender.screenFramesSkippedTotal)
    }

    private fun awaitFrames(
        sender: VideoSender,
        expected: Long,
    ) {
        awaitCondition { sender.framesSentTotal >= expected }
        assertEquals(expected, sender.framesSentTotal)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && !condition()) {
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for video sender state", condition())
    }

    private fun keyFrame(timestampUs: Long): ExternalVideoFrame =
        ExternalVideoFrame(
            accessUnit(byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte())),
            keyFrame = true,
            timestampUs = timestampUs,
            sps = byteArrayOf(0x67, 0x42, 0, 0x1f),
            pps = byteArrayOf(0x68, 0xce.toByte(), 6, 0xe2.toByte()),
        )

    private fun pFrame(timestampUs: Long): ExternalVideoFrame =
        ExternalVideoFrame(
            accessUnit(byteArrayOf(0x41, 0x9a.toByte(), 0x22)),
            keyFrame = false,
            timestampUs = timestampUs,
        )

    private fun accessUnit(slice: ByteArray): ByteArray =
        listOf(
            byteArrayOf(0x67, 0x42, 0, 0x1f),
            byteArrayOf(0x68, 0xce.toByte(), 6, 0xe2.toByte()),
            slice,
        ).fold(ByteArray(0)) { bytes, nal -> bytes + byteArrayOf(0, 0, 0, 1) + nal }
}
