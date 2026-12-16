package com.mcarplay.app.airplay

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.airplay.AirPlayPairingTest.MockReceiver
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

class RememberedReceiverVerifyTest {
    private val receiver = MockReceiver()
    private val controller = AirPlayCrypto.ed25519Generate()
    private val endpoint = CarPlayEndpoint("test", "", 0, 0, 7000, "receiver", null, null, listOf("127.0.0.1"), closedBeforeEndpoint = true)
    private val trustKey = requireNotNull(ReceiverPairingStore.key(endpoint, "controller"))
    private val trust =
        JSONObject()
            .put("pairingId", receiver.pairingId)
            .put("publicKey", Base64.getEncoder().encodeToString(receiver.staticKey.publicKey))
    private val identity =
        mapOf(
            "pairingId" to "controller",
            "privateKey" to Base64.getEncoder().encodeToString(controller.privateKey),
        )

    private fun client(
        target: CarPlayEndpoint,
        storedIdentity: Map<String, String> = identity,
        storedTrust: JSONObject? = trust,
    ): AirPlayClient {
        val context =
            object : ContextWrapper(null) {
                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences {
                    val values =
                        when (name) {
                            "airplay_identity" -> storedIdentity
                            "airplay_receiver_pairings" -> mapOf(trustKey to storedTrust?.toString())
                            else -> throw AssertionError(name)
                        }
                    return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                        assertEquals("getString", method.name)
                        values[args!![0] as String]
                    } as SharedPreferences
                }
            }
        return AirPlayClient(target, log = {}, context = context)
    }

    @Test
    fun missingIdentityOrTrustAndInvalidEndpointNeverOpenASocket() {
        val noBind: (Socket) -> Unit = { throw AssertionError("unexpected socket") }
        for (client in listOf(
            client(endpoint, storedIdentity = emptyMap()),
            client(endpoint, storedTrust = null),
            client(endpoint.copy(closedBeforeEndpoint = false)),
            client(endpoint.copy(portIsFallback = true)),
            client(endpoint.copy(airPlayPort = 0)),
            client(endpoint.copy(ipAddresses = listOf("127.0.0.1", "127.0.0.2"))),
            client(endpoint.copy(ipAddresses = emptyList())),
            client(endpoint).apply { cancelled = true },
        )) {
            assertNull(client.verifyRememberedReceiver(noBind) { true })
        }
        assertNull(client(endpoint).verifyRememberedReceiver(noBind) { false })
    }

    @Test
    fun failedBindingCannotBeRetriedOrReplacedWithOrdinaryPairing() {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port))
            var bindings = 0
            val failBind: (Socket) -> Unit = {
                bindings++
                throw IOException("network lost")
            }
            try {
                repeat(2) { assertNull(client.verifyRememberedReceiver(failBind) { true }) }
                assertEquals(1, bindings)
                assertFalse(client.reconnect())
                assertFalse(client.updateEndpoint(endpoint.copy(closedBeforeEndpoint = false), "late"))
                client.skipPairing("test")
                assertFalse(client.pairingUnsupported)
                assertNull(client.fetchInfo())
                assertNull(peer.next(50))
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun rejectionDoesNotRetryRegisterEraseOrDowngrade() {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port))
            // 接收端已忘记控制器，M4 返回 Authentication。
            peer.reply = { it.respond(200, receiver.handle(it.path, it.body)) }
            var bindings = 0
            try {
                assertNull(client.verifyRememberedReceiver({ bindings++ }) { true })
                assertEquals(1, bindings)
                repeat(2) { assertEquals("/pair-verify", peer.next()!!.path) }
                assertNull(peer.next(50))
                assertFalse(client.controlEncrypted)
                assertFalse(client.pairingUnsupported)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun bothStoredIdAndStoredKeyAreRequiredBeforeSigning() {
        Peer().use { peer ->
            peer.reply = { it.respond(200, receiver.handle(it.path, it.body)) }
            val changedId = JSONObject(trust.toString()).put("pairingId", "other")
            val changedKey = JSONObject(trust.toString()).put("publicKey", Base64.getEncoder().encodeToString(controller.publicKey))
            for (stored in listOf(changedId, changedKey)) {
                val client = client(endpoint.copy(airPlayPort = peer.port), storedTrust = stored)
                try {
                    assertNull(client.verifyRememberedReceiver({}) { true })
                    assertEquals("/pair-verify", peer.next()!!.path)
                    assertNull(peer.next(50))
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun staleSessionBeforeM3OrCancellationAtM4CannotPublishKeys() {
        receiver.pairings["controller"] = controller.publicKey
        for (stopAt in 1..2) {
            Peer().use { peer ->
                val current = AtomicBoolean(true)
                val client = client(endpoint.copy(airPlayPort = peer.port))
                var count = 0
                peer.reply = {
                    val response = receiver.handle(it.path, it.body)
                    if (++count == stopAt) {
                        if (stopAt == 1) current.set(false) else client.cancelled = true
                    }
                    it.respond(200, response)
                }
                try {
                    assertNull(client.verifyRememberedReceiver({}, current::get))
                    repeat(stopAt) { assertEquals("/pair-verify", peer.next()!!.path) }
                    assertNull(peer.next(50))
                    assertFalse(client.controlEncrypted)
                } finally {
                    client.close()
                }
            }
        }
    }

    private fun serveVerification(peer: Peer) {
        receiver.pairings["controller"] = controller.publicKey
        peer.reply = {
            if (it.path == "/pair-verify") {
                it.respond(200, receiver.handle(it.path, it.body))
                receiver.lastReadKey?.let { key -> it.connection.cipher = ControlCipher(key, receiver.lastWriteKey!!) }
            } else {
                it.respond(200)
            }
        }
    }

    @Test
    fun invalidInfoNeverStartsAPlaintextSideProbeOrReplacesTheVerifiedConnection() {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port))
            serveVerification(peer)
            try {
                assertNotNull(client.verifyRememberedReceiver({}) { true })
                val original = peer.next()!!.connection
                assertSame(original, peer.next()!!.connection)
                peer.reply = { it.respond(200, byteArrayOf(1)) }
                assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
                val info = peer.next()!!
                assertEquals("/info", info.path)
                assertSame(original, info.connection)
                assertNull(peer.next(250))
                assertNull(client.runPairing(windowMillis = 0))
                assertNull(client.retryWithPairing(windowMillis = 0))
                assertTrue(client.record(timeoutMillis = 2_000))
                assertSame(original, peer.next()!!.connection)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun receiverClosingDuringInfoEndsRecoveryWithoutReconnectOrSideProbe() {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port))
            serveVerification(peer)
            try {
                assertNotNull(client.verifyRememberedReceiver({}) { true })
                repeat(2) { assertEquals("/pair-verify", peer.next()!!.path) }
                peer.reply = { it.connection.socket.close() }
                assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
                assertEquals("/info", peer.next()!!.path)
                assertTrue(client.controlChannelClosed)
                assertFalse(client.reconnect())
                assertNull(client.runSetup())
                client.close()
                assertFalse(client.reconnect())
                assertNull(client.fetchInfo())
                assertNull(peer.next(250))
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun successfulVerifyKeepsTheBoundSocketForEncryptedControl() {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port))
            serveVerification(peer)
            var bound: Socket? = null
            val bind: (Socket) -> Unit = {
                assertFalse(it.isConnected)
                assertNull(bound)
                bound = it
            }
            try {
                assertNotNull(client.verifyRememberedReceiver(bind) { true })
                assertTrue(client.controlEncrypted)
                assertTrue(client.record(timeoutMillis = 2_000))
                val first = peer.next()!!
                val second = peer.next()!!
                val record = peer.next()!!
                assertEquals("/pair-verify", first.path)
                assertEquals("/pair-verify", second.path)
                assertEquals("RECORD", record.method)
                assertEquals(bound!!.localPort, first.connection.socket.port)
                assertSame(first.connection, second.connection)
                assertSame(first.connection, record.connection)
            } finally {
                client.close()
            }
        }
    }
}
