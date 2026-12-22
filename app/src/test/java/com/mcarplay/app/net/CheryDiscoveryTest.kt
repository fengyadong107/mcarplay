package com.mcarplay.app.net

import com.mcarplay.app.bt.CheryExperiments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CheryDiscoveryTest {
    private var now = 0L
    private var current = true
    private var matched = false
    private val scans = mutableListOf<DiscoveryStats>()
    private val logs = mutableListOf<String>()
    private val uptime get() = 100_000L + now
    private var lastInviteAt = 0L
    private var advertisedAt = 0L
    private val announcements = mutableListOf<Long>()
    private var bothEmpty = 0
    private var learnedChery450 = false
    private var ctrlReannounce = CheryExperiments.CTRL_REANNOUNCE
    private var earlyTransport = CheryExperiments.EARLY_TRANSPORT

    private fun discover(
        start: DiscoveryStats.() -> Unit = { started() },
        afterSleep: () -> Unit = {},
        beforeStop: DiscoveryStats.() -> Unit = {},
        beforeCreate: () -> Unit = {},
        beforeReannounce: () -> Unit = {},
        reannounce: () -> Boolean = { true },
        stopped: () -> Boolean = { true },
    ): DiscoveryStats? =
        CheryDiscovery.run(
            linkId = 7L,
            firstWaitMs = 3_000L,
            current = { current },
            log = { logs.add(it) },
            nowMs = { now },
            sleep = {
                now += it
                afterSleep()
            },
            ctrl =
                CheryDiscovery.Ctrl({ lastInviteAt }, { advertisedAt }, { uptime }) { ready ->
                    beforeReannounce()
                    if (!ready()) return@Ctrl false
                    announcements.add(now)
                    reannounce()
                },
            learnedChery450 = learnedChery450,
            onBothScansEmpty = { bothEmpty++ },
            ctrlReannounce = ctrlReannounce,
            earlyTransport = earlyTransport,
        ) {
            beforeCreate()
            val stats = DiscoveryStats { now }
            scans.add(stats)
            CheryDiscovery.Scan(
                stats,
                start = { stats.start() },
                matched = { matched },
                scanningWithoutService = stats::scanningWithoutService,
                stopAndCheckNoService = {
                    stats.beforeStop()
                    stats.stop()
                    stopped() && stats.stoppedWithoutService()
                },
                summary = stats::summary,
            )
        }

    @Test
    fun learned450StopsAfterOneFullEmptyScanByDefault() {
        learnedChery450 = true
        val result = discover()
        assertEquals(3_000L, now)
        assertSame(scans.single(), result)
        assertTrue(scans.single().stoppedWithoutService())
        assertTrue(logs.single().endsWith(" round=1"))
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
    }

    @Test
    fun unlearnedReceiverKeepsSecondScanWithoutReannounceByDefault() {
        val result = discover()
        assertEquals(4_500L, now)
        assertSame(scans[1], result)
        assertEquals(2, logs.size)
        assertTrue(announcements.isEmpty())
        assertEquals(1, bothEmpty)
    }

    @Test
    fun earlyTransportAloneRequiresTwoEmptyScansWithoutReannounce() {
        learnedChery450 = true
        earlyTransport = true
        val result = discover()
        assertEquals(4_500L, now)
        assertSame(scans[1], result)
        assertTrue(announcements.isEmpty())
        assertEquals(1, bothEmpty)
    }

    @Test
    fun ctrlReannounceAloneGetsOnlyOneShortFreshScan() {
        learnedChery450 = true
        ctrlReannounce = true
        val result = discover()
        assertEquals(4_500L, now)
        assertEquals(2, scans.size)
        assertSame(scans.last(), result)
        assertEquals(listOf(3_000L), announcements)
        assertEquals(1, bothEmpty)
        assertEquals(3, logs.size)
        assertEquals("HANDOFF: link=7 ctrl=requested round=2", logs[1])
        assertTrue(logs.first().startsWith("HANDOFF: link=7 nsd=no_service nsdMs=3000 "))
        assertTrue(logs.first().endsWith(" round=1"))
        assertTrue(logs.last().startsWith("HANDOFF: link=7 nsd=no_service nsdMs=1500 "))
        assertTrue(logs.last().endsWith(" round=2"))
    }

    @Test
    fun secondScanCanMatchImmediatelyAndFirstScanRejectsLateCallbacks() {
        val result =
            discover(start = {
                started()
                if (scans.size == 2) {
                    assertFalse(scans.first().found())
                    found()
                    resolved()
                    matched = validated(null)
                }
            })
        assertEquals(3_000L, now)
        assertSame(scans[1], result)
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
        assertTrue(logs.last().startsWith("HANDOFF: link=7 nsd=accepted "))
    }

    @Test
    fun visibleAdvertGetsFullGraceAndStaleInviteCannotSupplyEndpoint() {
        ctrlReannounce = true
        lastInviteAt = uptime - 42_000L
        discover(afterSleep = { if (now == 800L) advertisedAt = uptime })
        assertEquals(listOf(3_800L), announcements)
        assertEquals(4_500L, now)
        assertEquals(1, bothEmpty)
        assertFalse(matched)
    }

    @Test
    fun recentVisibilityOrFreshInvitePreventsReannounceButStillScans() {
        ctrlReannounce = true
        discover(afterSleep = { if (now == 2_900L) advertisedAt = uptime })
        assertEquals(4_500L, now)
        advertisedAt = 0L
        lastInviteAt = uptime
        discover()
        assertEquals(9_000L, now)
        assertEquals(2, bothEmpty)
        assertTrue(announcements.isEmpty())
        assertFalse(matched)
    }

    @Test
    fun failedOrThrowingReannounceNeverRestartsOrAbortsRetry() {
        ctrlReannounce = true
        discover(reannounce = {
            now += 180L
            false
        })
        assertEquals(4_500L, now)
        assertEquals(1, bothEmpty)
        val result =
            discover(
                reannounce = { throw IllegalStateException("sensitive") },
                afterSleep = {
                    if (now == 7_600L) {
                        val stats = scans.last()
                        assertTrue(stats.found())
                        assertTrue(stats.resolved())
                        matched = stats.validated(null)
                    }
                },
            )
        assertSame(scans.last(), result)
        assertTrue(matched)
        assertEquals(listOf(3_000L, 7_500L), announcements)
        assertEquals(1, bothEmpty)
        assertEquals(2, logs.count { it == "HANDOFF: link=7 ctrl=not_sent round=2" })
        assertFalse(logs.any { "sensitive" in it })
    }

    @Test
    fun losingOwnershipOrReceivingInviteAtRegistrationSkipsReannounce() {
        ctrlReannounce = true
        assertNull(discover(beforeReannounce = { current = false }))
        assertEquals(3_000L, now)
        assertEquals(0, bothEmpty)
        current = true
        discover(beforeReannounce = { lastInviteAt = uptime })
        assertEquals(7_500L, now)
        assertEquals(1, bothEmpty)
        assertTrue(announcements.isEmpty())
    }

    @Test
    fun secondScanMustHaveStartedAndStillBeEmptyAtRegistration() {
        ctrlReannounce = true
        discover(start = { if (scans.size == 1) started() })
        discover(start = {
            started()
            if (scans.size == 4) found()
        })
        discover(beforeReannounce = { scans.last().found() })
        assertEquals(6, scans.size)
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
    }

    @Test
    fun failedStopOrExpirationDuringSecondStopCannotReportTwoEmptyScans() {
        discover(stopped = { scans.size == 1 })
        assertEquals(2, scans.size)
        assertNull(discover(beforeStop = { if (scans.size == 4) current = false }))
        assertEquals(4, scans.size)
        assertEquals(0, bothEmpty)
    }

    @Test
    fun learned450StillReturnsFirstMatchImmediately() {
        learnedChery450 = true
        val result =
            discover(afterSleep = {
                val stats = scans.single()
                assertTrue(stats.found())
                assertTrue(stats.resolved())
                matched = stats.validated(null)
            })
        assertEquals(100L, now)
        assertSame(scans.single(), result)
        assertTrue(matched)
        assertEquals(0, bothEmpty)
    }

    @Test
    fun candidateCommittedAtDeadlinePreventsRetry() {
        val result =
            discover(beforeStop = {
                found()
                resolved()
                matched = validated(null)
            })
        assertSame(scans.single(), result)
        assertTrue(matched)
    }

    @Test
    fun pendingOrFailedStartAndAnyServiceFoundPreventRetry() {
        val scenarios =
            listOf<DiscoveryStats.() -> Unit>(
                {},
                { startFailed(0) },
                { startFailed(null) },
                {
                    started()
                    found()
                },
                {
                    started()
                    found()
                    resolveFailed(null, retrying = false)
                },
                {
                    started()
                    found()
                    resolved()
                },
                {
                    started()
                    found()
                    resolved()
                    validated("identity")
                },
            )
        for (start in scenarios) {
            scans.clear()
            val result = discover(start)
            assertSame(scans.single(), result)
        }
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
    }

    @Test
    fun unavailableNsdDoesNotRetryOrLogExceptionDetails() {
        assertNull(discover(beforeCreate = { throw IllegalStateException("sensitive") }))
        assertTrue(scans.isEmpty())
        assertEquals("HANDOFF: link=7 nsd=start_exception round=1 error=IllegalStateException", logs.single())
    }

    @Test
    fun exceptionEvenAfterStartedDoesNotTriggerRetry() {
        val result =
            discover(start = {
                started()
                throw IllegalStateException()
            })
        assertSame(scans.single(), result)
        assertTrue(logs.last().startsWith("HANDOFF: link=7 nsd=no_service "))
        assertEquals(0L, now)
    }

    @Test
    fun realInboundPreemptsLearned450DuringFirstScan() {
        learnedChery450 = true
        assertNull(discover(afterSleep = { current = now < 400L }))
        assertEquals(400L, now)
        assertTrue(scans.single().stoppedWithoutService())
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
    }

    @Test
    fun realInboundAtStopPreventsCreatingSecondBrowser() {
        assertNull(discover(beforeStop = { current = false }))
        assertEquals(1, scans.size)
        assertTrue(announcements.isEmpty())
        assertEquals(0, bothEmpty)
        assertTrue(scans.single().stoppedWithoutService())
    }

    @Test
    fun expirationDuringRetryStopsScanAndDiscardsResult() {
        val result = discover(afterSleep = { current = now < 3_100L })
        assertNull(result)
        assertEquals(3_100L, now)
        assertEquals(2, scans.size)
        assertEquals(0, bothEmpty)
        assertTrue(scans.last().stoppedWithoutService())
    }

    @Test
    fun interruptionPreservesFlagAndStopsWithoutRetry() {
        try {
            assertNull(discover(afterSleep = { throw InterruptedException() }))
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(scans.single().stoppedWithoutService())
        } finally {
            Thread.interrupted()
        }
    }
}
