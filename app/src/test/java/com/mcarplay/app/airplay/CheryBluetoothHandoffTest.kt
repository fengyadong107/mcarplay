package com.mcarplay.app.airplay

import com.mcarplay.app.SessionController
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.bt.BtAclTracker
import com.mcarplay.app.bt.BtSessionGate
import com.mcarplay.app.compat.ReceiverCompatibility.BluetoothLossAction.END_SESSION
import com.mcarplay.app.compat.ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION
import com.mcarplay.app.compat.ReceiverCompatibility.BluetoothLossAction.WAIT_FOR_SCREEN
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.service.AclLossGuard
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.VideoSender
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class CheryBluetoothHandoffTest {
    private val address = "02:00:00:00:00:01"

    @After
    fun clearAcl() = BtAclTracker.clear()

    @Test
    fun linkLossDuringPairingReleasesOutboundGateButProtectedHandoffKeepsIt() {
        val previousGate = BtSessionGate.sessionActive
        try {
            withSession { client, _ ->
                BtSessionGate.sessionActive = true
                SessionController.onSenderLinkClosed(linkId = 999)
                assertFalse(client.cancelled)
                assertTrue(SessionController.sessionStarting.get())
                assertTrue(BtSessionGate.sessionActive)
                assertStartupCancelledOnLoss()
                assertTrue(client.cancelled)
                assertFalse(BtSessionGate.sessionActive)
            }
            withSession { client, _ ->
                BtSessionGate.sessionActive = true
                assertNotNull(client.runScreenStream(null, "display-test"))
                loseBluetoothDuringStartup()
                assertFalse(client.cancelled)
                assertTrue(BtSessionGate.sessionActive)
            }
        } finally {
            BtSessionGate.sessionActive = previousGate
        }
    }

    @Test
    fun rfcommAndAclLossWhileFirstRecordIsPendingPreserveStartup() {
        withSession { client, peer ->
            assertFalse(client.receiverCompatibility().releaseBluetoothAfterSetup)
            val screen = client.runScreenStream(null, "display-test")
            assertNotNull(screen)
            assertEquals("SETUP", peer.next()!!.method)

            // 三次断链分别早于 RECORD 应答 170、25、43 ms。扣住回环应答，固定同一事件顺序。
            peer.reply = {}
            val executor = Executors.newSingleThreadExecutor()
            try {
                val accepted = executor.submit(Callable { client.record() })
                val record = peer.next()!!
                assertEquals("RECORD", record.method)
                assertFalse(client.sessionActive)
                assertFalse(client.networkHandoffReady)
                assertFalse(client.bluetoothReleaseRequested)
                val aclLoss = loseBluetoothDuringStartup()
                record.respond(200)
                assertTrue(accepted.get(2, TimeUnit.SECONDS))
                assertTrue(client.sessionActive)
                assertTrue(client.screenStartupPending)
                assertEquals(WAIT_FOR_SCREEN, SessionController.bluetoothDisconnectAction())
                SessionController.onSenderLinkClosed()
                assertFalse(SessionController.connectCancelled)
                assertTrue(SessionController.sessionStarting.get())
                BtAclTracker.record(address, connected = true, nowMillis = 2L)
                client.finishScreenStartup(screen!!)
                assertFalse(client.screenStartupPending)
                assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
                assertFalse(aclLoss.shouldEndSession())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun originalAclLossEndsSessionWhenRecordIsRejectedOrTimesOut() {
        for (status in listOf(500, null)) {
            withSession { client, peer ->
                assertNotNull(client.runScreenStream(null, "display-test"))
                assertEquals("SETUP", peer.next()!!.method)
                assertTrue(client.screenStartupPending)
                val aclLoss = loseBluetoothDuringStartup()
                peer.reply = { request -> if (status != null) request.respond(status) }
                assertFalse(client.record(timeoutMillis = if (status == null) 150 else 2_000))
                assertEquals("RECORD", peer.next()!!.method)
                assertFalse(client.screenStartupPending)
                assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
                // 防抖后复核同一次通知，车机无需再断一次蓝牙。
                assertTrue(aclLoss.shouldEndSession())
            }
        }
    }

    @Test
    fun oldAclLossCannotEndAReplacementConnectionEvenIfBluetoothDropsAgain() {
        withSession { client, _ ->
            assertNotNull(client.runScreenStream(null, "display-test"))
            val oldLoss = loseBluetoothDuringStartup()
            BtAclTracker.record(address, connected = true, nowMillis = 2L)
            client.close()
            assertTrue(client.reconnect())
            BtAclTracker.record(address, connected = false, nowMillis = 3L)
            val newLoss = AclLossGuard(address)
            assertFalse(oldLoss.shouldEndSession())
            assertTrue(newLoss.shouldEndSession())
        }
    }

    @Test
    fun userCancellationTakesPrecedenceOverPendingScreenHandoff() {
        withSession { client, _ ->
            assertNotNull(client.runScreenStream(null, "display-test"))
            assertEquals(WAIT_FOR_SCREEN, SessionController.bluetoothDisconnectAction())
            SessionController.connectCancelled = true
            assertStartupCancelledOnLoss()
        }
    }

    @Test
    fun cancelledStartupClosesThePublishedDataPortBeforeVideoStarts() {
        withOpenVideo {
            val generation = client.connectionGeneration
            assertTrue(client.isConnectionCurrent(generation))
            SessionController.connectCancelled = true
            SessionController.abortScreenStartup(client, generation, sender)
            assertTrue(SessionController.connectCancelled)
            assertNull(SessionController.currentClient)
            assertNull(SessionController.videoSender)
            assertFalse(client.isConnectionCurrent(generation))
            assertEquals(-1, socket.getInputStream().read())
        }
    }

    @Test
    fun lateStartupAbortCannotCloseAReconnectedClient() {
        withOpenVideo {
            val old = client.connectionGeneration
            client.close()
            assertTrue(client.reconnect())
            val current = client.connectionGeneration
            assertFalse(client.isConnectionCurrent(old))
            SessionController.abortScreenStartup(client, old, sender)
            assertSame(client, SessionController.currentClient)
            assertTrue(client.isConnectionCurrent(current))
            assertNotNull(client.runScreenStream(null, "display-test"))
        }
    }

    @Test
    fun startupAbortLeavesOrderlyTeardownInControl() {
        withOpenVideo {
            val generation = client.connectionGeneration
            SessionController.connectCancelled = true
            client.beginOrderlyStop()
            SessionController.abortScreenStartup(client, generation, sender)
            assertSame(client, SessionController.currentClient)
            assertSame(sender, SessionController.videoSender)
            assertEquals(generation, client.connectionGeneration)
            assertTrue(sender.openDataPort())
            assertTrue(client.teardownScreenStream())
            assertEquals(listOf("SETUP", "TEARDOWN"), List(2) { peer.next()!!.method })
        }
    }

    @Test
    fun waitingAclGuardKeepsVideoWhenStartupSucceeds() {
        withOpenVideo {
            val loss = loseBluetoothDuringStartup()
            val decision = FutureTask(Callable { loss.shouldEndSession() })
            val guard = Thread(decision, "acl-guard-test")
            guard.start()
            try {
                // 确认防抖线程已进入有界等待，避免先启动视频导致测试跳过等待分支。
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (guard.state != Thread.State.TIMED_WAITING && !decision.isDone && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertEquals(Thread.State.TIMED_WAITING, guard.state)
                assertTrue(client.record())
                assertTrue(sender.start {})
                client.finishScreenStartup(screen)
                assertFalse(decision.get(2, TimeUnit.SECONDS))
                assertEquals(KEEP_NETWORK_SESSION, SessionController.bluetoothDisconnectAction())
                assertTrue(sender.isRunning)
                assertFalse(SessionController.connectCancelled)
            } finally {
                decision.cancel(true)
                guard.join(2_000)
            }
        }
    }

    @Test
    fun initialSetupAndScreenReplyWithoutUsablePortCannotProtectStartup() {
        withSession { client, peer ->
            peer.reply = { request ->
                val response =
                    when (request.path) {
                        "/setup" -> mapOf("eventPort" to 0L)
                        "/info" -> mapOf("displays" to listOf(mapOf("uuid" to "display-test")))
                        else -> mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to 0L)))
                    }
                request.respond(200, BinaryPlist.encode(response))
            }
            val setup = client.runSetup()
            assertNotNull(setup)
            assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
            assertNull(client.runScreenStream(null, setup!!.displayUuid))
            assertStartupCancelledOnLoss()
        }
    }

    @Test
    fun sameModelAndVersionFromAnotherManufacturerStillCancelStartup() {
        withSession(manufacturer = "Other") { client, _ ->
            assertNotNull(client.runScreenStream(null, "display-test"))
            assertStartupCancelledOnLoss()
        }
    }

    @Test
    fun screenHandoffIsLimitedToStartupOnTheLiveConnection() {
        withSession { client, _ ->
            val first = client.runScreenStream(null, "display-test")
            assertNotNull(first)
            assertEquals(WAIT_FOR_SCREEN, SessionController.bluetoothDisconnectAction())
            SessionController.sessionStarting.set(false)
            assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
            SessionController.sessionStarting.set(true)
            assertTrue(client.teardownScreenStream())
            assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
            assertNotNull(client.runScreenStream(null, "display-test"))
            client.finishScreenStartup(first!!)
            assertTrue(client.screenStartupPending)
            assertEquals(WAIT_FOR_SCREEN, SessionController.bluetoothDisconnectAction())
            client.beginOrderlyStop()
            assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
            client.close()
            assertTrue(client.reconnect())
            assertStartupCancelledOnLoss()
        }
    }

    private fun loseBluetoothDuringStartup(): AclLossGuard {
        SessionController.onSenderLinkClosed()
        assertFalse(SessionController.connectCancelled)
        assertTrue(SessionController.sessionStarting.get())
        assertEquals(WAIT_FOR_SCREEN, SessionController.bluetoothDisconnectAction())
        BtAclTracker.record(address, connected = false, nowMillis = 1L)
        return AclLossGuard(address)
    }

    private fun assertStartupCancelledOnLoss() {
        assertEquals(END_SESSION, SessionController.bluetoothDisconnectAction())
        SessionController.onSenderLinkClosed()
        assertTrue(SessionController.connectCancelled)
        assertFalse(SessionController.sessionStarting.get())
    }

    private class VideoStartup(
        val client: AirPlayClient,
        val peer: Peer,
        val screen: AirPlayClient.ScreenStreamInfo,
        val sender: VideoSender,
        val socket: Socket,
    )

    private fun withOpenVideo(run: VideoStartup.() -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { receiver ->
            receiver.soTimeout = 2_000
            withSession(dataPort = receiver.localPort) { client, peer ->
                val screen = checkNotNull(client.runScreenStream(null, "display-test"))
                val ended = CountDownLatch(1)
                val sender =
                    VideoSender(
                        "127.0.0.1",
                        screen.dataPort,
                        screen.cipher,
                        640,
                        480,
                        log = {},
                        onEnded = { ended.countDown() },
                        externalVideoSource =
                            object : ExternalVideoSource {
                                override fun requestKeyFrame(): Boolean = true
                            },
                    )
                SessionController.videoSender = sender
                try {
                    assertTrue(sender.openDataPort())
                    assertFalse(sender.isRunning)
                    receiver.accept().use { socket ->
                        socket.soTimeout = 2_000
                        run(VideoStartup(client, peer, screen, sender, socket))
                    }
                } finally {
                    SessionController.videoSender = null
                    val started = sender.isRunning
                    sender.stop()
                    if (started) assertTrue(ended.await(2, TimeUnit.SECONDS))
                }
            }
        }
    }

    private fun withSession(
        manufacturer: String = "CHERY",
        dataPort: Int = 12345,
        run: (AirPlayClient, Peer) -> Unit,
    ) {
        Peer().use { peer ->
            val endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "synthetic-lan",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = "450.14",
                    ipAddresses = listOf("127.0.0.1"),
                    receiverSignals = ReceiverProfile.Signals(manufacturer = manufacturer, model = "Tiggo"),
                )
            val client = AirPlayClient(endpoint, log = {})
            val screen = BinaryPlist.encode(mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to dataPort.toLong()))))
            peer.reply = { it.respond(200, screen) }
            val previousPreset = VehiclePresetRuntime.current
            val previousClient = SessionController.currentClient
            val previousCancelled = SessionController.connectCancelled
            val previousStarting = SessionController.sessionStarting.getAndSet(true)
            try {
                VehiclePresetRuntime.current = VehiclePreset.AUTO
                SessionController.currentClient = client
                SessionController.connectCancelled = false
                assertNull(SessionController.videoSender)
                assertTrue(client.reconnect())
                run(client, peer)
            } finally {
                client.close()
                SessionController.currentClient = previousClient
                SessionController.connectCancelled = previousCancelled
                SessionController.sessionStarting.set(previousStarting)
                VehiclePresetRuntime.current = previousPreset
            }
        }
    }
}
