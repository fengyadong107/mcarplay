package com.mcarplay.app.carmic

/** 每条事件通道单独判定按下边沿。1 预热可缺省，2 按下，3 松开只复位按键。 */
internal class SiriRequestTrace {
    private var startedAt: Long? = null
    private var sequence = 0L
    private var sawSecond = false
    private var lastDownMs: Long? = null

    fun record(
        params: Any?,
        nowMs: Long,
        onPress: (Long) -> Unit = {},
    ): String {
        val raw = (params as? Map<*, *>)?.get("siriAction")
        val action = (raw as? Number)?.toLong()
        if (raw !is Int && raw !is Long || action == null || action !in 1L..3L) {
            if (!sawSecond) startedAt = null
            return "EVENT: requestSiri action=unknown"
        }
        // 丢失松开事件后允许下一次按下。持续重复的按下不能因按住超过十秒而再触发。
        val last = if (sawSecond) lastDownMs else startedAt
        if (last != null && nowMs - last >= STALE_MS) startedAt = null
        if (startedAt == null && action != 3L) {
            sequence++
            startedAt = nowMs
            sawSecond = false
        }
        val start = startedAt ?: return "EVENT: requestSiri action=$action sequence=none"
        if (action == 2L) {
            val gap = lastDownMs?.let { nowMs - it }
            lastDownMs = nowMs
            val fresh = !sawSecond && (gap == null || gap >= DEBOUNCE_MS)
            sawSecond = true
            if (fresh) onPress(sequence)
        }
        if (action == 3L) startedAt = null
        return "EVENT: requestSiri action=$action sequence=$sequence elapsedMs=${nowMs - start} sawAction2=$sawSecond"
    }

    private companion object {
        const val DEBOUNCE_MS = 300L
        const val STALE_MS = 10_000L
    }
}
