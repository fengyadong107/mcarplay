package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AirPlayChannelObservationTest {
    @Test
    fun controlChannelEofInvokesCallbackWithConnectionGeneration() {
        val logs = CopyOnWriteArrayList<String>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = AirPlayClient(endpoint(server.localPort), log = { logs += it })
            try {
                assertTrue(client.reconnect())
                val peer = server.accept()
                val generation = client.connectionGeneration
                val closed = CountDownLatch(1)
                val seen = AtomicReference<Long?>(null)
                client.onControlChannelClosed = { epoch ->
                    seen.set(epoch)
                    closed.countDown()
                }
                val socket = field(client, "socket") as Socket
                AirPlayClient::class.java
                    .getDeclaredMethod("startReader", Socket::class.java)
                    .apply { isAccessible = true }
                    .invoke(client, socket)
                peer.close()
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                assertEquals(generation, seen.get())
                assertTrue(logs.any { "CONTROL: 控制通道读线程结束" in it && "连接代次 $generation" in it })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun eventChannelEofInvokesCallbackWithConnectionGeneration() {
        val logs = CopyOnWriteArrayList<String>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = AirPlayClient(endpoint(1), log = { logs += it })
            try {
                val generation = client.connectionGeneration
                val closed = CountDownLatch(1)
                val seen = AtomicReference<Long?>(null)
                client.onEventChannelClosed = { epoch ->
                    seen.set(epoch)
                    closed.countDown()
                }
                val setup =
                    AirPlayClient.SetupInfo(
                        eventPort = server.localPort,
                        timingPort = 0,
                        keepAlivePort = null,
                        enabledFeatures = emptyList(),
                        displayWidth = 1280,
                        displayHeight = 720,
                        displayUuid = null,
                        maxFps = 30,
                    )
                client.connectEventChannel(null, setup)
                server.accept().close()
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                assertEquals(generation, seen.get())
                assertTrue(logs.any { "EVENT: 通道关闭（EOF）" in it })
            } finally {
                client.close()
            }
        }
    }

    private fun endpoint(port: Int) = Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, port, null, null, null, listOf("127.0.0.1"))

    private fun field(
        client: AirPlayClient,
        name: String,
    ): Any? =
        AirPlayClient::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(client)
}
