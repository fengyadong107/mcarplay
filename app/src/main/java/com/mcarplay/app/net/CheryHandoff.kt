package com.mcarplay.app.net

import com.mcarplay.app.bt.BtSessionGate
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import java.util.concurrent.atomic.AtomicBoolean

/** 只有本轮蓝牙身份和 AirPlay 标识都匹配选中车机才可提前学习，或尝试复用已有信任。 */
internal object CheryHandoff {
    /** 恢复已取得配对互斥后到达的真实回连。由主控锁保护，仅在恢复失败且该回连仍存活时补投。 */
    class ReturnDuringSetup(
        recovery: CarPlayEndpoint,
    ) {
        private val original = requireNotNull(recovery.observation)
        private var newest = original.session
        var pending: CarPlayEndpoint? = null
            private set

        fun offer(endpoint: CarPlayEndpoint): Boolean {
            val observation = endpoint.observation ?: return false
            if (observation.epoch != original.epoch || observation.binding != original.binding) return false
            if (observation.session < newest) return false
            // 同一条仍存活的链路可以晚到 0x4301 更新端口，已断开的代次不能重新入队。
            if (observation.session == newest && (pending == null || pending?.btLinkId != endpoint.btLinkId)) return false
            if (endpoint.closedBeforeEndpoint ||
                endpoint.portIsFallback ||
                endpoint.btLinkId == null ||
                endpoint.airPlayPort !in 1..65535 ||
                endpoint.ssid.isBlank()
            ) {
                return false
            }
            newest = observation.session
            pending = endpoint
            return true
        }

        fun closed(id: Long?) {
            if (pending?.btLinkId == id) pending = null
        }
    }

    /** 与新回连的 accept 登记互斥，不能等它发出 0x5703 才让路。合成端点永远不能重投普通配对。 */
    fun tryClaim(
        endpoint: CarPlayEndpoint,
        verified: Boolean,
        starting: AtomicBoolean,
        eligible: () -> Boolean = { true },
    ): Boolean {
        if (endpoint.closedBeforeEndpoint != verified) return false
        if (!verified) return starting.compareAndSet(false, true)
        return synchronized(BtSessionGate) { eligible() && !BtSessionGate.outboundPaused && starting.compareAndSet(false, true) }
    }

    fun canLearn(
        endpoint: CarPlayEndpoint,
        target: String,
    ): Boolean =
        !endpoint.closedBeforeEndpoint &&
            !endpoint.portIsFallback &&
            endpoint.btLinkId != null &&
            endpoint.airPlayPort in 1..65535 &&
            EndpointHosts.hasUsable(endpoint.ipAddresses) &&
            matches(endpoint, target, endpoint.deviceIdentifier, endpoint.sourceVersion)

    /** 同链晚到的真实 0x4301 可以补全占位端点。只承认配对后仍匹配原始身份的那一台。 */
    fun matchesStartup(
        initial: CarPlayEndpoint,
        active: CarPlayEndpoint,
        target: String,
    ): Boolean =
        initial.observation != null &&
            initial.observation == active.observation &&
            initial.btLinkId == active.btLinkId &&
            initial.ssid == active.ssid &&
            !initial.closedBeforeEndpoint &&
            (initial.deviceIdentifier.isNullOrBlank() || target.equals(initial.deviceIdentifier, true)) &&
            target.equals(active.startSessionDeviceId, true) &&
            canLearn(active, target)

    /** 只构造待验证的端点。此车型实测广播 IPv4，不能凭同名 SSID 或猜测的网关/端口发起配对。 */
    fun discovered(
        endpoint: CarPlayEndpoint,
        target: String,
        host: String,
        port: Int,
        deviceId: String?,
        version: String?,
        features: Long?,
        localIpv4: String?,
        rejected: (String) -> Unit = {},
    ): CarPlayEndpoint? {
        fun reject(reason: String): CarPlayEndpoint? {
            rejected(reason)
            return null
        }
        if (!endpoint.closedBeforeEndpoint || endpoint.portIsFallback) return reject("origin")
        if (deviceId.isNullOrBlank() || !target.equals(deviceId, ignoreCase = true)) return reject("identity")
        if (!matches(endpoint, target, deviceId, version)) return reject("profile")
        if (features == null ||
            features and AirPlayFeatures.CARPLAY_CONTROL == 0L ||
            AirPlayFeatures.supportsPairing(features) != true
        ) {
            return reject("features")
        }
        if (localIpv4 == null || host == localIpv4 || !EndpointHosts.isIpv4(host) || port !in 1..65535) return reject("address")
        if (EndpointHosts.isUnspecified(host) || !EndpointHosts.isSameNetwork(host, localIpv4)) return reject("subnet")
        return endpoint.copy(
            airPlayPort = port,
            ipAddresses = listOf(host),
            deviceIdentifier = deviceId,
            sourceVersion = version,
            advertisedFeatures = features,
        )
    }

    private fun matches(
        endpoint: CarPlayEndpoint,
        target: String,
        id: String?,
        version: String?,
    ): Boolean =
        target.isNotBlank() &&
            target.equals(id, ignoreCase = true) &&
            ReceiverCompatibility.resolve(endpoint.receiverSignals.copy(srcvers = version)).detectedChery450 == true
}
