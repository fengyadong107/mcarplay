package com.mcarplay.app.net

import com.mcarplay.app.bt.BtSessionGate
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class CheryHandoffTest {
    private val target = "10:aa:22:bb:33:cc"
    private val lost =
        CarPlayEndpoint(
            ssid = "test-car",
            passphrase = "synthetic",
            channel = 153,
            securityType = 2,
            airPlayPort = 0,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = emptyList(),
            receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY"),
            observation = ReceiverObservation("target", 1, 2),
            btLinkId = 3,
            closedBeforeEndpoint = true,
        )

    private fun discover(
        original: CarPlayEndpoint = lost,
        host: String = "192.168.2.1",
        port: Int = 7011,
        version: String? = "450.14",
        id: String? = target.uppercase(),
        features: Long? = AirPlayFeatures.parse("0x4040280,0x61"),
        local: String? = "192.168.2.30",
    ) = CheryHandoff.discovered(original, target, host, port, id, version, features, local)

    @Test
    fun onlyTheSelectedReceiverOnTheCarNetworkCanBeVerified() {
        val candidate = requireNotNull(discover())
        assertEquals(7011, candidate.airPlayPort)
        assertEquals(listOf("192.168.2.1"), candidate.ipAddresses)
        assertEquals(lost.btLinkId, candidate.btLinkId)
        assertEquals(lost.observation, candidate.observation)
        assertFalse(candidate.portIsFallback)
        assertTrue(candidate.closedBeforeEndpoint)
        assertFalse(CheryHandoff.canLearn(candidate, target))
        assertNull(discover(local = null))
        assertNull(discover(host = "10.0.0.1"))
        assertNull(discover(host = "192.168.2.30"))
        assertNull(discover(id = null))
        assertNull(discover(id = "10:aa:22:bb:33:cd"))
        assertNull(discover(version = "320.17.7"))
        assertNull(discover(features = AirPlayFeatures.CARPLAY_CONTROL))
        assertNull(discover(features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT))
        assertNull(discover(port = 0))
        assertNull(discover(lost.copy(portIsFallback = true)))
        assertNull(discover(lost.copy(closedBeforeEndpoint = false)))
        assertNull(discover(lost.copy(receiverSignals = ReceiverProfile.Signals(manufacturer = "Other"))))
    }

    @Test
    fun verifiedRecoveryYieldsToRealInboundEvenBeforeCredentialsAndCannotReenterFromAnInvite() {
        val candidate = requireNotNull(discover())
        val starting = AtomicBoolean(false)
        val listener = BtSessionGate.Inbounds()
        var retired = 0
        requireNotNull(listener.accept(listener.generation, target) { retired++ }).use { old ->
            assertTrue(old.finish())
            assertTrue(CheryHandoff.tryClaim(candidate, verified = true, starting))
            starting.set(false)
        }
        assertEquals(1, retired)
        requireNotNull(listener.accept(listener.generation, target) {}).use {
            assertFalse(CheryHandoff.tryClaim(candidate, verified = true, starting))
            assertFalse(starting.get())
        }
        assertTrue(CheryHandoff.tryClaim(candidate, verified = true, starting))
        assertFalse(CheryHandoff.tryClaim(candidate, verified = true, starting))
        // SETUP 200 后立即 EOF。普通邀请重投没有已验证的连接，不能再次取得配对互斥。
        starting.set(false)
        assertFalse(CheryHandoff.tryClaim(candidate, verified = false, starting))
        assertFalse(starting.get())
    }

    @Test
    fun retiringAnInboundAfterDisconnectCannotPublishRecoveryOrCloseTheReplacement() {
        val listener = BtSessionGate.Inbounds()
        val old = requireNotNull(listener.accept(listener.generation, target) {})
        val retire = listener.detach().single()
        requireNotNull(listener.accept(listener.generation, target) {}).use { current ->
            assertFalse(old.finish())
            retire(null)
            assertTrue(current.isCurrent)
            assertFalse(CheryHandoff.tryClaim(requireNotNull(discover()), verified = true, AtomicBoolean(false)))
        }
    }

    @Test
    fun onlyRealMatchingBluetoothEndpointIsLearnedBeforeScreenStartup() {
        val fresh =
            lost.copy(
                closedBeforeEndpoint = false,
                airPlayPort = 7000,
                ipAddresses = listOf("fe80::1"),
                deviceIdentifier = target.uppercase(),
                sourceVersion = "450.14",
            )
        assertTrue(CheryHandoff.canLearn(fresh, target))
        assertFalse(CheryHandoff.canLearn(fresh, "10:aa:22:bb:33:cd"))
        assertFalse(CheryHandoff.canLearn(fresh.copy(portIsFallback = true), target))
        assertFalse(CheryHandoff.canLearn(fresh.copy(btLinkId = null), target))
        assertFalse(CheryHandoff.canLearn(fresh.copy(sourceVersion = null), target))
        assertFalse(CheryHandoff.canLearn(fresh.copy(receiverSignals = ReceiverProfile.Signals()), target))
        assertFalse(CheryHandoff.canLearn(fresh.copy(closedBeforeEndpoint = true), target))
    }
}
