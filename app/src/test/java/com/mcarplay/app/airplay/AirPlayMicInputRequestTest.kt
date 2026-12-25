package com.mcarplay.app.airplay

import com.mcarplay.app.audio.AudioProfile
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AirPlayMicInputRequestTest {
    @Test
    fun requestDeadlineCoversWriteLockWaitAndDoesNotSendAfterExpiry() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = {}
            val client = AirPlayClient(endpoint(peer.port), log = {})
            val executor = Executors.newSingleThreadExecutor()
            try {
                assertTrue(client.reconnect())
                val lock =
                    AirPlayClient::class.java
                        .getDeclaredField("rtspWriteLock")
                        .apply { isAccessible = true }
                        .get(client) as java.util.concurrent.Semaphore
                assertTrue(lock.tryAcquire())
                try {
                    val request =
                        AirPlayClient::class.java
                            .getDeclaredMethod(
                                "request",
                                String::class.java,
                                String::class.java,
                                ByteArray::class.java,
                                Int::class.javaPrimitiveType,
                                String::class.java,
                                List::class.java,
                                java.lang.Long::class.java,
                                Boolean::class.javaPrimitiveType,
                                Function0::class.java,
                            ).apply { isAccessible = true }
                    val future =
                        executor.submit(
                            Callable {
                                runCatching {
                                    request.invoke(
                                        client,
                                        "GET",
                                        "/",
                                        ByteArray(0),
                                        120,
                                        "application/octet-stream",
                                        emptyList<Pair<String, String>>(),
                                        null,
                                        false,
                                        null,
                                    )
                                }.exceptionOrNull()
                            },
                        )
                    val error = future.get(2, TimeUnit.SECONDS)
                    assertTrue("error=$error", error?.cause != null)
                    assertEquals("RtspNotSentException", error?.cause?.javaClass?.simpleName)
                    assertTrue(
                        error
                            ?.cause
                            ?.message
                            .orEmpty()
                            .contains("未发送"),
                    )
                    assertFalse("SETUP lock timeout must be definite not-sent", error?.cause is SocketTimeoutException)
                    assertNull("expired request must not be written after lock wait", peer.next(200))
                } finally {
                    lock.release()
                }
            } finally {
                executor.shutdownNow()
                client.close()
            }
        }
    }

    @Test
    fun teardownReturnsFalseWithinItsBudgetWhenWriteLockIsHeld() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = {}
            val client = AirPlayClient(endpoint(peer.port), log = {})
            val executor = Executors.newSingleThreadExecutor()
            try {
                assertTrue(client.reconnect())
                val lock =
                    AirPlayClient::class.java
                        .getDeclaredField("rtspWriteLock")
                        .apply { isAccessible = true }
                        .get(client) as java.util.concurrent.Semaphore
                assertTrue(lock.tryAcquire())
                try {
                    val future =
                        executor.submit(
                            Callable {
                                val started = System.nanoTime()
                                val ok = client.teardownMicInput(107L, client.connectionGeneration)
                                ok to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                            },
                        )
                    val (ok, elapsed) = future.get(2, TimeUnit.SECONDS)
                    assertFalse(ok)
                    assertTrue("elapsed=$elapsed", elapsed >= 1_200)
                    assertTrue("elapsed=$elapsed", elapsed < 2_000)
                    assertNull(peer.next(200))
                } finally {
                    lock.release()
                }
            } finally {
                executor.shutdownNow()
                client.close()
            }
        }
    }

    @Test
    fun socketWriteBlockingTimesOutWithinDeadlineAsPossiblySent() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted =
            java.util.concurrent.atomic
                .AtomicReference<java.net.Socket?>()
        val acceptThread =
            thread(isDaemon = true, name = "stalled-peer") {
                runCatching { accepted.set(server.accept()) }
            }
        val client = AirPlayClient(endpoint(server.localPort), log = {})
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(client.reconnect())
            val socket =
                AirPlayClient::class.java
                    .getDeclaredField("socket")
                    .apply { isAccessible = true }
                    .get(client) as java.net.Socket
            runCatching {
                socket.sendBufferSize = 4096
                accepted.get()?.receiveBufferSize = 4096
            }
            val request =
                AirPlayClient::class.java
                    .getDeclaredMethod(
                        "request",
                        String::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType,
                        String::class.java,
                        List::class.java,
                        java.lang.Long::class.java,
                        Boolean::class.javaPrimitiveType,
                        Function0::class.java,
                    ).apply { isAccessible = true }
            val future =
                executor.submit(
                    Callable {
                        runCatching {
                            request.invoke(
                                client,
                                "POST",
                                "/blocked",
                                ByteArray(16 * 1024 * 1024),
                                150,
                                "application/octet-stream",
                                emptyList<Pair<String, String>>(),
                                null,
                                false,
                                null,
                            )
                        }.exceptionOrNull()
                    },
                )
            val error = future.get(2, TimeUnit.SECONDS)
            assertTrue("error=$error", error?.cause is SocketTimeoutException)
            assertTrue(
                error
                    ?.cause
                    ?.message
                    .orEmpty()
                    .contains("可能已发送"),
            )
        } finally {
            executor.shutdownNow()
            client.close()
            runCatching { accepted.get()?.close() }
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun audioSetupAttemptDistinguishesUncertainAcceptanceFromClearRejection() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = AirPlayClient(endpoint(peer.port), log = {})
            val profile = AudioProfile("media", 1L shl 15, 48_000, 25, streamType = 100L)
            try {
                assertTrue(client.reconnect())
                peer.reply = { it.respond(200) }
                val acceptedButUnparsable = client.runAudioStreamAttempt(ByteArray(32), profile)
                assertNull(acceptedButUnparsable.info)
                assertTrue(acceptedButUnparsable.uncertain)
                peer.reply = { it.respond(400) }
                val rejected = client.runAudioStreamAttempt(ByteArray(32), profile)
                assertNull(rejected.info)
                assertFalse(rejected.uncertain)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun peerRequestWithSameCseqDoesNotCompletePendingResponse() {
        val client = AirPlayClient(endpoint(1), log = {})
        try {
            val pending =
                AirPlayClient::class.java
                    .getDeclaredField("pendingResponses")
                    .apply { isAccessible = true }
                    .get(client) as ConcurrentHashMap<Int, LinkedBlockingQueue<Pair<String, ByteArray>>>
            val queue = LinkedBlockingQueue<Pair<String, ByteArray>>(1)
            pending[7] = queue
            val dispatch =
                AirPlayClient::class.java
                    .getDeclaredMethod("dispatchResponse", String::class.java, ByteArray::class.java, String::class.java)
                    .apply { isAccessible = true }
            dispatch.invoke(client, "OPTIONS / RTSP/1.0", ByteArray(0), "CSeq: 7\r\n")
            assertNull("peer request must not finish the pending response", queue.poll(100, TimeUnit.MILLISECONDS))
            val heads =
                AirPlayClient::class.java
                    .getDeclaredField("responseHeads")
                    .apply { isAccessible = true }
                    .get(client) as ConcurrentHashMap<Int, String>
            assertNull(heads[7])
            dispatch.invoke(client, "RTSP/1.0 200 OK", byteArrayOf(1), "CSeq: 7\r\n")
            val response = queue.poll(200, TimeUnit.MILLISECONDS)
            assertNotNull(response)
            assertEquals("RTSP/1.0 200 OK", response!!.first)
        } finally {
            client.close()
        }
    }

    @Test
    fun encryptedTimeoutBeforeSendDoesNotAdvanceCounterAndNextRequestDecrypts() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = AirPlayClient(endpoint(peer.port), log = {})
            try {
                assertTrue(client.reconnect())
                val phoneCipher = installEncryptedControl(client, peer)
                val locked = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder =
                    thread(isDaemon = true, name = "hold-control-cipher") {
                        synchronized(phoneCipher) {
                            locked.countDown()
                            release.await(2, TimeUnit.SECONDS)
                        }
                    }
                assertTrue(locked.await(1, TimeUnit.SECONDS))
                val errorRef =
                    java.util.concurrent.atomic
                        .AtomicReference<Throwable?>()
                val worker =
                    thread(isDaemon = true, name = "expired-encrypted-request") {
                        errorRef.set(runCatching { invokeRequest(client, "GET", "/expired", ByteArray(0), 120) }.exceptionOrNull())
                    }
                val blockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (worker.state != Thread.State.BLOCKED && System.nanoTime() < blockDeadline) Thread.sleep(2)
                assertEquals(Thread.State.BLOCKED, worker.state)
                Thread.sleep(180)
                release.countDown()
                holder.join(1_000)
                worker.join(2_000)
                assertFalse(worker.isAlive)
                val error = errorRef.get()
                assertEquals("RtspNotSentException", error?.cause?.javaClass?.simpleName)
                assertTrue(
                    error
                        ?.cause
                        ?.message
                        .orEmpty()
                        .contains("未发送"),
                )
                assertEquals(0L, phoneCipher.writeCounterSnapshot())
                assertNull(peer.next(200))

                val response = invokeRequest(client, "GET", "/after-timeout", ByteArray(0), 1_500) as Pair<*, *>
                assertTrue((response.first as String).contains("200"))
                assertEquals("/after-timeout", peer.next(1_000)?.path)
                assertEquals(1L, phoneCipher.writeCounterSnapshot())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun rejectedWriteTaskRestoresCipherCounterAndNextRequestDecrypts() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = AirPlayClient(endpoint(peer.port), log = {})
            try {
                assertTrue(client.reconnect())
                val phoneCipher = installEncryptedControl(client, peer)
                val executorField =
                    AirPlayClient::class.java
                        .getDeclaredField("rtspWriteExecutor")
                        .apply { isAccessible = true }
                val writeExecutor = executorField.get(client) as ExecutorService
                writeExecutor.shutdownNow()
                val error = runCatching { invokeRequest(client, "GET", "/rejected", ByteArray(0), 500) }.exceptionOrNull()
                assertEquals("RtspNotSentException", error?.cause?.javaClass?.simpleName)
                assertTrue(
                    error
                        ?.cause
                        ?.message
                        .orEmpty()
                        .contains("未发送"),
                )
                assertEquals(0L, phoneCipher.writeCounterSnapshot())
                assertNull(peer.next(200))

                executorField.set(client, rtspWriteExecutor("airplay-rtsp-write-restored"))
                val response = invokeRequest(client, "GET", "/after-reject", ByteArray(0), 1_500) as Pair<*, *>
                assertTrue((response.first as String).contains("200"))
                assertEquals("/after-reject", peer.next(1_000)?.path)
                assertEquals(1L, phoneCipher.writeCounterSnapshot())
            } finally {
                client.close()
            }
        }
    }

    private fun rtspWriteExecutor(name: String): ExecutorService =
        java.util.concurrent.ThreadPoolExecutor(
            0,
            1,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
        ) { runnable -> Thread(runnable, name).apply { isDaemon = true } }

    private fun installEncryptedControl(
        client: AirPlayClient,
        peer: AirPlayRecordLifecycleTest.Peer,
    ): ControlCipher {
        val phoneReadKey = ByteArray(32) { (it + 1).toByte() }
        val phoneWriteKey = ByteArray(32) { (it + 9).toByte() }
        val phoneCipher = ControlCipher(phoneReadKey, phoneWriteKey)
        val enableOnce =
            java.util.concurrent.atomic
                .AtomicBoolean(true)
        peer.reply = { request ->
            if (enableOnce.compareAndSet(true, false)) {
                request.connection.cipher = ControlCipher(phoneWriteKey, phoneReadKey)
                AirPlayClient::class.java
                    .getDeclaredField("cipher")
                    .apply { isAccessible = true }
                    .set(client, phoneCipher)
            }
            request.respond(200)
        }
        val response = invokeRequest(client, "GET", "/enable-encryption", ByteArray(0), 1_500) as Pair<*, *>
        assertTrue((response.first as String).contains("200"))
        assertEquals("/enable-encryption", peer.next(1_000)?.path)
        return phoneCipher
    }

    private fun invokeRequest(
        client: AirPlayClient,
        method: String,
        path: String,
        body: ByteArray,
        timeoutMillis: Int,
    ): Any? =
        AirPlayClient::class.java
            .getDeclaredMethod(
                "request",
                String::class.java,
                String::class.java,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
                List::class.java,
                java.lang.Long::class.java,
                Boolean::class.javaPrimitiveType,
                Function0::class.java,
            ).apply { isAccessible = true }
            .invoke(
                client,
                method,
                path,
                body,
                timeoutMillis,
                "application/octet-stream",
                emptyList<Pair<String, String>>(),
                null,
                false,
                null,
            )

    private fun endpoint(port: Int) =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "test",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
        )
}
