package com.mcarplay.app.compat

import com.mcarplay.app.iap2.ReceiverProfile
import java.security.MessageDigest

/** 协议事实 → 可解释策略。接收端例外只在这里登记；本轮状态通过参数传入，不跨会话缓存。 */
object ReceiverCompatibility {
    enum class Family { GENERIC, WINPLAY, DIPLAY, CLASSIC_MIB3 }

    enum class PairingMode { ADVERTISED_PLAIN, PAIR_AND_ENCRYPT, PROBE }

    enum class BluetoothRole { KEEP_DURING_BRINGUP, NETWORK_HANDOFF, SCREEN_HANDOFF }

    enum class BluetoothLossAction { KEEP_NETWORK_SESSION, WAIT_FOR_SCREEN, END_SESSION }

    data class Policy(
        val family: Family,
        val pairingMode: PairingMode,
        val bluetoothRole: BluetoothRole,
        val linkGeneration: ReceiverProfile.LinkGeneration,
        val allowBluetoothRetireRetry: Boolean,
        val requiresRealBluetoothIdentity: Boolean,
        /** 无稳定身份时为 null，禁止把所有未知接收端共用一份持久化兼容记忆。 */
        val memoryKey: String?,
        val rules: List<String>,
        /**
         * 会话 SETUP 后像 iPhone 一样发 `disableBluetooth`：车机关闭自身蓝牙，会话只走 Wi-Fi。
         * 2026-11-02 瑞虎 8Plus（iAP2 自报 Cloudrive / Tiggo / CHERY）车机日志：真 iPhone 每次会话开始
         * 约 0.1–0.6 s 都发，但已排除与断开后 20 s 原厂 `_PerformPeriodTasks` 崩溃的因果关系；且不主动
         * 断开直接熄火下车时，车机休眠前未走完 `setBtEnable` 会导致下次上车蓝牙保持关闭。
         * 奇瑞默认关闭，仅用户显式打开对应开关时发送。
         */
        val releaseBluetoothAfterSetup: Boolean = false,
        /**
         * SETUP `macAddress` 填本机在车机热点上的真实 Wi-Fi 地址（iPhone 同款）。艾瑞泽 8 把它记为
         * `mAutoReConnectMacAddress`；mcarplay 原先填占位 `aa:bb:cc:dd:ee:ff`（2026-11-02 车机日志）。
         */
        val reportWifiMacInSetup: Boolean = false,
        /**
         * 不 SETUP type-130 iAP 隧道。艾瑞泽 8 对它报 `Unsupported stream type: 130`，真 iPhone 从不请求，
         * 隧道在该车机上本就不可用（2026-11-02 车机日志）。去掉后断开后约 20 s 的原厂崩溃仍在，二者无关。
         */
        val skipIapTunnel: Boolean = false,
        /**
         * 控制通道请求带 `X-Apple-Client-Name` / `X-Apple-ProtocolVersion`（车机 AirPlay 库含这两个头名）。
         * 艾瑞泽 8 对 iPhone 记 `session started: From=iPhone`，对 mcarplay 为空 `From=`（2026-11-02）。
         */
        val sendAppleClientHeaders: Boolean = false,
        /**
         * 按 iPhone 的配对与认证顺序：pair-setup/pair-verify 带 `X-Apple-HKP: 0`（车机对 iPhone 记 `pair-setup HK, type 0`，
         * 对 mcarplay 的 `2` 记 `type 2`），pair-verify 后、SETUP 前发 `POST /auth-setup`（车机对 iPhone 记 `MFiSAP_Exchange`，
         * 对 mcarplay 从未出现）。2026-11-02 艾瑞泽 8 车机日志。
         */
        val iphoneAuthSequence: Boolean = false,
        /**
         * 蓝牙与网络隧道 iAP2 的 MFi 挑战都固定为该长度、只发一次、不学习（null = 按记忆轮换）。艾瑞泽 8 为 MFi Auth 3.0 芯片
         * （32 字节摘要），真 iPhone 每路认证一次 0.45 s 通过；mcarplay 发 20/16B 时车机芯片挂起（I2C `error -110`、认证线程
         * `sem_wait` 无返回），后续挑战排队，会话结束仍有认证挂起；长度记忆还曾把 32B 误记为被拒（2026-11-02 车机日志）。
         */
        val pinnedMfiChallengeLength: Int? = null,
        /** 对已核对的车机栈，同一会话只发送一次 RECORD，避免重复启动遗留定时器。 */
        val singleRecordPerSession: Boolean = false,
        /**
         * 推流中收到车机 ctrl 邀请（`GET /ctrl-int/1/connect`）时退役当前会话并按邀请重连。大众 Cinemo 栈车机
         * （ID7 `VW4131`、帕萨特 `VW4211`）推流中发邀请表示要重建会话：手机不接，车机约 18 s 后自行拆会话，
         * 用户看到黑屏（ID7 黑屏诊断：15 次断流前各有一次邀请）。其余车机推流中的邀请只记日志。
         */
        val reconnectOnStreamingInvite: Boolean = false,
        /** 只在实测反复拒收同步包的车机上允许降低控制口探测频率。 */
        val backoffOnSyncRefusal: Boolean = false,
        /** 车机自报的厂商与 AirPlay 栈是否匹配奇瑞 450.14。信息不全为 null，手选车型不改写。 */
        val detectedChery450: Boolean? = null,
    )

    data class PairingFallback(
        val useBtRetireHack: Boolean,
        val usePlainSession: Boolean,
    )

    fun resolve(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String = "",
        receiverInstance: String? = null,
        preset: VehiclePreset = VehiclePresetRuntime.current,
        cheryDisableBluetooth: Boolean = CompatibilityPrefs.cheryDisableBluetoothRuntime,
    ): Policy =
        applyPreset(
            resolveDetected(signals, mediaCapabilities, receiverInstance, cheryDisableBluetooth),
            preset,
            cheryDisableBluetooth,
        )

    /** 用户在主页手动选择车型后，在自动判定结果之上叠加该车型的适配开关（[VehiclePreset.AUTO] 不改动）。 */
    fun applyPreset(
        policy: Policy,
        preset: VehiclePreset,
        cheryDisableBluetooth: Boolean = CompatibilityPrefs.cheryDisableBluetoothRuntime,
    ): Policy =
        when (preset) {
            VehiclePreset.AUTO -> policy
            // 通用：关闭所有按车机登记的例外，走协议基线
            VehiclePreset.GENERIC ->
                policy.copy(
                    bluetoothRole = BluetoothRole.KEEP_DURING_BRINGUP,
                    allowBluetoothRetireRetry = false,
                    requiresRealBluetoothIdentity = false,
                    releaseBluetoothAfterSetup = false,
                    reportWifiMacInSetup = false,
                    skipIapTunnel = false,
                    sendAppleClientHeaders = false,
                    iphoneAuthSequence = false,
                    pinnedMfiChallengeLength = null,
                    singleRecordPerSession = false,
                    reconnectOnStreamingInvite = false,
                    backoffOnSyncRefusal = false,
                    rules = policy.rules + "manual.generic",
                )
            VehiclePreset.CHERY ->
                policy.copy(
                    bluetoothRole = BluetoothRole.SCREEN_HANDOFF,
                    releaseBluetoothAfterSetup = cheryDisableBluetooth,
                    reportWifiMacInSetup = true,
                    skipIapTunnel = true,
                    sendAppleClientHeaders = true,
                    iphoneAuthSequence = true,
                    pinnedMfiChallengeLength = 32,
                    rules =
                        policy.rules +
                            buildList {
                                if (cheryDisableBluetooth && "chery.disable-bluetooth" !in policy.rules) {
                                    add("chery.disable-bluetooth")
                                }
                                add("manual.chery")
                            },
                )
            VehiclePreset.VOLKSWAGEN ->
                policy.copy(reconnectOnStreamingInvite = true, rules = policy.rules + "manual.volkswagen")
            VehiclePreset.WINPLAY ->
                policy.copy(
                    family = Family.WINPLAY,
                    bluetoothRole = BluetoothRole.NETWORK_HANDOFF,
                    requiresRealBluetoothIdentity = true,
                    rules = policy.rules + "manual.winplay",
                )
            VehiclePreset.DIPLAY ->
                policy.copy(family = Family.DIPLAY, allowBluetoothRetireRetry = true, rules = policy.rules + "manual.diplay")
            VehiclePreset.CLASSIC_MIB3 ->
                policy.copy(
                    family = Family.CLASSIC_MIB3,
                    linkGeneration = ReceiverProfile.LinkGeneration.CLASSIC_MIB3,
                    rules = policy.rules + "manual.classic-mib3",
                )
        }

    private fun resolveDetected(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String,
        receiverInstance: String?,
        cheryDisableBluetooth: Boolean,
    ): Policy {
        val profile = ReceiverProfile.classify(signals)
        val generation = ReceiverProfile.linkGenerationOf(signals)
        val pairing =
            when (profile.era) {
                ReceiverProfile.Era.PRE_HOMEKIT -> PairingMode.ADVERTISED_PLAIN
                ReceiverProfile.Era.MODERN -> PairingMode.PAIR_AND_ENCRYPT
                else -> PairingMode.PROBE
            }
        val protocols = signals.externalAccessoryProtocols.map(::normalize).toSet()
        val manufacturer = normalize(signals.manufacturer)
        val srcvers = normalize(signals.srcvers)
        val winPlay =
            normalize(signals.model) == "winplay" &&
                manufacturer == "roylyl" &&
                "io.github.roylyl.winplay" in protocols
        val diPlay = normalize(signals.name) == "diplay" && "com.shilapi.xcertplay" in protocols
        val family =
            when {
                winPlay -> Family.WINPLAY
                diPlay -> Family.DIPLAY
                generation == ReceiverProfile.LinkGeneration.CLASSIC_MIB3 -> Family.CLASSIC_MIB3
                else -> Family.GENERIC
            }
        // WinPlay 1.2.4 与 1.2.5（13ccb04）的源码和 2026-10-27 实机对照：都按目标蓝牙地址过滤 SETUP、
        // 网络 iAP 认证后释放蓝牙。只登记核对过的固件号，不推断后续版本的交接时序。
        val winPlayFirmware = normalize(signals.firmwareVersion)
        val winPlayHandoff = winPlay && winPlayFirmware in WINPLAY_HANDOFF_FIRMWARE
        // DiPlay v0.2.21 自报 firmware=0.1.0（并非应用版本）。同时核对 EA 与名称，
        // 避免把 CARLINKIT 认证证书或单个显示名当成 DiPlay 软件身份。
        val diPlayWire010 = diPlay && normalize(signals.firmwareVersion) == "0.1.0"
        // 瑞虎 8Plus（iAP2 自报 Cloudrive / Tiggo / CHERY）：真 iPhone 会话期间会发 disableBluetooth 关闭车机蓝牙，
        // 但直接熄火下车时车机可能来不及 setBtEnable，导致下次上车蓝牙保持关闭；默认不发，仅开关打开时启用。
        val chery = manufacturer == "chery"
        val cheryReleasesBluetooth = chery && cheryDisableBluetooth
        // 2026-12-15 奇瑞实测，主屏 SETUP 成功后、首个 RECORD 应答前蓝牙链路已断开。
        val chery450 = chery && srcvers == "450.14"
        // 只登记已取得原厂库和崩溃证据的协议身份；srcvers 是 AirPlay 栈版本，不等于整车固件。
        val cherySingleRecord = chery && normalize(signals.model) == "tiggo" && srcvers == "320.17.7"
        // 大众车机型号自报 VWxxxx（ID7 VW4131、帕萨特 2025 VW4211），厂商字段并不统一（帕萨特报 Toppower）
        val vwStreamingInvite = VW_MODEL.matches(normalize(signals.model))
        val rules =
            buildList {
                add("protocol.${pairing.name.lowercase()}")
                if (winPlayHandoff) add("winplay.$winPlayFirmware.network-handoff")
                if (diPlayWire010) add("diplay.wire-0.1.0.bt-retire-retry")
                if (family == Family.CLASSIC_MIB3) add("iap2.classic-mib3")
                if (winPlay && !winPlayHandoff) add("winplay.unverified-firmware")
                if (diPlay && !diPlayWire010) add("diplay.unverified-firmware")
                if (cheryReleasesBluetooth) add("chery.disable-bluetooth")
                if (chery450) {
                    add("chery.450.14.screen-handoff")
                    add("chery.450.14.audio-sync-backoff")
                }
                if (chery) add("chery.real-wifi-mac")
                if (chery) add("chery.no-iap-tunnel")
                if (chery) add("chery.apple-client-headers")
                if (chery) add("chery.iphone-auth-sequence")
                if (chery) add("chery.mfi-32-only")
                if (cherySingleRecord) add("chery.tiggo.320.17.7.single-record")
                if (vwStreamingInvite) add("vw.streaming-invite-reconnect")
            }
        return Policy(
            family = family,
            pairingMode = pairing,
            bluetoothRole =
                when {
                    winPlayHandoff -> BluetoothRole.NETWORK_HANDOFF
                    chery450 -> BluetoothRole.SCREEN_HANDOFF
                    else -> BluetoothRole.KEEP_DURING_BRINGUP
                },
            linkGeneration = generation,
            allowBluetoothRetireRetry = diPlayWire010,
            requiresRealBluetoothIdentity = winPlayHandoff,
            memoryKey = memoryKey(signals, mediaCapabilities, receiverInstance),
            rules = rules,
            releaseBluetoothAfterSetup = cheryReleasesBluetooth,
            reportWifiMacInSetup = chery,
            skipIapTunnel = chery,
            sendAppleClientHeaders = chery,
            iphoneAuthSequence = chery,
            pinnedMfiChallengeLength = if (chery) 32 else null,
            singleRecordPerSession = cherySingleRecord,
            reconnectOnStreamingInvite = vwStreamingInvite,
            backoffOnSyncRefusal = chery450,
            detectedChery450 = chery450.takeIf { manufacturer.isNotEmpty() && srcvers.isNotEmpty() },
        )
    }

    fun bluetoothLossAction(
        policy: Policy,
        videoRunning: Boolean,
        networkHandoffReady: Boolean,
        /** 本会话已请求车机关蓝牙（disableBluetooth）：随后的蓝牙断开是预期结果，不收会话。 */
        bluetoothReleased: Boolean = false,
        screenStarting: Boolean = false,
        handoffActive: Boolean = true,
    ): BluetoothLossAction =
        when {
            videoRunning || (handoffActive && bluetoothReleased) -> BluetoothLossAction.KEEP_NETWORK_SESSION
            handoffActive && policy.bluetoothRole == BluetoothRole.NETWORK_HANDOFF && networkHandoffReady ->
                BluetoothLossAction.KEEP_NETWORK_SESSION
            policy.bluetoothRole == BluetoothRole.SCREEN_HANDOFF && screenStarting -> BluetoothLossAction.WAIT_FOR_SCREEN
            else -> BluetoothLossAction.END_SESSION
        }

    fun pairingFallback(
        policy: Policy,
        keysEstablished: Boolean,
        noPairing: Boolean,
        pairSetupRejected: Boolean,
        pairingForbidden: Boolean,
        attemptedPairing: Boolean,
        pairingUnsupported: Boolean,
        /** 用户开关「配对失败后尝试明文」：恢复旧兜底，403 仍禁止。 */
        allowPlainAfterFailure: Boolean = false,
    ): PairingFallback {
        if (keysEstablished || pairingForbidden) return PairingFallback(false, false)
        return PairingFallback(
            useBtRetireHack = policy.allowBluetoothRetireRetry && !noPairing && !pairSetupRejected && attemptedPairing,
            // 超时/复位不证明支持明文；只有能力明确声明或端点明确不支持配对才允许降级。
            usePlainSession =
                noPairing ||
                    pairingUnsupported ||
                    policy.pairingMode == PairingMode.ADVERTISED_PLAIN ||
                    (allowPlainAfterFailure && attemptedPairing),
        )
    }

    /** 只输出固定策略标签，不写入 SSID、MAC、序列号或原始身份文本。 */
    fun describe(policy: Policy): String =
        "COMPAT: family=${policy.family} pairing=${policy.pairingMode} bluetooth=${policy.bluetoothRole} " +
            "link=${policy.linkGeneration} btRetireRetry=${policy.allowBluetoothRetireRetry} rules=${policy.rules.joinToString(",") }"

    private fun memoryKey(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String,
        receiverInstance: String?,
    ): String? {
        if (signals.model.isNullOrBlank() || signals.manufacturer.isNullOrBlank() || receiverInstance.isNullOrBlank()) return null
        val values =
            listOf(
                normalize(receiverInstance),
                normalize(signals.manufacturer),
                normalize(signals.model),
                normalize(signals.firmwareVersion),
                signals.features?.toString(16).orEmpty(),
                normalize(signals.srcvers),
                signals.externalAccessoryProtocols
                    .map(::normalize)
                    .sorted()
                    .joinToString(","),
                mediaCapabilities,
            )
        val text = values.joinToString("") { "${it.length}:$it" }
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "rx1_" + hash.take(20).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** WinPlay iAP2 识别消息自报的固件号（`iap.ts` 硬编码）。 */
    private val WINPLAY_HANDOFF_FIRMWARE = setOf("1.2.4", "1.2.5")

    private val VW_MODEL = Regex("vw\\d{4}")

    private fun normalize(value: String?): String = value.orEmpty().trim().lowercase(java.util.Locale.ROOT)
}
