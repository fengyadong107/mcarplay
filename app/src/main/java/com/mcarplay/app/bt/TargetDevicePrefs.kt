package com.mcarplay.app.bt

import android.content.Context
import com.mcarplay.app.compat.ReceiverDetectionRuntime

/**
 * 「目标车机」选择偏好（2026-10-16）：
 *
 * 用户可能配对了多台 CarPlay 车机（真车 + 测试台），未指定目标时两条链路都按
 * 「任一已配对设备」处理——出站客户端逐个尝试、入站服务端来者不拒，连到哪台
 * 取决于谁先应答（不确定）。选定目标后**只对该设备**发起连接、也只接受该设备
 * 的连入，避免误连非目标车机（典型：家里两台车的其中一台）。
 *
 * 存地址 + 名称快照：地址是判定依据（大小写不敏感比对），名称仅用于 UI 展示
 * （设备可能改名，展示以快照为准，不用时重新选择即可）。
 */
object TargetDevicePrefs {
    private const val PREFS = "target_device"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"
    private const val KEY_CHERY_BINDING = "chery_binding"
    private const val KEY_CHERY_450 = "chery_450"
    private const val KEY_CHERY_TRIAL = "chery_trial"

    /** 仅供进行中的会话识别换车。即使切回原车，旧入口请求和恢复证据也不能复用。 */
    @Volatile
    internal var selectionRevision = 0L
        private set

    data class Target(
        val address: String,
        val name: String,
    )

    /** null = 未指定（自动：出站尝试全部候选、入站接受任一设备）。 */
    @Synchronized
    fun get(context: Context): Target? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = prefs.getString(KEY_ADDRESS, null)?.takeIf { it.isNotBlank() } ?: return null
        return Target(address = address, name = prefs.getString(KEY_NAME, null) ?: address)
    }

    /** 目标切换与会话回调共用一把锁，避免旧会话在换车后写回。 */
    @Synchronized
    fun set(
        context: Context,
        target: Target?,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!target?.address.equals(prefs.getString(KEY_ADDRESS, null), ignoreCase = true)) selectionRevision++
        if (target == null) {
            prefs.edit().clear().apply()
        } else {
            val editor = prefs.edit()
            if (!matches(target, prefs.getString(KEY_ADDRESS, null))) {
                editor.remove(KEY_CHERY_BINDING).remove(KEY_CHERY_450).remove(KEY_CHERY_TRIAL)
            }
            editor
                .putString(KEY_ADDRESS, target.address)
                .putString(KEY_NAME, target.name)
                .apply()
        }
    }

    /** 手动确认仅适用于当时选定的目标，不改变已识别的车型。 */
    @Synchronized
    internal fun confirmCheryTrial(
        context: Context,
        enabled: Boolean,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (enabled && !prefs.getString(KEY_ADDRESS, null).isNullOrBlank()) {
            prefs.edit().putBoolean(KEY_CHERY_TRIAL, true).apply()
        } else {
            prefs.edit().remove(KEY_CHERY_TRIAL).apply()
        }
    }

    @Synchronized
    internal fun cheryTrialConfirmed(
        context: Context,
        address: String,
    ): Boolean {
        if (address.isBlank()) return false
        val values = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        return address.equals(values[KEY_ADDRESS] as? String, ignoreCase = true) && values[KEY_CHERY_TRIAL] == true
    }

    /** 仅复用当前目标且本机绑定仍有效的识别结果。 */
    @Synchronized
    internal fun learnedChery450(
        context: Context,
        address: String,
    ): Boolean? {
        val values = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        if (!address.equals(values[KEY_ADDRESS] as? String, ignoreCase = true)) return null
        val binding = values[KEY_CHERY_BINDING] as? String ?: return null
        if (binding != ReceiverDetectionRuntime.binding(address)) return null
        return values[KEY_CHERY_450] as? Boolean
    }

    /** 缺失信号不覆盖已有结论，确知不匹配时则记为 false。 */
    @Synchronized
    internal fun rememberChery450(
        context: Context,
        binding: String,
        detected: Boolean?,
    ) {
        if (detected == null) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (binding != ReceiverDetectionRuntime.binding(prefs.getString(KEY_ADDRESS, null))) return
        prefs
            .edit()
            .putString(KEY_CHERY_BINDING, binding)
            .putBoolean(KEY_CHERY_450, detected)
            .apply()
    }

    fun matches(
        target: Target,
        address: String?,
    ): Boolean = address != null && address.equals(target.address, ignoreCase = true)
}
