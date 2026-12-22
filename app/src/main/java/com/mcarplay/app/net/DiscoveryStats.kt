package com.mcarplay.app.net

/** 一轮 NSD 发现的只读诊断摘要。只接收计数事件、系统错误码和固定拒绝原因，不接触服务信息。 */
internal class DiscoveryStats(
    private val nowMs: () -> Long,
) {
    private val requestedAt = nowMs()
    private var stoppedMs: Long? = null
    private var startedMs = -1L
    private var firstFoundMs = -1L
    private var firstResolvedMs = -1L
    private var startFailed = false
    private var startCode: Int? = null
    private var resolveCode: Int? = null
    private var found = 0
    private var attempts = 0
    private var failed = 0
    private var exceptions = 0
    private var resolved = 0
    private var accepted = 0
    private var rejected = 0
    private var committedRejection: String? = null
    private var pending = 0

    @Synchronized
    fun stop() {
        if (stoppedMs == null) stoppedMs = nowMs() - requestedAt
    }

    /** 只对已冻结的轮次判定。解析、验收和拒绝前必有 found，不能把它们当成未发现。 */
    @Synchronized
    fun stoppedWithoutService(): Boolean = stoppedMs != null && startedMs >= 0 && !startFailed && found == 0

    @Synchronized
    fun scanningWithoutService(): Boolean = stoppedMs == null && startedMs >= 0 && !startFailed && found == 0

    @Synchronized
    fun startFailed(code: Int?) {
        if (stoppedMs != null) return
        startFailed = true
        startCode = code
        stop()
    }

    @Synchronized
    fun started() {
        if (stoppedMs == null && startedMs < 0) startedMs = nowMs() - requestedAt
    }

    @Synchronized
    fun found(): Boolean {
        if (stoppedMs != null) return false
        if (found == 0) firstFoundMs = nowMs() - requestedAt
        found++
        pending++
        return true
    }

    @Synchronized
    fun beginResolve(): Boolean {
        if (stoppedMs != null) return false
        attempts++
        return true
    }

    // failed 按尝试计数。等待重试的服务仍计入 pending，直到最终失败或收到解析结果。
    @Synchronized
    fun resolveFailed(
        code: Int?,
        retrying: Boolean,
    ): Boolean {
        if (stoppedMs != null) return false
        failed++
        if (code == null) exceptions++ else resolveCode = code
        if (!retrying) pending--
        return true
    }

    @Synchronized
    fun resolved(): Boolean {
        if (stoppedMs != null) return false
        if (resolved == 0) firstResolvedMs = nowMs() - requestedAt
        resolved++
        pending--
        return true
    }

    // 验收可能查询本地网络。分开记录，避免把验收耗时计入 NSD 解析。
    @Synchronized
    fun validated(reason: String?): Boolean {
        if (stoppedMs != null) return false
        if (reason == null) {
            accepted++
        } else {
            rejected++
            committedRejection = reason
        }
        return true
    }

    @Synchronized
    fun lastRejection(): String? = committedRejection

    @Synchronized
    fun summary(): String {
        val reason =
            when {
                startFailed -> if (startCode == null) "start_exception" else "start_failed"
                accepted > 0 -> "accepted"
                resolved > accepted + rejected -> "accept_pending"
                pending > 0 -> "resolve_pending"
                rejected > 0 -> "rejected"
                exceptions > 0 -> "resolve_exception"
                failed > 0 -> "resolve_failed"
                startedMs < 0 -> "start_pending"
                else -> "no_service"
            }
        val elapsed = stoppedMs ?: (nowMs() - requestedAt)
        return "nsd=$reason nsdMs=$elapsed startedMs=$startedMs firstFoundMs=$firstFoundMs firstResolvedMs=$firstResolvedMs " +
            "found=$found attempts=$attempts failed=$failed exceptions=$exceptions resolved=$resolved " +
            "accepted=$accepted rejected=$rejected pending=$pending startCode=${startCode ?: "none"} resolveCode=${resolveCode ?: "none"}"
    }
}
