package com.mcarplay.app.audio

import android.os.Process

/** 只在目标线程入口调用。ROM 拒绝提权或不允许回读时仍继续收发音频。 */
internal fun requestAudioThreadPriority(log: (String) -> Unit) {
    val tid = runCatching { Process.myTid() }.getOrNull()
    val failure = runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }.exceptionOrNull()
    val actual = tid?.let { runCatching { Process.getThreadPriority(it) }.getOrNull() }
    log(
        "AUDIO: thread=${Thread.currentThread().name} tid=$tid priority=$actual requested=${Process.THREAD_PRIORITY_AUDIO}" +
            (failure?.let { " fallback=${it.javaClass.simpleName}" } ?: ""),
    )
}
