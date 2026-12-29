package com.mcarplay.app.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException

class CarLifeChannelConnectorTest {
    @Test
    fun commandRefusalsRetryEarlyThenConnectAllChannelsInOrder() {
        var now = 0L
        val attempts = mutableListOf<Pair<Long, Int>>()
        val failures = mutableListOf<Int>()
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    attempts += now to port
                    if (now <= 408L) throw ConnectException("ECONNREFUSED")
                    Socket()
                },
                sleep = { now += it },
                nowMs = { now },
            )
        connector.use {
            it.onAttemptFailed = { attempt, _ -> failures += attempt }
            assertEquals(7, it.connectAll(timeoutMs = 567).size)
            assertEquals(
                listOf(0L to 7240, 100L to 7240, 300L to 7240) + CarLifeChannel.entries.map { channel -> 500L to channel.port },
                attempts,
            )
            assertEquals(listOf(1, 2, 3), failures)
            assertEquals(4, it.progressSnapshot().attempts)
            assertFalse(it.progressSnapshot().refusedCommandOnly)
        }
    }

    @Test
    fun onlyTwoOrMoreCommandRefusalsAtTheDeadlineQualify() {
        for (attempts in 1..2) {
            var now = 0L
            val inProgress = mutableListOf<CarLifeChannelConnector.Progress>()
            val connector =
                CarLifeChannelConnector(
                    connect = { throw ConnectException("ECONNREFUSED") },
                    sleep = { now += it },
                    nowMs = { now },
                )
            connector.use {
                connector.onAttemptFailed = { _, _ -> inProgress += connector.progressSnapshot() }
                assertThrows(CarLifeListenerTimeoutException::class.java) {
                    connector.connectAll(timeoutMs = attempts * 100L, retryDelayMs = 100L)
                }
                assertEquals((1..attempts).toList(), inProgress.map { it.commandRefusals })
                assertTrue(inProgress.none { it.refusedCommandOnly })
                val snapshot = connector.progressSnapshot()
                assertEquals(attempts, snapshot.commandRefusals)
                assertEquals(attempts == 2, snapshot.refusedCommandOnly)
            }
        }
    }

    @Test
    fun laterCommandRefusalsCannotHideAnEarlierPartialConnectionOrOtherError() {
        for (partial in listOf(false, true)) {
            var now = 0L
            val connector =
                CarLifeChannelConnector(
                    connect = { port ->
                        if (now == 100L && port == 7240) {
                            if (!partial) throw SocketTimeoutException()
                            Socket()
                        } else {
                            throw ConnectException("ECONNREFUSED")
                        }
                    },
                    sleep = { now += it },
                    nowMs = { now },
                )
            connector.use {
                assertThrows(CarLifeListenerTimeoutException::class.java) {
                    connector.connectAll(timeoutMs = 400L, retryDelayMs = 100L)
                }
                val snapshot = connector.progressSnapshot()
                assertEquals(4, snapshot.attempts)
                assertEquals(3, snapshot.commandRefusals)
                assertFalse(snapshot.refusedCommandOnly)
            }
        }
    }

    @Test
    fun startupRetriesAreBoundedByAttemptCountAndRemainingBudget() {
        assertEquals(listOf(100L, 200L, 200L, 400L, 400L, 50L), retrySleeps())
        assertEquals(listOf(100L, 50L), retrySleeps(timeoutMs = 150))
        assertEquals(listOf(400L, 400L, 400L, 150L), retrySleeps(retryDelayMs = 400))
        assertEquals(listOf(75L, 75L, 25L), retrySleeps(timeoutMs = 175, retryDelayMs = 75))
    }

    @Test
    fun cancellationOnSecondRefusalStopsBeforeAnotherSleepOrConnect() {
        var now = 0L
        val connector =
            CarLifeChannelConnector(
                connect = { throw ConnectException("connection refused") },
                sleep = { now += it },
                nowMs = { now },
            )
        connector.onAttemptFailed = { attempt, _ -> if (attempt == 2) connector.close() }
        assertThrows(IOException::class.java) { connector.connectAll(timeoutMs = 1_000) }
        assertEquals(100L, now)
        assertEquals(2, connector.progressSnapshot().attempts)
        assertFalse(connector.progressSnapshot().timedOut)
        assertFalse(connector.progressSnapshot().refusedCommandOnly)
    }

    @Test
    fun nonRefusalOrOpenedCommandPermanentlyEndsEarlyRetries() {
        for (error in listOf(SocketTimeoutException(), SecurityException(), IOException("connection reset"))) {
            var attempts = 0
            val delays =
                retrySleeps {
                    if (++attempts == 1) throw error
                    throw ConnectException("connection refused")
                }
            assertEquals(listOf(400L, 400L, 400L, 150L), delays)
        }
        var attempts = 0
        val command = Socket()
        val delays =
            retrySleeps { port ->
                if (port == 7240 && ++attempts == 2) command else throw ConnectException("connection refused")
            }
        assertTrue(command.isClosed)
        assertEquals(listOf(100L, 400L, 400L, 400L, 50L), delays)
    }

    @Test
    fun closeChannelOnlyRetiresMatchingSocketAndKeepsOthers() {
        val connector = CarLifeChannelConnector(connect = { Socket() })
        connector.use {
            it.connectAll(timeoutMs = 100)
            val voice = it.socket(CarLifeChannel.VOICE)!!
            val media = it.socket(CarLifeChannel.MEDIA)!!
            val wrong = Socket()
            assertFalse(it.closeChannel(CarLifeChannel.VOICE, wrong))
            assertFalse(wrong.isClosed)
            assertTrue(it.closeChannel(CarLifeChannel.VOICE, voice))
            assertTrue(voice.isClosed)
            org.junit.Assert.assertNull(it.socket(CarLifeChannel.VOICE))
            assertFalse(it.closeChannel(CarLifeChannel.VOICE, voice))
            assertTrue(it.socket(CarLifeChannel.MEDIA) === media)
            assertFalse(media.isClosed)
        }
    }

    private fun retrySleeps(
        timeoutMs: Long = 1_350L,
        retryDelayMs: Long? = null,
        connect: (Int) -> Socket = { throw ConnectException("connection refused") },
    ): List<Long> {
        var now = 0L
        val delays = mutableListOf<Long>()
        val connector =
            CarLifeChannelConnector(
                connect = connect,
                sleep = { delay ->
                    delays += delay
                    now += delay
                },
                nowMs = { now },
            )
        connector.use {
            assertThrows(CarLifeListenerTimeoutException::class.java) {
                connector.connectAll(timeoutMs, retryDelayMs)
            }
            assertEquals(timeoutMs, now)
            assertEquals(delays.size, it.progressSnapshot().attempts)
        }
        return delays
    }

    @Test
    fun reportsFirstMissingPortWithoutAddingExtraProbesOrLeakingErrorText() {
        var now = 0L
        val ports = mutableListOf<Int>()
        val logs = mutableListOf<String>()
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    ports += port
                    throw ConnectException("PrivateCar 10.2.3.4 connection refused psk=SecretValue")
                },
                sleep = { now += 2 },
                nowMs = { now },
                log = logs::add,
            )
        assertThrows(CarLifeListenerTimeoutException::class.java) { connector.connectAll(timeoutMs = 3) }
        val summary = connector.diagnosticSummary()
        assertTrue(ports.isNotEmpty() && ports.all { it == 7240 })
        assertTrue(summary, summary.contains("lastFailedPort=7240 lastFailure=REFUSED"))
        assertTrue(summary, summary.contains("openedThisAttempt=none allConnectedOnce=false timedOut=true"))
        assertFalse(logs.joinToString().contains("PrivateCar"))
        assertFalse(logs.joinToString().contains("SecretValue"))
        val frozen = connector.diagnosticSummary()
        now += 10_000
        assertEquals(frozen, connector.diagnosticSummary())
        connector.close()
    }

    @Test
    fun reportsOpenedPrefixWithoutClaimingSevenListenersReady() {
        var now = 0L
        val opened = mutableListOf<Socket>()
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    if (port == 9240) throw ConnectException("connection refused")
                    Socket().also { opened += it }
                },
                sleep = { now += 2 },
                nowMs = { now },
            )
        assertThrows(CarLifeListenerTimeoutException::class.java) { connector.connectAll(timeoutMs = 1) }
        val summary = connector.diagnosticSummary()
        assertTrue(summary, summary.contains("lastFailedPort=9240 lastFailure=REFUSED openedThisAttempt=7240,8240"))
        assertTrue(summary, summary.contains("allConnectedOnce=false"))
        assertTrue(opened.all { it.isClosed })
        connector.close()
    }

    @Test
    fun cancellationAtLastConnectionCannotPublishSuccessOrLeakSockets() {
        val opened = mutableListOf<Socket>()
        lateinit var connector: CarLifeChannelConnector
        connector =
            CarLifeChannelConnector(
                connect = { port ->
                    if (port == 9440) connector.close()
                    Socket().also { opened += it }
                },
            )
        assertThrows(IOException::class.java) { connector.connectAll(timeoutMs = 100) }
        assertTrue(opened.size == 7 && opened.all { it.isClosed })
        assertTrue(connector.diagnosticSummary().contains("allConnectedOnce=false"))
        assertTrue(connector.diagnosticSummary().contains("stopped=true"))
        assertTrue(CarLifeChannel.entries.all { connector.socket(it) == null })
    }

    @Test
    fun connectsAsClientToAllSevenListeners() {
        val opened = mutableListOf<Int>()
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    opened += port
                    Socket()
                },
            )
        val sockets = connector.connectAll(timeoutMs = 100, retryDelayMs = 1)
        assertEquals(CarLifeChannel.entries.map { it.port }, opened)
        assertEquals(CarLifeChannel.entries.toSet(), sockets.keys)
        CarLifeChannel.entries.forEach { assertNotNull(connector.socket(it)) }
        connector.close()
        assertTrue(sockets.values.all { it.isClosed })
    }

    @Test
    fun partialAttemptIsClosedBeforeRetry() {
        var failNext = true
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    val socket = Socket()
                    if (failNext) {
                        failNext = false
                        socket.close()
                        throw IOException("not ready")
                    }
                    socket
                },
                sleep = {},
            )
        val sockets = connector.connectAll(timeoutMs = 100, retryDelayMs = 1)
        assertEquals(7, sockets.size)
        assertEquals(7, sockets.keys.size)
        connector.close()
    }

    @Test
    fun existingSevenChannelsNeverRequestAnEntry() {
        val connector = CarLifeChannelConnector(connect = { Socket() })
        var requests = 0
        connector.onAttemptFailed = { _, _ -> requests++ }
        assertEquals(7, connector.connectAll(timeoutMs = 1_000).size)
        assertEquals(0, requests)
        connector.close()
    }

    @Test
    fun closingDuringConnectDoesNotRequestAnEntryOrRetry() {
        lateinit var connector: CarLifeChannelConnector
        var requests = 0
        connector =
            CarLifeChannelConnector(
                connect = {
                    connector.close()
                    throw ConnectException("cancelled")
                },
                sleep = { error("must not sleep after cancellation") },
            )
        connector.onAttemptFailed = { _, _ -> requests++ }
        org.junit.Assert.assertThrows(IOException::class.java) { connector.connectAll(timeoutMs = 1_000) }
        assertEquals(0, requests)
    }

    @Test
    fun failedAttemptCanRequestTheEntryBeforeRetry() {
        val failedAttempts = mutableListOf<Int>()
        var requests = 0
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    if (requests == 0) throw ConnectException("listeners not started")
                    Socket()
                },
                sleep = {},
            )
        connector.onAttemptFailed = { attempt, error ->
            failedAttempts += attempt
            assertTrue(error is ConnectException)
            requests++
        }

        val sockets = connector.connectAll(timeoutMs = 100, retryDelayMs = 1)

        assertEquals(listOf(1), failedAttempts)
        assertEquals(7, sockets.size)
        connector.close()
    }

    @Test
    fun missingListenersFailWithoutClaimingSuccess() {
        var now = 0L
        val connector =
            CarLifeChannelConnector(
                connect = { throw IOException("connection refused") },
                sleep = { now += 2 },
                nowMs = { now },
            )
        // 超时有独立类型，会话据此区分“入口可能被拦截”与取消/其他失败。
        assertThrows(CarLifeListenerTimeoutException::class.java) {
            connector.connectAll(timeoutMs = 3, retryDelayMs = 1)
        }
        connector.close()
    }

    @Test
    fun connectAllDoesNotLogSuccessBeforeEveryChannelIsConnected() {
        val logs = mutableListOf<String>()
        val connector =
            CarLifeChannelConnector(
                connect = { port ->
                    if (port == CarLifeChannel.DATA.port) throw IOException("last listener not ready")
                    Socket()
                },
                sleep = {},
                nowMs =
                    object {
                        private var now = 0L

                        fun read(): Long {
                            now += 10
                            return now - 10
                        }
                    }::read,
                log = logs::add,
            )

        assertThrows(IOException::class.java) {
            connector.connectAll(timeoutMs = 20, retryDelayMs = 1)
        }
        assertTrue(logs.none { it.contains("连接完成") })
        connector.close()
    }
}
