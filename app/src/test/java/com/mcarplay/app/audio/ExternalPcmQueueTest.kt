package com.mcarplay.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPcmQueueTest {
    private val queue = ExternalPcmQueue(44_100)
    private val pacer = ExternalAudioPacer(1024, 44_100)
    private val frame = ByteArray(4096)
    private val ms = 1_000_000L

    private fun enqueue(
        number: Int,
        kind: ExternalPcmKind = ExternalPcmKind.MUSIC,
        at: Long = number * 40 * ms,
    ) = queue.offer(ByteArray(7056) { number.toByte() }, kind, at)

    @Test
    fun mediaGapAndBridgeDelayUseSeparateTimestampsAndExcludeStopIntervals() {
        queue.offer(frame, ExternalPcmKind.MUSIC, now = 10 * ms, receivedNs = 0)
        queue.offer(frame, ExternalPcmKind.MIXED, now = 410 * ms, receivedNs = 40 * ms)
        val stats = queue.summary()
        assertTrue(stats, "sourceGapMaxMs=40 bridgeMaxMs=370 inputGapMaxMs=400" in stats)
        queue.mediaStopped()
        queue.offer(frame, ExternalPcmKind.PROMPT, now = 1_200 * ms, receivedNs = 500 * ms)
        queue.offer(frame, ExternalPcmKind.MUSIC, now = 10_000 * ms, receivedNs = 9_999 * ms)
        val resumed = queue.summary()
        assertTrue(resumed, "sourceGapMaxMs=0 bridgeMaxMs=1" in resumed)
    }

    @Test
    fun continuousMusicCatchesUpWithoutDropsOrSilenceBelowSkipThreshold() {
        for (pauseMs in listOf(300, 400, 600, 800, 1000)) {
            checkCatchUp(pauseMs, mixedChunk = null)
        }
    }

    @Test
    fun promptStaysInItsOriginalSlotsWhenCatchingUp() {
        checkCatchUp(800, mixedChunk = 14)
    }

    private fun checkCatchUp(
        pauseMs: Int,
        mixedChunk: Int?,
    ) {
        val input = ExternalPcmQueue(44_100)
        val clock = ExternalAudioPacer(1024, 44_100)
        val now = pauseMs * ms
        input.offer(ByteArray(7056), ExternalPcmKind.MUSIC, 0L)
        assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, frame, 0))
        for (i in 1..pauseMs / 40) {
            val kind = if (i == mixedChunk) ExternalPcmKind.MIXED else ExternalPcmKind.MUSIC
            input.offer(ByteArray(7056) { i.toByte() }, kind, i * 40 * ms)
        }
        while (clock.deadline(clock.slots) <= now) {
            val slot = clock.slots
            assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, frame, now))
            val expected = ByteArray(frame.size) { ((slot * frame.size + it) / 7056).toByte() }
            assertArrayEquals("pauseMs=$pauseMs slot=$slot", expected, frame)
        }
        assertTrue(input.next(clock, frame, now) is ExternalAudioPacer.Step.Wait)
        assertTrue(input.summary().contains("staleDropMs=0"))
    }

    @Test
    fun skipRecoversFromOldMusicIncludingThePartlyConsumedHeadWithoutMovingExtraSlots() {
        enqueue(0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        for (i in 1..26) enqueue(i)
        val now = 1050 * ms
        assertEquals(ExternalAudioPacer.Step.Skip(44), queue.next(pacer, frame, now))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertEquals(46L, pacer.slots)
        assertTrue(frame.all { it == 24.toByte() })
        val summary = queue.summary()
        assertTrue(summary, summary.contains("staleDropMs=936"))
        assertTrue(summary, summary.contains("ageMaxMs=1050"))
        assertTrue(summary, summary.contains("inputGapMaxMs=40"))
        assertTrue(queue.summary().contains("staleDropMs=0"))
    }

    @Test
    fun anotherStallAfterSkipDefersTrimmingUntilTheLastDueSlot() {
        enqueue(0)
        queue.next(pacer, frame, 0)
        for (i in 1..26) enqueue(i)
        assertEquals(ExternalAudioPacer.Step.Skip(44), queue.next(pacer, frame, 1050 * ms))
        for (i in 27..34) enqueue(i)
        val now = pacer.deadline(59)
        while (pacer.slots < 59) {
            assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        }
        assertTrue(queue.summary().contains("staleDropMs=0"))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertTrue(frame.all { it == 32.toByte() })
        assertTrue(queue.next(pacer, frame, now) is ExternalAudioPacer.Step.Wait)
    }

    @Test
    fun recoveryStopsBeforePromptOrMixedAudioAndRetainsItsTail() {
        enqueue(0)
        queue.next(pacer, frame, 0)
        for (i in 1..26) enqueue(i, if (i == 7) ExternalPcmKind.MIXED else ExternalPcmKind.MUSIC)
        val now = 1050 * ms
        queue.next(pacer, frame, now)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertTrue(frame.all { it == 7.toByte() })
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, pacer.deadline(pacer.slots)))
        assertTrue(frame.take(7056 - frame.size).all { it == 7.toByte() })
        assertEquals(8, frame.last().toInt())
    }

    @Test
    fun mixedMediaKeepsMusicRecoveryActiveAndStopsAtFirstActualPromptSampleBlock() {
        var now = 0L
        val mixer = AudioDuckingMixer<String>(44_100) { now }
        val music = ByteArray(7056)
        queue.offer(mixer.media(music), mixer.lastMediaKind, now)
        queue.next(pacer, frame, now)
        var firstMixed = ByteArray(0)
        for (i in 1..26) {
            now = i * 40 * ms
            if (i == 15) mixer.prompt("tts", ByteArray(7056 * 8) { 7 })
            val output = mixer.media(music)
            if (i == 21) firstMixed = output.copyOf(frame.size)
            queue.offer(output, mixer.lastMediaKind, now)
        }
        now = 1050 * ms
        assertEquals(ExternalAudioPacer.Step.Skip(44), queue.next(pacer, frame, now))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertTrue(firstMixed.any { it != 0.toByte() })
        assertArrayEquals(firstMixed, frame)
        assertTrue(queue.summary().contains("staleDropMs=816"))
    }

    @Test
    fun standalonePromptDoesNotReactivateMusicTrimmingAfterStop() {
        enqueue(0)
        queue.next(pacer, frame, 0)
        for (i in 1..25) enqueue(i)
        queue.mediaStopped()
        enqueue(26, ExternalPcmKind.PROMPT)
        val now = 1050 * ms
        assertEquals(ExternalAudioPacer.Step.Skip(44), queue.next(pacer, frame, now))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertEquals(0, frame.first().toInt())
        assertTrue(queue.summary().contains("staleDropMs=0"))
    }

    @Test
    fun queueOwnsItsCopyEvenWhenMusicBypassesMixing() {
        val music = ByteArray(7056) { 42 }
        val mixer = AudioDuckingMixer<String>(44_100)
        queue.offer(mixer.media(music), mixer.lastMediaKind, 0L)
        music.fill(0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0L))
        assertTrue(frame.all { it == 42.toByte() })
    }

    @Test
    fun stoppedMediaDoesNotTrimEvenWithARecentBlockAndASkip() {
        enqueue(0)
        queue.next(pacer, frame, 0)
        for (i in 1..26) enqueue(i)
        queue.mediaStopped()
        val now = 1050 * ms
        assertEquals(ExternalAudioPacer.Step.Skip(44), queue.next(pacer, frame, now))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, now))
        assertEquals(0, frame.first().toInt())
        assertTrue(queue.summary().contains("staleDropMs=0"))
    }

    @Test
    fun freshBurstIsNeverDroppedByDepthAlone() {
        repeat(20) { enqueue(it, at = 0) }
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 80 * ms))
        assertTrue(frame.all { it == 0.toByte() })
        assertTrue(queue.summary().contains("staleDropMs=0"))
    }

    @Test
    fun sparseInputIsNotTrimmedByAgeAlone() {
        enqueue(1)
        enqueue(2, at = 1000 * ms)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 1000 * ms))
        assertTrue(frame.all { it == 1.toByte() })
    }

    @Test
    fun overflowPreservesPendingPromptAndWaitIsBounded() {
        assertFalse(queue.awaitFrame(frame.size, 1L))
        enqueue(1, ExternalPcmKind.PROMPT)
        for (i in 2..65) enqueue(i)
        assertTrue(queue.awaitFrame(frame.size, 1L))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 2600 * ms))
        assertTrue(frame.all { it == 1.toByte() })
        assertTrue(queue.summary().contains("overflowChunks=1"))
        queue.clear()
        assertFalse(queue.awaitFrame(frame.size, 1L))
    }
}
