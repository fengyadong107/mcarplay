package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiJoinHoldTest {
    @Test
    fun pickerShownAfterRequestCountsAsPendingChoice() {
        assertTrue(WifiCarPlayConnector.isUserChoicePending(uiPausedAtMs = 1_015, uiStopped = false, requestedAtMs = 1_000))
    }

    @Test
    fun uiLeftBeforeRequestOrStillInFrontIsNotPendingChoice() {
        assertFalse(
            "Already in another app: cannot tell a hung request from a picker",
            WifiCarPlayConnector.isUserChoicePending(900, false, 1_000),
        )
        assertFalse(WifiCarPlayConnector.isUserChoicePending(null, false, 1_000))
    }

    @Test
    fun homeLockOrAppSwitchAfterRequestKeepsFastRecovery() {
        // 浮窗选择框只 onPause；Home/锁屏/切应用会 onStop，挂起无框时须保留 5 秒快速兜底
        assertFalse(WifiCarPlayConnector.isUserChoicePending(uiPausedAtMs = 1_015, uiStopped = true, requestedAtMs = 1_000))
    }

    @Test
    fun noPickerKeepsFiveSecondRecovery() {
        val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
        assertEquals(200L, window.nextWaitMillis(now = 4_000, userChoicePending = false))
        assertEquals(1L, window.nextWaitMillis(now = 4_999, userChoicePending = false))
        assertEquals(0L, window.nextWaitMillis(now = 5_000, userChoicePending = false))
    }

    @Test
    fun pickerAfterFirstWindowKeepsOriginalRequestUntilAvailableCallback() {
        // 07:41:46.514 发出请求，51.536 仍等待选择，51.741 已关框，51.813 才收到 onAvailable。
        val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
        assertEquals(200L, window.nextWaitMillis(now = 5_022, userChoicePending = true))
        val closedAt = 5_227L
        val availableAt = 5_299L
        val waitMillis = window.nextWaitMillis(now = closedAt, userChoicePending = false)
        assertTrue(closedAt + waitMillis > availableAt)
    }

    @Test
    fun disconnectDuringCloseGraceDiscardsAvailableNetworkAndReleasesRequest() {
        val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
        window.nextWaitMillis(now = 5_022, userChoicePending = true)
        val owner = Any()
        val network = Any()
        val bindings = mutableListOf<Any?>()
        val binding = NetworkBinding<Any, Any>(bindProcess = { bindings.add(it) }, isUsable = { true })
        binding.replaceRequest(owner)
        var cancelled = false
        val isCancelled = { cancelled }
        assertTrue(window.nextWaitMillis(now = 5_227, userChoicePending = false) > 0)
        assertFalse(isCancelled())

        // 固定事件顺序：通过等待前检查 → 用户断开 → onAvailable 绑定并唤醒 → 发布结果。
        cancelled = true
        assertTrue(binding.bind(owner, network))
        val joined = finishWifiJoin(binding.current(), isCancelled) { binding.replaceRequest(null) }

        assertNull(joined)
        assertEquals(listOf(network, null), bindings)
        assertFalse(binding.bind(owner, network))
    }

    @Test
    fun availableNetworkWithoutCancellationKeepsBinding() {
        val network = Any()
        assertSame(network, finishWifiJoin(network, { false }) { error("Active request must stay bound") })
    }

    @Test
    fun closeNearDeadlineGetsOneBoundedGracePeriod() {
        val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
        window.nextWaitMillis(now = 4_700, userChoicePending = true)
        assertEquals(200L, window.nextWaitMillis(now = 4_900, userChoicePending = false))
        assertEquals(200L, window.nextWaitMillis(now = 5_100, userChoicePending = false))
        assertEquals(1L, window.nextWaitMillis(now = 5_499, userChoicePending = false))
        assertEquals(0L, window.nextWaitMillis(now = 5_500, userChoicePending = false))
    }

    @Test
    fun earlyPickerDoesNotShortenOrExtendFirstWindow() {
        val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
        window.nextWaitMillis(now = 1_000, userChoicePending = true)
        window.nextWaitMillis(now = 1_200, userChoicePending = false)
        assertEquals(200L, window.nextWaitMillis(now = 4_800, userChoicePending = false))
        assertEquals(0L, window.nextWaitMillis(now = 5_000, userChoicePending = false))
    }

    @Test
    fun holdLimitCapsBothVisiblePickerAndCloseGrace() {
        for (stillVisible in listOf(true, false)) {
            val window = WifiJoinWindow(deadline = 5_000, holdDeadline = 40_000)
            assertEquals(200L, window.nextWaitMillis(now = 12_000, userChoicePending = true))
            assertEquals(50L, window.nextWaitMillis(now = 39_950, userChoicePending = stillVisible))
            assertEquals(0L, window.nextWaitMillis(now = 40_000, userChoicePending = stillVisible))
        }
    }
}
