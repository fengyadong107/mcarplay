package com.mcarplay.app.audio

/** 仅发送线程访问。按窗口记录峰值，避免逐帧打印日志。 */
internal class AudioTimingStats {
    var real = 0
    var fill = 0
    var inputTimeouts = 0
    var maxWakeLateNs = 0L
    var maxEncodeNs = 0L
    var maxUdpNs = 0L

    fun summary(): String =
        "real=$real fill=$fill inputTimeouts=$inputTimeouts wakeLateMaxUs=${maxWakeLateNs / 1_000} " +
            "aacMaxUs=${maxEncodeNs / 1_000} udpMaxUs=${maxUdpNs / 1_000}"
}
