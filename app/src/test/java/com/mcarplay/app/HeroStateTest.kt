package com.mcarplay.app

import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.ConnectionTimeline
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroStateTest {
    private val selfTest = ConnectionTimeline(sink = {}, track = "self_test")

    @Test
    fun micStopRemainsTheSameActionAcrossCaptureStatesButNeverBecomesEnableOrDisconnect() {
        assertEquals(MicHomeAction.DISABLE, MicHomeAction.forLabel(R.string.session_car_mic_stop_ready))
        assertEquals(MicHomeAction.DISABLE, MicHomeAction.forLabel(R.string.session_car_mic_stop_active))
        assertEquals(MicHomeAction.DISABLE, MicHomeAction.forLabel(R.string.session_car_mic_stop_pending))
        assertEquals(MicHomeAction.ENABLE, MicHomeAction.forLabel(R.string.session_car_mic_start))
        assertEquals(MicHomeAction.DISCONNECT, MicHomeAction.forLabel(R.string.session_car_mic_disconnect))
        assertNull(MicHomeAction.forLabel(R.string.session_car_mic_releasing))
        assertNull(MicHomeAction.forLabel(null))
    }

    @Test
    fun selfTestRefusalDoesNotReplaceBluetoothWaitButIsShownWhenIdle() {
        val attempt = selfTest.begin("self_test")
        selfTest.stage(attempt, ConnectionStage.SELF_TEST)
        selfTest.finish(attempt, DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, failed = true)
        val latest = selfTest.snapshot()

        assertFalse(HeroState.CONNECTING.showCarWithSettings(checkConnection = false, latest = latest))
        assertTrue(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = latest))
        assertFalse(HeroState.CONNECTED.showCarWithSettings(checkConnection = false, latest = latest))
        assertFalse(HeroState.CONNECTED.showCarWithSettings(checkConnection = true, latest = latest))
    }

    @Test
    fun successfulSelfTestClearsIdleAdviceWithoutHidingAnActiveCarWithWait() {
        val failed = selfTest.begin("self_test")
        selfTest.finish(failed, DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, failed = true)
        assertTrue(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = selfTest.snapshot()))

        val retry = selfTest.begin("self_test")
        selfTest.stage(retry, ConnectionStage.SELF_TEST)
        selfTest.sourceFrame(retry)
        val latest = selfTest.snapshot()
        assertFalse(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = latest))
        assertTrue(HeroState.CONNECTING.showCarWithSettings(checkConnection = true, latest = latest))
        assertFalse(HeroState.CONNECTING.showCarWithSettings(checkConnection = false, latest = latest))
    }

    @Test
    fun idleRequiresAFailedRefusalWhileConnectingOnlyUsesTheLiveCheck() {
        assertFalse(HeroState.IDLE.showCarWithSettings(checkConnection = true, latest = null))
        assertTrue(HeroState.CONNECTING.showCarWithSettings(checkConnection = true, latest = null))
        val carPlay = ConnectionTimeline(sink = {})
        val attempt = carPlay.begin("receiver")
        carPlay.stage(attempt, ConnectionStage.CARWITH)
        carPlay.issue(attempt, DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED)
        assertFalse(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = carPlay.snapshot()))
        carPlay.finish(attempt, DiagnosticCode.CARWITH_LISTENERS_PENDING, failed = true)
        assertFalse(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = carPlay.snapshot()))
        val retry = carPlay.begin("retry")
        carPlay.stage(retry, ConnectionStage.CARWITH)
        carPlay.finish(retry, DiagnosticCode.CARWITH_COMMAND_PORT_REFUSED, failed = true)
        assertTrue(HeroState.IDLE.showCarWithSettings(checkConnection = false, latest = carPlay.snapshot()))
        assertFalse(HeroState.CONNECTING.showCarWithSettings(checkConnection = false, latest = carPlay.snapshot()))
    }
}
