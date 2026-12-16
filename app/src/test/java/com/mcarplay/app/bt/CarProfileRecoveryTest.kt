package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import android.media.AudioDeviceInfo
import com.mcarplay.app.bt.CarProfileRecovery.Commands
import com.mcarplay.app.bt.CarProfileRecovery.Profile
import com.mcarplay.app.bt.CarProfileRecovery.Result
import com.mcarplay.app.bt.CarProfileRecovery.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CarProfileRecoveryTest {
    private val current = AtomicBoolean(true)
    private val actions = mutableListOf<String>()
    private val acceptedTimes = mutableListOf<Long>()
    private var time = 0L
    private var bonded = true
    private var audioIdle: Boolean? = true
    private var musicActive = false
    private var outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val media = FakeProfile("media")
    private val calls = FakeProfile("calls")

    private inner class FakeProfile(
        val name: String,
    ) : Profile {
        override var available = true
        var state = State.CONNECTED
        var canRestore = true
        var playing: Boolean? = false
        var readState: () -> State = { state }
        var prepare: () -> Unit = {}
        var disconnect: () -> Boolean = {
            state = State.DISCONNECTED
            true
        }
        var connect: () -> Boolean = {
            state = State.CONNECTING
            true
        }

        override fun recoveryState(): State = readState()

        override fun isPlaying(): Boolean? {
            check(this === media)
            return playing
        }

        override fun prepareRecovery(): Commands? {
            check(this === media)
            prepare()
            if (!canRestore) return null
            return Commands(
                disconnect = {
                    actions.add("-$name")
                    disconnect()
                },
                connect = {
                    actions.add("+$name")
                    connect()
                },
            )
        }
    }

    private fun request(
        headset: Profile? = calls,
        media: Profile? = this.media,
        manual: Boolean = false,
        duringWait: () -> Unit = {},
    ): Result =
        CarProfileRecovery(
            isCurrent = current::get,
            isBonded = { bonded },
            audioIdle = { audioIdle },
            musicActive = { musicActive },
            outputTypes = { outputs },
            acquire = {
                when (it) {
                    BluetoothProfile.A2DP -> media
                    BluetoothProfile.HEADSET -> headset
                    else -> error("Unexpected profile")
                }
            },
            now = { time },
            sleep = {
                time += it
                duringWait()
            },
        ).request(allowMediaInterruption = manual) { sentAt ->
            actions.add("accepted")
            acceptedTimes.add(sentAt)
        }

    @Test
    fun acceptedDisconnectReportsTimeBeforeSystemCallEvenWhenAclLossComesFirst() {
        var aclLossAt = 0L
        media.prepare = { time = 125L }
        media.disconnect = {
            assertTrue(acceptedTimes.isEmpty())
            aclLossAt = time + 25L
            media.state = State.DISCONNECTED
            time = aclLossAt + 170L
            true
        }
        assertEquals(Result.REQUESTED, request())
        assertEquals(listOf(125L), acceptedTimes)
        assertTrue(acceptedTimes.single() < aclLossAt)
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun waitsForActualMediaDisconnectAndNeverTouchesConnectedHeadset() {
        calls.canRestore = false
        media.disconnect = {
            media.state = State.DISCONNECTING
            true
        }
        val result =
            request {
                assertEquals(listOf("-media", "accepted"), actions)
                media.state = if (time < 200L) State.CHANGING else State.DISCONNECTED
            }
        assertEquals(Result.REQUESTED, result)
        assertEquals(200L, time)
        assertEquals(listOf("-media", "accepted", "+media"), actions)
        assertEquals(State.CONNECTED, calls.state)
    }

    @Test
    fun headsetAloneDoesNotQualifyEvenWithManualConfirmation() {
        media.state = State.DISCONNECTED
        assertEquals(Result.INACTIVE, request())
        assertEquals(Result.INACTIVE, request(manual = true))
        assertTrue(actions.isEmpty())
    }

    @Test
    fun activeMediaRequiresConfirmationAndUnknownPlaybackAlwaysBlocks() {
        media.playing = null
        assertEquals(Result.UNAVAILABLE, request())
        assertEquals(Result.UNAVAILABLE, request(manual = true))
        media.playing = true
        assertEquals(Result.MEDIA_ACTIVE, request())
        assertTrue(actions.isEmpty())
        calls.state = State.DISCONNECTED
        assertEquals(Result.REQUESTED, request(manual = true))
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun playbackStartingDuringPreparationPreventsAutomaticDisconnect() {
        media.prepare = { media.playing = true }
        assertEquals(Result.MEDIA_ACTIVE, request())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun systemMusicBlocksAutomaticDisconnectEvenWhenA2dpReportsIdle() {
        media.playing = false
        media.prepare = { musicActive = true }
        assertEquals(Result.MEDIA_ACTIVE, request())
        assertTrue(actions.isEmpty())
        assertEquals(Result.REQUESTED, request(manual = true))
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun protectsOtherAudioOutputsEvenWhenConfirmed() {
        outputs = emptyList()
        assertEquals(Result.UNAVAILABLE, request(manual = true))
        val protectedTypes =
            listOf(
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )
        for (type in protectedTypes) {
            outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type)
            assertEquals(Result.BUSY, request())
            assertEquals(Result.BUSY, request(manual = true))
        }
        assertTrue(actions.isEmpty())
        outputs = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(Result.REQUESTED, request())
    }

    @Test
    fun refusesMissingOrUnknownStateAndActiveCallsEvenWhenConfirmed() {
        assertEquals(Result.UNAVAILABLE, request(headset = null))
        for (profile in listOf(media, calls)) {
            for (state in listOf(State.CONNECTING, State.DISCONNECTING, State.CHANGING, State.OCCUPIED)) {
                profile.state = state
                assertEquals(Result.BUSY, request(manual = true))
            }
            profile.state = State.UNKNOWN
            assertEquals(Result.UNAVAILABLE, request())
            profile.state = State.CONNECTED
        }
        calls.state = State.IN_CALL
        assertEquals(Result.IN_CALL, request())
        assertEquals(Result.IN_CALL, request(manual = true))
        calls.state = State.DISCONNECTED
        audioIdle = false
        assertEquals(Result.IN_CALL, request(manual = true))
        audioIdle = null
        assertEquals(Result.UNAVAILABLE, request())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun requiresAvailableMediaCommandsBeforeDisconnect() {
        media.canRestore = false
        assertEquals(Result.RESTRICTED, request())
        media.prepare = { throw InvocationTargetException(SecurityException()) }
        assertEquals(Result.RESTRICTED, request())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun rechecksBothProfilesBondAndSessionAfterPreparation() {
        media.prepare = { calls.available = false }
        assertEquals(Result.UNAVAILABLE, request())
        calls.available = true
        media.prepare = { media.state = State.OCCUPIED }
        assertEquals(Result.BUSY, request())
        media.state = State.CONNECTED
        media.prepare = { bonded = false }
        assertEquals(Result.NOT_BONDED, request())
        bonded = true
        media.prepare = { current.set(false) }
        assertEquals(Result.CANCELLED, request())
        assertTrue(actions.isEmpty())
    }

    @Test
    fun rejectedDisconnectDoesNotNotifyOrReconnect() {
        media.disconnect = { false }
        assertEquals(Result.REJECTED, request())
        assertEquals(listOf("-media"), actions)
        assertTrue(acceptedTimes.isEmpty())
    }

    @Test
    fun acceptedDisconnectNotifiesBeforeFailedReconnect() {
        media.connect = { throw IllegalAccessException() }
        assertEquals(Result.RESTRICTED, request())
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun neverConnectsOnUnconfirmedDisconnect() {
        media.disconnect = { true }
        assertEquals(Result.TIMEOUT, request())
        assertEquals(1_500L, time)
        assertEquals(listOf("-media", "accepted"), actions)
    }

    @Test
    fun acceptedDisconnectThatStaysDisconnectingRestoresMediaOnTimeout() {
        media.disconnect = {
            media.state = State.DISCONNECTING
            true
        }
        assertEquals(Result.TIMEOUT, request())
        assertEquals(1_500L, time)
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun missingMediaOrEarlyCancelOrUnbondedStopsBeforeCommands() {
        assertEquals(Result.UNAVAILABLE, request(media = null))
        current.set(false)
        assertEquals(Result.CANCELLED, request())
        current.set(true)
        bonded = false
        assertEquals(Result.NOT_BONDED, request())
        bonded = true
        assertTrue(actions.isEmpty())
    }

    @Test
    fun reconnectingDuringWaitReportsBusyWithoutConnect() {
        media.disconnect = {
            media.state = State.DISCONNECTING
            true
        }
        assertEquals(Result.BUSY, request { media.state = State.CONNECTING })
        assertEquals(listOf("-media", "accepted"), actions)
    }

    @Test
    fun rejectedOrCancelledReconnectIsReported() {
        media.connect = { false }
        assertEquals(Result.REJECTED, request())
        assertEquals(listOf("-media", "accepted", "+media"), actions)
        actions.clear()
        media.state = State.CONNECTED
        media.connect = {
            current.set(false)
            true
        }
        assertEquals(Result.CANCELLED, request())
        assertEquals(listOf("-media", "accepted", "+media"), actions)
    }

    @Test
    fun automaticReconnectBetweenChecksPreventsDuplicateRequest() {
        media.disconnect = {
            media.readState = {
                media.readState = { State.CONNECTING }
                State.DISCONNECTED
            }
            true
        }
        assertEquals(Result.BUSY, request())
        assertEquals(listOf("-media", "accepted"), actions)
    }

    @Test
    fun newCallOrAnotherDeviceStopsFurtherCommands() {
        media.disconnect = {
            audioIdle = false
            true
        }
        assertEquals(Result.IN_CALL, request(manual = true))
        assertEquals(listOf("-media", "accepted"), actions)
        actions.clear()
        audioIdle = true
        media.disconnect = { true }
        assertEquals(Result.BUSY, request { calls.state = State.OCCUPIED })
        assertEquals(listOf("-media", "accepted"), actions)
        actions.clear()
        calls.state = State.CONNECTED
        assertEquals(Result.BUSY, request { outputs = listOf(AudioDeviceInfo.TYPE_HEARING_AID) })
        assertEquals(listOf("-media", "accepted"), actions)
    }

    @Test
    fun cancellationWhileWaitingForDisconnectPreventsLateReconnect() {
        media.disconnect = { true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result =
                worker.submit(
                    Callable {
                        request {
                            entered.countDown()
                            assertTrue(release.await(2, TimeUnit.SECONDS))
                            media.state = State.DISCONNECTED
                        }
                    },
                )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            current.set(false)
            release.countDown()
            assertEquals(Result.CANCELLED, result.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("-media", "accepted"), actions)
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun inboundDuringSystemCallsPreventsAnyFurtherCommands() {
        media.disconnect = {
            current.set(false)
            true
        }
        assertEquals(Result.CANCELLED, request())
        assertEquals(listOf("-media", "accepted"), actions)
    }

    @Test
    fun cancellationTakesPrecedenceOverLateSystemError() {
        media.disconnect = {
            current.set(false)
            throw IllegalStateException()
        }
        assertEquals(Result.CANCELLED, request())
        assertEquals(listOf("-media"), actions)
    }

    @Test
    fun interruptedWaitPreservesInterruptAndPreventsReconnect() {
        media.disconnect = { true }
        try {
            assertEquals(Result.CANCELLED, request { throw InterruptedException() })
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("-media", "accepted"), actions)
        } finally {
            Thread.interrupted()
        }
    }
}
