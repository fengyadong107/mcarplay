package com.mcarplay.app.bt

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.mcarplay.app.bt.CarProfileRecovery.State
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 车机普通蓝牙配置文件。是否主动连接或断开由上层按车机策略决定。
 *
 * 奥迪 MIB3 实测（2026-10-18，用户报告）：手机与车机处于蓝牙**已连接**状态
 * （HFP 通话 / A2DP 媒体配置文件在线）时，车机不开放无线 CarPlay 的 iAP2 服务
 * 窗口——表现为 `BT-C: 连接失败（车机未就绪或不在无线配对窗口）` 每 3 秒重试。
 * 真 iPhone 的无线 CarPlay 也不依赖这些配置文件：控制通道走 iAP2 RFCOMM（独立
 * SDP 服务），声音走 WiFi 上的 AirPlay。该车机仍可使用只配对、断开配置文件的策略。
 * 部分奇瑞车机则可能需要普通蓝牙上线触发回连，见 [tryConnectCar]。
 *
 * 查询用公开的 `getProfileProxy`（需要主 Looper，应用进程有）。配置文件的连接和
 * 断开方法不在公开 SDK 中，即使有 `BLUETOOTH_CONNECT`，系统仍可能拒绝。
 *
 * 曾试过把这段挪到 Shizuku UserService（shell uid）执行，实测不可行：
 * UserService 里 `BluetoothManager.getAdapter()` 返回 null（无主 Looper 的应用
 * 上下文），查询恒为「未连接」，反而掩盖真实状态。故固定在应用进程内做。
 */
object BtProfiles {
    private const val TAG = "BT-PROFILE"
    private const val PROXY_TIMEOUT_MILLIS = 1_200L

    /** 关心的配置文件（按断开优先级排列）。 */
    private val profiles: List<Int> =
        listOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            BluetoothProfile.LE_AUDIO,
        )

    private fun profileName(profile: Int): String =
        when (profile) {
            BluetoothProfile.HEADSET -> "通话(HFP)"
            BluetoothProfile.A2DP -> "音频(A2DP)"
            BluetoothProfile.LE_AUDIO -> "低功耗音频(LE)"
            else -> "profile#$profile"
        }

    /** 每次服务重连都创建新条目，即使系统复用同一个代理对象，旧状态也随之失效。 */
    private class Proxy(
        val id: Int,
        val service: BluetoothProfile,
    )

    private val proxies = HashMap<Int, Proxy>()

    enum class ConnectResult {
        ALREADY_ACTIVE,
        REQUESTED,
        REJECTED,
        RESTRICTED,
        UNAVAILABLE,
        NOT_BONDED,
        CANCELLED,
    }

    /** 仅在监听就绪后由本轮 worker 调用一次。REQUESTED 只表示系统受理，仍需等待车机回连。 */
    fun tryConnectCar(
        context: Context,
        device: BluetoothDevice,
        isCurrent: () -> Boolean,
        allowMedia: Boolean = true,
        allowCalls: Boolean = true,
    ): ConnectResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return ConnectResult.UNAVAILABLE
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return ConnectResult.RESTRICTED
        }
        val deadline = SystemClock.elapsedRealtime() + PROXY_TIMEOUT_MILLIS
        return CarProfileConnect(
            isCurrent = isCurrent,
            isBonded = { device.bondState == BluetoothDevice.BOND_BONDED },
            acquire = { id -> awaitProxy(context, id, deadline, isCurrent)?.let { CarProfile(it, device) } },
        ).request(allowMedia, allowCalls)
    }

    /** 仅供已确认奇瑞目标的连接线程调用。只重连 A2DP，不动 HFP、设备级连接和连接策略。 */
    internal fun recoverCar(
        context: Context,
        device: BluetoothDevice,
        allowMediaInterruption: Boolean,
        onDisconnectAccepted: (Long) -> Unit,
        isCurrent: () -> Boolean,
    ): CarProfileRecovery.Result {
        if (Looper.myLooper() == Looper.getMainLooper()) return CarProfileRecovery.Result.UNAVAILABLE
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return CarProfileRecovery.Result.RESTRICTED
        }
        val deadline = SystemClock.elapsedRealtime() + PROXY_TIMEOUT_MILLIS

        fun current(): Boolean {
            val target = TargetDevicePrefs.get(context) ?: return false
            return TargetDevicePrefs.matches(target, device.address) && isCurrent()
        }

        val audio = context.getSystemService(AudioManager::class.java) ?: return CarProfileRecovery.Result.UNAVAILABLE
        return CarProfileRecovery(
            isCurrent = ::current,
            isBonded = { device.bondState == BluetoothDevice.BOND_BONDED },
            audioIdle = { audio.mode.takeIf { it >= 0 }?.let { it == AudioManager.MODE_NORMAL } },
            musicActive = { audio.isMusicActive },
            outputTypes = { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type } },
            acquire = { id -> awaitProxy(context, id, deadline, ::current)?.let { CarProfile(it, device) } },
            now = SystemClock::elapsedRealtime,
        ).request(allowMediaInterruption, onDisconnectAccepted)
    }

    private class CarProfile(
        private val proxy: Proxy,
        private val device: BluetoothDevice,
    ) : CarProfileConnect.Profile,
        CarProfileRecovery.Profile {
        private val service = proxy.service
        override val available: Boolean get() = synchronized(proxies) { proxies[proxy.id] === proxy }

        override fun state(): CarProfileConnect.State {
            when (service.getConnectionState(device)) {
                BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_CONNECTING -> return CarProfileConnect.State.ACTIVE
                BluetoothProfile.STATE_DISCONNECTED -> Unit
                else -> return CarProfileConnect.State.BUSY
            }
            // 单连接系统可能为车机断开已连接的耳机，交给用户在系统蓝牙中切换。
            val occupied = intArrayOf(BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_CONNECTING)
            return if (service.getDevicesMatchingConnectionStates(occupied).isEmpty()) {
                CarProfileConnect.State.IDLE
            } else {
                CarProfileConnect.State.BUSY
            }
        }

        override fun recoveryState(): State {
            if (proxy.id == BluetoothProfile.HEADSET) {
                val headset = service as? BluetoothHeadset ?: return State.UNKNOWN
                if (headset.isAudioConnected(device)) return State.IN_CALL
            }
            // 即使目标已在线，也要检查多点连接、耳机正在连接等情况。查询矛盾时不能当作已断开。
            val active =
                intArrayOf(BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_CONNECTING, BluetoothProfile.STATE_DISCONNECTING)
            val devices = service.getDevicesMatchingConnectionStates(active)
            if (devices.any { it != device }) return State.OCCUPIED
            return when (service.getConnectionState(device)) {
                BluetoothProfile.STATE_CONNECTED -> if (devices.isNotEmpty()) State.CONNECTED else State.CHANGING
                BluetoothProfile.STATE_DISCONNECTED -> if (devices.isEmpty()) State.DISCONNECTED else State.CHANGING
                BluetoothProfile.STATE_CONNECTING -> State.CONNECTING
                BluetoothProfile.STATE_DISCONNECTING -> State.DISCONNECTING
                else -> State.UNKNOWN
            }
        }

        override fun isPlaying(): Boolean? = (service as? BluetoothA2dp)?.isA2dpPlaying(device)

        override fun prepareRecovery(): CarProfileRecovery.Commands? {
            if (proxy.id != BluetoothProfile.A2DP || service !is BluetoothA2dp) return null
            val connect = prepare() ?: return null
            val disconnect = command("disconnect") ?: return null
            return CarProfileRecovery.Commands(disconnect, connect)
        }

        override fun prepare(): (() -> Boolean)? = command("connect")

        private fun command(name: String): (() -> Boolean)? {
            val method =
                try {
                    service.javaClass.getMethod(name, BluetoothDevice::class.java)
                } catch (_: NoSuchMethodException) {
                    return null
                }
            if (method.returnType != Boolean::class.javaPrimitiveType) return null
            return { method.invoke(service, device) as Boolean }
        }
    }

    data class DisconnectResult(
        val known: Boolean,
        val before: List<String>,
        val remaining: List<String>,
    ) {
        val disconnected: Boolean get() = known && remaining.isEmpty()
    }

    /** 检测路径不使用设备级 disconnect 兜底；查询失败不能当作「原本未连接」。 */
    fun disconnectChecked(
        context: Context,
        device: BluetoothDevice,
    ): DisconnectResult {
        val address = runCatching { device.address }.getOrNull() ?: return DisconnectResult(false, emptyList(), emptyList())
        val before = checkedState(context, address)
        for (id in profiles.filter { it != BluetoothProfile.LE_AUDIO }) {
            if (profileName(id) in before.second) proxy(context, id)?.let { disconnectProfile(it, device) }
        }
        val deadline = SystemClock.uptimeMillis() + 1_500L
        var after = checkedState(context, address)
        while (after.second.isNotEmpty() && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                return DisconnectResult(false, before.second, after.second)
            }
            after = checkedState(context, address)
        }
        return DisconnectResult(before.first && after.first, before.second, after.second)
    }

    private fun checkedState(
        context: Context,
        address: String,
    ): Pair<Boolean, List<String>> {
        var known = true
        val connected =
            profiles.filter { it != BluetoothProfile.LE_AUDIO }.mapNotNull { id ->
                val service = proxy(context, id)
                if (service == null) {
                    known = false
                    return@mapNotNull null
                }
                try {
                    if (service.connectedDevices.any { it.address.equals(address, ignoreCase = true) }) profileName(id) else null
                } catch (_: Exception) {
                    known = false
                    null
                }
            }
        return known to connected
    }

    /** 该地址当前在线（已连接）的配置文件名称。 */
    fun connectedNames(
        context: Context,
        address: String,
    ): List<String> =
        profiles.mapNotNull { id ->
            val p = proxy(context, id) ?: return@mapNotNull null
            val connected =
                try {
                    @Suppress("DEPRECATION")
                    p.connectedDevices.any { it.address.equals(address, ignoreCase = true) }
                } catch (_: Throwable) {
                    false
                }
            if (connected) profileName(id) else null
        }

    /**
     * 尽力断开该设备的全部配置文件连接。
     *
     * @return 断开前在线的配置文件（空 = 本来就没连接，无需任何动作）
     */
    fun disconnect(
        context: Context,
        device: BluetoothDevice,
    ): List<String> {
        val address =
            try {
                device.address
            } catch (_: SecurityException) {
                return emptyList()
            }
        val before = connectedNames(context, address)
        if (before.isEmpty()) return emptyList()
        for (id in profiles) {
            if (profileName(id) !in before) continue
            proxy(context, id)?.let { disconnectProfile(it, device) }
        }
        if (!awaitDisconnected(context, address, 1_500L)) {
            // 配置级断开未生效（个别 ROM 限流）：设备级断开兜底（@hide，同样只要求
            // BLUETOOTH_CONNECT）。车载/耳机当前连接的设备可能被一并断开，属预期。
            runCatching { BluetoothDevice::class.java.getMethod("disconnect").invoke(device) }
            awaitDisconnected(context, address, 500L)
        }
        return before
    }

    /** 断开后仍在线的配置文件（用于日志判断是否真的断开）。 */
    fun stillConnected(
        context: Context,
        address: String,
    ): List<String> = connectedNames(context, address)

    private fun awaitDisconnected(
        context: Context,
        address: String,
        timeoutMillis: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            if (connectedNames(context, address).isEmpty()) return true
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return connectedNames(context, address).isEmpty()
    }

    private fun proxy(
        context: Context,
        profile: Int,
    ): BluetoothProfile? =
        try {
            awaitProxy(context, profile, SystemClock.elapsedRealtime() + PROXY_TIMEOUT_MILLIS) { true }?.service
        } catch (_: SecurityException) {
            null
        }

    private fun awaitProxy(
        context: Context,
        profile: Int,
        deadline: Long,
        isCurrent: () -> Boolean,
    ): Proxy? {
        synchronized(proxies) { proxies[profile]?.let { return it } }
        if (!isCurrent() || SystemClock.elapsedRealtime() >= deadline) return null
        // getProfileProxy 的回调经主线程 Handler 投递，不能在主线程等待。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "proxy() 在主线程调用——getProfileProxy 回调会被阻塞，返回 null")
            return null
        }
        val adapter =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter
                ?: return null
        val latch = CountDownLatch(1)
        val requested =
            try {
                adapter.getProfileProxy(
                    context.applicationContext,
                    object : BluetoothProfile.ServiceListener {
                        private var owned: Proxy? = null

                        override fun onServiceConnected(
                            id: Int,
                            service: BluetoothProfile,
                        ) {
                            // 代理由进程复用。迟到的回调不能覆盖新代理，也不执行连接动作。
                            synchronized(proxies) {
                                if (id !in proxies) {
                                    owned = Proxy(id, service).also { proxies[id] = it }
                                }
                            }
                            latch.countDown()
                        }

                        override fun onServiceDisconnected(id: Int) {
                            synchronized(proxies) {
                                if (proxies[id] === owned) proxies.remove(id)
                                owned = null
                            }
                            latch.countDown()
                        }
                    },
                    profile,
                )
            } catch (denied: SecurityException) {
                throw denied
            } catch (_: Throwable) {
                false
            }
        if (!requested) return null
        while (isCurrent()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            if (latch.await(minOf(remaining, 100L), TimeUnit.MILLISECONDS)) {
                return synchronized(proxies) { proxies[profile] }
            }
        }
        return null
    }

    /**
     * 断开某配置文件的连接。`disconnect(BluetoothDevice)` 是 @SystemApi（编译期
     * 不可见），反射调用；失败不抛，由调用方按最终状态判定。
     */
    private fun disconnectProfile(
        proxy: BluetoothProfile,
        device: BluetoothDevice,
    ): Boolean =
        try {
            proxy.javaClass
                .getMethod("disconnect", BluetoothDevice::class.java)
                .invoke(proxy, device)
                ?.let { it as? Boolean }
                ?: true
        } catch (_: Throwable) {
            false
        }
}
