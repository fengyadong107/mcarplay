package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import com.mcarplay.app.bt.BtProfiles.ConnectResult
import com.mcarplay.app.bt.CarProfileConnect.Profile
import com.mcarplay.app.bt.CarProfileConnect.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CarProfileConnectTest {
    private val current = AtomicBoolean(true)
    private val requests = mutableListOf<String>()

    private class FakeProfile(
        val state: State = State.IDLE,
        val connect: (() -> Boolean)? = null,
    ) : Profile {
        override var available = true

        override fun state(): State = state

        override fun prepare(): (() -> Boolean)? = connect
    }

    private fun request(
        media: Profile? = FakeProfile { requests.add("media") },
        calls: Profile? = FakeProfile { requests.add("calls") },
        allowMedia: Boolean = true,
        allowCalls: Boolean = true,
        isBonded: () -> Boolean = { true },
    ): ConnectResult =
        CarProfileConnect(current::get, isBonded) { id ->
            when (id) {
                BluetoothProfile.A2DP -> media
                BluetoothProfile.HEADSET -> calls
                else -> error("Unexpected profile")
            }
        }.request(allowMedia, allowCalls)

    @Test
    fun prefersMediaWhenBothProfilesAreAllowed() {
        assertEquals(ConnectResult.REQUESTED, request())
        assertEquals(listOf("media"), requests)
        requests.clear()
        assertEquals(ConnectResult.REQUESTED, request(media = FakeProfile()))
        assertEquals(listOf("calls"), requests)
    }

    @Test
    fun singleProfileReceiverOnlyRequestsItsAdvertisedService() {
        assertEquals(ConnectResult.REQUESTED, request(allowMedia = false))
        assertEquals(listOf("calls"), requests)
        requests.clear()
        assertEquals(ConnectResult.REQUESTED, request(allowCalls = false))
        assertEquals(listOf("media"), requests)
        requests.clear()
        assertEquals(ConnectResult.RESTRICTED, request(media = FakeProfile(), allowCalls = false))
        assertEquals(ConnectResult.RESTRICTED, request(calls = FakeProfile(), allowMedia = false))
        assertEquals(ConnectResult.UNAVAILABLE, request(allowMedia = false, allowCalls = false))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun refusalDoesNotCauseAnotherRequest() {
        val media =
            FakeProfile {
                requests.add("media")
                false
            }
        assertEquals(ConnectResult.REJECTED, request(media))
        assertEquals(listOf("media"), requests)
    }

    @Test
    fun activeOrBusyProfilesAreLeftAloneAndTimeoutIsNotIdle() {
        for (state in listOf(State.ACTIVE, State.BUSY)) {
            val expected = if (state == State.ACTIVE) ConnectResult.ALREADY_ACTIVE else ConnectResult.UNAVAILABLE
            val profile = FakeProfile(state) { requests.add("busy") }
            assertEquals(expected, request(media = profile))
            assertEquals(expected, request(calls = profile))
            assertEquals(expected, request(media = profile, allowMedia = false))
            assertEquals(expected, request(calls = profile, allowCalls = false))
        }
        assertEquals(ConnectResult.UNAVAILABLE, request(media = null))
        assertEquals(ConnectResult.UNAVAILABLE, request(calls = null))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun hiddenMethodAndDeniedAccessAreDistinguishedFromServiceFailure() {
        assertEquals(ConnectResult.RESTRICTED, request(media = FakeProfile(), calls = FakeProfile()))
        assertEquals(ConnectResult.RESTRICTED, request(isBonded = { throw SecurityException() }))
        assertEquals(ConnectResult.RESTRICTED, request(media = FakeProfile { throw IllegalAccessException() }))
        assertEquals(ConnectResult.RESTRICTED, request(media = FakeProfile { throw InvocationTargetException(SecurityException()) }))
        assertEquals(ConnectResult.UNAVAILABLE, request(media = FakeProfile { throw IllegalStateException() }))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun missingOrRevokedBondNeverConnects() {
        assertEquals(ConnectResult.NOT_BONDED, request(isBonded = { false }))
        var bonded = true
        assertEquals(ConnectResult.NOT_BONDED, request(isBonded = { bonded.also { bonded = false } }))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun serviceRestartInvalidatesBothProfilesBeforeRequest() {
        for (invalidateMedia in listOf(true, false)) {
            val media = FakeProfile { requests.add("media") }
            val calls = FakeProfile { requests.add("calls") }
            var checks = 0
            val result =
                request(media, calls) {
                    if (++checks == 2) (if (invalidateMedia) media else calls).available = false
                    true
                }
            assertEquals(ConnectResult.UNAVAILABLE, result)
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun stopWhileSystemIsHandlingRequestDiscardsLateResult() {
        val media =
            FakeProfile {
                requests.add("media")
                current.set(false)
                true
            }
        assertEquals(ConnectResult.CANCELLED, request(media))
        assertEquals(listOf("media"), requests)
    }

    @Test
    fun stopWhileAcquiringProxyPreventsFurtherWork() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val acquired = mutableListOf<Int>()
        try {
            val result =
                worker.submit(
                    Callable {
                        CarProfileConnect(current::get, { true }) { id ->
                            acquired.add(id)
                            entered.countDown()
                            assertTrue(release.await(2, TimeUnit.SECONDS))
                            FakeProfile { requests.add("stale") }
                        }.request()
                    },
                )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            current.set(false)
            release.countDown()
            assertEquals(ConnectResult.CANCELLED, result.get(2, TimeUnit.SECONDS))
            assertEquals(listOf(BluetoothProfile.A2DP), acquired)
            assertTrue(requests.isEmpty())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun inboundDuringFinalBondCheckPreventsConnect() {
        var checks = 0
        val result =
            request {
                if (++checks == 2) current.set(false)
                true
            }
        assertEquals(ConnectResult.CANCELLED, result)
        assertTrue(requests.isEmpty())
    }
}
