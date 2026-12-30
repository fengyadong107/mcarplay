package com.mcarplay.app.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticRedactorTest {
    @Test
    fun micResultsRetainRoundAndAudioCountersWithoutStreamIdentifiers() {
        val line = "MIC_OBSERVATION round=3 mode=C_100 item=recognition result=matched complete=false"
        val counters = "MIC_LEVEL samples=16000 rmsPct=12 peakPct=35 round=3 experiment=C_100 tx0x58001=25"
        val session = "MIC_SESSION enabled=true mode=C_100"
        val rejected = "MIC_SESSION enabled=false reason=network-mismatch action=enable-rejected"
        val reply =
            "MIC_REPLY_AUDIO round=3 mode=C_100 phase=after-stop udpPackets=12 VOICE{pcm=2 nonzero=1 phone=2} " +
                "possibleOverlap=true ignoredRequests=2 firstIgnoredRequestMs=3495"
        val action = "EVENT: requestSiri action=3 sequence=1 elapsedMs=3419 sawAction2=true"
        val key = "MIC_KEY sequence=1 result=sent key=0x21"
        val consent = "MIC_CONSENT action=manual remember=true"
        val check = "MIC_CHECK step=5 item=wheel_short result=no_ui"
        val ended = "MIC_CHECK event=ended completed=1 answered=1 skipped=0 unauthorized=hint_once"
        val done = "MIC_CHECK event=finished completed=10 answered=9 skipped=1 screen_on=ok reconnect=no_standby"
        val ignored = "MIC_REQUEST entry=0x10024 accepted=false reason=no-permission"
        val details = listOf(session, rejected, action, key, reply, line, counters, consent, check, ended, done, ignored).joinToString("\n")
        val safe = DiagnosticRedactor().redact("$details connId=4938234 streamConnectionID=6117734")
        assertEquals("$details connId=<redacted> streamConnectionID=<redacted>", safe)
    }

    @Test
    fun handoffAndTouchCountersSurviveRedactionWithoutReceiverIdentifiers() {
        val handoff = "HANDOFF: link=42 result=discovery_identity elapsedMs=80"
        val touch = "CARLIFE_SESSION_DIAGNOSTICS touch=[reports=3 contacts=6 mapped=3 downOk=1 moveOk=2 upOk=1 failed=0 maxWriteMs=26]"
        val safe = DiagnosticRedactor().redact("$handoff\n$touch deviceID=11:22:33:44:55:66")
        assertTrue(safe.contains(handoff))
        assertTrue(safe.contains(touch))
        assertFalse(safe.contains("11:22:33:44:55:66"))
    }

    @Test
    fun bluetoothRetryAndDiscoveryDiagnosticsKeepOnlyFixedStatesAndCounters() {
        val summary =
            "BT-RECOVERY trigger=AUTO phase=start\n" +
                "BT-RECOVERY trigger=AUTO result=REQUESTED elapsedMs=120\n" +
                "BT-RECOVERY trigger=AUTO acl=NO_REBUILD_OBSERVED\n" +
                "BT-RECOVERY trigger=MANUAL acl=REBUILT\n" +
                "BT-RECOVERY trigger=MANUAL acl=UNKNOWN\n" +
                "BT-RECOVERY phase=stall earlyCloseMs=490\n" +
                "BT-RECOVERY state=WAITING wifiBound=true\n" +
                "AUDIO: mediaSignal=PAUSE mainAudio=car\n" +
                "SESSION: screenOutput=true lastMedia=PCM\n" +
                "HANDOFF: link=1 nsd=no_service nsdMs=1500 round=2\n" +
                "HANDOFF: link=1 result=discovery_unresolved elapsedMs=3000\n" +
                "HANDOFF: link=1 result=revalidation_failed elapsedMs=3100\n" +
                "HANDOFF: link=1 nsd=resolve_failed nsdMs=3000 startedMs=11 firstFoundMs=31 firstResolvedMs=-1 " +
                "found=1 attempts=2 failed=2 exceptions=0 resolved=0 accepted=0 rejected=0 pending=0 startCode=none resolveCode=3"
        assertEquals(summary, DiagnosticRedactor.scrubAtSource(summary))
    }

    @Test
    fun performanceCountersRemainNumericAndMissingCountersStayAbsent() {
        val record = JSONObject()
        addGcStats(record) {
            when (it) {
                "art.gc.gc-count" -> "0"
                "art.gc.gc-time" -> "42"
                "art.gc.blocking-gc-count" -> "unsupported"
                else -> error("unavailable")
            }
        }
        val redactor = DiagnosticRedactor()
        val safe = JSONObject(redactor.redact(record.toString()))
        assertEquals(0L, safe.getLong("gcCount"))
        assertEquals(42L, safe.getLong("gcTimeMs"))
        assertFalse(safe.has("blockingGcCount"))
        assertFalse(safe.has("blockingGcTimeMs"))
        val counters = "debugLogDropped=3 debugLogWriteFailures=0 debugLogReadFailures=1 queueMaxMs=520 ageMaxMs=800"
        assertEquals(counters, redactor.redact(counters))
    }

    @Test
    fun sourceStartupDiagnosticsRetainFixedPortAndPermissionEvidence() {
        val text =
            "CARLIFE-DIAG event=ENTRY result=REQUESTED background=false\n" +
                "CARLIFE_SELF_TEST_DIAGNOSTICS schema=1 state=CONNECTED entry=REQUESTED " +
                "lastFailedPort=7240 lastFailure=REFUSED openedThisAttempt=none allConnectedOnce=false timedOut=true\n" +
                "carwith.application=enabled=true systemApp=false updatedSystemApp=false targetSdk=33\n" +
                "carwith.permission.CAPTURE_VIDEO_OUTPUT=declared=true granted=false"
        assertEquals(text, DiagnosticRedactor().redact(text))
    }

    @Test
    fun bluetoothDiagnosticsRetainFixedEvidenceWithoutRevealingPeer() {
        val safe =
            DiagnosticRedactor().redact(
                "BT-DIAG schema=1 run=2 event=CONNECT_END number=3 peer=1 phase=CONNECT outcome=FAILED " +
                    "elapsedMs=120 error=IOException reason=READ_FAILED readRet=-1\n" +
                    "BT-DIAG event=SDP_REGISTER service=CARPLAY uuid=2d8d2466-e14d-451c-88bc-7301abea291a " +
                    "outcome=OK evidence=LOCAL_REGISTRATION_ONLY\n" +
                    "目标「Family Car」 address=AA:BB:CC:DD:EE:FF",
            )
        assertTrue(safe.contains("error=IOException reason=READ_FAILED readRet=-1"))
        assertTrue(safe.contains("uuid=2d8d2466-e14d-451c-88bc-7301abea291a"))
        assertTrue(safe.contains("evidence=LOCAL_REGISTRATION_ONLY"))
        assertFalse(safe.contains("Family Car"))
        assertFalse(safe.contains("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun detectionPrivateIndexesAreOmittedWhileProgressCountersRemainUseful() {
        val safe =
            DiagnosticRedactor().redact(
                "binding=private-index capabilityDigest=private-capabilities environmentDigest=private-environment " +
                    "DETECT state=COLLECTING videoFrames=42 audioPackets=21 touches=5",
            )
        assertFalse(safe.contains("private-index"))
        assertFalse(safe.contains("private-capabilities"))
        assertFalse(safe.contains("private-environment"))
        assertTrue(safe.contains("state=COLLECTING videoFrames=42 audioPackets=21 touches=5"))
    }

    @Test
    fun videoDiagnosticsSurviveRedaction() {
        // 帕萨特排查依赖这些行进报告：参数集字节、码流统计、链路环境都不含标识，不得被当成线上报文删掉
        val lines =
            listOf(
                "  ↳ avcC=01 42 80 28 ff e1 00 0c 67 42 80 28 da 01 40 16 e9 a8 28 30 01 00 04 68 ce 06 e2",
                "VIDEO: CarWith 参数集 profile=66 constraint=0x80 level=31 chroma=1 poc=2 refs=1 | cabac=0 sliceGroups=1",
                "VIDEO: 车机经屏幕数据口回传 4B（累计 4B）前 32 字节=00 01 02 03",
                "ENV: Wi-Fi rssi=-48dBm 5745MHz 标准=5 速率=433Mbps tx=433 rx=390；温控=正常 亮屏=true",
                "EVENT: 本轮车机命令统计 forceKeyFrame=60 requestUI=20 hidSendReport=0",
            )
        val safe = DiagnosticRedactor().redact(lines.joinToString("\n"))
        assertEquals(lines.joinToString("\n"), safe)
    }

    @Test
    fun voiceObservationAndCommunicationSnapshotSurviveRedaction() {
        val lines =
            listOf(
                "CARLIFE-VOICE: 命令 kind=0x10026 len=13 fields=[1=3, 2:len4] 第1次 relMs=120 modules=[4(语音)=1×2, 6(麦克风)=0×1]",
                "CARLIFE-VOICE: 命令 kind=0x10022 len=0 fields=[] 第2次 relMs=3507 sinceRecognitionMs=3402",
                "CARLIFE-VOICE: 9242 收到 kind=0x58001 len=8 第1次 relMs=30",
                "CARLIFE-VOICE: 本轮汇总 run=ab12cd34 0x10024=2 0x10071=1 0x50006=1(empty=1)",
                "EVENT: changeModes params={resources=[{resourceID=1, transferType=3, takeConstraint=500}], " +
                    "appStates=[{appStateID=1, entity=2, speechMode=1}]}",
                "EVENT: 控制通道 EOF（连接代次 3，批次 1 仅记录）",
                "comm.audioMode=IN_COMMUNICATION comm.communicationDevice=TYPE_BLUETOOTH_SCO comm.targetSelected=true " +
                    "comm.routeMatchesTarget=true comm.bluetoothConnectPermission=true comm.hfpProfileState=CONNECTED comm.scoRoute=true",
            )
        val text = lines.joinToString("\n")
        assertEquals(text, DiagnosticRedactor().redact(text))
    }

    @Test
    fun hidesCredentialsAndShortSessionKeys() {
        val safe =
            DiagnosticRedactor().redact(
                "psk=VerySecret123 password=\"two words\" readKey=0123456789abcdef writeKey=fedcba9876543210 nonce=challenge",
            )
        listOf("VerySecret123", "two words", "0123456789abcdef", "fedcba9876543210", "challenge").forEach {
            assertFalse(safe.contains(it))
        }
        assertTrue(safe.contains("psk=<redacted>"))
    }

    @Test
    fun removesBearerCredentialsAndPemBlocks() {
        val pem = "-----BEGIN " + "PRIVATE KEY-----\nprivate-base64-material\n-----END PRIVATE KEY-----"
        val safe = DiagnosticRedactor().redact("Authorization: Bearer special-access-token\n$pem")
        assertFalse(safe.contains("special-access-token"))
        assertFalse(safe.contains("private-base64-material"))
    }

    @Test
    fun omitsWireDumpsThatCouldContainHexEncodedCredentials() {
        val safe = DiagnosticRedactor().redact("[12:34:56.000] RAW tx: 70617373776f7264\nbodyHex=deadbeef\n0x4301 原始体=secret")
        assertFalse(safe.contains("70617373776f7264"))
        assertFalse(safe.contains("deadbeef"))
        assertTrue(safe.contains("[12:34:56.000] [wire payload omitted]"))
    }

    @Test
    fun preservesTimesVersionsPortsErrorCodesAndStackFrames() {
        val safe =
            DiagnosticRedactor().redact(
                "[12:34:56.789] version=0.1.0 port=7240 stage=CARWITH error=ECONNREFUSED\n" +
                    " at com.mcarplay.app.carlife.CarLifeSession.start(CarLifeSession.kt:42)",
            )
        assertTrue(safe.contains("12:34:56.789"))
        assertTrue(safe.contains("version=0.1.0 port=7240"))
        assertTrue(safe.contains("ECONNREFUSED"))
        assertTrue(safe.contains("CarLifeSession.kt:42"))
    }

    @Test
    fun correlatesAddressesWithoutRevealingThem() {
        val safe =
            DiagnosticRedactor().redact(
                "10.2.3.4:7240 10.2.3.4:8240 AA:BB:CC:DD:EE:FF aa:bb:cc:dd:ee:ff [fe80::12ab%wlan0]:7000",
            )
        assertFalse(safe.contains("10.2.3.4"))
        assertFalse(safe.contains("fe80::12ab"))
        assertFalse(safe.contains("AA:BB"))
        assertEquals(2, Regex("<IP-1>").findAll(safe).count())
        assertEquals(2, Regex("<MAC-1>").findAll(safe).count())
    }

    @Test
    fun hidesNamesEvenWhenLaterMentionedWithoutLabels() {
        val safe = DiagnosticRedactor().redact("ssid=PrivateHome\n正在加入 PrivateHome…\n目标「Family Pad」\nFamily Pad disconnected")
        assertFalse(safe.contains("PrivateHome"))
        assertFalse(safe.contains("Family Pad"))
        assertEquals(2, Regex("<NAME-1>").findAll(safe).count())
    }

    @Test
    fun invitedWifiLogLineHidesLiveSsid() {
        val safe =
            DiagnosticRedactor().redact(
                ">>> [主动连车机] 车机已在 WiFi 上发 ctrl 邀请（无 0x5703/0x4301）——按手机当前 WiFi \"MIB3 Car AP\" 绑定后继续",
            )
        assertFalse(safe, safe.contains("MIB3 Car AP"))
        assertTrue(safe, safe.contains("0x5703/0x4301"))
    }

    @Test
    fun ssidWithSpacesIsHiddenWithoutRemovingFollowingTechnicalFields() {
        val safe = DiagnosticRedactor().redact("ssid=Private Family WiFi channel=48 security=2\njoining Private Family WiFi")
        assertFalse(safe.contains("Private Family WiFi"))
        assertFalse(safe.contains("Family"))
        assertTrue(safe.contains("channel=48 security=2"))
    }

    @Test
    fun usesKnownNamesWhenRollingLogNoLongerContainsTheirDeclaration() {
        assertFalse(DiagnosticRedactor(listOf("FamilyCar")).redact("连接 FamilyCar 失败").contains("FamilyCar"))
    }

    @Test
    fun hidesContactInformationLocationsUrlsAndFullDigestsInUntrustedLogs() {
        val safe =
            DiagnosticRedactor().redact(
                "mail=example@example.test phone=13912345678 latitude=30.123 longitude=120.456 " +
                    "https://example.test/?token=hidden 0123456789abcdef0123456789abcdef",
            )
        listOf("example@example.test", "13912345678", "30.123", "120.456", "example.test", "0123456789abcdef").forEach {
            assertFalse(safe.contains(it))
        }
    }

    @Test
    fun knownNameIsReplacedOnlyAsWholeToken() {
        val safe = DiagnosticRedactor(listOf("CarPlay")).redact("CarPlayService started\nconnecting CarPlay now")
        assertTrue(safe.contains("CarPlayService started"))
        assertTrue(safe.contains("connecting <NAME-1> now"))
    }

    @Test
    fun nameLabelInsideIdentifierAndAppConstantsAreNotAliased() {
        val safe =
            DiagnosticRedactor().redact(
                "广播 _carplay-ctrl._tcp name=sender id=x\nVideoSender: sender ready\nserviceName=Lobby lobby",
            )
        assertTrue(safe.contains("name=sender"))
        assertTrue(safe.contains("VideoSender: sender ready"))
        assertTrue(safe.contains("serviceName=Lobby"))
        assertFalse(safe.contains("<NAME-"))
    }

    @Test
    fun sourceScrubUsesGenericPlaceholders() {
        assertEquals("", DiagnosticRedactor.scrubAtSource(""))
        val safe = DiagnosticRedactor.scrubAtSource("peer 10.0.0.1 ssid=Home")
        assertEquals("peer <redacted-at-source> ssid=<redacted-at-source>", safe)
    }
}
