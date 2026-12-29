package com.mcarplay.app.carlife

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.provider.Settings
import com.mcarplay.app.bt.TargetDevicePrefs

/** 只读、固定字段的源端环境；不读取其他应用私有偏好，不授予权限。缺少某项权限不直接判为根因。 */
object CarLifeSourceEnvironment {
    private const val CARLIFE_CONNECT_SERVICE = "com.baidu.carlife.service.CarlifeConnectService"
    private val permissions =
        listOf(
            "CAPTURE_VIDEO_OUTPUT",
            "CAPTURE_SECURE_VIDEO_OUTPUT",
            "INJECT_EVENTS",
            "ADD_TRUSTED_DISPLAY",
            "RECORD_AUDIO",
            "BLUETOOTH_CONNECT",
            "FOREGROUND_SERVICE",
        )

    fun snapshot(context: Context): Map<String, String> =
        linkedMapOf<String, String>().apply {
            put("source.schema", "1")
            packageState(context, CarLifeLauncher.CARWITH_PACKAGE, "carwith", this)
            packageState(context, CarLifeLauncher.CARLIFE_PACKAGE, "carlife", this)
            // 这是系统功能标记，不能据此推断原厂设置页的「连接与提示」开关。
            put(
                "carwith.featureSwitch",
                runCatching {
                    when (val value = Settings.Global.getString(context.contentResolver, "ex_func_carWith")) {
                        null -> "UNSET"
                        "0" -> "OFF"
                        else -> value.toIntOrNull()?.let { if (it == 0) "OFF" else "ON" } ?: "UNKNOWN"
                    }
                }.getOrDefault("UNKNOWN"),
            )
            put("carwith.connectionPrompt", "UNKNOWN")
            put("mcarplay.backgroundStartAllowed", CarLifeLauncher.backgroundStartAllowed(context)?.toString() ?: "unknown")
            put(
                "carlife.connectService",
                try {
                    val service =
                        context.packageManager.getServiceInfo(
                            ComponentName(CarLifeLauncher.CARLIFE_PACKAGE, CARLIFE_CONNECT_SERVICE),
                            0,
                        )
                    val permissionGranted =
                        service.permission?.let {
                            context.packageManager.checkPermission(it, CarLifeLauncher.CARWITH_PACKAGE) == PackageManager.PERMISSION_GRANTED
                        } ?: true
                    "found=true enabled=${service.enabled} exported=${service.exported} callerPermissionGranted=$permissionGranted"
                } catch (_: PackageManager.NameNotFoundException) {
                    "found=false"
                } catch (_: Exception) {
                    "unknown"
                },
            )
            communicationSnapshot(context, this)
        }

    /** 只读通信快照（批次 1）：无地址/名称，不申请权限；缺失时记 unknown。 */
    private fun communicationSnapshot(
        context: Context,
        result: MutableMap<String, String>,
    ) {
        val audio = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
        result["comm.audioMode"] =
            runCatching { audio?.mode?.let(::audioModeName) }.getOrNull() ?: "unknown"
        val device = runCatching { audio?.communicationDevice }.getOrNull()
        result["comm.communicationDevice"] =
            when {
                audio == null -> "unknown"
                device == null -> "none"
                else -> audioDeviceName(device.type)
            }
        val target = runCatching { TargetDevicePrefs.get(context) }.getOrNull()
        result["comm.targetSelected"] = (target != null).toString()
        val routeAddress = runCatching { device?.address }.getOrNull().orEmpty()
        result["comm.routeMatchesTarget"] =
            when {
                target == null || routeAddress.isBlank() -> "unknown"
                else -> routeAddress.equals(target.address, ignoreCase = true).toString()
            }
        val bluetoothGranted =
            runCatching {
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        result["comm.bluetoothConnectPermission"] = bluetoothGranted.toString()
        result["comm.hfpProfileState"] =
            if (!bluetoothGranted) {
                "unknown_permission"
            } else {
                runCatching {
                    val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                    when (adapter?.getProfileConnectionState(BluetoothProfile.HEADSET)) {
                        BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
                        BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
                        BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
                        BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
                        else -> "UNKNOWN"
                    }
                }.getOrDefault("UNKNOWN")
            }
        result["comm.scoRoute"] =
            when {
                audio == null -> "unknown"
                device == null -> "false"
                else -> (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO).toString()
            }
    }

    internal fun audioModeName(mode: Int): String =
        when (mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
            else -> "MODE_$mode"
        }

    internal fun audioDeviceName(type: Int): String =
        when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "TYPE_BUILTIN_SPEAKER"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "TYPE_BUILTIN_EARPIECE"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "TYPE_BLUETOOTH_SCO"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "TYPE_BLUETOOTH_A2DP"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "TYPE_WIRED_HEADSET"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "TYPE_USB_DEVICE"
            else -> "TYPE_$type"
        }

    @Suppress("DEPRECATION")
    private fun packageState(
        context: Context,
        packageName: String,
        prefix: String,
        result: MutableMap<String, String>,
    ) {
        try {
            val info = context.packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            val app = info.applicationInfo
            result["$prefix.packageState"] = "AVAILABLE"
            result["$prefix.application"] =
                app?.let {
                    "enabled=${it.enabled} systemApp=${it.flags and ApplicationInfo.FLAG_SYSTEM != 0} " +
                        "updatedSystemApp=${it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0} targetSdk=${it.targetSdkVersion}"
                } ?: "unknown"
            permissions.forEach { shortName ->
                val permission = "android.permission.$shortName"
                val declared = permission in info.requestedPermissions.orEmpty()
                val granted = context.packageManager.checkPermission(permission, packageName) == PackageManager.PERMISSION_GRANTED
                result["$prefix.permission.$shortName"] = "declared=$declared granted=$granted"
            }
        } catch (_: PackageManager.NameNotFoundException) {
            result["$prefix.packageState"] = "MISSING"
        } catch (_: Exception) {
            result["$prefix.packageState"] = "UNKNOWN"
        }
    }
}
