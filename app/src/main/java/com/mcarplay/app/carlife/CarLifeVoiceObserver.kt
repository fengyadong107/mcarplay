package com.mcarplay.app.carlife

/**
 * 车机麦克风上行批次 1 只读观察：全量记录语音命令，按会话汇总计数与相对间隔。
 * 不读取音频内容、不改变协议行为；独立于后续实验开关。
 */
internal class CarLifeVoiceObserver {
    private val counts = linkedMapOf<Int, Int>()
    private var sentPrepared = 0
    private var sentMicData = 0
    private var sentDone = 0
    private var recognitionAtMs: Long? = null
    private var awaitingMediaInit = false
    private var wakeupWithoutRecognition = 0
    private var prepareBeforeRecognition = 0
    private var lastRecognitionToPrepareMs: Long? = null
    private var lastRecognitionToWakeupMs: Long? = null
    private var lastRecognitionToMediaInitMs: Long? = null
    private var voiceInterruptZeroLength = 0

    @Synchronized
    fun onCommand(
        kind: Int,
        payload: ByteArray,
        atMs: Long,
    ): String {
        val count = counts.merge(kind, 1, Int::plus) ?: 1
        val line = StringBuilder("CARLIFE-VOICE: 命令 kind=")
        line.append(hexKind(kind))
        line.append(" len=").append(payload.size)
        line.append(" fields=").append(CarLifeCommandRouter.protobufShape(payload))
        line
            .append(" 第")
            .append(count)
            .append("次 relMs=")
            .append(atMs)
        val previousRecognition = recognitionAtMs
        when (kind) {
            CarLifeProtocol.MD_MIC_RECOGNITION -> {
                if (previousRecognition != null) {
                    line.append(" sinceRecognitionMs=").append(atMs - previousRecognition)
                }
                recognitionAtMs = atMs
                awaitingMediaInit = true
                lastRecognitionToMediaInitMs = null
            }

            CarLifeProtocol.MD_MIC_PREPARE -> {
                if (previousRecognition == null) {
                    prepareBeforeRecognition++
                    line.append(" beforeRecognition=true")
                } else {
                    val gap = atMs - previousRecognition
                    lastRecognitionToPrepareMs = gap
                    line.append(" sinceRecognitionMs=").append(gap)
                }
            }

            CarLifeProtocol.MD_MIC_WAKEUP -> {
                if (previousRecognition == null) {
                    wakeupWithoutRecognition++
                    line.append(" withoutRecognition=true")
                } else {
                    val gap = atMs - previousRecognition
                    lastRecognitionToWakeupMs = gap
                    line.append(" sinceRecognitionMs=").append(gap)
                }
            }

            CarLifeProtocol.MD_MODULE_STATUS -> {
                if (previousRecognition != null) line.append(" sinceRecognitionMs=").append(atMs - previousRecognition)
                line.append(" modules=").append(formatModules(CarLifeProtocol.parseModuleStatus(payload)))
            }

            else -> if (previousRecognition != null) line.append(" sinceRecognitionMs=").append(atMs - previousRecognition)
        }
        return line.toString()
    }

    @Synchronized
    fun onMediaInit(atMs: Long): String? {
        val recognition = recognitionAtMs ?: return null
        if (!awaitingMediaInit) return null
        awaitingMediaInit = false
        val gap = atMs - recognition
        lastRecognitionToMediaInitMs = gap
        return "CARLIFE-VOICE: 媒体初始化 sinceRecognitionMs=$gap relMs=$atMs"
    }

    /** 9242 收包只计数；0x58001 首条与每 100 条留痕，0x50006 同样限流并单独计零长度。 */
    @Synchronized
    fun onVoiceFrame(
        kind: Int,
        size: Int,
        atMs: Long,
    ): String? {
        if (kind != CarLifeProtocol.VR_AUDIO_MIC_DATA && kind != CarLifeProtocol.VR_AUDIO_INTERRUPT) return null
        val count = counts.merge(kind, 1, Int::plus) ?: 1
        if (kind == CarLifeProtocol.VR_AUDIO_INTERRUPT && size == 0) voiceInterruptZeroLength++
        if (count != 1 && count % 100 != 0) return null
        return "CARLIFE-VOICE: 9242 收到 kind=${hexKind(kind)} len=$size 第${count}次 relMs=$atMs"
    }

    /** 仅在写入成功后计数，发送音频不逐帧打日志。 */
    @Synchronized
    fun onSent(kind: Int) {
        when (kind) {
            CarLifeProtocol.HU_MIC_PREPARED -> sentPrepared++
            CarLifeProtocol.VR_AUDIO_MIC_DATA -> sentMicData++
            CarLifeProtocol.VR_AUDIO_DONE -> sentDone++
        }
    }

    @Synchronized
    fun summary(): String {
        fun count(kind: Int): Int = counts[kind] ?: 0
        return "0x10024=${count(CarLifeProtocol.MD_MIC_RECOGNITION)} " +
            "0x10071=${count(CarLifeProtocol.MD_MIC_PREPARE)} " +
            "0x10022=${count(CarLifeProtocol.MD_MIC_WAKEUP)} " +
            "0x10023=${count(CarLifeProtocol.MD_MIC_END)} " +
            "0x10026=${count(CarLifeProtocol.MD_MODULE_STATUS)} " +
            "0x18072=${count(CarLifeProtocol.HU_MIC_PREPARED)} " +
            "0x58001=${count(CarLifeProtocol.VR_AUDIO_MIC_DATA)} " +
            "0x50006=${count(CarLifeProtocol.VR_AUDIO_INTERRUPT)}(empty=$voiceInterruptZeroLength) " +
            "wakeupWithoutRecognition=$wakeupWithoutRecognition " +
            "prepareBeforeRecognition=$prepareBeforeRecognition " +
            "recToPrepareMs=${lastRecognitionToPrepareMs ?: "none"} " +
            "recToWakeupMs=${lastRecognitionToWakeupMs ?: "none"} " +
            "recToMediaInitMs=${lastRecognitionToMediaInitMs ?: "none"} " +
            "tx0x18072=$sentPrepared tx0x58001=$sentMicData tx0x58009=$sentDone"
    }

    private fun formatModules(entries: List<CarLifeProtocol.ModuleStatus>): String {
        if (entries.isEmpty()) return "[]"
        val grouped = linkedMapOf<Pair<Int, Int>, Int>()
        for (entry in entries) grouped.merge(entry.moduleId to entry.status, 1, Int::plus)
        return grouped.entries.joinToString(prefix = "[", postfix = "]") { (key, count) ->
            "${key.first}(${CarLifeProtocol.moduleName(key.first)})=${key.second}×$count"
        }
    }

    private fun hexKind(kind: Int): String = "0x" + kind.toUInt().toString(16).uppercase()
}
