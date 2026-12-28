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
        queue.mediaStopped(frame.size)
        queue.offer(frame, ExternalPcmKind.PROMPT, now = 1_200 * ms, receivedNs = 500 * ms)
        queue.offer(frame, ExternalPcmKind.MUSIC, now = 10_000 * ms, receivedNs = 9_999 * ms)
        val resumed = queue.summary()
        assertTrue(resumed, "sourceGapMaxMs=0 bridgeMaxMs=1" in resumed)
    }

    @Test
    fun firstFillDropsOldMusicButLaterFillsAndSkipKeepTheResumedFragment() {
        enqueue(1, at = 0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        val firstFill = pacer.deadline(1) + ExternalAudioPacer.FILL_AFTER_NANOS
        assertEquals(ExternalAudioPacer.Step.Wait(1), queue.next(pacer, frame, firstFill - 1))
        assertTrue(queue.awaitFrame(7056 - frame.size, 1L))
        assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, firstFill))
        assertTrue(frame.all { it == 1.toByte() })

        val head = ByteArray(400) { 2 }
        val tail = ByteArray(frame.size - head.size) { 3 }
        queue.offer(head, ExternalPcmKind.MUSIC, firstFill)
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, firstFill))
        val stalled = firstFill + ExternalAudioPacer.MAX_LATE_NANOS
        assertTrue(queue.next(pacer, frame, stalled) is ExternalAudioPacer.Step.Skip)
        assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, stalled))
        val resumed = pacer.deadline(pacer.slots)
        queue.offer(tail, ExternalPcmKind.MUSIC, resumed)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, resumed))
        assertArrayEquals(head + tail, frame)
    }

    @Test
    fun shortPromptAfterMediaGapPlaysOnEndWithoutWaitingForMusic() {
        val prompt = ByteArray(1136) { 2 }
        offerPromptAfterMediaGap(prompt)
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, pacer.deadline(pacer.slots)))
        assertArrayEquals(prompt.copyOf(frame.size), frame)
    }

    @Test
    fun shortPromptAfterMediaGapPlaysAfterGraceWithoutEndOrMusic() {
        val prompt = ByteArray(1136) { 2 }
        val end = offerPromptAfterMediaGap(prompt) + ExternalAudioPacer.FILL_AFTER_NANOS
        while (pacer.deadline(pacer.slots) < end) {
            assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, pacer.deadline(pacer.slots)))
        }
        assertEquals(ExternalAudioPacer.Step.Wait(1), queue.next(pacer, frame, end - 1))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, pacer.deadline(pacer.slots)))
        assertArrayEquals(prompt.copyOf(frame.size), frame)
    }

    private fun offerPromptAfterMediaGap(prompt: ByteArray): Long {
        enqueue(1, at = 0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        val firstFill = pacer.deadline(1) + ExternalAudioPacer.FILL_AFTER_NANOS
        val at = firstFill + 300 * ms
        while (pacer.deadline(pacer.slots) <= at) {
            val now = maxOf(firstFill, pacer.deadline(pacer.slots))
            assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, now))
        }
        queue.offer(prompt, ExternalPcmKind.PROMPT, at)
        return at
    }

    @Test
    fun eachGapPreservesPromptAndMixedFragmentsButRemovesInterleavedMusic() {
        val prompt = ByteArray(256) { 2 }
        val mixed = ByteArray(256) { 3 }
        val music = ByteArray(256) { 1 }
        val resumed = ByteArray(frame.size - prompt.size - mixed.size) { 4 }
        queue.offer(frame, ExternalPcmKind.MUSIC, 0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        for (kind in listOf(ExternalPcmKind.MUSIC, ExternalPcmKind.MIXED)) {
            val now = pacer.deadline(pacer.slots)
            queue.offer(prompt, ExternalPcmKind.PROMPT, now)
            queue.offer(music, ExternalPcmKind.MUSIC, now)
            queue.offer(mixed, ExternalPcmKind.MIXED, now)
            val firstFill = now + ExternalAudioPacer.FILL_AFTER_NANOS
            while (pacer.deadline(pacer.slots) <= firstFill) {
                assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, firstFill))
            }
            val next = pacer.deadline(pacer.slots)
            queue.offer(resumed.copyOf(400), kind, next)
            queue.promptEnded(frame.size)
            queue.offer(resumed.copyOfRange(400, resumed.size), kind, next)
            assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, next))
            assertArrayEquals(prompt + mixed + resumed, frame)
        }
    }

    @Test
    fun stopPreventsPartlyConsumedMusicFromLeakingIntoFirstFrameAfterLongSilence() {
        enqueue(1, at = 0)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        queue.mediaStopped(frame.size)

        val firstFill = pacer.deadline(1) + ExternalAudioPacer.FILL_AFTER_NANOS
        repeat(150) {
            val now = maxOf(firstFill, pacer.deadline(pacer.slots))
            assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, now))
        }
        val resumed = pacer.deadline(pacer.slots)
        enqueue(2, at = resumed)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, resumed))
        assertTrue(frame.all { it == 2.toByte() })
        assertEquals(150L, pacer.filledFrames)
        assertEquals(0L, pacer.skippedFrames)
        val stats = queue.summary()
        assertTrue(stats, "ageMaxMs=0 " in stats)
    }

    @Test
    fun stopPreservesCompleteMusicFramesAndOnlyProtectedSamplesWithinTheTail() {
        queue.offer(ByteArray(frame.size + 256) { 1 }, ExternalPcmKind.MUSIC, 0)
        val prompt = ByteArray(256) { 2 }
        val mixed = ByteArray(256) { 3 }
        queue.offer(prompt, ExternalPcmKind.PROMPT, 0)
        queue.offer(ByteArray(256) { 1 }, ExternalPcmKind.MUSIC, 0)
        queue.offer(mixed, ExternalPcmKind.MIXED, 0)
        queue.offer(ByteArray(256) { 1 }, ExternalPcmKind.MUSIC, 0)
        queue.mediaStopped(frame.size)
        queue.mediaStopped(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        assertTrue(frame.all { it == 1.toByte() })

        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, pacer.deadline(1)))
        assertArrayEquals((prompt + mixed).copyOf(frame.size), frame)
        assertFalse(queue.awaitFrame(4, 1L))
    }

    @Test
    fun stopCombinesQueuedAndBufferedPromptsBeforePaddingOnlyTheLastFrame() {
        val mixed = ByteArray(2960) { 2 }
        val prompt = ByteArray(1136) { 3 }
        queue.offer(mixed, ExternalPcmKind.MIXED, 0)
        queue.mediaStopped(frame.size, now = 0)
        queue.offer(prompt, ExternalPcmKind.PROMPT, 0)
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        assertArrayEquals(mixed + prompt, frame)
        assertFalse(queue.awaitFrame(4, 1L))
    }

    @Test
    fun stopGraceRestartsOnPromptInputAndRemainsAvailableUntilMusicResumes() {
        val first = ByteArray(512) { 2 }
        val second = ByteArray(624) { 3 }
        queue.offer(first, ExternalPcmKind.MIXED, 0)
        queue.mediaStopped(frame.size, now = 0)
        assertTrue(queue.next(pacer, frame, 80 * ms) is ExternalAudioPacer.Step.Wait)
        queue.offer(second, ExternalPcmKind.PROMPT, 80 * ms)
        val end = 80 * ms + ExternalAudioPacer.FILL_AFTER_NANOS
        assertEquals(ExternalAudioPacer.Step.Wait(1), queue.next(pacer, frame, end - 1))
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, end))
        assertArrayEquals((first + second).copyOf(frame.size), frame)

        queue.offer(second, ExternalPcmKind.PROMPT, end)
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, pacer.deadline(1)))
        assertArrayEquals(second.copyOf(frame.size), frame)
        queue.offer(first, ExternalPcmKind.MUSIC, pacer.deadline(1))
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, pacer.deadline(2) + ExternalAudioPacer.FILL_AFTER_NANOS))
    }

    @Test
    fun pauseAfterBriefMusicResumeLetsUnfinishedPromptPlayAtEndOrOnIdle() {
        val prompt = ByteArray(1136) { 2 }
        val music = ByteArray(1920) { 3 }
        for (kind in listOf(ExternalPcmKind.PROMPT, ExternalPcmKind.MIXED)) {
            val input = ExternalPcmQueue(44_100)
            val clock = ExternalAudioPacer(1024, 44_100)
            input.mediaStopped(frame.size, now = 0)
            input.offer(prompt, kind, ms)
            input.offer(music, ExternalPcmKind.MUSIC, 2 * ms)
            input.mediaStopped(frame.size, discardMusicTail = false, now = 3 * ms)
            assertTrue(input.next(clock, frame, 4 * ms) is ExternalAudioPacer.Step.Wait)
            if (kind == ExternalPcmKind.PROMPT) input.promptEnded(frame.size)
            val now = if (kind == ExternalPcmKind.PROMPT) 4 * ms else 3 * ms + ExternalAudioPacer.FILL_AFTER_NANOS
            assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, frame, now))
            assertArrayEquals((prompt + music).copyOf(frame.size), frame)
        }
    }

    @Test
    fun pauseNeverPadsMusicWhenThePromptFitsInEarlierCompleteFrames() {
        val prompt = ByteArray(frame.size) { 2 }
        val music = ByteArray(1920) { 3 }
        queue.offer(prompt, ExternalPcmKind.PROMPT, 0)
        queue.offer(music, ExternalPcmKind.MUSIC, 0)
        queue.mediaStopped(frame.size, discardMusicTail = false, now = 0)
        queue.promptEnded(frame.size)
        assertEquals(ExternalAudioPacer.Step.Send, queue.next(pacer, frame, 0))
        assertArrayEquals(prompt, frame)
        val now = pacer.deadline(1) + ExternalAudioPacer.FILL_AFTER_NANOS
        assertEquals(ExternalAudioPacer.Step.Fill, queue.next(pacer, frame, now))
        assertTrue(queue.awaitFrame(music.size, 1L))
        assertFalse(queue.awaitFrame(frame.size, 1L))
    }

    @Test
    fun pcmStopKeepsWholePacketsWhilePauseAlsoRetainsTheLastFragment() {
        for (stop in listOf(true, false)) {
            val input = ExternalPcmQueue(48_000)
            val clock = ExternalAudioPacer(AudioSender.SAMPLES_PER_PACKET, 48_000)
            val packet = ByteArray(AudioSender.PACKET_BYTES)
            val music = ByteArray(packet.size * 2 + 16) { 1 }
            input.offer(music, ExternalPcmKind.MUSIC, 0)
            assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, packet, 0))
            input.mediaStopped(packet.size, discardMusicTail = stop)
            assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, packet, clock.deadline(1)))
            assertTrue(packet.all { it == 1.toByte() })
            input.offer(ByteArray(packet.size) { 2 }, ExternalPcmKind.MUSIC, clock.deadline(2))
            assertEquals(ExternalAudioPacer.Step.Send, input.next(clock, packet, clock.deadline(2)))
            assertArrayEquals(ByteArray(packet.size) { if (!stop && it < 16) 1 else 2 }, packet)
        }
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
        queue.mediaStopped(frame.size)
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
        queue.mediaStopped(frame.size)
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
