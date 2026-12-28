package com.mcarplay.app.net

import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkBindingTest {
    private fun endpoint(port: Int) = CarPlayEndpoint("car", "", 0, 0, port, null, null, null, emptyList())

    @Test
    fun lossDuringDiscoveryKeepsOnlyTheLatestRealEndpointForRejoining() {
        val environment = Environment()
        val owner = Any()
        val binding = environment.binding
        binding.replaceRequest(owner)
        val network = environment.liveNetwork(111)
        val late = endpoint(7000)
        for (receivedBeforeLoss in listOf(true, false)) {
            assertTrue(binding.bind(owner, network))
            val attempt = EndpointAttempt()
            val joined = checkNotNull(binding.currentBinding())
            attempt.discover(joined)
            if (receivedBeforeLoss) attempt.pending = late
            val merged = attempt.pending
            assertTrue(
                binding.lost(owner, network) { lost ->
                    assertFalse(Thread.holdsLock(binding))
                    assertSame(joined, lost)
                    assertTrue(attempt.networkLost)
                },
            )
            if (!receivedBeforeLoss) attempt.pending = late
            assertFalse(attempt.publish(merged) { error("published after network loss") })
            assertSame(late, attempt.takePending())
            assertNull(attempt.takePending())
        }
        val stopped = EndpointAttempt()
        stopped.discover(null)
        assertTrue(stopped.networkLost)
        stopped.pending = late
        assertNull(stopped.takePending(cancelled = true))
        assertNull(stopped.takePending())
    }

    @Test
    fun closingBluetoothAfterDiscoveryCleanupRevokesQueuedRetryButPreservesPublishedSession() {
        val waiting = EndpointAttempt()
        assertNull(waiting.afterIdleLinkClosed())
        val attempt = EndpointAttempt()
        attempt.discover(null)
        val late = endpoint(7000)
        attempt.pending = late
        val retry = attempt.takePending()
        assertSame(late, retry)
        assertNull(attempt.afterIdleLinkClosed())

        val published = EndpointAttempt()
        assertTrue(published.publish(null) {})
        assertSame(published, published.afterIdleLinkClosed())
    }

    @Test
    fun publishingAndChangingTheBindingAreExclusiveAndDiscoveryEndsAtFirstPublish() {
        val environment = Environment()
        val binding = environment.binding
        val owner = Any()
        val network = environment.liveNetwork(111)
        binding.replaceRequest(owner)
        assertTrue(binding.bind(owner, network))
        val attempt = EndpointAttempt()
        attempt.discover(binding.currentBinding())
        val merged = endpoint(7000)
        val newer = endpoint(7001)
        attempt.pending = newer
        var count = 0
        assertTrue(
            attempt.publish(merged) {
                assertTrue(Thread.holdsLock(binding))
                count++
            },
        )
        assertSame(newer, attempt.takePending())
        assertTrue(binding.lost(owner, network))
        assertFalse(attempt.networkLost)
        assertTrue(attempt.publish(null) { count++ })
        assertEquals(2, count)
    }

    @Test
    fun publishedEndpointIsConsumedAndRecoveryDoesNotRequireOrdinaryDiscovery() {
        val environment = Environment()
        val owner = Any()
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, environment.liveNetwork(111)))
        val first = EndpointAttempt()
        first.discover(environment.binding.currentBinding())
        first.pending = endpoint(7000)
        assertTrue(first.publish(first.pending) {})
        assertNull(first.takePending())
        val verified = EndpointAttempt()
        assertFalse(verified.networkLost)
        assertTrue(verified.publish(null) {})
    }

    @Test
    fun discoveryCannotResumeAfterLossEvenWhenTheSameNetworkReturns() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        val binding = environment.binding
        binding.replaceRequest(owner)
        assertTrue(binding.bind(owner, network))
        val first = checkNotNull(binding.currentBinding())
        assertTrue(binding.bind(owner, TestNetwork(111)))
        assertSame(first, binding.currentBinding())
        assertTrue(first.valid)

        assertTrue(binding.lost(owner, TestNetwork(111)))
        assertFalse(first.valid)
        assertNull(binding.currentBinding())
        assertTrue(binding.bind(owner, network))
        val second = checkNotNull(binding.currentBinding())
        assertNotSame(first, second)
        assertTrue(second.valid)
        assertFalse(first.valid)
    }

    @Test
    fun discoveryRejectsReplacedNetworkAndStaleLossCannotCancelTheNextRequest() {
        val environment = Environment()
        val owner = Any()
        val binding = environment.binding
        binding.replaceRequest(owner)
        assertTrue(binding.bind(owner, environment.liveNetwork(111)))
        val first = checkNotNull(binding.currentBinding())
        val other = environment.liveNetwork(112)
        assertTrue(binding.bind(owner, other))
        val second = checkNotNull(binding.currentBinding())
        assertFalse(first.valid)
        assertFalse(binding.lost(owner, first.network))
        assertTrue(second.valid)

        val replacement = Any()
        binding.replaceRequest(replacement)
        assertFalse(second.valid)
        assertTrue(binding.bind(replacement, other))
        val third = checkNotNull(binding.currentBinding())
        assertFalse(binding.lost(owner, other))
        assertTrue(third.valid)
        assertSame(third, binding.currentBinding())
    }

    @Test
    fun lossWithRecreatedNetworkValueClearsProcessBinding() {
        val environment = Environment()
        val owner = Any()
        val available = environment.liveNetwork(111)
        val lost = TestNetwork(111)
        assertNotSame(available, lost)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, available))

        assertTrue(environment.binding.lost(owner, lost))
        assertNull(environment.binding.current())
        assertEquals(listOf(available, null), environment.bindings)
    }

    @Test
    fun deadNetworkIsNotReusedEvenWhenLossCallbackWasMissed() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        environment.liveIds.clear()

        assertNull(environment.binding.current())
        assertNull(environment.binding.current())
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun retiredRequestCannotBindOrClearReplacementNetwork() {
        val environment = Environment()
        val oldOwner = Any()
        val newOwner = Any()
        val oldNetwork = environment.liveNetwork(111)
        val newNetwork = environment.liveNetwork(112)
        environment.binding.replaceRequest(oldOwner)
        assertTrue(environment.binding.bind(oldOwner, oldNetwork))
        assertSame(oldOwner, environment.binding.replaceRequest(newOwner))
        assertTrue(environment.binding.bind(newOwner, newNetwork))

        assertFalse(environment.binding.bind(oldOwner, oldNetwork))
        assertFalse(environment.binding.lost(oldOwner, TestNetwork(112)))
        assertSame(newNetwork, environment.binding.current())
        assertEquals(listOf(oldNetwork, null, newNetwork), environment.bindings)
    }

    @Test
    fun failedProcessBindingIsNotReportedAsConnected() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        environment.allowBinding = false

        assertFalse(environment.binding.bind(owner, network))
        assertNull(environment.binding.current())
        assertTrue(environment.bindings.isEmpty())
    }

    @Test
    fun lossOfAnotherNetworkDoesNotClearCurrentBinding() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(112)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))

        assertFalse(environment.binding.lost(owner, TestNetwork(111)))
        assertSame(network, environment.binding.current())
    }

    @Test
    fun releaseRejectsCallbacksThatArriveAfterUnregistration() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))

        assertSame(owner, environment.binding.replaceRequest(null))
        assertFalse(environment.binding.isCurrent(owner))
        assertFalse(environment.binding.bind(owner, network))
        assertNull(environment.binding.current())
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun lossAfterProactiveInvalidationIsStillReportedOnce() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        val discovery = checkNotNull(environment.binding.currentBinding())
        environment.liveIds.clear()
        assertNull(environment.binding.current())
        assertFalse(discovery.valid)

        assertTrue("Async onLost after current() must still notify", environment.binding.lost(owner, TestNetwork(111)))
        assertFalse("Notification is one-shot", environment.binding.lost(owner, TestNetwork(111)))
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun invalidatedNetworkOfRetiredRequestIsNotReported() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        environment.liveIds.clear()
        assertNull(environment.binding.current())
        val next = Any()
        environment.binding.replaceRequest(next)

        assertFalse(environment.binding.lost(owner, network))
        assertFalse(environment.binding.lost(next, network))
    }

    private data class TestNetwork(
        val id: Int,
    )

    private class Environment {
        val liveIds = mutableSetOf<Int>()
        val bindings = mutableListOf<TestNetwork?>()
        var allowBinding = true
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = { network ->
                    if (network != null && !allowBinding) {
                        false
                    } else {
                        bindings += network
                        true
                    }
                },
                isUsable = { it.id in liveIds },
            )

        fun liveNetwork(id: Int): TestNetwork = TestNetwork(id).also { liveIds += id }
    }
}
