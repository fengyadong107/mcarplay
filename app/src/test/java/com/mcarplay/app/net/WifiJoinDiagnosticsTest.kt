package com.mcarplay.app.net

import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("NewApi")
class WifiJoinDiagnosticsTest {
    @Test
    fun logsOnlyStableStagesOncePerReasonWithoutNetworkDetails() {
        val target = "private-network 02:00:00:00:00:01 private-passphrase"
        val lines = mutableListOf<String>()
        val diagnostics = WifiJoinDiagnostics<String>()
        val reasons =
            listOf(
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION,
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION,
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING,
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND,
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE,
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_UNKNOWN,
                Int.MAX_VALUE,
            )
        diagnostics.observe(target, { true }, lines::add, {}, {}).use {
            for ((index, reason) in reasons.withIndex()) {
                diagnostics.onFailure("other-network", reason)
                assertEquals("Ignore a different target", index, lines.size)
                diagnostics.onFailure(String(target.toCharArray()), reason)
                assertEquals("Accept an equivalent specifier", index + 1, lines.size)
                diagnostics.onFailure(target, reason)
            }
        }
        val stages = listOf("association", "authentication", "ip_provisioning", "not_found", "no_response", "unknown", "unknown")
        assertEquals(stages.map { "WiFi: 应用专属网络失败阶段=$it" }, lines)
    }

    @Test
    fun cancelledOrRetiredListenerCannotLogIntoRetryForSameTarget() {
        val lines = mutableListOf<String>()
        val first = WifiJoinDiagnostics<String>()
        val retry = WifiJoinDiagnostics<String>()
        var current = true
        var removed = 0
        val reason = WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION
        first.observe("target", { current }, lines::add, {}, { removed++ }).use {
            first.onFailure("target", reason)
            current = false
            first.onFailure("target", WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION)
        }
        current = true
        retry.observe("target", { current }, lines::add, {}, { removed++ }).use {
            first.onFailure("target", WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE)
            retry.onFailure("target", reason)
        }
        assertEquals(2, removed)
        assertEquals(List(2) { "WiFi: 应用专属网络失败阶段=association" }, lines)
    }

    @Test
    fun failedRegistrationAttemptsCleanupWithoutExposingCallback() {
        val diagnostics = WifiJoinDiagnostics<String>()
        val lines = mutableListOf<String>()
        var removed = false
        assertThrows(SecurityException::class.java) {
            diagnostics.observe(
                "target",
                { true },
                lines::add,
                add = {
                    diagnostics.onFailure("target", 1)
                    throw SecurityException("no permission")
                },
                remove = { removed = true },
            )
        }
        diagnostics.onFailure("target", 1)
        assertTrue(removed)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun unregisterFailureDoesNotMaskRequestFailureOrAllowFurtherLogs() {
        val diagnostics = WifiJoinDiagnostics<String>()
        val lines = mutableListOf<String>()
        var removed = false
        val observation =
            diagnostics.observe("target", { true }, lines::add, {}) {
                removed = true
                diagnostics.onFailure("target", 1)
                throw SecurityException("permission revoked")
            }
        assertThrows(InterruptedException::class.java) {
            observation.use { throw InterruptedException() }
        }
        diagnostics.onFailure("target", 2)
        assertTrue(removed)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun registrationFailureCanClearOnlyItsOwnRequestAndBinding() {
        val binding = NetworkBinding<String, Any>(bindProcess = { true }, isUsable = { true })
        val retired = Any()
        val current = Any()
        binding.replaceRequest(retired)
        binding.replaceRequest(current)
        assertTrue(binding.bind(current, "live"))
        assertFalse(binding.clearIfCurrent(retired))
        assertEquals("live", binding.current())
        assertTrue(binding.clearIfCurrent(current))
        assertNull(binding.current())
        assertFalse(binding.bind(current, "late"))
    }
}
