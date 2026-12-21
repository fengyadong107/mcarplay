package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RfcommDialTest {
    @Test(timeout = 5_000)
    fun realTimerClosesTheSocketWhileConnectIsBlocked() {
        val closed = CountDownLatch(1)
        val socket = Closeable { closed.countDown() }
        val owner = AtomicReference<Closeable?>(socket)
        assertThrows(RfcommDial.Timeout::class.java) {
            RfcommDial.connect(socket, owner, 50L, { true }) {
                assertTrue("close must unblock connect", closed.await(3, TimeUnit.SECONDS))
                throw IOException("socket closed")
            }
        }
        assertNull(owner.get())
    }

    @Test
    fun deadlineWinsOverBothReadFailureAndLateSuccess() {
        for (readFailed in listOf(true, false)) {
            val dial = Dial()
            val timeout =
                assertThrows(RfcommDial.Timeout::class.java) {
                    dial.connect {
                        dial.expire.run()
                        if (readFailed) throw IOException("read failed, socket might closed or timeout, read ret: -1")
                    }
                }
            assertEquals("CONNECT_DEADLINE", BluetoothFailure.reason(timeout))
            assertEquals("error=SocketTimeoutException reason=CONNECT_DEADLINE", BluetoothFailure.describe(timeout))
            assertNull(dial.owner.get())
            assertEquals(1, dial.socket.closes)
        }
    }

    @Test
    fun staleDeadlineCannotCloseTheSocketHandedToIap2() {
        val dial = Dial()
        assertTrue(dial.connect {})
        assertTrue(dial.timer.isCancelled)
        dial.expire.run()
        assertSame(dial.socket, dial.owner.get())
        assertEquals(0, dial.socket.closes)
    }

    @Test
    fun detachOrRestartCancelsTheOldDialWithoutClosingItsReplacement() {
        for (restart in listOf(false, true)) {
            val dial = Dial()
            val replacement = Socket()
            val connected =
                dial.connect {
                    dial.current = !restart
                    assertSame(dial.socket, dial.owner.getAndSet(replacement))
                    dial.socket.close()
                    dial.expire.run()
                    if (!restart) throw IOException("socket closed")
                }
            assertFalse(connected)
            assertTrue(dial.timer.isCancelled)
            assertSame(replacement, dial.owner.get())
            assertEquals(0, replacement.closes)
            assertEquals(1, dial.socket.closes)
        }
    }

    @Test
    fun stopBeforeTakingBackTheSocketDiscardsLateSuccess() {
        val dial = Dial()
        assertFalse(dial.connect { dial.current = false })
        assertTrue(dial.timer.isCancelled)
        assertNull(dial.owner.get())
        assertEquals(1, dial.socket.closes)
    }

    @Test
    fun ordinaryFailuresAreRethrownAfterCleanup() {
        for (failure in listOf(IOException("read failed"), SecurityException("permission denied"))) {
            val dial = Dial()
            assertSame(failure, assertThrows(failure.javaClass) { dial.connect { throw failure } })
            assertTrue(dial.timer.isCancelled)
            dial.expire.run()
            assertNull(dial.owner.get())
            assertEquals(1, dial.socket.closes)
        }
    }

    @Test
    fun noDeadlineDoesNotScheduleAnything() {
        val dial = Dial()
        var called = false
        val connected =
            RfcommDial.connect(dial.socket, dial.owner, null, { true }, { _, _ -> error("unexpected timer") }) {
                called = true
            }
        assertTrue(called)
        assertTrue(connected)
        assertSame(dial.socket, dial.owner.get())
        assertEquals(0, dial.socket.closes)
    }

    private class Socket : Closeable {
        var closes = 0

        override fun close() {
            closes++
        }
    }

    private class Dial {
        val socket = Socket()
        val owner = AtomicReference<Socket?>(socket)
        var current = true
        lateinit var expire: Runnable
        val timer = CompletableFuture<Unit>()

        fun connect(block: () -> Unit) = RfcommDial.connect(socket, owner, 500L, { current }, ::schedule, block)

        private fun schedule(
            delayMs: Long,
            task: Runnable,
        ): CompletableFuture<Unit> {
            assertEquals(500L, delayMs)
            expire = task
            return timer
        }
    }
}
