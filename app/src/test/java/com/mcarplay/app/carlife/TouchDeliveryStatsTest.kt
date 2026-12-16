package com.mcarplay.app.carlife

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchDeliveryStatsTest {
    @Test
    fun mappedContactsAreNotProofOfWritesAndMultiTouchUsesActionMask() {
        val stats = TouchDeliveryStats()
        stats.report(2, 0)
        stats.report(2, 1)
        stats.report(2, 2)
        stats.notReady()
        stats.noSocket()
        stats.wrote(CarLifeWireTouch(CarLifeProtocol.TOUCH_DOWN, 12345, 54321), true, 2_000_000)
        stats.wrote(CarLifeWireTouch(CarLifeProtocol.TOUCH_MOVE, 3, 4), false, 26_000_000)
        val pointerUp = CarLifeProtocol.TouchAction.withPointer(CarLifeProtocol.TouchAction.POINTER_UP, 1)
        stats.wrote(CarLifeWireTouch(CarLifeProtocol.TOUCH_ACTION, 3, 4, action = pointerUp), true, 3_000_000)
        val summary = stats.summary()
        assertTrue(summary, "reports=3 contacts=6 mapped=3" in summary)
        assertTrue(summary, "notReady=1 noSocket=1" in summary)
        assertTrue(summary, "downOk=1 moveOk=0 upOk=1 failed=1" in summary)
        assertTrue(summary, "maxWriteMs=26" in summary)
        assertFalse(summary.contains("12345"))
        assertFalse(summary.contains("54321"))
    }
}
