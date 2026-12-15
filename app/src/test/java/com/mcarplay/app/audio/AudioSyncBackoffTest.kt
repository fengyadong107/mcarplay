package com.mcarplay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AudioSyncBackoffTest {
    private val refused = IOException("sendto failed: ECONNREFUSED (Connection refused)")
    private val unreachable = IOException("sendto failed: ENETUNREACH (Network is unreachable)")
    private var nowMillis = 0L

    private fun policy(
        enabled: Boolean = true,
        codec: AudioCodec = AudioCodec.AAC_LC,
        type: Long = 102L,
        rate: Int = 44_100,
    ) = AudioSyncBackoff(enabled, codec, type, rate, UdpSendGate(clock = { nowMillis * 1_000_000L }))

    @Test
    fun alternatingRefusalsBackOffAndTwoSuccessesRestoreNormalCadence() {
        val sync = policy()
        for (delay in listOf(1_000L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L)) {
            assertTrue(sync.onFailure(refused))
            assertEquals(delay, sync.delayMillis)
            nowMillis += delay
            assertEquals(1, sync.onSuccess())
            assertEquals(1_000L, sync.delayMillis)
            nowMillis += sync.delayMillis
        }
        assertTrue(sync.probing)
        sync.onSuccess()
        assertFalse(sync.probing)
        assertTrue(sync.onFailure(refused))
        assertEquals(1_000L, sync.delayMillis)
    }

    @Test
    fun sparseOrAmbiguousErrorsDoNotQualify() {
        val sync = policy()
        repeat(8) {
            assertTrue(sync.onFailure(refused))
            sync.onSuccess()
            sync.onSuccess()
            assertFalse(sync.probing)
        }
        for (other in listOf(unreachable, IOException("Connection refused"), IOException("NOT_ECONNREFUSED"), IOException())) {
            repeat(4) {
                assertTrue(sync.onFailure(refused))
                sync.onSuccess()
                assertTrue(sync.onFailure(other))
                sync.onSuccess()
                assertFalse(sync.probing)
            }
        }
        repeat(3) { assertTrue(sync.onFailure(IOException("send failed", refused))) }
        assertTrue(sync.probing)
    }

    @Test
    fun sustainedRefusalKeepsProbingButRouteFailuresStillExpire() {
        val sync = policy()
        repeat(15) {
            assertTrue(sync.onFailure(refused))
            nowMillis += sync.delayMillis
        }
        assertEquals(8_000L, sync.delayMillis)
        assertTrue(sync.onFailure(unreachable))
        assertEquals(1, sync.dropped)
        assertFalse(sync.probing)
        assertEquals(1_000L, sync.delayMillis)
        nowMillis += 2_999
        assertTrue(sync.onFailure(unreachable))
        nowMillis++
        assertFalse(sync.onFailure(unreachable))
    }

    @Test
    fun otherReceiversAndAudioFormatsRetainOriginalGate() {
        for (sync in listOf(policy(enabled = false), policy(codec = AudioCodec.PCM), policy(type = 100L), policy(rate = 48_000))) {
            repeat(8) {
                assertTrue(sync.onFailure(refused))
                assertEquals(1_000L, sync.delayMillis)
                sync.onSuccess()
            }
            repeat(3) {
                assertTrue(sync.onFailure(refused))
                nowMillis += sync.delayMillis
            }
            assertFalse(sync.onFailure(refused))
        }
    }

    @Test
    fun twelveMinuteAlternatingTraceReducesFailedSendsWithoutDisablingProbes() {
        fun replay(enabled: Boolean): Int {
            val sync = policy(enabled)
            nowMillis = 0
            var failures = 0
            while (nowMillis < 720_000L) {
                sync.onSuccess()
                nowMillis += sync.delayMillis
                if (nowMillis >= 720_000L) break
                assertTrue(sync.onFailure(refused))
                failures++
                nowMillis += sync.delayMillis
            }
            return failures
        }
        assertEquals(360, replay(enabled = false))
        assertEquals(83, replay(enabled = true))
    }
}
