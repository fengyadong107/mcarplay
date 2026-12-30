package com.mcarplay.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.mcarplay.app.BuildConfig
import com.mcarplay.app.MainActivity
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.audio.SilentProjectionActivity
import com.mcarplay.app.bt.AutoConnectPrefs
import com.mcarplay.app.bt.BtAclTracker
import com.mcarplay.app.carlife.CarLifeDiagnostics
import com.mcarplay.app.carlife.CarLifeLauncher
import com.mcarplay.app.compat.ReceiverCompatibility.BluetoothLossAction
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.i18n.AppLanguage
import com.mcarplay.app.util.Bg
import com.mcarplay.app.util.DebugFileLog
import java.lang.ref.WeakReference

/** 同一次 ACL 断开只处理原来那轮连接。启动中的主屏要等视频启动或失败后再裁决。 */
internal class AclLossGuard(
    private val address: String,
) {
    private val loss = BtAclTracker.observe(address)
    private val attempt = ConnectionDiagnostics.timeline.snapshot()?.id

    private fun stillDisconnected(): Boolean =
        loss?.connected != true && BtAclTracker.observe(address) === loss && ConnectionDiagnostics.timeline.snapshot()?.id == attempt

    /** 仅补足本车配置文件重连或手动启动首轮退避的剩余时间。到期仍须复查本次断开。 */
    fun profileRecoveryGraceMs(): Long {
        val at = loss?.atMillis ?: return 0
        return if (stillDisconnected()) SessionController.profileRecoveryGraceMs(address, at) else 0
    }

    /** 在服务原有的防抖线程上等待，数据口首连、RECORD 和数据口重试各有 5、10、5 秒上限。 */
    fun shouldEndSession(): Boolean {
        if (!stillDisconnected()) return false
        var action = SessionController.bluetoothDisconnectAction()
        if (action == BluetoothLossAction.WAIT_FOR_SCREEN) {
            SessionController.currentClient?.awaitScreenStartup(20_000L)
            action = SessionController.bluetoothDisconnectAction()
        }
        return action != BluetoothLossAction.KEEP_NETWORK_SESSION &&
            stillDisconnected() &&
            !SessionController.keepBluetoothRetryAfterAclLoss(address)
    }
}

/**
 * 前台保活服务：连接建立期间以 connectedDevice 类型常驻，
 * 防止 app 退到后台后被系统/MagicOS 省电策略杀死导致断连。
 * 连接逻辑仍运行在 MainActivity 派生的线程里——本服务负责保住进程。
 */
class CarPlayService : Service() {
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** 「下车」收尾：有会话就断，没有就收前台与自检。 */
    private fun endSessionForParkedCar() {
        if (SessionController.isSessionRunning()) {
            SessionController.disconnect(applicationContext, DiagnosticCode.BT_LINK_CLOSED)
        } else {
            CarLifeDiagnostics.stop()
            removeConnectionNotification()
            stopSelf()
        }
    }

    /**
     * 息屏保活：CPU 唤醒锁维持编码/协议线程与 TCP 存活探测的响应。
     * Wi‑Fi 低延迟锁不在这里拿：它会让入网所需的扫描失败，见 [StreamingWifiLock]。
     */
    private fun acquireLocks() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        wakeLock =
            power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CarPlaySender:session").apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        StreamingWifiLock.release()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // ACL 断开不一定是下车：WinPlay 在网络 iAP 接入后会释放蓝牙。
        // 已启动的 Wi-Fi 视频由媒体通道结束/网络失效负责收尾，不能被蓝牙交接误停。
        if (intent?.action == ACTION_AUTO_STOP_SESSION) {
            val action = SessionController.bluetoothDisconnectAction()
            if (action == BluetoothLossAction.KEEP_NETWORK_SESSION) {
                val frames = SessionController.videoSender?.framesSentTotal ?: 0
                Bg.run("bt-handoff-log") {
                    SessionController.appendLog("AUTO: 蓝牙已断开，兼容策略保留已接入的网络会话（已发送 $frames 帧）")
                }
                return START_STICKY
            }
            // ACL 广播会抖动：2026-11-11 真机日志里 9 秒内「连上→断开→连上→断开」6 次，
            // 每次断开都立刻拆会话、连上又重新拉起，白白重建 BT 监听/mDNS/Wi-Fi。
            // 先等一小会儿，车机若又连回来就当这次断开没发生。
            val flapAddress = intent.getStringExtra(EXTRA_ACL_ADDRESS).orEmpty()
            if (flapAddress.isNotBlank() || action == BluetoothLossAction.WAIT_FOR_SCREEN) {
                val guard = AclLossGuard(flapAddress)
                fileLog("SVC: 收到「下车自动结束」——先等 ${ACL_FLAP_GUARD_MS}ms 看车机是否只是抖了一下")
                Bg.run("acl-flap-guard") {
                    Thread.sleep(ACL_FLAP_GUARD_MS)
                    val recoveryGrace = guard.profileRecoveryGraceMs()
                    if (recoveryGrace > 0) {
                        fileLog("AUTO: 蓝牙恢复窗口内保留回连监听，${recoveryGrace}ms 后复查")
                        Thread.sleep(recoveryGrace)
                    }
                    if (guard.shouldEndSession()) {
                        endSessionForParkedCar()
                    } else {
                        fileLog("AUTO: 蓝牙或会话状态已更新，忽略本次「下车自动结束」")
                    }
                }
                // 还没决定结束，先保持粘性
                return START_STICKY
            }
            fileLog("SVC: 收到「下车自动结束」——收起会话")
            endSessionForParkedCar()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_DIAGNOSTIC) {
            fileLog("SVC: 收到「停止 CarWith 自检」")
            CarLifeDiagnostics.stop()
            if (!SessionController.isSessionRunning()) {
                removeConnectionNotification()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_AUTO_START_SESSION && AutoConnectPrefs.isManualStopCoolingDown(applicationContext)) {
            fileLog("AUTO: 手动断开后的冷却期——忽略服务队列中的自动启动")
            if ((SessionController.isDisconnecting() || !SessionController.isSessionRunning()) && !CarLifeDiagnostics.isRunning()) {
                if (stopSelfResult(startId)) clearNotificationOwner()
            }
            return START_NOT_STICKY
        }
        // 系统按 START_STICKY 拿 null intent 重启时，上面所有 action 分支都会落空。此时
        // 进程内的会话对象已随上次进程消失，不会再有 ACTION_AUTO_STOP 来收尾——如果照样
        // 起前台通知 + 唤醒锁，就是「运行中」通知和 PARTIAL_WAKE_LOCK 一起常驻到用户手动
        // 连一次再断开为止。没有会话就直接收工。
        if (intent?.action == null && !SessionController.isSessionRunning() && !CarLifeDiagnostics.isRunning()) {
            fileLog("SVC: 系统空启动（无会话）——直接停服务")
            removeConnectionNotification()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // 必须显式指定类型为 connectedDevice：
        // 2 参 startForeground 会拾取 manifest 声明的全部类型（含 mediaProjection），
        // 而 Android 14 启动 mediaProjection 类型要求 AppOps PROJECT_MEDIA（用户当次授权才有效）——
        // 重启/授权过期后直接 SecurityException 崩溃（2026-10-09 实测踩坑）。
        // 但**已有投影时**必须继续带上 mediaProjection 类型：否则这次 startForeground
        // 会把类型摘掉，Android 14 会连带停掉投影（自动连接刚拿到的令牌就废了）。
        val fgsTypes =
            if (mediaProjection != null) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
        synchronized(notificationLock) { notificationOwner = WeakReference(this) }
        androidx.core.app.ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            fgsTypes,
        )
        acquireLocks()
        // 授权结果在（用户刚确认投屏）时：升级前台类型再创建投影（try/catch 兜底不崩）
        if (pendingProjectionResult != null) {
            upgradeToProjection()
            takeProjection()
        } else if (mediaProjection != null) {
            upgradeToProjection()
        }
        // 上车自动连接：进程可能是被 ACL 广播冷启动的，先建会话对象（BT client/server、
        // WiFi 连接器、mDNS 广播器都在 ensureSessionObjects 里），再走与首页按钮相同的流程。
        // 放后台线程：冷启动时 ensure 要读偏好/绑定 UserService，别压在服务主线程上。
        if (intent?.action == ACTION_AUTO_START_SESSION) {
            fileLog("SVC: 收到「上车自动启动」——拉起会话")
            val app = applicationContext
            Bg.run("auto-session-start") {
                if (AutoConnectPrefs.isManualStopCoolingDown(app)) return@run
                SessionController.ensure(app)
                // 自动连接默认带声音：CarWith 原生音频无需投屏授权；否则先静默领取投屏令牌，
                // 失败退回只推视频。（旧写法 `!isAvailable && …` 在 CarWith 可用时恒为 false，
                // 会覆盖用户刚选的「开启声音」——2026-10-27 WinPlay 实测第二次会话无声。）
                // 手机主动连接普通蓝牙也会触发 ACL 广播，复用现有会话时保留用户的声音选择。
                val audio =
                    if (SessionController.isSessionRunning()) null else CarLifeLauncher.isAvailable(app) || acquireProjectionSilently()
                SessionController.startConnection(app, automatic = true, automaticAudio = audio)
            }
        } else if (intent?.action == ACTION_START_DIAGNOSTIC) {
            fileLog("SVC: 收到「启动 CarWith 自检」")
            if (!CarLifeDiagnostics.start(applicationContext) && !SessionController.isSessionRunning()) {
                removeConnectionNotification()
                stopSelf()
            }
        }
        return START_STICKY
    }

    /**
     * 自动连接时静默领取 MediaProjection（AudioPlaybackCapture 的授权来源）。
     *
     * Android 14 的顺序硬约束：**先**有授权结果 → **再**把 FGS 类型升级为
     * mediaProjection → 才能调 `getMediaProjection`。这里直接复用
     * [pendingProjectionResult] + [upgradeToProjection] + [takeProjection]，
     * 与手动授权走同一条路径（唯一区别是令牌来自 [SilentProjectionActivity]）。
     *
     * @return 是否拿到实例；false 时自动连接只推视频（不弹窗、不重试）
     */
    private fun acquireProjectionSilently(): Boolean {
        val grant =
            SilentProjectionActivity.request(applicationContext)
                ?: run {
                    fileLog("SVC: 静默投屏令牌获取失败——本次自动连接只推视频")
                    return false
                }
        pendingProjectionResult = grant.resultCode to grant.data
        upgradeToProjection()
        takeProjection()
        val ok = mediaProjection != null
        fileLog(
            if (ok) {
                "SVC: 静默投屏令牌已就绪（自动连接带声音）"
            } else {
                "SVC: 静默投屏令牌无效（getMediaProjection 失败）"
            },
        )
        return ok
    }

    private fun takeProjection() {
        val (code, data) = pendingProjectionResult ?: return
        pendingProjectionResult = null
        try {
            val manager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            val projection = manager.getMediaProjection(code, data)
            // Android 14+：createVirtualDisplay 前必须注册回调（资源管理强制）
            projection?.registerCallback(
                object : android.media.projection.MediaProjection.Callback() {
                    override fun onStop() {
                        mediaProjection = null
                        // 关键诊断：授权丢失会导致音频/镜像不可用（此前只写 logcat，HKS 加密看不到）
                        fileLog("SVC: MediaProjection 被系统停止（onStop）——音频/镜像需重新授权")
                    }
                },
                android.os.Handler(android.os.Looper.getMainLooper()),
            )
            mediaProjection = projection
            if (projection != null) {
                fileLog("SVC: MediaProjection 就绪（投影创建成功）")
            } else {
                fileLog("SVC: getMediaProjection 返回 null（授权结果已失效？）")
            }
        } catch (error: Exception) {
            fileLog("SVC: getMediaProjection 失败 - ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun upgradeToProjection() {
        try {
            androidx.core.app.ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (error: Exception) {
            fileLog("SVC: 升级 mediaProjection FGS 类型失败 - ${error.message}")
        }
    }

    override fun onDestroy() {
        clearNotificationOwner()
        // START_NOT_STICKY lets the system tear down a self-test without a
        // follow-up command. Release its sockets and lease before the process
        // can be recreated and treated as a stale formal session.
        CarLifeDiagnostics.stop()
        releaseLocks()
        // Android 14+：MediaProjection 与前台的 mediaProjection 类型绑定——
        // 保活服务停止（如用户点「断开连接」）时系统会连带停止投影。
        fileLog(
            "SVC: onDestroy（保活服务停止）mediaProjection=" +
                (if (mediaProjection != null) "仍在（即将被系统回收）" else "null"),
        )
        super.onDestroy()
    }

    /** 投影生命周期等关键事件：logcat + 文件双写（HKS 环境下文件是唯一可读通道）。 */
    private fun fileLog(message: String) {
        android.util.Log.i("CarPlayService", message)
        DebugFileLog
            .append(this, message)
    }

    companion object {
        private const val CHANNEL_ID = "carplay_connection"
        private const val NOTIFICATION_ID = 1

        private val notificationLock = Any()
        private var notificationOwner = WeakReference<CarPlayService>(null)

        /** 只更新已启动服务的通知。排到主线程后再读取当前会话，避免迟到的提示覆盖恢复状态。 */
        internal fun refreshConnectionNotification() {
            val owner = synchronized(notificationLock) { notificationOwner }
            owner.get()?.mainExecutor?.execute { owner.get()?.updateConnectionNotification() }
        }

        /** 上车自动连接：车机蓝牙 ACL 连上时由 CarBluetoothReceiver 投递。 */
        const val ACTION_AUTO_START_SESSION = "com.mcarplay.app.action.AUTO_START"

        /**
         * 连接流程显式拉起保活服务。必须带非 null action：无 action 的 startForegroundService
         * 会命中 onStartCommand 的「系统空启动」自停分支（见下方 start）。
         */
        const val ACTION_ENSURE_FOREGROUND = "com.mcarplay.app.action.ENSURE_FOREGROUND"

        /** 目标蓝牙 ACL 断开时检查是否自动收摊；Wi-Fi 视频已启动时保留会话。 */
        const val ACTION_AUTO_STOP_SESSION = "com.mcarplay.app.action.AUTO_STOP"

        /** [ACTION_AUTO_STOP_SESSION] 携带的 ACL 断开设备地址（抖动判定用）。 */
        const val EXTRA_ACL_ADDRESS = "com.mcarplay.app.extra.ACL_ADDRESS"

        /**
         * 下车判定前的去抖窗口：ACL 断开后等这么久，期间车机重连就不结束会话。
         * 车机蓝牙抖动（充电/休眠/系统重启）常见于 3 秒内自愈；真下车时多等 4 秒无感。
         */
        const val ACL_FLAP_GUARD_MS = 4_000L

        /** CarWith-only connectivity self-test; keeps the process alive without CarPlay. */
        const val ACTION_START_DIAGNOSTIC = "com.mcarplay.app.action.START_CARLIFE_DIAGNOSTIC"

        const val ACTION_STOP_DIAGNOSTIC = "com.mcarplay.app.action.STOP_CARLIFE_DIAGNOSTIC"

        /** 镜像模式：授权后由 MainActivity 写入；服务重声明 FGS 类型后方可创建虚拟屏。 */
        @Volatile
        var mediaProjection: android.media.projection.MediaProjection? = null

        /** 授权结果暂存：由服务在前台类型升级后调用 getMediaProjection（Android 14+ 顺序要求）。 */
        @Volatile
        var pendingProjectionResult: Pair<Int, Intent>? = null

        /**
         * 显式 action 启动：无 action 的 startForegroundService 会在会话对象尚未建好时
         * 命中 onStartCommand 的「系统空启动（无会话）——直接停服务」分支，把
         * ACTION_AUTO_START 刚拿到的前台与 PARTIAL_WAKE_LOCK 一起收掉，进程被系统冻结
         * （2026-11-25 22:00 会话：startForeground 后 40ms 自停，随后 8 分钟无唤醒锁）。
         */
        fun start(context: Context) {
            context.startForegroundService(
                Intent(context, CarPlayService::class.java).setAction(ACTION_ENSURE_FOREGROUND),
            )
        }

        fun stop(context: Context) {
            synchronized(notificationLock) { notificationOwner.clear() }
            context.stopService(Intent(context, CarPlayService::class.java))
        }

        fun startDiagnostic(context: Context) {
            context.startForegroundService(
                Intent(context, CarPlayService::class.java).setAction(ACTION_START_DIAGNOSTIC),
            )
        }

        fun stopDiagnostic(context: Context) {
            context.startService(
                Intent(context, CarPlayService::class.java).setAction(ACTION_STOP_DIAGNOSTIC),
            )
        }
    }

    private fun clearNotificationOwner() {
        synchronized(notificationLock) {
            if (notificationOwner.get() === this) notificationOwner.clear()
        }
    }

    private fun removeConnectionNotification() {
        clearNotificationOwner()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun updateConnectionNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = buildNotification()
            // 下车和手动断开可能从后台线程移除通知，校验与发布必须和清理互斥。
            synchronized(notificationLock) {
                if (notificationOwner.get() !== this) return
                if (foregroundServiceType == android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) return
                manager.notify(NOTIFICATION_ID, notification)
            }
        } catch (error: RuntimeException) {
            fileLog("SVC: 更新连接通知失败 - ${error.javaClass.simpleName}")
        }
    }

    private fun buildNotification(): Notification {
        val text = AppLanguage.localized(this)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    text.getString(R.string.notif_channel_connection),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = text.getString(R.string.notif_channel_connection_desc)
                    setShowBadge(false)
                },
            )
        }
        // 点击通知 → 打开 App 主界面（此前缺 setContentIntent，点击无反应）
        val contentIntent =
            android.app.PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        val waiting = SessionController.waitingForCarWithForeground()
        val micSupported = BuildConfig.FLAVOR == "standard" && BuildConfig.DEBUG
        val warning = micSupported && SessionController.carMicReleaseWarning()
        val micEnabled = micSupported && SessionController.sessionCarMicEnabled()
        val title =
            when {
                warning -> R.string.session_car_mic_release_warning
                waiting -> R.string.ma_carwith_waiting_title
                else -> R.string.notif_running_title
            }
        val body =
            when {
                warning -> R.string.session_car_mic_release_action
                micSupported && SessionController.sessionCarMicStopping() -> R.string.session_car_mic_notif_stopping
                micEnabled && SessionController.sessionCarMicCapturing() -> R.string.session_car_mic_notif_active
                waiting -> R.string.ma_carwith_waiting_hint
                micEnabled -> R.string.session_car_mic_notif_ready
                else -> R.string.notif_running_text
            }
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(text.getString(title))
            .setContentText(text.getString(body))
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
