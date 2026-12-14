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
            sentSlots.add(slot++)
            slot += timeline.onOutput()
        }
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
