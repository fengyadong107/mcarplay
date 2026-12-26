package com.mcarplay.app.carmic

import com.mcarplay.app.airplay.BinaryPlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicInputProfileTest {
    private val info =
        mapOf(
            "audioFormats" to
                listOf(
                    mapOf(
                        "type" to 107L,
                        "audioType" to "speechRecognition",
                        "audioInputFormats" to 0x10000010L,
                        "audioOutputFormats" to 0L,
                    ),
                    mapOf(
                        "type" to 100L,
                        "audioType" to "speechRecognition",
                        "audioInputFormats" to 0x20000040L,
                        "audioOutputFormats" to 0x20000040L,
                    ),
                ),
        )

    @Test
    fun selects107OpusFirstWithPcmFallback() {
        val opus = MicInputProfileSelector.select(info, MicInputRoute.INDEPENDENT_107, opusAvailable = true)
        assertNotNull(opus)
        assertEquals(MicInputCodec.OPUS, opus!!.codec)
        assertEquals(0x10000000L, opus.formatBit)
        assertEquals(16_000, opus.clockRateHz)
        assertEquals(48_000, opus.decodeRateHz)
        assertEquals(320L, opus.spf)
        val pcm = MicInputProfileSelector.select(info, MicInputRoute.INDEPENDENT_107, opusAvailable = false)
        assertNotNull(pcm)
        assertEquals(MicInputCodec.PCM16, pcm!!.codec)
        assertEquals(0x10L, pcm.formatBit)
        assertEquals(16_000, pcm.decodeRateHz)
    }

    @Test
    fun shared100RequiresBothDirectionsAndPrefersPcm24() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = true)
        assertNotNull(profile)
        assertEquals(MicInputCodec.PCM16, profile!!.codec)
        assertEquals(0x40L, profile.formatBit)
        assertEquals(24_000, profile.clockRateHz)
        assertEquals(480L, profile.spf)
        val inputOnly =
            mapOf(
                "audioFormats" to
                    listOf(
                        mapOf(
                            "type" to 100L,
                            "audioType" to "speechRecognition",
                            "audioInputFormats" to 0x20000040L,
                            "audioOutputFormats" to 0L,
                        ),
                    ),
            )
        assertNull(MicInputProfileSelector.select(inputOnly, MicInputRoute.SHARED_100, opusAvailable = true))
        assertNull(MicInputProfileSelector.select(null, MicInputRoute.INDEPENDENT_107, opusAvailable = true))
    }

    @Test
    fun setupBodyContainsInputDescriptionAndParsesBack() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.INDEPENDENT_107, opusAvailable = true)!!
        val decoded = BinaryPlist.parse(MicInputProfileSelector.setupBody(profile, 42L, 50000)) as Map<*, *>
        val stream = (decoded["streams"] as List<*>).single() as Map<*, *>
        assertEquals(107L, (stream["type"] as Number).toLong())
        assertEquals(42L, (stream["streamConnectionID"] as Number).toLong())
        assertEquals(0x10000000L, (stream["audioFormat"] as Number).toLong())
        assertEquals("speechRecognition", stream["audioType"])
        assertEquals(true, stream["input"])
        assertEquals(50000L, (stream["dataPort"] as Number).toLong())
        assertEquals(320L, (stream["spf"] as Number).toLong())
        assertEquals(false, stream["supportsRTPPacketRedundancy"])
    }

    @Test
    fun assessesSetupEchoesAndRejections() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = false)!!
        val accepted =
            mapOf(
                "status" to 0L,
                "streams" to
                    listOf(
                        mapOf(
                            "type" to 100L,
                            "status" to 0L,
                            "input" to true,
                            "audioFormat" to 0x40L,
                            "audioType" to "speechRecognition",
                            "streamConnectionID" to 42L,
                            "streamID" to -32676L,
                            "dataPort" to -32676L,
                        ),
                    ),
            )
        val ok = MicInputProfileSelector.assessSetupResponse(profile, 42L, accepted)
        assertTrue(ok.summary(), ok.accepted)
        assertEquals(65536 - 32676, ok.peerDataPort)
        assertTrue(ok.echoType && ok.echoInput && ok.echoFormat && ok.echoConnectionId && ok.echoStreamId && ok.echoDataPort)
        assertFalse(ok.summary().contains("32676"))
        assertTrue(ok.summary().contains("response=streams=[100:0] rootStatus=0"))

        val wrongFormat =
            mapOf(
                "status" to 0L,
                "streams" to
                    listOf(
                        mapOf(
                            "type" to 100L,
                            "status" to 0L,
                            "audioFormat" to 0x20000000L,
                            "streamConnectionID" to 42L,
                            "dataPort" to 5000L,
                        ),
                    ),
            )
        val rejected = MicInputProfileSelector.assessSetupResponse(profile, 42L, wrongFormat)
        assertFalse(rejected.accepted)
        assertEquals("format-mismatch", rejected.reason)
        assertTrue(rejected.allocated)

        val missingId =
            mapOf(
                "status" to 0L,
                "streams" to listOf(mapOf("type" to 100L, "status" to 0L, "dataPort" to 5000L)),
            )
        assertEquals("missing-connection-id", MicInputProfileSelector.assessSetupResponse(profile, 42L, missingId).reason)

        val noStream = mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 107L)))
        val noMatch = MicInputProfileSelector.assessSetupResponse(profile, 42L, noStream)
        assertFalse(noMatch.accepted)
        assertEquals("no-matching-stream", noMatch.reason)
        assertTrue(noMatch.allocated)
        assertTrue(noMatch.summary().contains("response=streams=[107] rootStatus=0"))

        val emptyStreams = mapOf("status" to 0L, "streams" to emptyList<Any>())
        val empty = MicInputProfileSelector.assessSetupResponse(profile, 42L, emptyStreams)
        assertFalse(empty.accepted)
        assertEquals("no-matching-stream", empty.reason)
        assertFalse(empty.allocated)
        assertTrue(empty.summary().contains("response=streams=[] rootStatus=0"))

        val missingStreams = mapOf("status" to 0L)
        val missing = MicInputProfileSelector.assessSetupResponse(profile, 42L, missingStreams)
        assertEquals("no-matching-stream", missing.reason)
        assertTrue(missing.summary().contains("response=streams=missing rootStatus=0"))
    }

    @Test
    fun shared100RequiresBothBitsInSameEntry() {
        val split =
            mapOf(
                "audioFormats" to
                    listOf(
                        mapOf(
                            "type" to 100L,
                            "audioType" to "speechRecognition",
                            "audioInputFormats" to 0x40L,
                            "audioOutputFormats" to 0L,
                        ),
                        mapOf(
                            "type" to 100L,
                            "audioType" to "speechRecognition",
                            "audioInputFormats" to 0L,
                            "audioOutputFormats" to 0x40L,
                        ),
                    ),
            )
        assertNull(MicInputProfileSelector.select(split, MicInputRoute.SHARED_100, opusAvailable = false))
    }

    @Test
    fun setupHttpFailureAndInvalidSuccessAreNeverAccepted() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = false)!!
        val matching =
            mapOf(
                "status" to 0L,
                "streams" to
                    listOf(
                        mapOf(
                            "type" to 100L,
                            "status" to 0L,
                            "input" to true,
                            "audioFormat" to 0x40L,
                            "audioType" to "speechRecognition",
                            "streamConnectionID" to 42L,
                            "streamID" to 7L,
                            "dataPort" to 5000L,
                        ),
                    ),
            )
        val ok = MicInputProfileSelector.assessSetupHttp(profile, 42L, 200, matching, bodyEmpty = false)
        assertTrue(ok.assessment.accepted)
        assertFalse(ok.uncertain)

        val emptyOk = MicInputProfileSelector.assessSetupHttp(profile, 42L, 200, emptyMap<Any, Any>(), bodyEmpty = false)
        assertFalse(emptyOk.assessment.accepted)
        assertEquals("no-matching-stream", emptyOk.assessment.reason)
        assertFalse(emptyOk.assessment.allocated)
        assertTrue(emptyOk.uncertain)

        val emptyStreamsOk =
            MicInputProfileSelector.assessSetupHttp(
                profile,
                42L,
                200,
                mapOf("status" to 0L, "streams" to emptyList<Any>()),
                bodyEmpty = false,
            )
        assertFalse(emptyStreamsOk.assessment.accepted)
        assertEquals("no-matching-stream", emptyStreamsOk.assessment.reason)
        assertFalse(emptyStreamsOk.assessment.allocated)
        assertTrue(emptyStreamsOk.uncertain)

        val invalidOk = MicInputProfileSelector.assessSetupHttp(profile, 42L, 200, null, bodyEmpty = false)
        assertFalse(invalidOk.assessment.accepted)
        assertTrue(invalidOk.uncertain)

        val http500 = MicInputProfileSelector.assessSetupHttp(profile, 42L, 500, matching, bodyEmpty = false)
        assertFalse(http500.assessment.accepted)
        assertEquals("http-500", http500.assessment.reason)
        assertTrue(http500.assessment.allocated)
        assertTrue(http500.uncertain)

        val clear400 = MicInputProfileSelector.assessSetupHttp(profile, 42L, 400, null, bodyEmpty = true)
        assertFalse(clear400.assessment.accepted)
        assertEquals("http-400", clear400.assessment.reason)
        assertFalse(clear400.assessment.allocated)
        assertFalse(clear400.uncertain)

        val malformed500 = MicInputProfileSelector.assessSetupHttp(profile, 42L, 500, null, bodyEmpty = false)
        assertFalse(malformed500.assessment.accepted)
        assertTrue(malformed500.uncertain)
    }

    @Test
    fun malformedSetup200DoesNotProveThatType100WasNotAllocated() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = false)!!
        val cases =
            listOf(
                mapOf("streams" to mapOf("type" to 100L, "dataPort" to 5000L)),
                mapOf("streams" to listOf("invalid")),
                mapOf("status" to "0"),
            )
        for (root in cases) {
            val result = MicInputProfileSelector.assessSetupHttp(profile, 42L, 200, root, bodyEmpty = false)
            assertFalse(root.toString(), result.assessment.accepted)
            assertTrue(root.toString(), result.uncertain)
        }
    }

    @Test
    fun teardownRequiresExact200AndRejectsUnparsableBody() {
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 500 expected 200", null))
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", null, bodyEmpty = false))
        assertTrue(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", null, bodyEmpty = true))
        val emptyStreams = mapOf("status" to 0L, "streams" to emptyList<Any>())
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", emptyStreams))
        val errorStatus = mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 107L, "status" to 1L)))
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", errorStatus))
        val statusOnly = mapOf("status" to 0L)
        assertTrue(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", statusOnly))
    }

    @Test
    fun malformedStatusFieldsAndUnknownHttpStatusAreRejected() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = false)!!
        val stream =
            mapOf(
                "type" to 100L,
                "status" to 0L,
                "input" to true,
                "audioFormat" to 0x40L,
                "audioType" to "speechRecognition",
                "streamConnectionID" to 42L,
                "streamID" to 7L,
                "dataPort" to 5000L,
            )
        val matching = mapOf("status" to 0L, "streams" to listOf(stream))
        val stringStreamStatus = mapOf("status" to 0L, "streams" to listOf(stream + ("status" to "1")))
        val rejected = MicInputProfileSelector.assessSetupResponse(profile, 42L, stringStreamStatus)
        assertFalse(rejected.accepted)
        assertEquals("stream-status", rejected.reason)
        val stringRootStatus = mapOf("status" to "0", "streams" to listOf(stream))
        assertEquals("root-status", MicInputProfileSelector.assessSetupResponse(profile, 42L, stringRootStatus).reason)
        val unknownStatus = MicInputProfileSelector.assessSetupHttp(profile, 42L, null, matching, bodyEmpty = false)
        assertFalse(unknownStatus.assessment.accepted)
        assertEquals("invalid-status", unknownStatus.assessment.reason)
        assertTrue(unknownStatus.uncertain)
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", mapOf("status" to "0")))
        assertFalse(
            MicInputProfileSelector.validateTeardownResponse(
                107L,
                "RTSP/1.0 200 OK",
                mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 107L, "status" to "1"))),
            ),
        )
        assertFalse(
            MicInputProfileSelector.validateTeardownResponse(
                107L,
                "RTSP/1.0 200 OK",
                mapOf("status" to 0L, "streams" to listOf(mapOf("type" to "107", "status" to 0L))),
            ),
        )
    }

    @Test
    fun nonIntegralStatusAndOutOfRangePortsAreRejectedAfterPlistRoundTrip() {
        val profile = MicInputProfileSelector.select(info, MicInputRoute.SHARED_100, opusAvailable = false)!!

        fun stream(
            status: Any?,
            dataPort: Any? = 5000L,
        ): Map<String, Any?> =
            mapOf(
                "type" to 100L,
                "status" to status,
                "input" to true,
                "audioFormat" to 0x40L,
                "audioType" to "speechRecognition",
                "streamConnectionID" to 42L,
                "streamID" to 7L,
                "dataPort" to dataPort,
            )

        fun roundTrip(root: Map<String, Any?>): Map<*, *> = BinaryPlist.parse(BinaryPlist.encode(root)) as Map<*, *>
        for (badStatus in listOf<Any>(0.5, Double.NaN)) {
            val setupRoot = roundTrip(mapOf("status" to 0L, "streams" to listOf(stream(badStatus))))
            val setup = MicInputProfileSelector.assessSetupResponse(profile, 42L, setupRoot)
            assertFalse("status=$badStatus", setup.accepted)
            assertEquals("stream-status", setup.reason)
            val rootBad = roundTrip(mapOf("status" to badStatus, "streams" to listOf(stream(0L))))
            assertEquals("root-status", MicInputProfileSelector.assessSetupResponse(profile, 42L, rootBad).reason)
            val teardownBadRoot = roundTrip(mapOf("status" to badStatus))
            assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", teardownBadRoot))
            val teardownBadStream =
                roundTrip(mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 107L, "status" to badStatus))))
            assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", teardownBadStream))
        }
        val badPortRoot = roundTrip(mapOf("status" to 0L, "streams" to listOf(stream(0L, 65_537L))))
        val badPort = MicInputProfileSelector.assessSetupResponse(profile, 42L, badPortRoot)
        assertFalse(badPort.accepted)
        assertEquals("invalid-data-port", badPort.reason)
        val floatPortRoot = roundTrip(mapOf("status" to 0L, "streams" to listOf(stream(0L, 5000.5))))
        assertEquals(
            "invalid-data-port",
            MicInputProfileSelector.assessSetupResponse(profile, 42L, floatPortRoot).reason,
        )
    }

    @Test
    fun teardownOnlyAcceptsMatchingStreamType() {
        assertTrue(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", null))
        val matching = mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 107L, "status" to 0L)))
        assertTrue(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", matching))
        val other = mapOf("status" to 0L, "streams" to listOf(mapOf("type" to 100L, "status" to 0L)))
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 200 OK", other))
        assertFalse(MicInputProfileSelector.validateTeardownResponse(107L, "RTSP/1.0 500 Error", null))
        val teardown = BinaryPlist.parse(MicInputProfileSelector.teardownBody(107L)) as Map<*, *>
        val stream = (teardown["streams"] as List<*>).single() as Map<*, *>
        assertEquals(107L, (stream["type"] as Number).toLong())
        assertEquals(setOf("type"), stream.keys)
    }
}
