package com.mcarplay.app.net

import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class WifiJoinCoordinatorTest {
    private var selection = 0L
    private val joins = WifiJoinCoordinator { selection }
    private val wifi = WifiConfiguration("test-car", "synthetic", 11, 2, btLinkId = 1L)
    private val completions = mutableListOf<Boolean>()

    @Test
    fun activationGuidanceYieldsToAnOutstandingNetworkRequest() {
        assertFalse(joins.joining())
        val bind = requireNotNull(joins.prepare(joins.epoch, wifi) { true })
        assertTrue(joins.joining())
        assertTrue(bind())
        assertFalse(joins.joining())
        val cancelled = requireNotNull(joins.prepare(joins.epoch, wifi) { error("cancelled") })
        joins.cancel()
        assertFalse(joins.joining())
        assertFalse(cancelled())
    }

    @Test
    fun lateRegistrationFailureCanOnlyRetryTheSameUnclaimedJoin() {
        fun reuse(onBound: ((Boolean) -> Unit)? = null): Any {
            lateinit var token: Any
            val task =
                joins.prepare(joins.epoch, wifi, onBound) {
                    networkHandle = 42L
                    token = joinToken
                    assertEquals(onBound == null, joins.ownsUnclaimedJoin(token))
                    true
                }!!
            assertTrue(task())
            return token
        }

        val first = reuse()
        assertTrue(joins.ownsUnclaimedJoin(first))
        val second = reuse()
        assertFalse(joins.ownsUnclaimedJoin(first))
        assertTrue(joins.ownsUnclaimedJoin(second))
        selection++
        assertFalse(joins.ownsUnclaimedJoin(second))
        assertFalse(joins.ownsUnclaimedJoin(reuse(completions::add)))
        val last = reuse()
        joins.cancel()
        assertFalse(joins.ownsUnclaimedJoin(last))
    }

    @Test
    fun startupFailureNeedsTheExactClaimedLinkAndCannotBeUsedForEarlyDiscovery() {
        fun join(link: Long): WifiJoinCoordinator.Binding {
            val task =
                joins.prepare(joins.epoch, wifi.copy(btLinkId = link), completions::add) {
                    networkHandle = 42L
                    true
                }!!
            assertTrue(task())
            assertNull(joins.awaitBinding(link, wifi.ssid, 0))
            assertNull(joins.endpointBinding(link, "other", 42L))
            assertNull(joins.endpointBinding(link, wifi.ssid, 43L))
            assertNull(joins.endpointBinding(null, wifi.ssid, 42L))
            return requireNotNull(joins.endpointBinding(link, wifi.ssid, 42L))
        }

        val first = join(1L)
        joins.recordFailedHandoff(first, "car")
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        assertTrue(joins.recordFailedStartup(first, "CAR"))
        assertFalse(joins.claimAvailabilityRetry("CAR", wifi.ssid, 42L))
        assertFalse(joins.recordFailedStartup(first, "other"))
        assertTrue(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        assertFalse(joins.hasRecoveryEvidence("other", wifi.ssid, 42L))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, null))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 43L))
        selection += 2 // 切换到另一辆车，再切回原车。
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        val next = join(2L)
        assertFalse(joins.recordFailedStartup(first, "CAR"))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        assertTrue(joins.recordFailedStartup(next, "car"))
        assertTrue(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        joins.cancel()
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        assertEquals(listOf(true, true), completions)
    }

    @Test
    fun failedDiscoveryMustMatchTheCarsCurrentBinding() {
        fun join(link: Long): WifiJoinCoordinator.Binding {
            val task =
                joins.prepare(joins.epoch, wifi.copy(btLinkId = link)) {
                    networkHandle = 42L
                    true
                }!!
            assertTrue(task())
            return requireNotNull(joins.awaitBinding(link, wifi.ssid, 0))
        }

        val first = join(1)
        assertNull(joins.endpointBinding(1L, wifi.ssid, 42L))
        assertFalse(joins.recordFailedStartup(first, "CAR"))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        joins.recordFailedHandoff(first, "CAR")
        assertTrue(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        assertFalse(joins.hasRecoveryEvidence("other", wifi.ssid, 42L))
        assertFalse(joins.hasRecoveryEvidence("car", "other", 42L))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, null))
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 43L))
        val second = join(2)
        joins.recordFailedHandoff(first, "CAR")
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        joins.recordFailedHandoff(second, "CAR")
        assertTrue(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        joins.cancel()
        assertFalse(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
    }

    @Test
    fun availabilityTrialNeedsTwoEmptyScansOnTheSameBindingAndSharesOneBudgetAcrossLinks() {
        fun failHandoff(
            link: Long,
            empty: Boolean,
        ) {
            val task =
                joins.prepare(joins.epoch, wifi.copy(btLinkId = link)) {
                    networkHandle = 42L
                    true
                }!!
            assertTrue(task())
            joins.recordFailedHandoff(requireNotNull(joins.awaitBinding(link, wifi.ssid, 0)), "CAR", emptyDiscovery = empty)
        }

        fun claim() = joins.claimAvailabilityRetry("car", wifi.ssid, 42L)
        failHandoff(1, false)
        assertFalse(claim())
        failHandoff(2, true)
        selection += 2
        assertFalse(claim())
        failHandoff(3, true)
        assertFalse(joins.claimAvailabilityRetry("other", wifi.ssid, 42L))
        assertFalse(joins.claimAvailabilityRetry("car", "different", 42L))
        assertFalse(joins.claimAvailabilityRetry("car", wifi.ssid, 43L))
        assertTrue(claim())
        assertFalse(claim())
        failHandoff(4, true)
        assertFalse(claim())
        assertTrue(joins.hasRecoveryEvidence("car", wifi.ssid, 42L))
        joins.cancel()
        assertFalse(claim())
        failHandoff(5, true)
        assertTrue(claim())
    }

    @Test
    fun earlyCloseObservesOriginalNetworkWithoutASecondJoinOrEndpointLock() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val task =
            joins.prepare(joins.epoch, wifi) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                networkHandle = 42L
                true
            }!!
        val worker = runAsync(task)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        try {
            assertNull(joins.awaitBinding(1, wifi.ssid, 0))
            assertNull(joins.awaitBinding(2, wifi.ssid, 0))
            val binding = FutureTask { joins.awaitBinding(1, wifi.ssid, 2000) }
            Thread(binding).start()
            release.countDown()
            val ready = requireNotNull(binding.get(2, TimeUnit.SECONDS))
            assertTrue(worker.get(2, TimeUnit.SECONDS))
            assertTrue(joins.ownsBinding(ready, 42L))
            assertFalse(joins.ownsBinding(ready, 43L))
            assertNull(joins.awaitBinding(1, "other", 0))
            assertNull(joins.awaitBinding(2, wifi.ssid, 0))
            // 新回连，即使同名同网络，也不能让旧验证再拿到配对资格。
            val next = joins.prepare(joins.epoch, wifi.copy(btLinkId = 2), completions::add) { true }!!
            assertFalse(joins.ownsBinding(ready, 42L))
            assertTrue(next())
            assertEquals(listOf(true), completions)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun declineFailureOrCancellationCannotPromoteAnOldWifiTask() {
        val declined =
            joins.prepare(joins.epoch, wifi) {
                joins.decline(this)
                networkHandle = 42L
                true
            }!!
        declined()
        assertNull(joins.awaitBinding(1, wifi.ssid, 0))
        assertTrue(joins.consumeDecline(1, wifi.ssid))
        joins.prepare(joins.epoch, wifi) {
            networkHandle = 42L
            false
        }!!()
        assertNull(joins.awaitBinding(1, wifi.ssid, 0))
        joins.prepare(joins.epoch, wifi) {
            networkHandle = 42L
            true
        }!!()
        val ready = requireNotNull(joins.awaitBinding(1, wifi.ssid, 0))
        joins.cancel()
        assertFalse(joins.ownsBinding(ready, 42L))
        assertNull(joins.awaitBinding(1, wifi.ssid, 0))
        // 旧配对被蓝牙断链中止，但监听仍运行。新回连即使同热点同网络也有独立资格。
        joins.prepare(joins.epoch, wifi.copy(btLinkId = 2)) {
            networkHandle = 42L
            true
        }!!()
        assertTrue(joins.ownsBinding(requireNotNull(joins.awaitBinding(2, wifi.ssid, 0)), 42L))
        assertFalse(joins.ownsBinding(ready, 42L))
    }

    @Test
    fun aRealEndpointTakesOverTheJoinWhileRecoveryIsWaiting() {
        val task =
            joins.prepare(joins.epoch, wifi) {
                networkHandle = 123L
                true
            }!!
        assertNull(joins.prepare(joins.epoch, wifi, completions::add) { error("must reuse join") })
        assertTrue(task())
        assertEquals(listOf(true), completions)
        assertNull(joins.awaitBinding(1, wifi.ssid, 0))
    }

    @Test
    fun credentialAndEndpointShareOneRequestIncludingUserChoice() {
        val prompt = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val first =
            joins.prepare(joins.epoch, wifi) {
                prompt.countDown()
                answer.awaitWhileActive(5_000) { !cancelled }
            }!!
        val worker = runAsync(first)
        assertTrue(prompt.await(2, TimeUnit.SECONDS))
        try {
            // 0x4301 可能没有密码、信道和安全类型，仍应接续已在等待用户的请求。
            val endpoint = wifi.copy(passphrase = "", channel = 0, securityType = 0)
            assertNull(joins.prepare(joins.epoch, endpoint, completions::add) { error("second prompt") })
            assertNull(joins.prepare(joins.epoch, wifi.copy(channel = 6)) { error("duplicate credentials") })
            assertTrue(completions.isEmpty())
        } finally {
            answer.countDown()
        }
        assertTrue(worker.get(2, TimeUnit.SECONDS))
        assertEquals(listOf(true), completions)
    }

    @Test
    fun endpointFirstSharesFailureAndAllowsExplicitRetry() {
        val first = joins.prepare(joins.epoch, wifi, completions::add) { false }!!
        assertNull(joins.prepare(joins.epoch, wifi) { error("duplicate join") })
        assertNull(joins.prepare(joins.epoch, wifi.copy(ssid = "other")) { error("wrong receiver") })
        assertNull(joins.prepare(joins.epoch, wifi, onlyIfIdle = true) { error("pending invite") })
        assertFalse(first())
        assertTrue(joins.prepare(joins.epoch, wifi, completions::add) { true }!!())
        assertEquals(listOf(false, true), completions)
    }

    @Test
    fun betterCredentialsReplaceAnIncompleteQueuedJoinAndKeepEndpoint() {
        val partial = wifi.copy(passphrase = "", securityType = 0)
        val stale = joins.prepare(joins.epoch, partial, completions::add) { error("must not run") }!!
        val fresh = joins.prepare(joins.epoch, wifi) { true }!!
        assertFalse(stale())
        assertTrue(fresh())
        assertEquals(listOf(true), completions)
    }

    @Test
    fun endpointForAnotherCarSupersedesPendingCredentials() {
        val stale = joins.prepare(joins.epoch, wifi) { error("wrong hotspot") }!!
        val fresh = joins.prepare(joins.epoch, wifi.copy(ssid = "second"), completions::add) { true }!!
        assertTrue(fresh())
        assertFalse(stale())
        assertEquals(listOf(true), completions)
    }

    @Test
    fun rapidRestartCancelsDialogWithoutWaitingForAnswerOrReleasingTheNewNetwork() {
        val oldEpoch = joins.epoch
        val entered = CountDownLatch(1)
        val actions = mutableListOf<String>()
        val stale =
            joins.prepare(oldEpoch, wifi, { error("stale endpoint") }) {
                entered.countDown()
                assertFalse(CountDownLatch(1).awaitWhileActive(90_000) { !cancelled })
                assertFalse(joins.publish(this) { error("stale UI") })
                actions.add("release old")
                true // 即便系统迟到地报成功，也不能触发旧端点。
            }!!
        val old = runAsync(stale)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        joins.cancel()
        val current =
            joins.prepare(joins.epoch, wifi, completions::add) {
                joins.publish(this) { actions.add("bind new") }
            }!!
        assertNull(joins.prepare(oldEpoch, wifi) { error("old epoch") })
        val worker = runAsync(current)
        old.get(2, TimeUnit.SECONDS)
        assertTrue(worker.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("release old", "bind new"), actions)
        assertEquals(listOf(true), completions)
    }

    @Test
    fun cancelledBindingIsDiscardedEvenIfCallbackWakesWorkerWithSuccess() {
        val latch = CountDownLatch(1)
        val started = CountDownLatch(1)
        val active =
            joins.prepare(joins.epoch, wifi, { error("cancelled endpoint") }) {
                latch.awaitWhileActive(15_000) {
                    started.countDown()
                    !cancelled
                }
            }!!
        val worker = runAsync(active)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        joins.cancel()
        latch.countDown()
        assertFalse(worker.get(2, TimeUnit.SECONDS))
        assertFalse(latch.awaitWhileActive(0) { true })
    }

    @Test
    fun activeWaitWakesImmediatelyWhenSupersededAndOldCleanupCannotClearReplacement() {
        val started = CountDownLatch(1)
        val first =
            joins.prepare(joins.epoch, wifi, completions::add) {
                started.countDown()
                assertTrue(awaitCancellation(120_000))
                assertFalse(joins.publish(this) { error("stale binding") })
                false
            }!!
        val worker = runAsync(first)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val next = joins.prepare(joins.epoch, wifi.copy(passphrase = "updated")) { true }!!
        assertFalse(worker.get(2, TimeUnit.SECONDS))
        assertTrue(next())
        assertEquals(listOf(true), completions)
    }

    @Test
    fun exceptionEndsAttemptAndNotifiesWaitingEndpointOnce() {
        val failed = joins.prepare(joins.epoch, wifi, completions::add) { throw SecurityException() }!!
        assertThrows(SecurityException::class.java) { failed() }
        val retry = joins.prepare(joins.epoch, wifi, completions::add) { true }!!
        assertTrue(retry())
        assertFalse(retry())
        assertEquals(listOf(false, true), completions)
    }

    @Test
    fun unclaimedLinkCannotReplaceCredentialsForAnEndpointAlreadyPairingOnTheSameSsid() {
        val active = joins.prepare(joins.epoch, wifi, completions::add) { true }!!
        val other = wifi.copy(btLinkId = 2L, passphrase = "unrelated")
        assertNull(joins.prepare(joins.epoch, other) { error("wrong Bluetooth link") })
        assertTrue(active())
        assertEquals(listOf(true), completions)
    }

    @Test
    fun cancelBeforeDelayedEndpointDoesNotReopenTheDialogOrBlockLaterRetries() {
        val first =
            joins.prepare(joins.epoch, wifi) {
                joins.decline(this)
                false
            }!!
        assertFalse(first())
        assertNull(joins.prepare(joins.epoch, wifi) { error("duplicate credentials") })
        val endpoint = joins.prepare(joins.epoch, wifi, completions::add) { error("reopened dialog") }!!
        assertFalse(endpoint())
        assertTrue(joins.prepare(joins.epoch, wifi, completions::add) { true }!!())
        assertEquals(listOf(false, true), completions)
    }

    @Test
    fun delayedEndpointAfterDeclineDoesNotReopenDialogOrStealConcurrentJoin() {
        val first =
            joins.prepare(joins.epoch, wifi) {
                joins.decline(this)
                false
            }!!
        assertFalse(first())
        val next = wifi.copy(btLinkId = 2L)
        val second = joins.prepare(joins.epoch, next) { true }!!
        val delayed = joins.prepare(joins.epoch, wifi, completions::add) { error("reopened dialog") }!!
        assertFalse(delayed())
        assertNull(joins.prepare(joins.epoch, next, completions::add) { error("duplicate join") })
        assertTrue(second())
        assertEquals(listOf(false, true), completions)
    }

    @Test
    fun declineIsVisibleBeforeOldWorkerReturnsAndBeforeEndpointClaimsPairing() {
        val answered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first =
            joins.prepare(joins.epoch, wifi) {
                joins.decline(this)
                answered.countDown()
                assertTrue(finish.await(3, TimeUnit.SECONDS))
                false
            }!!
        val worker = runAsync(first)
        assertTrue(answered.await(2, TimeUnit.SECONDS))
        val other = wifi.copy(btLinkId = 2L)
        val second = joins.prepare(joins.epoch, other) { true }!!
        try {
            assertFalse(joins.consumeDecline(other.btLinkId, other.ssid))
            assertTrue(joins.consumeDecline(wifi.btLinkId, wifi.ssid))
            assertNull(joins.prepare(joins.epoch, other, completions::add) { error("replaced B") })
        } finally {
            finish.countDown()
        }
        assertFalse(worker.get(2, TimeUnit.SECONDS))
        assertFalse(joins.consumeDecline(wifi.btLinkId, wifi.ssid))
        assertTrue(second())
        assertEquals(listOf(true), completions)
    }

    @Test
    fun closingOneLinkClearsOnlyItsOwnUnconsumedChoice() {
        val other = wifi.copy(btLinkId = 2L)
        for (target in listOf(wifi, other)) {
            val decline =
                joins.prepare(joins.epoch, target) {
                    joins.decline(this)
                    false
                }!!
            assertFalse(decline())
        }
        joins.forgetDecline(1L)
        assertTrue(joins.prepare(joins.epoch, wifi, completions::add) { true }!!())
        assertFalse(joins.prepare(joins.epoch, other, completions::add) { error("reopened dialog") }!!())
        assertEquals(listOf(true, false), completions)
    }

    @Test
    fun newBluetoothSessionWithSameHotspotNeverInheritsPreviousCancellation() {
        val next = wifi.copy(btLinkId = 2L)
        val first =
            joins.prepare(joins.epoch, wifi) {
                joins.decline(this)
                false
            }!!
        assertFalse(first())
        assertTrue(joins.prepare(joins.epoch, next, completions::add) { true }!!())
        assertEquals(listOf(true), completions)
    }

    private fun runAsync(block: () -> Boolean): FutureTask<Boolean> =
        FutureTask { block() }.also {
            Thread(it, "test-wifi-join").apply {
                isDaemon = true
                start()
            }
        }
}
