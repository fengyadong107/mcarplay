package com.mcarplay.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class CarWithAutoPlayTest {
    @Test
    fun bridgeRetriesCannotClaimAnUnarmedStoppedOrAlreadyClaimedSession() {
        val gate = CarWithAutoPlay()
        assertNull(gate.claim())
        gate.arm(10L)
        assertEquals(10L, gate.claim())
        gate.arm(20L)
        assertNull(gate.claim())
        val stopped = CarWithAutoPlay()
        stopped.stop()
        stopped.arm(30L)
        assertNull(stopped.claim())
    }

    @Test
    fun pauseBeforeVideoCancelsTheWaitAndLateVideoCannotRearmPlayback() {
        val gate = CarWithAutoPlay()
        assertFalse(gate.awaitVideoReady(0))
        val waiting = FutureTask { gate.awaitVideoReady(25_000) }
        val worker = Thread(waiting).apply { start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (worker.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(Thread.State.TIMED_WAITING, worker.state)
            gate.stop()
            assertFalse(waiting.get(2, TimeUnit.SECONDS))
            gate.onVideoReady()
            assertFalse(gate.awaitVideoReady(0))
            val next = CarWithAutoPlay()
            next.onVideoReady()
            assertTrue(next.awaitVideoReady(0))
        } finally {
            worker.interrupt()
            worker.join(2_000)
        }
    }

    @Test
    fun retiredBridgeBeforeStartCannotReportPlaybackOrSendKeys() {
        for (playing in listOf(false, true)) {
            val gate = CarWithAutoPlay(naturalStartMs = 0)
            gate.onMediaInit()
            if (playing) gate.onMediaPcm()
            gate.start({ false }, { error("bridge retired") }, { error("unexpected log") })
        }
    }

    @Test
    fun nativePlaybackBeforeWorkerOrWithoutInitNeverSendsAKeyOrReportsFailure() {
        for (hasInit in listOf(true, false)) {
            val gate = CarWithAutoPlay(mediaTimeoutMs = 0)
            if (hasInit) gate.onMediaInit()
            gate.onMediaPcm()
            val logs = mutableListOf<String>()
            gate.start({ true }, { error("already playing") }, logs::add)
            assertTrue(logs.single().contains("已在播放"))
        }
    }

    @Test
    fun mediaStartingDuringInitDoesNotTriggerDuplicatePlayOrFailure() {
        val gate = CarWithAutoPlay()
        val logs = mutableListOf<String>()
        val waiting = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result =
                worker.submit {
                    gate.start(
                        isCurrent = {
                            waiting.countDown()
                            true
                        },
                        sendStartKey = { error("must allow native playback") },
                        log = logs::add,
                    )
                }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            gate.onMediaInit()
            gate.onMediaPcm()
            result.get(2, TimeUnit.SECONDS)
            assertTrue(logs.single().contains("已在播放"))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun firstPcmAcknowledgesExactlyOneRequest() {
        val gate = CarWithAutoPlay(naturalStartMs = 0)
        gate.onMediaInit()
        var keys = 0
        val logs = mutableListOf<String>()
        gate.start({ true }, {
            keys++
            gate.onMediaPcm()
            true
        }, logs::add)
        assertEquals(1, keys)
        assertTrue(logs.last().contains("媒体已起播"))
    }

    @Test
    fun noInitNoKeyAndRetriesStayBounded() {
        val gate = CarWithAutoPlay(mediaTimeoutMs = 0, naturalStartMs = 0, retryMs = 0)
        val logs = mutableListOf<String>()
        gate.start({ true }, { error("no INIT") }, logs::add)
        assertTrue(logs.single().contains("未就绪"))
        gate.onMediaInit()
        var keys = 0
        gate.start({ true }, { ++keys > 0 }, logs::add)
        assertEquals(3, keys)
        assertTrue(logs.last().contains("未能自动起播"))
    }

    @Test
    fun stoppedOrReplacedSessionsDoNotReportFailureOrRetry() {
        for (stop in listOf(false, true)) {
            val gate = CarWithAutoPlay(naturalStartMs = 0, retryMs = 0)
            gate.onMediaInit()
            var current = true
            val logs = mutableListOf<String>()
            var keys = 0
            gate.start({ current }, {
                keys++
                if (stop) gate.stop() else current = false
                true
            }, logs::add)
            assertEquals(1, keys)
            assertFalse(logs.any { it.contains("未能") || it.contains("已起播") })
        }
    }

    @Test
    fun stopReleasesWaitersBeforeInitAndWhileWaitingForPcm() {
        for (initialized in listOf(false, true)) {
            val gate = CarWithAutoPlay(naturalStartMs = 0)
            val ready = CountDownLatch(1)
            if (initialized) gate.onMediaInit()
            val worker = Executors.newSingleThreadExecutor()
            try {
                val result =
                    worker.submit {
                        gate.start(
                            isCurrent = {
                                if (!initialized) ready.countDown()
                                true
                            },
                            sendStartKey = {
                                check(initialized)
                                ready.countDown()
                                true
                            },
                            log = { check(!it.contains("未能")) },
                        )
                    }
                assertTrue(ready.await(2, TimeUnit.SECONDS))
                gate.stop()
                result.get(2, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
            }
        }
    }
}
