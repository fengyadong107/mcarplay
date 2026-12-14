package com.mcarplay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class AacOutputTimelineTest {
    private val timeline = AacOutputTimeline()
    private val sentSlots = mutableListOf<Long>()
    private var slot = 0L

    private fun encode(
        accepted: Boolean,
        outputs: Int = 0,
    ) {
        slot += timeline.onInput(accepted)
        repeat(outputs) {
            val after = timeline.onOutput()
            if (after == AacOutputTimeline.DISCARD) return@repeat
            sentSlots.add(slot++)
            slot += after
        }
    }

    @Test
    fun skipAccountsForPendingAudioAndGapsBeforeSendingFreshOutput() {
        encode(true) // A 待输出
        encode(false) // B 拒收
        slot += timeline.onSkip(50)
        encode(true, 2) // A、C 一起吐出
        assertEquals(listOf(52L), sentSlots)
        assertEquals(1L, timeline.expiredFrames)
        assertEquals(53L, slot)
    }

    @Test
    fun repeatedSkipsDoNotDoubleCountUndrainedPackets() {
        encode(true)
        encode(false)
        encode(true)
        encode(false)
        slot += timeline.onSkip(44)
        slot += timeline.onSkip(45)
        encode(false, 1) // 拒收时也会吐出旧包
        encode(true)
        slot += timeline.onSkip(50)
        encode(true)
        encode(false, 2) // 两个旧包都不能消费最新的缺口
        encode(true, 2)
        assertEquals(listOf(145L, 147L), sentSlots)
        assertEquals(3L, timeline.expiredFrames)
        assertEquals(148L, slot)
    }

    @Test
    fun encodingStallCanExpireTheCurrentBatchBeforeSendingIt() {
        val pacer = ExternalAudioPacer(1024, 44100)
        assertEquals(null, pacer.skipIfLate(9_000_000_000L))
        assertEquals(ExternalAudioPacer.Step.Send, pacer.next(0, true))
        encode(true)
        val now = pacer.deadline(45)
        assertEquals(null, pacer.skipIfLate(pacer.deadline(1) + ExternalAudioPacer.MAX_LATE_NANOS))
        val skip = requireNotNull(pacer.skipIfLate(now))
        slot += timeline.onSkip(skip.frames)
        assertEquals(AacOutputTimeline.DISCARD, timeline.onOutput())
        assertEquals(45L, slot)
        assertEquals(44L, pacer.skippedFrames)
        assertEquals(ExternalAudioPacer.Step.Send, pacer.next(now, true))
        encode(true, 1)
        assertEquals(listOf(45L), sentSlots)
        assertEquals(pacer.slots, slot)
    }

    @Test
    fun encoderWarmupDoesNotSkipSlots() {
        encode(true)
        encode(true)
        assertEquals(0L, slot)
        encode(true, 3)
        assertEquals(listOf(0L, 1L, 2L), sentSlots)
    }

    @Test
    fun delayedOutputKeepsItsSlotWhenNextInputWasRejected() {
        encode(true) // A
        encode(false) // B
        assertEquals(0L, slot)
        encode(true, 1) // C 入队，吐 A
        assertEquals(2L, slot)
        encode(true, 1) // D 入队，吐 C
        assertEquals(listOf(0L, 2L), sentSlots)
    }

    @Test
    fun gapsWithinOneOutputBatchAdvanceOnlyAtTheirOwnBoundaries() {
        encode(true)
        encode(false)
        encode(true)
        encode(true)
        encode(false)
        encode(true, 4)
        assertEquals(listOf(0L, 2L, 3L, 5L), sentSlots)
    }

    @Test
    fun consecutiveRejectionsWaitForAllEarlierPacketsEvenWhenRejectionDrainsOne() {
        encode(true)
        encode(true)
        encode(false, 1)
        repeat(1000) { encode(false) }
        assertEquals(1L, slot)
        encode(true, 2)
        assertEquals(listOf(0L, 1L, 1003L), sentSlots)
    }

    @Test
    fun rejectedInputWithNoPendingAudioAdvancesImmediately() {
        encode(false)
        assertEquals(1L, slot)
        encode(true, 1)
        encode(false)
        assertEquals(3L, slot)
        encode(true, 1)
        assertEquals(listOf(1L, 3L), sentSlots)
    }
}
