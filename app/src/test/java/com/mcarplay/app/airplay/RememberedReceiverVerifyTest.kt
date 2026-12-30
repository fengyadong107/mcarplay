package com.mcarplay.app.airplay

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.airplay.AirPlayPairingTest.MockReceiver
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Connection
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.compat.InfoRequest
import com.mcarplay.app.compat.ReceiverObservation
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
import java.util.concurrent.CopyOnWriteArrayList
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
        initialInfoRequest: InfoRequest = InfoRequest.GET_EMPTY_PLIST,
        log: (String) -> Unit = {},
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
                            "device_identity" -> emptyMap<String, String>()
                            else -> throw AssertionError(name)
                        }
                    return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                        assertEquals("getString", method.name)
                        values[args!![0] as String]
                    } as SharedPreferences
                }
            }
        return AirPlayClient(target, log = log, context = context, initialInfoRequest = initialInfoRequest)
    }

    @Test
    fun recoveryExplainsMissingCredentialsAndCancellationWithoutLoggingIdentity() {
        val messages = mutableListOf<String>()
        val noBind: (Socket) -> Unit = { throw AssertionError("unexpected socket") }
        val missing = client(endpoint, storedIdentity = emptyMap(), log = messages::add)
        val invalid = client(endpoint, storedIdentity = identity + ("privateKey" to "invalid!"), log = messages::add)
        val untrusted = client(endpoint, storedTrust = null, log = messages::add)
        val cancelled = client(endpoint, log = messages::add)
        for (client in listOf(missing, invalid)) {
            assertNull(client.verifyRememberedReceiver(noBind) { true })
            assertTrue(messages.last().contains("本地身份"))
        }
        assertNull(untrusted.verifyRememberedReceiver(noBind) { true })
        assertTrue(messages.last().contains("未找到已保存配对"))
        assertNull(cancelled.verifyRememberedReceiver(noBind) { false })
        assertTrue(messages.last().contains("取消"))
        assertFalse(messages.any { "controller" in it || "invalid!" in it || identity.getValue("privateKey") in it })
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
            val messages = mutableListOf<String>()
            val client = client(endpoint.copy(airPlayPort = peer.port), log = messages::add)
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
                assertTrue(messages.any { "已保存配对验证失败" in it })
                assertFalse(messages.any { "head=" in it || receiver.pairingId in it || trust.getString("publicKey") in it })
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
        var exchanges = 0
        peer.reply = {
            if (it.path == "/pair-verify") {
                it.respond(200, receiver.handle(it.path, it.body))
                if (++exchanges == 2) it.connection.cipher = ControlCipher(receiver.lastReadKey!!, receiver.lastWriteKey!!)
            } else {
                it.respond(200)
            }
        }
    }

    @Test
    fun verifiedBindingBelongsToTheLiveReceiverAndIsRemovedOnClose() {
        Peer().use { peer ->
            val observation = ReceiverObservation("local-car", 1L, 1L)
            val client = client(endpoint.copy(airPlayPort = peer.port, observation = observation))
            val expected = ReceiverPairingStore.verifiedBinding(observation.binding, receiver.staticKey.publicKey)
            assertNotNull(expected)
            serveVerification(peer)
            try {
                assertNull(client.verifiedReceiverBinding)
                assertNotNull(client.verifyRememberedReceiver({}, { true }, { true }))
                assertEquals(expected, client.verifiedReceiverBinding)
            } finally {
                client.close()
            }
            assertNull(client.verifiedReceiverBinding)
        }
    }

    private fun withVerifiedPeer(
        initialInfoRequest: InfoRequest = InfoRequest.GET_EMPTY_PLIST,
        stillBound: () -> Boolean = { true },
        log: (String) -> Unit = {},
        run: (AirPlayClient, Peer, Connection) -> Unit,
    ) {
        Peer().use { peer ->
            val client = client(endpoint.copy(airPlayPort = peer.port), initialInfoRequest = initialInfoRequest, log = log)
            serveVerification(peer)
            try {
                // 控制器接管后，验证阶段的条件不再成立，仍须按当前网络绑定判断能否重取。
                var claimed = false
                assertNotNull(client.verifyRememberedReceiver({}, { !claimed }, stillBound))
                claimed = true
                val original = peer.next()!!.connection
                assertSame(original, peer.next()!!.connection)
                run(client, peer, original)
                assertNull(peer.next(100))
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun temporaryStatusEmptyOrInvalidInfoCanRecoverHidOnSameEncryptedConnection() {
        val display = mapOf("widthPixels" to 1920L, "heightPixels" to 720L, "uuid" to "private-uuid")
        val devices = listOf(mapOf("uuid" to "0", "hidDescriptor" to byteArrayOf(1, 2)))
        val valid = BinaryPlist.encode(mapOf("displays" to listOf(display), "hidDevices" to devices, "name" to "private-name"))
        val failures = listOf(455 to valid, 200 to ByteArray(0), 200 to byteArrayOf(1), 200 to BinaryPlist.encode(listOf(1L)))
        for ((status, body) in failures) {
            val messages = CopyOnWriteArrayList<String>()
            withVerifiedPeer(log = messages::add) { client, peer, original ->
                var first = true
                peer.reply = { request ->
                    when (request.path) {
                        "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                        "/info" -> {
                            if (first) request.respond(status, body) else request.respond(200, valid)
                            first = false
                        }

                        else -> request.respond(500)
                    }
                }
                val setup = requireNotNull(client.runSetup())
                assertEquals(listOf("0"), setup.hidDeviceUuids)
                assertEquals(2, setup.hidDescriptors.getValue("0").size)
                assertEquals(1920, setup.displayWidth)
                assertEquals(720, setup.displayHeight)
                assertEquals("private-uuid", setup.displayUuid)
                val session = peer.next()!!
                assertEquals("SETUP", session.method)
                assertSame(original, session.connection)
                repeat(2) {
                    val info = peer.next()!!
                    assertEquals("/info", info.path)
                    assertEquals("GET", info.method)
                    assertSame(original, info.connection)
                }
                assertFalse(messages.any { "hex=" in it || "private-name" in it || "private-uuid" in it })
            }
        }
    }

    @Test
    fun interimContinueWaitsForFinalInfoOnSameCSeqWithoutRetry() {
        withVerifiedPeer { client, peer, original ->
            val devices = listOf(mapOf("uuid" to "0"))
            peer.reply = { request ->
                request.respond(100)
                request.respond(200, BinaryPlist.encode(mapOf("hidDevices" to devices)))
            }
            assertEquals(devices, client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0)?.get("hidDevices"))
            val info = peer.next()!!
            assertEquals("/info", info.path)
            assertSame(original, info.connection)
        }
    }

    @Test
    fun unsupportedGetDoesNotEnableDetectionOrRepeatTheUnsupportedMethod() {
        for (status in listOf(405, 501)) {
            withVerifiedPeer { client, peer, original ->
                peer.reply = { it.respond(status) }
                assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
                val info = peer.next()!!
                assertEquals("GET", info.method)
                assertSame(original, info.connection)
            }
        }
    }

    @Test
    fun validInfoWithoutHidReportsTheMissingCapabilityWithoutRetry() {
        val messages = mutableListOf<String>()
        withVerifiedPeer(log = messages::add) { client, peer, original ->
            peer.reply = { it.respond(200, BinaryPlist.encode(mapOf("displays" to emptyList<Any>()))) }
            assertNotNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
            assertSame(original, peer.next()!!.connection)
            assertTrue(messages.any { "/info" in it && "HID=0" in it })
        }
    }

    @Test
    fun bindingChangedWhileWaitingForRetryCannotReceiveAnotherInfoRequest() {
        val bound = AtomicBoolean(true)
        val invalidate: (String) -> Unit = { if ("原加密通道重取" in it) bound.set(false) }
        withVerifiedPeer(stillBound = bound::get, log = invalidate) { client, peer, original ->
            peer.reply = { it.respond(455) }
            assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
            assertFalse(bound.get())
            assertSame(original, peer.next()!!.connection)
        }
    }

    @Test
    fun unsupportedCachedMethodUsesOnlyRetryForGet() {
        withVerifiedPeer(InfoRequest.POST_EMPTY_PLIST) { client, peer, original ->
            peer.reply = { it.respond(if (it.method == "POST") 405 else 455) }
            assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
            for (method in listOf("POST", "GET")) {
                val info = peer.next()!!
                assertEquals(method, info.method)
                assertSame(original, info.connection)
            }
        }
    }

    @Test
    fun rejectedInfoCannotTriggerMethodFallbackOrPublishErrorBody() {
        val errorBody = BinaryPlist.encode(mapOf("hidDevices" to listOf(mapOf("uuid" to "1"))))
        for (status in listOf(401, 403, 407, 408, 470, 504)) {
            withVerifiedPeer(InfoRequest.POST_EMPTY_PLIST) { client, peer, original ->
                peer.reply = { it.respond(status, errorBody) }
                assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
                val info = peer.next()!!
                assertEquals("POST", info.method)
                assertSame(original, info.connection)
                assertEquals(InfoRequest.POST_EMPTY_PLIST, client.negotiatedInfoRequest)
            }
        }
    }

    @Test
    fun noInfoResponseDoesNotRepeatTimeoutOrTrySideConnection() {
        val messages = mutableListOf<String>()
        withVerifiedPeer(log = messages::add) { client, peer, original ->
            peer.reply = {}
            assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
            assertSame(original, peer.next()!!.connection)
            assertTrue(messages.any { "/info" in it && "超时" in it })
        }
    }

    @Test
    fun cancelledOrReplacedBindingStopsInfoRetry() {
        for (cancelled in listOf(true, false)) {
            val bound = AtomicBoolean(true)
            withVerifiedPeer(stillBound = bound::get) { client, peer, original ->
                peer.reply = {
                    if (cancelled) client.cancelled = true else bound.set(false)
                    it.respond(455)
                }
                assertNull(client.loadInfoWithDiagnostics(sideProbeDelayMillis = 0))
                assertSame(original, peer.next()!!.connection)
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
                repeat(2) {
                    val info = peer.next()!!
                    assertEquals("/info", info.path)
                    assertSame(original, info.connection)
                }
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
