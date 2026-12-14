package com.mcarplay.app.util

import android.content.Context
import com.mcarplay.app.diagnostics.RotatingTextFile
import java.io.File

/**
 * 全局调试文件日志（files/main_debug.log）。
 *
 * 荣耀机型 logcat 被 HKS 加密，本文件是 adb 侧唯一调试通道（run-as 读取）。
 * MainActivity 与 CarPlayService 共用一个后台队列，避免文件读写阻塞音视频和界面线程。
 */
object DebugFileLog {
    private val writer = AsyncLogWriter()

    /**
     * 调试桥 tap：入队时记住 remote 监听者，落盘成功后在写线程依次回调，异常隔离。
     * 仅有监听者时分配连续 seq，供断线重连回补。
     */
    @Volatile
    var tap: ((seq: Long, line: String) -> Unit)? = null

    /** 最近交给监听者的序号（0 = 本进程尚无回调）。 */
    val lastSeq: Long get() = writer.lastSeq

    internal fun storageStatus(): String = writer.storageStatus()

    /**
     * 「本次进程启动」标记行。日志文件跨进程保留（最多 2MB），用户反馈问题时
     * 历史轮次的日志会把真正有用的部分淹没——导出默认只取最后一条标记之后的内容。
     * 标记本身写进文件而不是只记内存偏移：文件可能被 2MB 截断，偏移会失效。
     */
    const val SESSION_MARKER = "===== mcarplay 进程启动（本次日志起点）====="

    /**
     * 写入本次启动标记。由 [com.mcarplay.app.SenderApp.onCreate] 调用一次；
     * 重复调用会产生多条标记，导出仍取最后一条，行为安全。
     */
    fun markSessionStart(context: Context) {
        append(context, SESSION_MARKER)
    }

    /**
     * 读文件尾部原始字节（远程调试桥 `log_file.req` 用，最大 [maxBytes]）。
     * 文件不存在时返回空数组。读取失败或队列等待超时返回 null。
     */
    fun readTail(
        context: Context,
        maxBytes: Int,
    ): ByteArray? =
        writer.readAfterPending {
            val file = File(context.filesDir, "main_debug.log")
            if (!file.isFile) return@readAfterPending ByteArray(0)
            val len = file.length()
            val start = if (len <= maxBytes) 0L else len - maxBytes
            file.inputStream().use { input ->
                input.channel.position(start)
                input.readBytes()
            }
        }

    /** 只由 [writer] 的后台线程访问，连首次获取 filesDir 也不占用调用线程。 */
    private var store: RotatingTextFile? = null

    private fun store(context: Context): RotatingTextFile =
        store ?: RotatingTextFile(File(context.filesDir, "main_debug.log"), 2_000_000).also { store = it }

    /**
     * 读取最近 [maxBytes] 的日志正文。[currentSessionOnly] = true 时只返回最后一条 [SESSION_MARKER]
     * 之后的内容（无标记时返回全文——首次安装/旧版本文件都属这种情形）。
     */
    fun readRecent(
        context: Context,
        maxBytes: Int,
        currentSessionOnly: Boolean,
    ): String? =
        runCatching {
            val text = writer.readAfterPending { store(context).read(maxBytes) } ?: return null
            if (currentSessionOnly) currentSessionSlice(text) else text
        }.getOrNull()

    /**
     * 取最后一条启动标记之后的内容（纯函数，单测覆盖边界）。
     * 无标记 → 全文：旧版本写入的文件里没有标记，此时全量比空更好。
     */
    internal fun currentSessionSlice(text: String): String {
        val markerAt = text.lastIndexOf(SESSION_MARKER)
        return if (markerAt < 0) text else text.substring(markerAt + SESSION_MARKER.length)
    }

    fun append(
        context: Context,
        message: String,
    ) {
        try {
            val app = context.applicationContext
            writer.append(message, tap) { store(app).append(it) }
        } catch (_: Throwable) {
        }
    }
}
