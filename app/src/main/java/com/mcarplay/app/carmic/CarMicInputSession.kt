package com.mcarplay.app.carmic

import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal data class MicInputSetupOutcome(
    val transport: String,
    val assessment: MicSetupAssessment?,
    val elapsedMs: Long,
    val uncertain: Boolean,
)

internal data class MicInputEndInfo(
    val mode: String,
    val reason: String,
    val setupAccepted: Boolean,
    val setupUncertain: Boolean,
    val remoteRelease: String,
    val observePackets: Long,
    val observePeerPackets: Long,
    val stats: String,
    val releaseExpected: Boolean = false,
    val observeComplete: Boolean = false,
    val observeActualMs: Long = 0L,
    val observeDrained: Long = 0L,
)

/**
 * 批次 2b 供音端：绑定本轮网络与本地 UDP 端口，按 type 发出一次输入流 SETUP，
 * 只接收、认证、解码并统计（不写 9242）。停止后按 type TEARDOWN，并保留 UDP 观察窗。
 */
internal class CarMicInputSession(
    val profile: MicInputProfile,
    private val sharedSecret: ByteArray,
    private val connectionId: Long,
    private val epoch: Long,
    private val peerAddress: InetAddress,
    private val network: Network?,
    private val setup: (MicInputProfile, Long, Int, Long) -> MicInputSetupOutcome,
    private val teardown: (Long, Long) -> Boolean,
    private val isValid: () -> Boolean,
    private val sink: (ByteArray) -> Unit = {},
    private val log: (String) -> Unit,
    private val onFinished: (CarMicInputSession) -> Unit = {},
    private val maxDurationMs: Long = 30_000L,
    private val firstPcmTimeoutMs: Long = 5_000L,
    private val idleTimeoutMs: Long = 3_000L,
    private val observeMs: Long = 3_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val decoderFactory: (MicInputProfile) -> MicDecoder? = MicDecoderFactory::create,
    private val releaseValid: () -> Boolean = isValid,
) {
    private data class ObserveResult(
        val all: Long,
        val peer: Long,
        val actualMs: Long,
        val complete: Boolean,
        val drained: Long,
    )

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var stopReason: String? = null

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    var setupOutcome: MicInputSetupOutcome? = null
        private set

    @Volatile
    var endInfo: MicInputEndInfo? = null
        private set

    // 以下计数只在接收线程访问，结束日志读取时已停止更新。
    private var datagrams = 0L
    private var wrongSource = 0L
    private var packets = 0L
    private var authenticated = 0L
    private var malformed = 0L
    private var authFailed = 0L
    private var duplicate = 0L
    private var reordered = 0L
    private var decodeErrors = 0L
    private var decodedBytes = 0L
    private var decodedSamples = 0L
    private var silentPackets = 0L
    private var peak = 0
    private var squareSum = 0.0
    private var firstPacketMs = -1L
    private var firstPcmMs = -1L
    private var adapterRateHz = 0
    private var adapter: MicPcmAdapter? = null

    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        val worker =
            Thread(::run, "car-mic-input-${profile.route.label}").apply {
                isDaemon = true
            }
        thread = worker
        worker.start()
        return true
    }

    fun requestStop(reason: String) {
        if (stopReason == null) {
            stopReason = reason
            log("CAR-MIC: 停止请求 mode=${profile.route.label} reason=$reason")
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        requestStop("closed")
        runCatching { socket?.close() }
        thread?.interrupt()
    }

    private fun run() {
        val runStartedAt = nowMs()
        var endReason = "unknown"
        var setupAttempted = false
        var setupCompleted = false
        var setupAccepted = false
        var setupUncertain = false
        var setupAllocated = false
        var releaseExpected = false
        var release = "skipped"
        var teardownAttempted = false
        var observed = ObserveResult(0, 0, 0, false, 0)
        var lastStats = ""
        var decoder: MicDecoder? = null
        var rtp: MicRtpDecoder? = null
        var dataSocket: DatagramSocket? = null
        try {
            val opened = openSocket()
            if (opened == null) {
                endReason = "socket-bind-failed"
                return
            }
            dataSocket = opened
            socket = opened
            val dataPort = opened.localPort
            if (dataPort <= 0) {
                endReason = "socket-bind-failed"
                return
            }
            if (stopReason != null) {
                endReason = stopReason ?: "cancelled"
                return
            }
            val setupStarted = nowMs()
            setupAttempted = true
            val outcome = setup(profile, connectionId, dataPort, epoch)
            setupCompleted = true
            val setupElapsed = nowMs() - setupStarted
            setupOutcome = outcome
            val assessment = outcome.assessment
            val accepted = assessment?.accepted == true
            setupAccepted = accepted
            setupUncertain = outcome.uncertain
            setupAllocated = assessment?.allocated == true
            log(
                "CAR-MIC: MIC_SETUP mode=${profile.route.label} format=${profile.label} " +
                    "transport=${outcome.transport} elapsedMs=$setupElapsed " +
                    (assessment?.summary() ?: "accepted=false reason=no-response"),
            )
            if (!accepted) {
                endReason = "setup-${assessment?.reason ?: outcome.transport}"
                return
            }
            stopReason?.let {
                endReason = it
                return
            }
            if (closed.get() || !isValid()) {
                endReason = "session-invalid"
                return
            }
            if (nowMs() - runStartedAt >= maxDurationMs) {
                endReason = "max-duration"
                return
            }
            decoder = decoderFactory(profile)
            if (decoder == null) {
                endReason = "DECODE_FAILED"
                return
            }
            stopReason?.let {
                endReason = it
                return
            }
            if (closed.get() || !isValid()) {
                endReason = "session-invalid"
                return
            }
            if (nowMs() - runStartedAt >= maxDurationMs) {
                endReason = "max-duration"
                return
            }
            val key = MicRtpDecoder.deriveInputKey(sharedSecret, connectionId)
            val decoderRtp = MicRtpDecoder(profile.streamType.toInt(), key)
            rtp = decoderRtp
            adapterRateHz = decoder.outputRateHz
            adapter = MicPcmAdapter(adapterRateHz, profile.channels)
            endReason = receiveLoop(opened, decoderRtp, decoder, runStartedAt)
            lastStats = statsSummary(decoderRtp)
            log("CAR-MIC: MIC_RX mode=${profile.route.label} reason=$endReason $lastStats")
        } catch (error: Exception) {
            endReason = "error-${error.javaClass.simpleName}"
            if (setupAttempted && !setupCompleted) setupUncertain = true
            rtp?.let { lastStats = statsSummary(it) }
            log("CAR-MIC: MIC_RX mode=${profile.route.label} reason=$endReason $lastStats")
        } finally {
            releaseExpected = setupAttempted && (setupAccepted || setupUncertain || setupAllocated)
            if (releaseExpected) {
                if (!closed.get() && releaseValid()) {
                    teardownAttempted = true
                    release = if (runCatching { teardown(profile.streamType, epoch) }.getOrDefault(false)) "ok" else "failed"
                } else {
                    release = "stale"
                }
            }
            if (teardownAttempted) {
                observed = observe(dataSocket)
            }
            runCatching { socket?.close() }
            closed.set(true)
            endInfo =
                MicInputEndInfo(
                    mode = profile.route.label,
                    reason = endReason,
                    setupAccepted = setupAccepted,
                    setupUncertain = setupUncertain,
                    remoteRelease = release,
                    observePackets = observed.all,
                    observePeerPackets = observed.peer,
                    stats = lastStats,
                    releaseExpected = releaseExpected,
                    observeComplete = observed.complete,
                    observeActualMs = observed.actualMs,
                    observeDrained = observed.drained,
                )
            log(
                "CAR-MIC: MIC_END mode=${profile.route.label} reason=$endReason setupAccepted=$setupAccepted " +
                    "setupUncertain=$setupUncertain releaseExpected=$releaseExpected remoteRelease=$release " +
                    "observeComplete=${observed.complete} observeMs=${observed.actualMs} " +
                    "observeDrained=${observed.drained} observePackets=${observed.all} " +
                    "observePeerPackets=${observed.peer}",
            )
            runCatching { onFinished(this) }
            runCatching { decoder?.close() }
        }
    }

    private fun receiveLoop(
        dataSocket: DatagramSocket,
        rtp: MicRtpDecoder,
        decoder: MicDecoder,
        sessionStartedAt: Long,
    ): String {
        val startedAt = nowMs()
        var firstValidAt: Long? = null
        var lastValidAt = startedAt
        val buffer = ByteArray(8192)
        while (true) {
            stopReason?.let { return it }
            if (!isValid()) return "session-invalid"
            val now = nowMs()
            if (now - sessionStartedAt >= maxDurationMs) return "max-duration"
            if (firstValidAt == null && now - startedAt >= firstPcmTimeoutMs) {
                return noValidPcmReason()
            }
            if (firstValidAt != null && now - lastValidAt >= idleTimeoutMs) {
                return if (authFailed > 0) "AUTH_FAILED" else "NO_RTP"
            }
            val datagram = DatagramPacket(buffer, buffer.size)
            val packet =
                try {
                    dataSocket.receive(datagram)
                    datagram
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    return stopReason ?: "socket-closed"
                }
            datagrams++
            if (!samePeer(packet.address, peerAddress)) {
                wrongSource++
                continue
            }
            val wire = buffer.copyOf(packet.length)
            val result = rtp.open(wire)
            val opened = result.opened
            if (opened == null) {
                when (result.error) {
                    MicRtpDecoder.Error.MALFORMED -> malformed++
                    MicRtpDecoder.Error.AUTH_FAILED -> authFailed++
                    MicRtpDecoder.Error.DUPLICATE -> duplicate++
                    MicRtpDecoder.Error.REORDERED -> reordered++
                    null -> Unit
                }
                continue
            }
            packets++
            authenticated++
            if (firstPacketMs < 0) firstPacketMs = nowMs() - startedAt
            val decoded =
                try {
                    decoder.decode(opened.payload)
                } catch (_: Exception) {
                    decodeErrors++
                    if (decodeErrors >= MAX_DECODE_ERRORS) return "DECODE_FAILED"
                    continue
                }
            decodedBytes += decoded.size
            if (decoded.isEmpty()) continue
            if (decoder.outputRateHz != adapterRateHz) {
                adapterRateHz = decoder.outputRateHz
                adapter = MicPcmAdapter(adapterRateHz, profile.channels)
            }
            val pcm16 = adapter?.convert(decoded) ?: continue
            if (pcm16.isEmpty()) continue
            var silent = true
            for (index in 0 until pcm16.size step 2) {
                val sample = (((pcm16[index + 1].toInt() and 0xFF) shl 8) or (pcm16[index].toInt() and 0xFF)).toShort().toInt()
                if (sample != 0) silent = false
                val magnitude = kotlin.math.abs(sample)
                if (magnitude > peak) peak = magnitude
                squareSum += sample.toDouble() * sample
            }
            decodedSamples += pcm16.size / 2
            if (silent) silentPackets++
            if (firstValidAt == null) {
                firstValidAt = now
                firstPcmMs = nowMs() - startedAt
                log(
                    "CAR-MIC: 首个有效 PCM mode=${profile.route.label} elapsedMs=$firstPcmMs " +
                        "bytes=${pcm16.size} rate=${decoder.outputRateHz}→16000 silent=$silent",
                )
            }
            lastValidAt = now
            if (!closed.get() && isValid() && stopReason == null) sink(pcm16)
        }
    }

    private fun noValidPcmReason(): String =
        when {
            authFailed > 0L -> "AUTH_FAILED"
            packets > 0L && decodeErrors > 0L -> "DECODE_FAILED"
            packets > 0L -> "NO_PCM"
            else -> "NO_RTP"
        }

    private fun observe(dataSocket: DatagramSocket?): ObserveResult {
        if (dataSocket == null || observeMs <= 0L) return ObserveResult(0, 0, 0, false, 0)
        val buffer = ByteArray(2048)
        var drained = 0L
        try {
            dataSocket.soTimeout = 1
            val drainDeadline = nowMs() + DRAIN_MAX_MS
            while (drained < DRAIN_MAX_PACKETS && nowMs() < drainDeadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    dataSocket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                drained++
            }
        } catch (_: Exception) {
            return ObserveResult(0, 0, 0, false, drained)
        }
        val start = nowMs()
        var all = 0L
        var peer = 0L
        while (true) {
            val remaining = observeMs - (nowMs() - start)
            if (remaining <= 0L) break
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                dataSocket.soTimeout = minOf(100L, remaining).coerceAtLeast(1L).toInt()
                dataSocket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                return ObserveResult(all, peer, nowMs() - start, complete = false, drained)
            }
            all++
            if (samePeer(packet.address, peerAddress)) peer++
        }
        val actual = nowMs() - start
        return ObserveResult(all, peer, actual, complete = actual >= observeMs, drained)
    }

    private fun statsSummary(rtp: MicRtpDecoder): String {
        val rms = if (decodedSamples == 0L) 0 else kotlin.math.sqrt(squareSum / decodedSamples).toInt()
        return "datagrams=$datagrams wrongSource=$wrongSource authenticated=$authenticated " +
            "malformed=$malformed authFailed=$authFailed duplicate=$duplicate reordered=$reordered " +
            "lost=${rtp.lostPackets} decodeErrors=$decodeErrors decodedBytes=$decodedBytes " +
            "samples=$decodedSamples silentPackets=$silentPackets peak=$peak rms=$rms " +
            "firstPacketMs=$firstPacketMs firstPcmMs=$firstPcmMs srcRate=$adapterRateHz dstRate=16000"
    }

    private fun openSocket(): DatagramSocket? =
        runCatching {
            val created = DatagramSocket(null)
            created.reuseAddress = true
            if (network != null) network.bindSocket(created)
            created.bind(InetSocketAddress(0))
            created.soTimeout = 100
            runCatching { created.receiveBufferSize = 256 * 1024 }
            created
        }.onFailure { log("CAR-MIC: UDP 绑定失败 reason=${it.javaClass.simpleName}") }.getOrNull()

    companion object {
        private const val MAX_DECODE_ERRORS = 8
        private const val DRAIN_MAX_PACKETS = 256L
        private const val DRAIN_MAX_MS = 100L

        internal fun samePeer(
            remote: InetAddress,
            peer: InetAddress,
        ): Boolean = normalized(remote) == normalized(peer)

        private fun normalized(address: InetAddress): String {
            val bytes = address.address
            if (address is Inet6Address && bytes.size == 16) {
                val mapped =
                    bytes.copyOfRange(0, 10).all { it == 0.toByte() } &&
                        bytes[10] == 0xFF.toByte() &&
                        bytes[11] == 0xFF.toByte()
                if (mapped) {
                    val v4 = bytes.copyOfRange(12, 16)
                    return "v4:" + v4.joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                return "v6:" + bytes.joinToString("") { "%02x".format(it) }
            }
            if (address is Inet4Address && bytes.size == 4) {
                return "v4:" + bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
            }
            return "addr:" + bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
