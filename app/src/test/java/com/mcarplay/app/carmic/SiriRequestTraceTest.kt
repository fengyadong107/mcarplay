package com.mcarplay.app.carmic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SiriRequestTraceTest {
    private val trace = SiriRequestTrace()
    private val forwarded = mutableListOf<Long>()

    private fun event(
        action: Any?,
        time: Long,
    ) {
        trace.record(mapOf("siriAction" to action), time) { forwarded += it }
    }

    @Test
    fun groupsReceiverEventsWithoutRetainingParameters() {
        val first = trace.record(mapOf("siriAction" to 1L, "siriTriggerTimestamp" to 99887766L), 40_049L)
        assertTrue("sequence=1 elapsedMs=0" in first)
        assertFalse("99887766" in first)
        assertTrue("elapsedMs=500" in trace.record(mapOf("siriAction" to 2), 40_549L))
        assertTrue("elapsedMs=3419 sawAction2=true" in trace.record(mapOf("siriAction" to 3L), 43_468L))
        assertTrue("sequence=none" in trace.record(mapOf("siriAction" to 3L), 43_500L))
        assertTrue("sequence=2 elapsedMs=0" in trace.record(mapOf("siriAction" to 1), 45_490L))
        assertTrue("sawAction2=false" in trace.record(mapOf("siriAction" to 3), 45_600L))
    }

    @Test
    fun malformedActionsAndNewConnectionsCannotCompleteAnOldSequence() {
        for (invalid in listOf(null, "2", 2.5, 0L, 4_294_967_297L)) {
            trace.record(mapOf("siriAction" to 1), 100L)
            assertTrue("unknown" in trace.record(mapOf("siriAction" to invalid), 120L))
            assertTrue("sequence=none" in trace.record(mapOf("siriAction" to 3), 130L))
        }
        trace.record(mapOf("siriAction" to 1), 140L)
        val standalone = SiriRequestTrace().record(mapOf("siriAction" to 2), 170L)
        assertTrue("sequence=1 elapsedMs=0" in standalone)
    }

    @Test
    fun forwardsOnlyOneDownPerVehicleSequenceAndHandlesImmediateReleaseWithoutPrewarm() {
        event(1L, 40_049)
        assertTrue(forwarded.isEmpty())
        event(2L, 40_549)
        assertEquals(listOf(1L), forwarded)
        event(2L, 40_950)
        event(3L, 43_468)
        event(3L, 43_470)
        event(1, 45_490)
        event(2, 45_988)
        event(3, 48_869)
        assertEquals(listOf(1L, 2L), forwarded)
        event(2, 49_000)
        event(3, 49_001)
        event(2, 49_050)
        event(3, 49_051)
        assertEquals(listOf(1L, 2L, 3L), forwarded)
    }

    @Test
    fun missingReleaseExpiresOnlyAfterInactivityAndMalformedEventsCannotRearmAHeldKey() {
        event(3, 0)
        event(1, 1)
        event("2", 2)
        event(3, 3)
        assertTrue(forwarded.isEmpty())
        event(2, 500)
        event(null, 2_000)
        event(1, 3_000)
        event(2, 6_000)
        event(2, 12_000)
        assertEquals(1, forwarded.size)
        event(2, 22_001)
        assertEquals(2, forwarded.size)
    }
}
