package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BtSessionGateTest {
    private val inbounds = BtSessionGate.Inbounds()

    private fun accept(
        address: String?,
        closeSocket: () -> Unit = {},
    ): BtSessionGate.Inbound = requireNotNull(inbounds.accept(inbounds.generation, address, closeSocket))

    @Test
    fun olderHandshakeCannotClaimTheNextAvailabilityTrialAfterItsReplacementCloses() {
        val old = requireNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        val newer = accept(ADDRESS.lowercase())
        newer.use {
            assertFalse(old.claimIfLatest { error("已被同车回连取代") })
            assertTrue(newer.handoff.claimIfLatest { true })
        }
        assertFalse(old.claimIfLatest { error("旧握手不能恢复资格") })
        accept(ADDRESS).use { current ->
            old.close()
            assertTrue(current.handoff.claimIfLatest { true })
            inbounds.detach()
            assertFalse(current.handoff.claimIfLatest { error("用户已停止") })
        }
    }

    @Test
    fun inboundDuringDialWinsBeforeOutboundHandshakeEvenBeforeWorkerStarts() {
        val dialing = CountDownLatch(1)
        val connected = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val yieldOutbound =
                worker.submit(
                    Callable {
                        assertFalse(BtSessionGate.outboundPaused)
                        dialing.countDown()
                        assertTrue(connected.await(2, TimeUnit.SECONDS))
                        BtSessionGate.shouldYieldBeforeHandshake(ADDRESS)
                    },
                )
            assertTrue(dialing.await(2, TimeUnit.SECONDS))
            accept(ADDRESS.lowercase()).use {
                assertTrue(BtSessionGate.outboundPaused)
                connected.countDown()
                assertTrue(yieldOutbound.get(2, TimeUnit.SECONDS))
            }
            assertFalse(BtSessionGate.outboundPaused)
        } finally {
            connected.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun failedInboundBeforeConnectReturnsLeavesTheDialUsable() {
        assertThrows(IOException::class.java) {
            accept(ADDRESS).use {
                assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
                throw IOException("stream unavailable")
            }
        }
        assertFalse(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun detachAndRestartInvalidatePendingSocketAndLateWorkerWithoutTouchingNewInbound() {
        val generation = inbounds.generation
        var closed = 0
        val old = accept(ADDRESS) { closed++ }
        val detached = inbounds.detach()
        assertFalse(BtSessionGate.outboundPaused)
        assertTrue(inbounds.detach().isEmpty()) // stop 不重复接管 detach 的 socket
        accept(ADDRESS).use { current ->
            assertNull(inbounds.accept(generation, ADDRESS) {})
            assertFalse(old.isCurrent)
            assertFalse(old.publish { throw AssertionError("stale channel") })
            detached.single()(null)
            old.close()
            assertEquals(1, closed)
            assertTrue(current.isCurrent)
            assertTrue(BtSessionGate.outboundPaused)
            assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
        }
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun oldSocketClosingDoesNotHoldTheGateOrReleaseANewListener() {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val old =
            accept(ADDRESS) {
                closing.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
            }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val closed =
                worker.submit {
                    old.handoff.offer(1) {
                        old.close()
                        assertNull(BtSessionGate.takeHandoff(1, ADDRESS))
                    }
                }
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            assertTrue(BtSessionGate.handoffPending(ADDRESS))
            val replacement = BtSessionGate.Inbounds()
            requireNotNull(replacement.accept(replacement.generation, ADDRESS) {}).use { current ->
                assertTrue(inbounds.detach().isEmpty())
                assertTrue(current.isCurrent)
                assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
                current.handoff.offer(2) {
                    assertTrue(current.finish())
                    checkNotNull(BtSessionGate.takeHandoff(2, ADDRESS)).use {
                        release.countDown()
                        closed.get(2, TimeUnit.SECONDS)
                        assertTrue(it.isCurrent)
                        assertTrue(replacement.detach().isEmpty())
                        assertFalse(it.isCurrent)
                    }
                }
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun unknownAndOtherReceiversPauseNewProbesWithoutTakingOverAnExistingDial() {
        for (address in listOf(null, "", "11:22:33:44:55:66")) {
            accept(address).use {
                assertTrue(BtSessionGate.outboundPaused)
                assertFalse(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
                assertFalse(BtSessionGate.shouldYieldBeforeHandshake(null))
                assertFalse(BtSessionGate.shouldYieldBeforeHandshake(""))
            }
        }
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun laterInboundFinishingFirstStillLeavesOlderSessionForGracefulDetach() {
        val releases = mutableListOf<String>()
        val first = accept(ADDRESS) { releases.add("first socket") }
        assertTrue(first.publish { releases.add("first channel") })
        assertTrue(first.publish { reason -> releases.add("first session $reason") })
        accept(ADDRESS) { releases.add("second socket") }.use { second ->
            assertTrue(second.publish { releases.add("second channel") })
        }
        assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
        val detached = inbounds.detach()
        assertFalse(BtSessionGate.outboundPaused)
        first.close() // 工作线程即使先退出也不能抢先关掉待发送 EA01 的通道
        assertEquals(listOf("second channel"), releases)
        detached.single()("stop")
        assertEquals(listOf("second channel", "first session stop"), releases)
    }

    @Test
    fun stopRetiresPendingAndActivePeersAndRejectsLateSessionPublication() {
        var sockets = 0
        var channels = 0
        val pending = accept(ADDRESS) { sockets++ }
        val active = accept("11:22:33:44:55:66") { sockets++ }
        assertTrue(active.publish { channels++ })
        inbounds.detach().forEach { it(null) }
        assertFalse(active.publish { throw AssertionError("stale session") })
        pending.close()
        active.close()
        assertEquals(1, sockets)
        assertEquals(1, channels)
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun releasingInboundKeepsEstablishedSessionQuiet() {
        BtSessionGate.sessionActive = true
        try {
            accept(ADDRESS).close()
            assertTrue(BtSessionGate.outboundPaused)
            assertFalse(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
        } finally {
            BtSessionGate.sessionActive = false
        }
        assertFalse(BtSessionGate.outboundPaused)
    }

    @Test
    fun earlyCloseProtectsOnlyThatCarBeforeSocketRetirementAndDoesNotPauseVerification() {
        val other = "11:22:33:44:55:66"
        val inbound =
            accept(ADDRESS.lowercase()) {
                // 入站已移除，控制器甚至还未收到早断回调，此时也不能拨号。
                assertFalse(BtSessionGate.outboundPaused)
                assertTrue(BtSessionGate.handoffPending(ADDRESS))
                assertNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
            }
        lateinit var held: BtSessionGate.Handoff
        inbound.use {
            it.handoff.offer(11) {
                assertTrue(inbound.finish())
                assertNull(BtSessionGate.takeHandoff(null, ADDRESS))
                assertNull(BtSessionGate.takeHandoff(12, ADDRESS))
                assertNull(BtSessionGate.takeHandoff(11, other))
                held = checkNotNull(BtSessionGate.takeHandoff(11, ADDRESS))
                assertNull(BtSessionGate.takeHandoff(11, ADDRESS))
            }
        }
        held.use {
            assertTrue(it.isCurrent)
            assertFalse(BtSessionGate.outboundPaused)
            assertTrue(BtSessionGate.dialBlocked(ADDRESS))
            assertFalse(BtSessionGate.dialBlocked(other))
            assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
            assertFalse(BtSessionGate.handoffPending(null))
            assertFalse(BtSessionGate.handoffPending(other))
            checkNotNull(BtSessionGate.beginOutboundHandshake(other)).close()
        }
        assertFalse(BtSessionGate.dialBlocked(ADDRESS))
        assertFalse(BtSessionGate.handoffPending(ADDRESS))
        assertFalse(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
    }

    @Test
    fun realReturnInvalidatesRecoveryEvenIfItsOwnHandshakeEndsBeforeTheOldWorkerResumes() {
        val old = checkNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        old.offer(1) {
            checkNotNull(BtSessionGate.takeHandoff(1, ADDRESS)).use { held ->
                accept(ADDRESS.lowercase()).use {
                    assertTrue(it.isCurrent)
                    assertFalse(held.isCurrent)
                    assertTrue(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
                }
                assertFalse(held.isCurrent)
            }
        }
        assertFalse(BtSessionGate.shouldYieldBeforeHandshake(ADDRESS))
    }

    @Test
    fun lateOfferAndCloseCannotReplaceOrReleaseTheNewerHandoff() {
        val first = accept(ADDRESS)
        val late = accept(ADDRESS)
        first.handoff.offer(1) { error("superseded before its callback") }
        first.close()
        lateinit var old: BtSessionGate.Handoff
        late.handoff.offer(2) {
            assertTrue(late.finish())
            old = checkNotNull(BtSessionGate.takeHandoff(2, ADDRESS))
        }
        val fresh = accept(ADDRESS)
        assertFalse(old.isCurrent)
        fresh.handoff.offer(3) {
            assertTrue(fresh.finish())
            checkNotNull(BtSessionGate.takeHandoff(3, ADDRESS)).use {
                old.close()
                late.close()
                assertTrue(it.isCurrent)
                assertTrue(BtSessionGate.handoffPending(ADDRESS))
            }
        }
    }

    @Test
    fun declineDispatchFailureAndCancellationDoNotLeaveAQuietPeriod() {
        val ignored = checkNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        ignored.offer(1) {}
        assertFalse(BtSessionGate.handoffPending(ADDRESS))
        val failed = checkNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        assertThrows(IOException::class.java) {
            failed.offer(2) {
                checkNotNull(BtSessionGate.takeHandoff(2, ADDRESS))
                throw IOException("dispatch failed")
            }
        }
        assertFalse(BtSessionGate.handoffPending(ADDRESS))
        val active = checkNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        active.offer(3) {
            checkNotNull(BtSessionGate.takeHandoff(3, ADDRESS)).use {
                BtSessionGate.cancelHandoffs()
                assertFalse(it.isCurrent)
                assertFalse(BtSessionGate.handoffPending(ADDRESS))
            }
        }
        val cancelled = checkNotNull(BtSessionGate.beginOutboundHandshake(ADDRESS))
        BtSessionGate.cancelHandoffs()
        cancelled.offer(4) { error("late callback after cancellation") }
    }

    @Test
    fun simultaneousInboundDoesNotSkipFailureCountingOrResetAndOnlyMutesThePrompt() {
        var now = 0L
        val policy = InboundWaitPolicy { now }

        fun failed(ms: Long = 50) = policy.recordFailureAndShouldPrompt(ADDRESS, emptyList(), "READ_FAILED", ms)

        assertFalse(failed())
        assertFalse(failed())
        accept(ADDRESS.lowercase()).use {
            assertFalse(failed(InboundWaitPolicy.FAST_FAILURE_MILLIS))
            assertFalse(failed())
            assertFalse(policy.isWaiting(ADDRESS))
            assertFalse(failed())
            assertFalse(failed())
            assertTrue(policy.isWaiting(ADDRESS))
        }
        now += InboundWaitPolicy.PROBE_INTERVAL_MILLIS - 1
        assertTrue(policy.skipOutbound(ADDRESS))
        now++
        assertFalse(policy.skipOutbound(ADDRESS))
        policy.connected(ADDRESS)
        accept("11:22:33:44:55:66").use {
            val services = listOf(InboundWaitPolicy.INBOUND_ONLY_SIGNATURE)
            assertTrue(policy.recordFailureAndShouldPrompt(ADDRESS, services, "READ_FAILED", 50))
        }
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}
