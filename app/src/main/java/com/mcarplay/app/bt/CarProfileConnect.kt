package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import com.mcarplay.app.bt.BtProfiles.ConnectResult
import java.lang.reflect.InvocationTargetException

/** 一次只请求一个普通蓝牙配置文件。代理就绪回调只提供代理，绝不发起连接。 */
internal class CarProfileConnect(
    private val isCurrent: () -> Boolean,
    private val isBonded: () -> Boolean,
    private val acquire: (Int) -> Profile?,
) {
    enum class State { IDLE, ACTIVE, BUSY }

    interface Profile {
        val available: Boolean

        fun state(): State

        /** 仅查找方法，系统不提供时返回 null。 */
        fun prepare(): (() -> Boolean)?
    }

    private fun cancelled(): Boolean = Thread.currentThread().isInterrupted || !isCurrent()

    fun request(
        allowMedia: Boolean = true,
        allowCalls: Boolean = true,
    ): ConnectResult {
        try {
            if (cancelled()) return ConnectResult.CANCELLED
            if (!isBonded()) return ConnectResult.NOT_BONDED
            val media = acquire(BluetoothProfile.A2DP)
            if (cancelled()) return ConnectResult.CANCELLED
            val calls = acquire(BluetoothProfile.HEADSET)
            if (cancelled()) return ConnectResult.CANCELLED
            val mediaState = media?.state()
            val callsState = calls?.state()
            if (cancelled()) return ConnectResult.CANCELLED
            if (media?.available == false || calls?.available == false) return ConnectResult.UNAVAILABLE
            if (mediaState == State.ACTIVE || callsState == State.ACTIVE) return ConnectResult.ALREADY_ACTIVE
            if (mediaState != State.IDLE || callsState != State.IDLE) return ConnectResult.UNAVAILABLE

            // 车机服务限制只用于选取请求，两个通道仍须检查占用。两者可用时优先 A2DP。
            if (!allowMedia && !allowCalls) return ConnectResult.UNAVAILABLE
            val connect =
                media.takeIf { allowMedia }?.prepare()
                    ?: calls.takeIf { allowCalls }?.prepare()
                    ?: return ConnectResult.RESTRICTED
            if (!isBonded()) return ConnectResult.NOT_BONDED
            if (!media.available || !calls.available) return ConnectResult.UNAVAILABLE
            if (cancelled()) return ConnectResult.CANCELLED
            val accepted = connect()
            if (cancelled()) return ConnectResult.CANCELLED
            return if (accepted) ConnectResult.REQUESTED else ConnectResult.REJECTED
        } catch (error: Exception) {
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            return when {
                cancelled() -> ConnectResult.CANCELLED
                cause is SecurityException || cause is IllegalAccessException -> ConnectResult.RESTRICTED
                else -> ConnectResult.UNAVAILABLE
            }
        }
    }
}
