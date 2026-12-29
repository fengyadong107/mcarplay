package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicReplyObserverTest {
    private var now = 100L
    private val logs = mutableListOf<String>()
    private val observer = MicReplyObserver({ logs.add(it) }, { now })
    private val silence = CarLifeAudioEvent.Pcm(ByteArray(16), 16_000, 1)
    private val signal = CarLifeAudioEvent.Pcm(byteArrayOf(0, 0, 0, 13), 16_000, 1)

    @Test
    fun captureStopSeparatesRequestFromReleaseAndLateAudioByChannel() {
        observer.begin(7, CarMicExperiment.C_100)
        observer.onAudio(CarLifeChannel.MEDIA, CarLifeAudioEvent.Init(16_000, 1, 16), true, true)
        now += 25
        observer.onAudio(CarLifeChannel.MEDIA, silence, false, false)
        observer.onAudio(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(CarLifeProtocol.MEDIA_STOP), false, false)
        observer.onPacketSent()
        assertTrue(logs.isEmpty())

        observer.onCaptureStopped(7)
        val request = logs.single()
        assertTrue("round=7 mode=C_100 phase=request" in request)
        assertTrue("udpPackets=1 firstUdpMs=25" in request)
        assertTrue("MEDIA{init=1 stop=1 pcm=1 nonzero=0 firstPcmMs=25 firstNonzeroMs=-1" in request)

        now += 100
        observer.onAudio(CarLifeChannel.TTS, signal, false, true)
        observer.onAudio(CarLifeChannel.VOICE, signal, null, false)
        now += 2_900
        observer.end(7)
        observer.onAudio(CarLifeChannel.MEDIA, silence, true, true)
        now += 10
        observer.onAudio(CarLifeChannel.MEDIA, signal, true, true)
        observer.onPacketSent()
        now += 4_990
        observer.tick()

        val reply = logs.last()
        assertTrue("phase=after-stop reason=window elapsedMs=8000 udpPackets=1 firstUdpMs=3010" in reply)
        assertTrue("MEDIA{init=0 stop=0 pcm=2 nonzero=1 firstPcmMs=3000 firstNonzeroMs=3010" in reply)
        assertTrue("phone=2 car=0 unknown=0 running=2 nonzeroPhoneRunning=1" in reply)
        assertTrue("TTS{init=0 stop=0 pcm=1 nonzero=1 firstPcmMs=100 firstNonzeroMs=100 phone=0 car=1" in reply)
        assertTrue("VOICE{init=0 stop=0 pcm=1 nonzero=1 firstPcmMs=100 firstNonzeroMs=100 phone=0 car=0 unknown=1 running=0" in reply)
        assertFalse("0, 0, 0, 13" in reply)
    }

    @Test
    fun ignoredRecognitionsMarkPossibleOverlapWithoutClosingOrExtendingTheReplyWindow() {
        observer.begin(7, CarMicExperiment.C_100)
        assertNull(observer.afterStopRound)
        observer.onIgnoredRecognition(now, 7)
        val stoppedAt = now
        observer.onCaptureStopped(7)
        val request = logs.single()
        assertFalse("possibleOverlap" in request || "ignoredRequests" in request || "firstIgnoredRequestMs" in request)
        now = stoppedAt + 3_076
        observer.end(7)
        now = stoppedAt + 3_495
        observer.onIgnoredRecognition(now, 7)
        now = stoppedAt + 3_497
        observer.onIgnoredRecognition(now, 7)
        now = stoppedAt + 8_075
        observer.tick()
        assertEquals(1, logs.size)
        observer.onAudio(CarLifeChannel.TTS, signal, true, true)
        observer.onPacketSent()
        now++
        observer.tick()

        assertEquals(2, logs.size)
        val reply = logs.last()
        assertTrue("phase=after-stop reason=window elapsedMs=8076 udpPackets=1 firstUdpMs=8075" in reply)
        assertTrue("TTS{init=0 stop=0 pcm=1 nonzero=1 firstPcmMs=8075 firstNonzeroMs=8075" in reply)
        assertTrue("possibleOverlap=true ignoredRequests=2 firstIgnoredRequestMs=3495" in reply)
        assertNull(observer.afterStopRound)
    }

    @Test
    fun injectionCountsPacketsWithoutPcmAndIgnoresActivityAtDeadlineEvenIfTickIsLate() {
        observer.begin(1, CarMicExperiment.A1)
        observer.end(1)
        now += MicReplyObserver.WINDOW_MS - 1
        observer.onPacketSent()
        observer.end(1)
        observer.tick()
        assertEquals(1, logs.size)
        now++
        observer.onIgnoredRecognition(now, 1)
        observer.onAudio(CarLifeChannel.VOICE, signal, true, true)
        observer.onPacketSent()
        now += 300
        observer.onIgnoredRecognition(now, 1)
        observer.tick()
        observer.tick()
        assertEquals(2, logs.size)
        assertTrue("elapsedMs=5000 udpPackets=1 firstUdpMs=4999" in logs.last())
        assertTrue("VOICE{init=0 stop=0 pcm=0 nonzero=0" in logs.last())
        assertTrue("possibleOverlap=false ignoredRequests=0 firstIgnoredRequestMs=-1" in logs.last())
        assertFalse(logs.any { "今天天气" in it })
    }

    @Test
    fun silenceWithoutCallbacksStillSettlesAndCaptureOnlyDoesNotStartAnotherWindow() {
        assertFalse(observer.observing)
        observer.begin(2, CarMicExperiment.C_100)
        observer.end(2)
        assertTrue(observer.observing)
        now += MicReplyObserver.WINDOW_MS
        observer.tick()
        assertFalse(observer.observing)
        observer.begin(3, CarMicExperiment.B0_100)
        assertFalse(observer.observing)
        observer.onPacketSent()
        observer.begin(4, CarMicExperiment.A1_NO_INPUT)
        assertFalse(observer.observing)
        observer.reset()
        assertEquals(2, logs.size)
        assertTrue(logs.all { "round=2" in it && "udpPackets=0 firstUdpMs=-1" in it && "pcm=1" !in it })
    }

    @Test
    fun fastFeedbackFlushesAfterStopBeforeExportAndIgnoresLateCallbacks() {
        observer.begin(8, CarMicExperiment.C_100)
        observer.feedbackComplete(8)
        assertTrue(logs.isEmpty())
        observer.onCaptureStopped(8)
        observer.onAudio(CarLifeChannel.VOICE, signal, true, true)
        now += 3_000
        observer.onIgnoredRecognition(now, 8)
        observer.onIgnoredRecognition(now - 3_000, 8)
        observer.onIgnoredRecognition(now - 3_001, 8)
        observer.end(8)
        now += 250
        observer.onPacketSent()
        observer.feedbackComplete(8)
        assertFalse(observer.observing)
        assertEquals(2, logs.size)
        assertTrue("round=8 mode=C_100 phase=after-stop reason=feedback elapsedMs=3250 udpPackets=1" in logs.last())
        assertTrue("VOICE{init=0 stop=0 pcm=1 nonzero=1" in logs.last())
        assertTrue("possibleOverlap=true ignoredRequests=2 firstIgnoredRequestMs=0" in logs.last())

        observer.onIgnoredRecognition(now, 8)
        observer.feedbackComplete(8)
        observer.begin(9, CarMicExperiment.A1)
        observer.end(9)
        now += MicReplyObserver.WINDOW_MS - 250
        observer.feedbackComplete(8)
        observer.tick()
        assertTrue(observer.observing)
        assertEquals(3, logs.size)
        now += 250
        observer.feedbackComplete(9)
        observer.tick()
        assertFalse(observer.observing)
        assertEquals(4, logs.size)
        assertTrue("round=9 mode=A1 phase=after-stop reason=window elapsedMs=5000" in logs.last())
        assertTrue("possibleOverlap=false ignoredRequests=0 firstIgnoredRequestMs=-1" in logs.last())
    }

    @Test
    fun staleIgnoredRecognitionCannotMarkAnotherRoundStoppedInTheSameMillisecond() {
        observer.begin(4, CarMicExperiment.A1)
        observer.end(4)
        val oldRound = requireNotNull(observer.afterStopRound)
        observer.onIgnoredRecognition(now, oldRound)
        observer.begin(5, CarMicExperiment.C_100)
        assertTrue("round=4 mode=A1 phase=after-stop reason=next" in logs.last())
        assertTrue("possibleOverlap=true ignoredRequests=1 firstIgnoredRequestMs=0" in logs.last())
        assertNull(observer.afterStopRound)
        observer.onCaptureStopped(5)
        observer.onIgnoredRecognition(now, oldRound)
        observer.reset()
        observer.onIgnoredRecognition(now, 5)
        observer.reset()

        assertNull(observer.afterStopRound)
        assertEquals(4, logs.size)
        assertTrue("round=5 mode=C_100 phase=after-stop reason=reset" in logs.last())
        assertTrue("possibleOverlap=false ignoredRequests=0 firstIgnoredRequestMs=-1" in logs.last())
    }

    @Test
    fun nextRoundAndResetFlushOnlyOnceAndIgnoreStaleCompletions() {
        observer.begin(4, CarMicExperiment.A1)
        observer.end(4)
        observer.onPacketSent()
        observer.begin(5, CarMicExperiment.C_100)
        assertTrue("round=4 mode=A1 phase=after-stop reason=next" in logs.last())
        observer.onCaptureStopped(4)
        observer.end(4)
        now += MicReplyObserver.WINDOW_MS
        observer.tick()
        assertEquals(2, logs.size)
        observer.reset()
        observer.onAudio(CarLifeChannel.MEDIA, signal, true, true)
        observer.end(5)
        observer.reset()
        assertEquals(3, logs.size)
        assertTrue("round=5 mode=C_100 phase=request reason=reset elapsedMs=5000 udpPackets=0" in logs.last())
    }
}
