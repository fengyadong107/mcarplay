package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

class BluetoothResponderTest {
    @Test
    fun waitsSilentlyThenEchoesCompleteMarkersAndLatestSyn() {
        val phone = Iap2LinkEngine()
        phone.startBluetoothResponder()
        phone.advanceTime(10_000)
        assertNull(phone.nextDeadlineMillis())
        assertTrue(phone.takeOutput().isEmpty())

        val marker = Iap2LinkEngine.MARKER
        phone.feed(byteArrayOf(0, 1) + marker.copyOf(3), 10_001)
        assertTrue(phone.takeOutput().isEmpty())
        phone.feed(marker.copyOfRange(3, marker.size) + marker, 10_002)
        assertArrayEquals(marker + marker, phone.takeOutput())
        assertNull(phone.nextDeadlineMillis())

        phone.feed(syn(), 10_003)
        val echo = phone.takeOutput()
        val packet = checkNotNull(Iap2LinkPacket.decode(echo))
        assertEquals(0xC0, packet.control)
        assertEquals(99, packet.ack)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        phone.feed(syn(), 10_004)
        assertArrayEquals(echo, phone.takeOutput())

        phone.feed(syn(sequence = 42), 10_005)
        val next = checkNotNull(Iap2LinkPacket.decode(phone.takeOutput()))
        assertEquals(42, next.ack)
        assertEquals(packet.seq + 1, next.seq)
        phone.feed(ack(packet.seq) + data(packet.seq, 43), 10_006)
        assertNull(phone.pollEvent())
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        phone.feed(ack(next.seq), 10_007)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    @Test
    fun rejectsSynAckAndMatchingAckThatStartedBeforeEchoWasHandedOff() {
        val phone = Iap2LinkEngine()
        phone.startBluetoothResponder()
        val earlyAck = ack(100)
        phone.feed(earlyAck + syn(control = 0xC0), 1)
        assertNull(phone.peerSynchronization)
        phone.feed(syn() + earlyAck + earlyAck.copyOf(7), 2)
        assertEquals(100, Iap2LinkPacket.decode(phone.takeOutput())?.seq)
        phone.feed(earlyAck.copyOfRange(7, earlyAck.size), 3)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        phone.feed(earlyAck, 4)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    @Test(timeout = 5_000)
    fun queuedAvailabilityOnlyReportsWriteAndSubsequentCumulativeAck() {
        val stream = Peer()
        stream.channel().use { phone ->
            assertTrue(stream.logs.contains("LINK handshake role=responder"))
            assertTrue(phone.sendControl(byteArrayOf(1), awaitAck = false, trackAvailability = true))
            assertTrue(phone.sendControl(byteArrayOf(2), awaitAck = false))
            stream.receive(syn())
            assertEquals(0xC0, Iap2LinkPacket.decode(stream.writes.take())?.control)
            assertFalse(phone.awaitReady(0))
            assertTrue(stream.availabilityLogs().isEmpty())

            // 这批 ACK 到达时，101/102 尚未真正写出。
            stream.receive(ack(100) + ack(101))
            assertTrue(phone.awaitReady(1_000))
            assertEquals(101, stream.writes.take()[5].toInt() and 0xFF)
            stream.receive(ack(103) + data(100, 100))
            assertArrayEquals(byteArrayOf(1), phone.recvControl(1_000))
            assertTrue(stream.availabilityLogs().single().startsWith("LINK 0x4300 written seq=101 atMs="))
            stream.receive(data(102, 101))
            assertArrayEquals(byteArrayOf(1), phone.recvControl(1_000))
            assertTrue(stream.availabilityLogs().last().startsWith("LINK 0x4300 ACK seq=101 ack=102 atMs="))
        }
        assertEquals(2, stream.availabilityLogs().size)
    }

    @Test(timeout = 5_000)
    fun delayedDequeuePreservesReadTimestampAndIgnoresCloseSentinel() {
        val stream = Peer()
        stream.channel().use { phone ->
            stream.connect(phone)
            assertFalse(phone.hasQueuedControl)
            assertEquals(-1L, phone.lastControlReadAtMs)
            assertTrue(phone.sendControl(byteArrayOf(1), awaitAck = false, trackAvailability = true))
            stream.receive(data(101, 100) + data(101, 101))
            assertArrayEquals(byteArrayOf(1), phone.recvControl(1_000))
            val firstRead = phone.lastControlReadAtMs
            assertTrue(firstRead >= 0)
            assertTrue(stream.availabilityLogs().last().endsWith("ack=101 atMs=$firstRead"))
            assertTrue(phone.hasQueuedControl)

            // 模拟业务处理延迟，下一次 read 也在第二帧出队之前完成。
            Thread.sleep(20)
            stream.receive(data(101, 102))
            stream.receive(ByteArray(0))
            assertTrue(phone.awaitTerminated(1_000))
            assertArrayEquals(byteArrayOf(1), phone.recvControl(0))
            assertEquals(firstRead, phone.lastControlReadAtMs)
            assertTrue(phone.hasQueuedControl)
            assertArrayEquals(byteArrayOf(1), phone.recvControl(0))
            val nextRead = phone.lastControlReadAtMs
            assertTrue(nextRead > firstRead)
            assertFalse(phone.hasQueuedControl)
            assertNull(phone.recvControl(0))
            assertEquals(nextRead, phone.lastControlReadAtMs)
        }
    }

    @Test(timeout = 5_000)
    fun wraparoundAckCanConfirmLastFragmentButNotFutureOne() {
        val stream = Peer()
        stream.channel().use { phone ->
            stream.connect(phone)
            // 对端零重传，可靠消息可在不收 ACK 的情况下推进到 254。
            repeat(154) { assertTrue(phone.sendControl(byteArrayOf(1))) }
            assertTrue(phone.sendControl(byteArrayOf(2), awaitAck = false, trackAvailability = true))
            assertTrue(phone.sendControl(byteArrayOf(3), awaitAck = false))
            stream.receive(ack(254) + ack(1) + data(0, 100))
            assertArrayEquals(byteArrayOf(1), phone.recvControl(1_000))
            assertTrue(stream.availabilityLogs().last().startsWith("LINK 0x4300 ACK seq=255 ack=0 atMs="))
        }
    }

    @Test(timeout = 5_000)
    fun writeFailureAndMissingAckAreDistinct() {
        val failed = Peer()
        failed.channel().use { phone ->
            failed.connect(phone)
            failed.failWrite = true
            phone.sendControl(byteArrayOf(1), awaitAck = false, trackAvailability = true)
            assertTrue(phone.awaitTerminated(1_000))
            assertEquals("LINK 0x4300 write=unconfirmed ACK=unconfirmed", failed.availabilityLogs().single())
        }
        val silent = Peer()
        silent.channel().use { phone ->
            silent.connect(phone)
            assertTrue(phone.sendControl(byteArrayOf(1), awaitAck = false, trackAvailability = true))
            assertTrue(phone.isAlive)
        }
        assertEquals("LINK 0x4300 ACK=unconfirmed seq=101", silent.availabilityLogs().last())
    }

    private inner class Peer : DuplexStream {
        private val input = LinkedBlockingQueue<ByteArray>()
        val writes = LinkedBlockingQueue<ByteArray>()
        val logs = CopyOnWriteArrayList<String>()

        @Volatile
        var failWrite = false

        fun channel() = Iap2LinkChannel(this, bluetoothResponder = true) { logs += it }

        fun availabilityLogs() = logs.filter { it.startsWith("LINK 0x4300") }

        fun connect(phone: Iap2LinkChannel) {
            receive(syn())
            assertEquals(100, Iap2LinkPacket.decode(writes.take())?.seq)
            receive(ack(100))
            assertTrue(phone.awaitReady(1_000))
        }

        fun receive(bytes: ByteArray) = input.put(bytes)

        override fun read(buffer: ByteArray): Int {
            val bytes = input.take()
            if (bytes.isEmpty()) return -1
            bytes.copyInto(buffer)
            return bytes.size
        }

        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("write failed")
            writes.put(bytes)
        }

        override fun close() = receive(ByteArray(0))
    }

    private fun syn(
        sequence: Int = 99,
        control: Int = 0x80,
    ): ByteArray {
        val peer = Iap2LinkEngine(maxRetransmissions = 0)
        peer.start(0)
        val bytes = peer.takeOutput()
        val packet = checkNotNull(Iap2LinkPacket.decode(bytes.copyOfRange(Iap2LinkEngine.MARKER.size, bytes.size)))
        return Iap2LinkPacket.encode(packet.copy(control = control, seq = sequence))
    }

    private fun ack(sequence: Int): ByteArray =
        byteArrayOf(0xFF.toByte(), 0x5A, 0, 9, 0x40, 99, sequence.toByte(), 0, 0).apply {
            this[8] = Iap2LinkPacket.checksum(this, 0, 8).toByte()
        }

    private fun data(
        ack: Int,
        sequence: Int,
    ): ByteArray =
        Iap2LinkPacket.encode(
            Iap2LinkPacket.LinkPacket(0x40, sequence, ack, Iap2LinkEngine.SESSION_CONTROL, byteArrayOf(1)),
        )
}
