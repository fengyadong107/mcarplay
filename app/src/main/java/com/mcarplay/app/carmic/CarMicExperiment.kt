package com.mcarplay.app.carmic

import com.mcarplay.app.BuildConfig
import com.mcarplay.app.carlife.CarLifeProtocol

internal enum class CarMicExperiment(
    val label: String,
    val phraseId: String? = null,
    val phraseText: String? = null,
) {
    C_100("C100 车机麦克风语音识别"),
    A1("A1 注入「今天天气怎么样」", "a1_phrase", "今天天气怎么样"),
    A1_PREPARED("A1 + 0x18072 准备应答", "a1_phrase", "今天天气怎么样"),
    A1_DONE("A1 + 0x58009 结束帧", "a1_phrase", "今天天气怎么样"),
    A1_OTHER("A1 对照「现在几点了」", "a1_other", "现在几点了"),
    A1_NO_INPUT("A1 无输入对照"),
    B0_107("B0 107 输入流（立即）"),
    B0_100("B0 100 输入流（立即）"),
    B1_107("B1 107（等 0x10024）"),
    B1_100("B1 100（等 0x10024）"),
    ;

    val isInjection: Boolean get() = phraseId != null
    val isNoInput: Boolean get() = this == A1_NO_INPUT
    val isImmediateInput: Boolean get() = this == B0_107 || this == B0_100
    val disabledReason: String?
        get() = if (inputRoute == MicInputRoute.INDEPENDENT_107) "已禁用：实测 107 会拉断投屏，请改用 100" else null

    val inputRoute: MicInputRoute?
        get() =
            when (this) {
                B0_107, B1_107 -> MicInputRoute.INDEPENDENT_107
                B0_100, B1_100, C_100 -> MicInputRoute.SHARED_100
                else -> null
            }

    companion object {
        val legacyFeedbackModes: List<CarMicExperiment> = listOf(C_100, A1, B0_100)
    }
}

/** 跟踪 0x10026 语音模块（id=4）状态，仅在看到 4=1 后的 4=0 视为语音退出。 */
internal class MicVoiceModuleTracker {
    private var active = false

    @Synchronized
    fun isActive(): Boolean = active

    @Synchronized
    fun reset() {
        active = false
    }

    @Synchronized
    fun onModuleStatus(modules: List<CarLifeProtocol.ModuleStatus>): Boolean {
        var exit = false
        for (module in modules) {
            if (module.moduleId != VOICE_MODULE_ID) continue
            when (module.status) {
                1 -> active = true
                0 -> {
                    if (active) {
                        active = false
                        exit = true
                    }
                }
            }
        }
        return exit
    }

    companion object {
        private const val VOICE_MODULE_ID = 4
    }
}

/** type=100 输入/输出互斥：租约以唯一令牌一一对应，释放必须携带原令牌。 */
internal class MicType100Mutex {
    private val lock = Any()
    private var nextLease = 0L
    private var playbackLease: Long? = null
    private var inputLease: Long? = null

    fun tryAcquirePlayback(): Long? =
        synchronized(lock) {
            if (inputLease != null || playbackLease != null) return null
            val lease = ++nextLease
            playbackLease = lease
            lease
        }

    fun releasePlayback(lease: Long): Boolean =
        synchronized(lock) {
            if (playbackLease != lease) return false
            playbackLease = null
            true
        }

    fun isPlaybackBusy(playbackRunning: () -> Boolean): Boolean = synchronized(lock) { playbackLease != null || playbackRunning() }

    fun tryAcquireInput(playbackRunning: () -> Boolean): Long? =
        synchronized(lock) {
            if (playbackLease != null || inputLease != null || playbackRunning()) return null
            val lease = ++nextLease
            inputLease = lease
            lease
        }

    fun releaseInput(lease: Long): Boolean =
        synchronized(lock) {
            if (inputLease != lease) return false
            inputLease = null
            true
        }

    fun isInputBusy(): Boolean = synchronized(lock) { inputLease != null }
}

/** 批次 2a/2b 的实验授权：仅 standardDebug、单次、30 秒未用即过期；每次授权带唯一 ticket。 */
internal class CarMicExperimentGate(
    private val buildSupported: () -> Boolean = { BuildConfig.FLAVOR == "standard" && BuildConfig.DEBUG },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Ticket(
        val mode: CarMicExperiment,
        val id: Long,
    )

    private var armed: CarMicExperiment? = null
    private var armedAtMs = 0L

    @Volatile
    var ticketId = 0L
        private set

    @Synchronized
    fun isSupported(): Boolean = buildSupported()

    @Synchronized
    fun arm(mode: CarMicExperiment): Boolean {
        if (!buildSupported()) return false
        armed = mode
        armedAtMs = clock()
        ticketId++
        return true
    }

    @Synchronized
    fun ticket(): Ticket? = currentTicketLocked()

    @Synchronized
    fun armedMode(): CarMicExperiment? = currentTicketLocked()?.mode

    /** 待登记的过期票和请求到达后才颁发的票都不能视为缺少授权。 */
    @Synchronized
    fun isUnarmedForRecognition(expectedTicketId: Long): Boolean = buildSupported() && ticketId == expectedTicketId && armed == null

    /** 以请求到达时刻判定授权，通话状态查询等后续预检不能再消费或清除新票。 */
    @Synchronized
    fun takeForRecognition(expectedTicketId: Long): CarMicExperiment? {
        if (ticketId != expectedTicketId) return null
        val mode = currentTicketLocked()?.mode ?: return null
        if (!mode.isImmediateInput) armed = null
        return mode
    }

    @Synchronized
    fun consume(mode: CarMicExperiment): Boolean {
        val current = currentTicketLocked() ?: return false
        if (current.mode != mode) return false
        armed = null
        return true
    }

    @Synchronized
    fun consume(ticket: Ticket): Boolean {
        val current = currentTicketLocked() ?: return false
        if (current.id != ticket.id || current.mode != ticket.mode) return false
        armed = null
        return true
    }

    @Synchronized
    fun armAndConsume(mode: CarMicExperiment): Boolean {
        if (!buildSupported() || !mode.isImmediateInput) return false
        armed = null
        return true
    }

    @Synchronized
    fun clear() {
        armed = null
    }

    @Synchronized
    fun takeExpired(): CarMicExperiment? {
        val mode = armed ?: return null
        if (clock() - armedAtMs < TTL_MS) return null
        armed = null
        return mode
    }

    private fun currentTicketLocked(): Ticket? {
        val mode = armed ?: return null
        if (!buildSupported()) {
            armed = null
            return null
        }
        // 到期后立即拒绝消费，保留模式供页面在下一次刷新时登记未触发结果。
        if (clock() - armedAtMs >= TTL_MS) return null
        return Ticket(mode, ticketId)
    }

    companion object {
        const val TTL_MS = 30_000L
    }
}
