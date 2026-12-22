package com.mcarplay.app.transport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Iap2LinkChannelTest {
    /** 写永远阻塞（模拟对端不读、L2CAP 窗口耗尽），直到 close() 才释放。 */
    private class BlockedWriteStream : DuplexStream {
        val writeStarted = CountDownLatch(1)
        private val released = CountDownLatch(1)

        override fun read(buffer: ByteArray): Int {
            released.await()
            return -1
        }

        override fun write(bytes: ByteArray) {
            writeStarted.countDown()
            released.await()
        }

        override fun close() {
            released.countDown()
        }
    }

    /**
     * 写阻塞时 close() 必须能立刻完成。
     *
     * 旧实现把所有 socket 写放在通道锁内：对端不读时 write 一直阻塞并持锁，
     * close()（同为 synchronized(lock)）跟着卡死，读线程（入站 ACK/EOF 收尾）与
     * 节拍线程（重传/协商定时器）也一起冻住——链路层没有写超时，只能靠「写不持锁」。
     */
    @Test(timeout = 5_000)
    fun closeCompletesWhileWriteIsBlocked() {
        val stream = BlockedWriteStream()
        val channel = Iap2LinkChannel(stream, name = "blocked-write")
        assertTrue("引擎启动后应立刻有帧写出并阻塞", stream.writeStarted.await(2, TimeUnit.SECONDS))
        channel.close()
        assertNull(channel.readClosedBeforeReadyMs)
        // 没超时即说明 close() 没有被阻塞中的写卡住
    }

    /** 对端在协商阶段直接关闭：awaitReady 立刻 false，且能判定为「已终止」而不是「超时」。 */
    @Test(timeout = 5_000)
    fun closedPeerFailsReadyImmediately() {
        val channel = Iap2LinkChannel(ClosedStream(), name = "closed-peer")
        val startedAt = System.nanoTime()
        assertFalse(channel.awaitReady(5_000))
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("对端关闭应立即返回，实际等了 ${elapsedMs}ms", elapsedMs < 1_000)
        assertTrue("应判定为已终止，日志才能区分「对端关闭」与「协商超时」", channel.awaitTerminated(0))
        assertNotNull(channel.readClosedBeforeReadyMs)
        channel.close()
    }

    @Test(timeout = 5_000)
    fun failedReadCountsButFailedWriteDoesNot() {
        val readFailure =
            object : ClosedStream() {
                override fun read(buffer: ByteArray): Int = throw IOException("socket closed")
            }
        val writeFailure =
            object : ClosedStream() {
                override fun write(bytes: ByteArray): Unit = throw IOException("write failed")
            }
        Iap2LinkChannel(readFailure).use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertNotNull(channel.readClosedBeforeReadyMs)
        }
        Iap2LinkChannel(writeFailure).use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertNull(channel.readClosedBeforeReadyMs)
            assertNull(channel.brokenPipeBeforeReadyMs)
        }
    }

    @Test(timeout = 5_000)
    fun preReadyBrokenPipeIsIndependentOfReadFailureAndPeerEof() {
        for (error in listOf(IOException("Broken pipe"), IOException("write failed", IOException("send: EPIPE")))) {
            val stream =
                object : ClosedStream() {
                    override fun write(bytes: ByteArray): Unit = throw error
                }
            Iap2LinkChannel(stream).use { channel ->
                assertTrue(channel.awaitTerminated(2_000))
                assertNotNull(channel.brokenPipeBeforeReadyMs)
                assertNull(channel.readClosedBeforeReadyMs)
                assertFalse(channel.closedByPeer)
            }
        }
    }

    @Test(timeout = 5_000)
    fun cancelledWriteReturningBrokenPipeDoesNotRecordAnEarlyFailure() {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val stream =
            object : ClosedStream() {
                override fun write(bytes: ByteArray) {
                    started.countDown()
                    cancelled.await()
                    throw IOException("Broken pipe")
                }

                override fun close() = cancelled.countDown()
            }
        val channel = Iap2LinkChannel(stream)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        channel.close()
        assertTrue(channel.awaitTerminated(2_000))
        assertNull(channel.brokenPipeBeforeReadyMs)
        assertNull(channel.readClosedBeforeReadyMs)
        assertFalse(channel.closedByPeer)
    }

    @Test(timeout = 5_000)
    fun postReadyBrokenPipeDoesNotCount() {
        val pair = InMemoryStreamPair()
        val fail = CountDownLatch(1)
        val stream =
            object : DuplexStream by pair.sideA {
                override fun write(bytes: ByteArray) {
                    if (fail.count == 0L) throw IOException("Broken pipe")
                    pair.sideA.write(bytes)
                }
            }
        Iap2LinkChannel(stream).use { phone ->
            Iap2LinkChannel(pair.sideB).use {
                assertTrue(phone.awaitReady(2_000))
                fail.countDown()
                phone.sendControl(byteArrayOf(1, 2, 3))
                assertTrue(phone.awaitTerminated(2_000))
                assertNull(phone.brokenPipeBeforeReadyMs)
                assertFalse(phone.closedByPeer)
            }
        }
    }

    @Test(timeout = 5_000)
    fun closingAfterHandshakeBeforeSessionStartsIsNotAnEarlyClose() {
        val pair = InMemoryStreamPair()
        Iap2LinkChannel(pair.sideA).use { phone ->
            Iap2LinkChannel(pair.sideB).use { assertTrue(phone.awaitReady(2_000)) }
            assertTrue(phone.awaitTerminated(2_000))
            assertNull(phone.readClosedBeforeReadyMs)
        }
    }

    @Test(timeout = 5_000)
    fun closedByPeerOnlyCountsPeerReadEnd() {
        Iap2LinkChannel(ClosedStream(), name = "peer-close").use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertTrue("对端 EOF 必须标为 closedByPeer", channel.closedByPeer)
        }

        val pair = InMemoryStreamPair()
        Iap2LinkChannel(pair.sideA, name = "local-close").use { channel ->
            assertFalse(channel.closedByPeer)
            channel.close()
            assertFalse("本机 close() 不算对端断链", channel.closedByPeer)
        }
        pair.sideB.close()

        val writeFailure =
            object : DuplexStream {
                private val closed = CountDownLatch(1)

                override fun read(buffer: ByteArray): Int {
                    closed.await()
                    return -1
                }

                override fun write(bytes: ByteArray): Unit = throw IOException("write failed")

                override fun close() = closed.countDown()
            }
        Iap2LinkChannel(writeFailure, name = "write-failure").use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertFalse("本机写失败不算对端断链", channel.closedByPeer)
        }

        val readFailure =
            object : ClosedStream() {
                override fun read(buffer: ByteArray): Int = throw IOException("local read failed")
            }
        Iap2LinkChannel(readFailure, name = "read-failure").use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertFalse("本机读异常不算对端断链", channel.closedByPeer)
        }

        val rfcommEof =
            object : ClosedStream() {
                override fun read(buffer: ByteArray): Int = throw IOException("bt socket closed, read return: -1")
            }
        Iap2LinkChannel(rfcommEof, name = "rfcomm-eof").use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertTrue("Android RFCOMM EOF 异常算对端断链", channel.closedByPeer)
        }

        val peerReset =
            object : ClosedStream() {
                override fun read(buffer: ByteArray): Int = throw IOException("Connection reset by peer")
            }
        Iap2LinkChannel(peerReset, name = "peer-reset").use { channel ->
            assertTrue(channel.awaitTerminated(2_000))
            assertTrue("对端 reset 算对端断链", channel.closedByPeer)
        }

        val localCancelRfcomm =
            object : DuplexStream {
                private val closed = CountDownLatch(1)

                override fun read(buffer: ByteArray): Int {
                    closed.await()
                    throw IOException("bt socket closed, read return: -1")
                }

                override fun write(bytes: ByteArray) = Unit

                override fun close() = closed.countDown()
            }
        Iap2LinkChannel(localCancelRfcomm, name = "local-cancel-rfcomm").use { channel ->
            channel.close()
            assertTrue(channel.awaitTerminated(2_000))
            assertFalse("本机取消触发的 RFCOMM EOF 异常不算对端断链", channel.closedByPeer)
        }
    }

    private open class ClosedStream : DuplexStream {
        override fun read(buffer: ByteArray): Int = -1

        override fun write(bytes: ByteArray) = Unit

        override fun close() = Unit
    }
}
