package com.mcarplay.app.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** 一个 specifier 窗口一个监听器。失败通知不参与入网判断，也不唤醒等待线程。 */
internal fun observeWifiJoinFailures(
    context: Context,
    request: NetworkRequest,
    isCurrent: () -> Boolean,
    log: (String) -> Unit,
): AutoCloseable? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
    return try {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_WIFI_STATE) != PackageManager.PERMISSION_GRANTED) return null
        val target = request.networkSpecifier as? WifiNetworkSpecifier ?: return null
        val manager = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        WifiFailureApi34.observe(manager, target, isCurrent, log)
    } catch (_: Exception) {
        if (registrationFailureLogged.compareAndSet(false, true)) {
            log("WiFi: 无法注册应用专属网络失败监听")
        }
        null
    }
}

private val registrationFailureLogged = AtomicBoolean(false)

/** 低版本不加载引用 LocalOnlyConnectionFailureListener 的类。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private object WifiFailureApi34 {
    private val directExecutor = Executor { it.run() }

    fun observe(
        manager: WifiManager,
        target: WifiNetworkSpecifier,
        isCurrent: () -> Boolean,
        log: (String) -> Unit,
    ): AutoCloseable {
        val diagnostics = WifiJoinDiagnostics<WifiNetworkSpecifier>()
        val listener = WifiManager.LocalOnlyConnectionFailureListener(diagnostics::onFailure)
        return diagnostics.observe(
            target,
            isCurrent,
            log,
            add = { manager.addLocalOnlyConnectionFailureListener(directExecutor, listener) },
            remove = { manager.removeLocalOnlyConnectionFailureListener(listener) },
        )
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class WifiJoinDiagnostics<T : Any> {
    private var report: ((T, Int) -> Unit)? = null

    @Synchronized
    fun onFailure(
        specifier: T,
        reason: Int,
    ) {
        report?.invoke(specifier, reason)
    }

    fun observe(
        target: T,
        isCurrent: () -> Boolean,
        log: (String) -> Unit,
        add: () -> Unit,
        remove: () -> Unit,
    ): AutoCloseable {
        try {
            add()
        } catch (error: Exception) {
            // 系统可能已保存监听器、随后才在服务端拒绝注册。
            runCatching { remove() }
            throw error
        }
        val seen = mutableSetOf<Int>()
        synchronized(this) {
            report = { specifier, reason ->
                if (specifier == target && isCurrent() && seen.add(reason)) {
                    log("WiFi: 应用专属网络失败阶段=${failureStage(reason)}")
                }
            }
        }
        return AutoCloseable {
            // 先断开对请求和会话的引用，即使注销失败或还有排队中的通知也不再记录。
            synchronized(this) { report = null }
            runCatching { remove() }
        }
    }

    private fun failureStage(reason: Int): String =
        when (reason) {
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> "association"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> "authentication"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> "ip_provisioning"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> "not_found"
            WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> "no_response"
            else -> "unknown"
        }
}
