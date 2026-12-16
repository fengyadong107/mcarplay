package com.mcarplay.app.net

import com.mcarplay.app.bt.BtSessionGate
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import java.util.concurrent.atomic.AtomicBoolean

/** 只有本轮蓝牙身份和 AirPlay 标识都匹配选中车机才可提前学习，或尝试复用已有信任。 */
internal object CheryHandoff {
    /** 与新回连的 accept 登记互斥，不能等它发出 0x5703 才让路。合成端点永远不能重投普通配对。 */
    fun tryClaim(
        endpoint: CarPlayEndpoint,
        verified: Boolean,
        starting: AtomicBoolean,
    ): Boolean {
        if (endpoint.closedBeforeEndpoint != verified) return false
        if (!verified) return starting.compareAndSet(false, true)
        return synchronized(BtSessionGate) { !BtSessionGate.outboundPaused && starting.compareAndSet(false, true) }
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
    ): CarPlayEndpoint? {
        if (!endpoint.closedBeforeEndpoint || endpoint.portIsFallback || !matches(endpoint, target, deviceId, version)) return null
        if (features == null ||
            features and AirPlayFeatures.CARPLAY_CONTROL == 0L ||
            AirPlayFeatures.supportsPairing(features) != true
        ) {
            return null
        }
        if (localIpv4 == null || host == localIpv4 || !EndpointHosts.isIpv4(host) || port !in 1..65535) return null
        if (EndpointHosts.isUnspecified(host) || !EndpointHosts.isSameNetwork(host, localIpv4)) return null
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
