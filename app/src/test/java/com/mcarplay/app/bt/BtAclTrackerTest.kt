package com.mcarplay.app.bt

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BtAclTrackerTest {
    private val car = "ab:cd:ef"

    @After
    fun clearAcl() = BtAclTracker.clear()

    @Test
    fun duplicateBroadcastsRefreshTheParkingSnapshotButNotTheRebuildTime() {
        BtAclTracker.record(car, true, 100)
        BtAclTracker.record(car, true, 110)
        assertNull(BtAclTracker.observe(car)?.lastRebuild)
        BtAclTracker.record(car.uppercase(), false, 120)
        val down = BtAclTracker.observe(car)
        BtAclTracker.record(car, false, 150)
        assertNotSame(down, BtAclTracker.observe(car))
        assertEquals(150L, BtAclTracker.observe(car)?.atMillis)
        BtAclTracker.record("other", true, 155)
        assertNull(BtAclTracker.observe(car)?.lastRebuild)
        BtAclTracker.record(car, true, 160)
        val cycle = requireNotNull(BtAclTracker.observe(car)?.lastRebuild)
        assertEquals(120L, cycle.lostAt)
        assertEquals(160L, cycle.restoredAt)
        BtAclTracker.record(car, true, 170)
        BtAclTracker.record(car, false, 180)
        assertSame(cycle, BtAclTracker.observe(car)?.lastRebuild)
        BtAclTracker.record(car, true, 190)
        assertEquals(180L, BtAclTracker.observe(car)?.lastRebuild?.lostAt)
    }
}
