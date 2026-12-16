package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import android.media.AudioDeviceInfo
import java.lang.reflect.InvocationTargetException

/** 本轮 worker 仅恢复选中车机原先在线的 A2DP。HFP 只读，不能假定应用获准恢复通话配置文件。 */
internal class CarProfileRecovery(
    private val isCurrent: () -> Boolean,
    private val isBonded: () -> Boolean,
    private val audioIdle: () -> Boolean?,
    private val musicActive: () -> Boolean,
    private val outputTypes: () -> List<Int>,
    private val acquire: (Int) -> Profile?,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    /** REQUESTED 仅表示系统受理重连请求，是否连上仍需观察实际回连。 */
    enum class Result {
        REQUESTED,
        IN_CALL,
        MEDIA_ACTIVE,
        CANCELLED,
        NOT_BONDED,
        INACTIVE,
        BUSY,
        UNAVAILABLE,
        RESTRICTED,
        REJECTED,
        TIMEOUT,
    }

    enum class State { CONNECTED, DISCONNECTED, CONNECTING, DISCONNECTING, CHANGING, OCCUPIED, IN_CALL, UNKNOWN }

    class Commands(
        val disconnect: () -> Boolean,
        val connect: () -> Boolean,
    )

    interface Profile {
        val available: Boolean

        fun recoveryState(): State

        fun isPlaying(): Boolean?

        fun prepareRecovery(): Commands?
    }

    private fun cancelled(): Boolean = Thread.currentThread().isInterrupted || !isCurrent()

    fun request(
        allowMediaInterruption: Boolean,
        onDisconnectAccepted: (Long) -> Unit,
    ): Result {
        try {
            if (cancelled()) return Result.CANCELLED
            if (!isBonded()) return Result.NOT_BONDED
            val media = acquire(BluetoothProfile.A2DP)
            if (cancelled()) return Result.CANCELLED
            if (media == null) return Result.UNAVAILABLE
            val calls = acquire(BluetoothProfile.HEADSET)
            if (cancelled()) return Result.CANCELLED
            if (calls == null) return Result.UNAVAILABLE

            fun disconnectBlocker(): Result? {
                when (inspect(media, calls) { return it }) {
                    State.CONNECTED -> Unit
                    State.DISCONNECTED -> return Result.INACTIVE
                    else -> return Result.BUSY
                }
                val playing = media.isPlaying() ?: return Result.UNAVAILABLE
                // A2DP 服务异常时也可能返回 false，自动恢复还要避开系统正在播放的媒体。
                return if (!allowMediaInterruption && (playing || musicActive())) Result.MEDIA_ACTIVE else null
            }

            disconnectBlocker()?.let { return it }
            val commands = media.prepareRecovery() ?: return Result.RESTRICTED
            disconnectBlocker()?.let { return it }
            invoke(media, calls, commands.disconnect, onDisconnectAccepted)?.let { return it }

            val deadline = now() + DISCONNECT_TIMEOUT_MS
            while (true) {
                when (inspect(media, calls) { return it }) {
                    State.DISCONNECTED -> break
                    State.CONNECTING -> return Result.BUSY
                    else -> Unit
                }
                val remaining = deadline - now()
                if (remaining <= 0) {
                    // 断开已受理但仍在断开中：补发一次重连，避免普通蓝牙停在断开态；仍连接则无需处理。
                    if (inspect(media, calls) { return it } != State.CONNECTED) invoke(media, calls, commands.connect)
                    return Result.TIMEOUT
                }
                sleep(minOf(remaining, 100L))
            }
            // 系统可能已自动拉起，重新读取两个通道，不能重复请求或再次断开。
            if (inspect(media, calls) { return it } != State.DISCONNECTED) return Result.BUSY
            return invoke(media, calls, commands.connect) ?: Result.REQUESTED
        } catch (error: Exception) {
            return failure(error)
        }
    }

    private inline fun inspect(
        media: Profile,
        calls: Profile,
        abort: (Result) -> Nothing,
    ): State {
        if (cancelled()) abort(Result.CANCELLED)
        val mediaState = media.recoveryState()
        val callState = calls.recoveryState()
        if (!isBonded()) abort(Result.NOT_BONDED)
        val idle = audioIdle() ?: abort(Result.UNAVAILABLE)
        if (callState == State.IN_CALL || !idle) abort(Result.IN_CALL)
        if (!media.available || !calls.available || mediaState == State.UNKNOWN || callState == State.UNKNOWN) abort(Result.UNAVAILABLE)
        if (callState != State.CONNECTED && callState != State.DISCONNECTED) abort(Result.BUSY)
        val outputs = outputTypes()
        if (outputs.isEmpty()) abort(Result.UNAVAILABLE)
        if (mediaState == State.OCCUPIED || outputs.any(::protectedOutput)) abort(Result.BUSY)
        if (cancelled()) abort(Result.CANCELLED)
        return mediaState
    }

    private fun invoke(
        media: Profile,
        calls: Profile,
        command: () -> Boolean,
        onAccepted: (Long) -> Unit = {},
    ): Result? {
        if (cancelled()) return Result.CANCELLED
        if (!media.available || !calls.available) return Result.UNAVAILABLE
        // ACL 广播可能早于断开调用返回。只有系统受理后才将发出命令的时间交给上层。
        val sentAt = now()
        val accepted =
            try {
                command()
            } catch (error: Exception) {
                val reason = failure(error)
                return if (cancelled()) Result.CANCELLED else reason
            }
        if (accepted) onAccepted(sentAt)
        return when {
            cancelled() -> Result.CANCELLED
            !accepted -> Result.REJECTED
            else -> null
        }
    }

    private fun failure(error: Exception): Result {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        return when {
            Thread.currentThread().isInterrupted -> Result.CANCELLED
            cause is SecurityException || cause is IllegalAccessException -> Result.RESTRICTED
            else -> Result.UNAVAILABLE
        }
    }

    private companion object {
        const val DISCONNECT_TIMEOUT_MS = 1_500L

        fun protectedOutput(type: Int): Boolean =
            when (type) {
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_HEARING_AID,
                -> true
                else -> false
            }
    }
}
