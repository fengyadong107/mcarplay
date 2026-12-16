package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class DiscoveryStatsTest {
    private var now = 1_000L
    private val stats = DiscoveryStats { now }

    @Test
    fun distinguishesMissingStartCallbackFromStartedWithoutServices() {
        now += 25
        assertTrue(stats.summary().startsWith("nsd=start_pending nsdMs=25 startedMs=-1 "))
        stats.started()
        now += 975
        assertEquals(
            "nsd=no_service nsdMs=1000 startedMs=25 firstFoundMs=-1 firstResolvedMs=-1 " +
                "found=0 attempts=0 failed=0 exceptions=0 resolved=0 accepted=0 rejected=0 pending=0 startCode=none resolveCode=none",
            stats.summary(),
        )
    }

    @Test
    fun preservesStartFailureCodeIncludingZeroAndSeparatesSynchronousExceptions() {
        now += 15
        stats.startFailed(0)
        now += 500
        assertTrue(stats.summary().startsWith("nsd=start_failed nsdMs=15 "))
        assertTrue(stats.summary().endsWith("startCode=0 resolveCode=none"))
        val next = DiscoveryStats { now }
        next.startFailed(null)
        assertTrue(next.summary().startsWith("nsd=start_exception "))
        assertTrue(next.summary().endsWith("startCode=none resolveCode=none"))
    }

    @Test
    fun retryRemainsPendingUntilResolutionFailsForGood() {
        stats.started()
        now += 125
        stats.found()
        stats.beginResolve()
        stats.resolveFailed(3, retrying = true)
        now += 200
        assertTrue(stats.summary().startsWith("nsd=resolve_pending nsdMs=325 startedMs=0 firstFoundMs=125 "))
        assertTrue(stats.summary().endsWith("pending=1 startCode=none resolveCode=3"))
        stats.beginResolve()
        stats.resolveFailed(4, retrying = false)
        assertTrue(stats.summary().startsWith("nsd=resolve_failed "))
        assertTrue(stats.summary().contains("found=1 attempts=2 failed=2 exceptions=0 resolved=0 "))
        assertTrue(stats.summary().endsWith("pending=0 startCode=none resolveCode=4"))
    }

    @Test
    fun thrownResolveRequestIsNotReportedAsPendingOrNoService() {
        stats.started()
        stats.found()
        stats.beginResolve()
        stats.resolveFailed(null, retrying = false)
        assertTrue(stats.summary().startsWith("nsd=resolve_exception "))
        assertTrue(stats.summary().contains("failed=1 exceptions=1 "))
        assertTrue(stats.summary().endsWith("pending=0 startCode=none resolveCode=none"))
    }

    @Test
    fun recordsFirstTimingsAndCountsRejectedAndAcceptedCandidatesSeparately() {
        stats.started()
        now += 10
        stats.found()
        stats.beginResolve()
        now += 20
        stats.resolved()
        stats.validated("identity")
        assertEquals("identity", stats.lastRejection())
        assertTrue(stats.summary().startsWith("nsd=rejected "))
        now += 10
        stats.found()
        stats.beginResolve()
        now += 20
        stats.resolved()
        stats.validated(null)
        assertEquals(
            "nsd=accepted nsdMs=60 startedMs=0 firstFoundMs=10 firstResolvedMs=30 " +
                "found=2 attempts=2 failed=0 exceptions=0 resolved=2 accepted=1 rejected=1 pending=0 startCode=none resolveCode=none",
            stats.summary(),
        )
    }

    @Test
    fun validationAtDeadlineIsNotCountedAsSlowResolution() {
        stats.started()
        stats.found()
        stats.beginResolve()
        now += 20
        stats.resolved()
        now += 100
        stats.stop()
        assertNull(stats.lastRejection())
        assertFalse(stats.validated("identity"))
        assertNull(stats.lastRejection())
        val summary = stats.summary()
        assertTrue(summary.startsWith("nsd=accept_pending nsdMs=120 startedMs=0 firstFoundMs=0 firstResolvedMs=20 "))
        assertTrue(summary.contains("resolved=1 accepted=0 rejected=0 pending=0 "))
    }

    @Test
    fun stopDuringValidationKeepsOnlyTheLastCommittedRejection() {
        stats.started()
        for (reason in listOf("identity", "subnet")) {
            stats.found()
            stats.beginResolve()
            stats.resolved()
            assertTrue(stats.validated(reason))
            assertEquals(reason, stats.lastRejection())
            assertFalse(stats.summary().contains(reason))
        }
        stats.found()
        stats.beginResolve()
        stats.resolved()
        stats.stop()
        val frozen = stats.summary()
        assertTrue(frozen.startsWith("nsd=accept_pending "))
        assertTrue(frozen.contains("resolved=3 accepted=0 rejected=2 "))
        assertFalse(stats.validated("address"))
        assertEquals("subnet", stats.lastRejection())
        assertEquals(frozen, stats.summary())
        assertNull(DiscoveryStats { now }.lastRejection())
    }

    @Test
    fun lateCallbacksAndDelayedRetryCannotChangeStoppedOrRestartedScan() {
        stats.started()
        stats.found()
        stats.beginResolve()
        now += 3_000
        stats.stop()
        val frozen = stats.summary()
        assertTrue(frozen.startsWith("nsd=resolve_pending nsdMs=3000 "))
        val next = DiscoveryStats { now }
        next.started()
        now += 10
        stats.started()
        stats.startFailed(3)
        assertFalse(stats.found())
        assertFalse(stats.beginResolve())
        assertFalse(stats.resolveFailed(1, retrying = true))
        assertFalse(stats.resolved())
        assertFalse(stats.validated(null))
        stats.stop()
        assertEquals(frozen, stats.summary())
        assertTrue(next.summary().startsWith("nsd=no_service nsdMs=10 startedMs=0 firstFoundMs=-1 firstResolvedMs=-1 "))
    }

    @Test
    fun concurrentCallbacksKeepExactCounts() {
        stats.started()
        val workers =
            List(4) { index ->
                thread {
                    repeat(100) {
                        stats.found()
                        stats.beginResolve()
                        stats.resolved()
                        stats.validated(if (index % 2 == 0) null else "subnet")
                    }
                }
            }
        workers.forEach { it.join() }
        assertEquals("subnet", stats.lastRejection())
        val summary = stats.summary()
        assertTrue(summary.contains("found=400 attempts=400 failed=0 exceptions=0 resolved=400 accepted=200 rejected=200 pending=0 "))
    }
}
