package com.mcarplay.app.carmic

enum class MicInputRoute(
    val streamType: Long,
    val label: String,
) {
    INDEPENDENT_107(107L, "107"),
    SHARED_100(100L, "100"),
}

enum class MicInputCodec { OPUS, PCM16 }

data class MicInputProfile(
    val route: MicInputRoute,
    val audioType: String,
    val formatBit: Long,
    val codec: MicInputCodec,
    val clockRateHz: Int,
    val decodeRateHz: Int,
    val channels: Int = 1,
) {
    val streamType: Long get() = route.streamType
    val spf: Long get() = (clockRateHz / 50).toLong()
    val label: String get() = "${route.label}/$codec/0x${formatBit.toString(16)}/${clockRateHz}Hz"
}

data class MicSetupAssessment(
    val accepted: Boolean,
    val reason: String,
    val allocated: Boolean,
    val streamId: Long?,
    val peerDataPort: Int?,
    val echoType: Boolean,
    val echoInput: Boolean,
    val echoFormat: Boolean,
    val echoConnectionId: Boolean,
    val echoStreamId: Boolean,
    val echoDataPort: Boolean,
    val responseSummary: String = "",
) {
    fun summary(): String =
        "accepted=$accepted reason=$reason allocated=$allocated echoType=$echoType echoInput=$echoInput " +
            "echoFormat=$echoFormat echoId=$echoConnectionId echoStreamId=$echoStreamId echoDataPort=$echoDataPort" +
            responseSummary.takeIf { it.isNotEmpty() }?.let { " response=$it" }.orEmpty()
}

internal data class MicSetupHttpResult(
    val assessment: MicSetupAssessment,
    val uncertain: Boolean,
)

internal object MicInputProfileSelector {
    private const val AUDIO_TYPE = "speechRecognition"
    private const val FORMAT_PCM16 = 0x10L
    private const val FORMAT_PCM24 = 0x40L
    private const val FORMAT_OPUS16 = 0x10000000L
    private const val FORMAT_OPUS24 = 0x20000000L

    fun select(
        info: Map<*, *>?,
        route: MicInputRoute,
        opusAvailable: Boolean,
    ): MicInputProfile? {
        val entries =
            (info?.get("audioFormats") as? List<*>)
                .orEmpty()
                .filterIsInstance<Map<*, *>>()
                .filter { integral(it["type"]) == route.streamType }
                .filter { (it["audioType"] as? String)?.equals(AUDIO_TYPE, ignoreCase = true) == true }

        fun declared(
            key: String,
            bit: Long,
        ): Boolean =
            entries.any { entry ->
                val mask = integral(entry[key]) ?: 0L
                mask >= 0 && (mask and bit) != 0L
            }

        fun declaredInput(bit: Long): Boolean =
            if (route == MicInputRoute.SHARED_100) {
                entries.any { entry ->
                    val input = integral(entry["audioInputFormats"]) ?: 0L
                    val output = integral(entry["audioOutputFormats"]) ?: 0L
                    input >= 0 && output >= 0 && (input and bit) != 0L && (output and bit) != 0L
                }
            } else {
                declared("audioInputFormats", bit)
            }

        return when (route) {
            MicInputRoute.INDEPENDENT_107 ->
                when {
                    opusAvailable && declaredInput(FORMAT_OPUS16) ->
                        MicInputProfile(route, AUDIO_TYPE, FORMAT_OPUS16, MicInputCodec.OPUS, 16_000, 48_000)

                    declaredInput(FORMAT_PCM16) ->
                        MicInputProfile(route, AUDIO_TYPE, FORMAT_PCM16, MicInputCodec.PCM16, 16_000, 16_000)

                    else -> null
                }

            MicInputRoute.SHARED_100 ->
                when {
                    declaredInput(FORMAT_PCM24) ->
                        MicInputProfile(route, AUDIO_TYPE, FORMAT_PCM24, MicInputCodec.PCM16, 24_000, 24_000)

                    opusAvailable && declaredInput(FORMAT_OPUS24) ->
                        MicInputProfile(route, AUDIO_TYPE, FORMAT_OPUS24, MicInputCodec.OPUS, 24_000, 48_000)

                    else -> null
                }
        }
    }

    fun setupDescription(
        profile: MicInputProfile,
        connectionId: Long,
        dataPort: Int,
    ): Map<String, Any?> =
        linkedMapOf(
            "type" to profile.streamType,
            "streamConnectionID" to connectionId,
            "audioFormat" to profile.formatBit,
            "audioType" to profile.audioType,
            "input" to true,
            "audioLatencyMs" to 0L,
            "dataPort" to dataPort.toLong(),
            "spf" to profile.spf,
            "supportsRTPPacketRedundancy" to false,
        )

    fun setupBody(
        profile: MicInputProfile,
        connectionId: Long,
        dataPort: Int,
    ): ByteArray =
        com.mcarplay.app.airplay.BinaryPlist.encode(
            linkedMapOf(
                "streams" to listOf(setupDescription(profile, connectionId, dataPort)),
            ),
        )

    fun teardownBody(streamType: Long): ByteArray =
        com.mcarplay.app.airplay.BinaryPlist
            .encode(linkedMapOf("streams" to listOf(linkedMapOf<String, Any?>("type" to streamType))))

    fun assessSetupResponse(
        profile: MicInputProfile,
        connectionId: Long,
        root: Map<*, *>?,
    ): MicSetupAssessment {
        if (root == null) return rejected("invalid-root", allocated = false, responseSummary = "root=none")
        val entries = (root["streams"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        val responseSummary = summarizeResponse(root, entries)
        val allocated =
            entries.any { entry ->
                (portValue(entry["dataPort"]) ?: 0) > 0 ||
                    (portValue(entry["controlPort"]) ?: 0) > 0 ||
                    entry["streamID"] != null
            }
        if (root.containsKey("status")) {
            val rootStatus =
                integral(root["status"])
                    ?: return rejected("root-status", allocated, entries.isNotEmpty(), responseSummary)
            if (rootStatus != 0L) return rejected("root-status", allocated, entries.isNotEmpty(), responseSummary)
        }
        val matching = entries.filter { integral(it["type"]) == profile.streamType }
        if (matching.isEmpty()) return rejected("no-matching-stream", allocated, entries.isNotEmpty(), responseSummary)
        if (matching.size != 1) return rejected("multiple-matching-streams", allocated = true, responseSummary = responseSummary)
        val stream = matching.single()
        if (stream.containsKey("status")) {
            val streamStatus =
                integral(stream["status"])
                    ?: return rejected("stream-status", allocated = true, responseSummary = responseSummary)
            if (streamStatus != 0L) return rejected("stream-status", allocated = true, responseSummary = responseSummary)
        }
        val echoType = stream["type"] != null
        val echoInput = stream["input"] != null
        if (echoInput && !isInputTrue(stream["input"])) {
            return rejected("input-mismatch", true, responseSummary = responseSummary)
        }
        val echoFormat = stream["audioFormat"] != null
        if (echoFormat && integral(stream["audioFormat"]) != profile.formatBit) {
            return rejected("format-mismatch", true, responseSummary = responseSummary)
        }
        val echoConnectionId = stream["streamConnectionID"] != null
        if (echoConnectionId) {
            val id = integral(stream["streamConnectionID"])
            if (id != connectionId) return rejected("connection-id-mismatch", true, responseSummary = responseSummary)
        } else if (profile.route == MicInputRoute.SHARED_100) {
            return rejected("missing-connection-id", true, responseSummary = responseSummary)
        }
        val echoStreamId = stream["streamID"] != null
        val streamId =
            if (echoStreamId) {
                integral(stream["streamID"])
                    ?: return rejected("invalid-stream-id", true, responseSummary = responseSummary)
            } else {
                null
            }
        val echoDataPort = stream["dataPort"] != null
        val peerDataPort =
            if (echoDataPort) {
                portValue(stream["dataPort"])
                    ?: return rejected("invalid-data-port", true, responseSummary = responseSummary)
            } else {
                null
            }
        val audioType = stream["audioType"] as? String
        if (stream["audioType"] != null && !audioType.equals(profile.audioType, ignoreCase = true)) {
            return rejected("audio-type-mismatch", true, responseSummary = responseSummary)
        }
        return MicSetupAssessment(
            accepted = true,
            reason = "accepted",
            allocated = true,
            streamId = streamId,
            peerDataPort = peerDataPort,
            echoType = echoType,
            echoInput = echoInput,
            echoFormat = echoFormat,
            echoConnectionId = echoConnectionId,
            echoStreamId = echoStreamId,
            echoDataPort = echoDataPort,
            responseSummary = responseSummary,
        )
    }

    private fun summarizeResponse(
        root: Map<*, *>,
        entries: List<Map<*, *>>,
    ): String {
        val streams =
            when {
                !root.containsKey("streams") -> "streams=missing"
                root["streams"] !is List<*> -> "streams=invalid"
                else ->
                    entries.joinToString(prefix = "streams=[", postfix = "]") { entry ->
                        val type = integral(entry["type"])?.toString() ?: "?"
                        val status = integral(entry["status"])?.let { ":$it" }.orEmpty()
                        "$type$status"
                    }
            }
        val rootStatus = integral(root["status"])?.let { " rootStatus=$it" }.orEmpty()
        return streams + rootStatus
    }

    fun assessSetupHttp(
        profile: MicInputProfile,
        connectionId: Long,
        httpStatus: Int?,
        root: Map<*, *>?,
        bodyEmpty: Boolean,
    ): MicSetupHttpResult {
        val base =
            if (root == null) {
                rejected(
                    if (bodyEmpty) "http-${httpStatus ?: "unknown"}" else "invalid-body",
                    responseSummary = if (bodyEmpty) "root=empty" else "root=invalid",
                )
            } else {
                assessSetupResponse(profile, connectionId, root)
            }
        if (httpStatus == 200) {
            // 200 中没有可确认的流，不能证明车机未分配资源。
            return MicSetupHttpResult(base, uncertain = !base.accepted)
        }
        if (httpStatus == null) {
            val forced = if (base.accepted) base.copy(accepted = false, reason = "invalid-status") else base
            return MicSetupHttpResult(forced, uncertain = true)
        }
        val reason = "http-$httpStatus"
        val forced = if (base.accepted) base.copy(accepted = false, reason = reason) else base
        val uncertain = forced.allocated || (root == null && !bodyEmpty)
        return MicSetupHttpResult(forced, uncertain)
    }

    fun validateTeardownResponse(
        streamType: Long,
        statusLine: String,
        root: Map<*, *>?,
        bodyEmpty: Boolean = true,
    ): Boolean {
        if (statusCode(statusLine) != 200) return false
        if (root == null) return bodyEmpty
        if (root.containsKey("status")) {
            val rootStatus = integral(root["status"]) ?: return false
            if (rootStatus != 0L) return false
        }
        if (!root.containsKey("streams")) return true
        val streams = root["streams"] as? List<*> ?: return false
        if (streams.size != 1) return false
        val entry = streams.single() as? Map<*, *> ?: return false
        if (integral(entry["type"]) != streamType) return false
        if (entry.containsKey("status")) {
            val entryStatus = integral(entry["status"]) ?: return false
            if (entryStatus != 0L) return false
        }
        return true
    }

    private fun statusCode(statusLine: String): Int? =
        statusLine
            .substringAfter(' ', "")
            .trimStart()
            .substringBefore(' ')
            .toIntOrNull()
            ?.takeIf { it in 100..599 }

    private fun isInputTrue(value: Any?): Boolean =
        when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            else -> false
        }

    private fun integral(value: Any?): Long? =
        when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }

    private fun portValue(value: Any?): Int? {
        val raw = integral(value) ?: return null
        return when (raw) {
            in 1..65_535 -> raw.toInt()
            in -32_768..-1 -> raw.toInt() and 0xFFFF
            else -> null
        }
    }

    fun rejected(
        reason: String,
        allocated: Boolean = false,
        anyStream: Boolean = false,
        responseSummary: String = "",
    ): MicSetupAssessment =
        MicSetupAssessment(
            accepted = false,
            reason = reason,
            allocated = allocated || anyStream,
            streamId = null,
            peerDataPort = null,
            echoType = false,
            echoInput = false,
            echoFormat = false,
            echoConnectionId = false,
            echoStreamId = false,
            echoDataPort = false,
            responseSummary = responseSummary,
        )
}
