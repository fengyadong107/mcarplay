package com.mcarplay.app.airplay

import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainBufferedAudioOfferTest {
    @Test
    fun sessionSetupOmitsMainBufferedAndKeepsOtherFeatures() {
        val client = cheryClient(7000)
        val expected =
            listOf(
                "uiContext",
                "viewAreas",
                "cornerMasks",
                "focusTransfer",
                "h.264Level5.1",
                "altScreen",
                "enhancedSiri",
                "sessionManagement",
                "logTransfer",
                "iAPChannel",
                "vehicleStateProtocol",
                "videoPlayback",
            )
        for (encrypted in listOf(true, false)) {
            val body = client.buildSessionSetupBody("02:00:00:00:00:01", timingPort = 35449, encrypted = encrypted)
            val setup = BinaryPlist.parse(body) as Map<*, *>
            assertEquals("encrypted=$encrypted", expected, setup["features"])
        }
    }

    @Test
    fun cherySetupKeepsRealtimeAacAndPcmCandidates() {
        Peer().use { peer ->
            val formats =
                listOf(
                    mapOf("type" to 100L, "audioType" to "media", "audioOutputFormats" to (1L shl 15)),
                    mapOf("type" to 102L, "audioType" to "media", "audioOutputFormats" to (1L shl 22)),
                )
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                    "/info" -> request.respond(200, BinaryPlist.encode(mapOf("audioFormats" to formats)))
                    else -> request.respond(500)
                }
            }
            val client = cheryClient(peer.port)
            try {
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                val request = peer.next()!!
                assertEquals("SETUP", request.method)
                assertEquals("/setup", request.path)
                val setup = BinaryPlist.parse(request.body) as Map<*, *>
                assertFalse("mainBuffered" in (setup["features"] as List<*>))

                val candidates = client.audioCandidates()
                assertEquals(listOf(102L, 100L), candidates.map { it.streamType })
                assertEquals(listOf(AudioCodec.AAC_LC, AudioCodec.PCM), candidates.map { it.codec })
                assertEquals(listOf(44_100, 48_000), candidates.map { it.sampleRate })
                assertEquals(candidates.last(), client.audioCandidates(preferCompat = true).single())
            } finally {
                client.close()
            }
        }
    }

    private fun cheryClient(port: Int) =
        AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "synthetic-lan",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "450.14",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
            ),
            log = {},
        )
}
