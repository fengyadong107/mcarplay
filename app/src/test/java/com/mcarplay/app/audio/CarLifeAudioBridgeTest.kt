package com.mcarplay.app.audio

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class CarLifeAudioBridgeTest {
    @Test
    fun onlyMediaStopDiscardsUnfinishedMusicBeforeTheFirstAacFrame() {
        val next = ByteArray(AacLcEncoder.pcmBytes(2)) { 2 }
        val tail = ByteArray(next.size / 2) { 1 }
        for (kind in listOf(CarLifeProtocol.MEDIA_STOP, CarLifeProtocol.MEDIA_PAUSE)) {
            val frame =
                firstFrame { bridge ->
                    bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Pcm(tail, 48_000, 2))
                    bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(kind))
                    bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Pcm(next, 48_000, 2))
                }
            val expected = if (kind == CarLifeProtocol.MEDIA_STOP) next else tail + next.copyOf(tail.size)
            assertArrayEquals(expected, frame)
        }
    }

    @Test
    fun mediaStopSendsBufferedShortPromptWithoutAnyFurtherInputOrOldMusic() {
        val music = ByteArray(2960) { 1 }
        val prompt = ByteArray(1136) { 2 }
        val frame =
            firstFrame { bridge ->
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Pcm(music, 48_000, 2))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Pcm(prompt, 48_000, 2))
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(CarLifeProtocol.MEDIA_STOP))
            }
        assertArrayEquals(prompt.copyOf(AacLcEncoder.pcmBytes(2)), frame)
    }

    @Test
    fun monoPromptSpanningMediaStopRemainsContiguousUntilTtsEnd() {
        val frame =
            firstFrame { bridge ->
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Pcm(ByteArray(2960) { 1 }, 48_000, 2))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Pcm(ByteArray(256) { 2 }, 48_000, 1))
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(CarLifeProtocol.MEDIA_STOP))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Pcm(ByteArray(312) { 3 }, 48_000, 1))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Stop(CarLifeProtocol.NAVI_TTS_END))
            }
        assertArrayEquals((ByteArray(512) { 2 } + ByteArray(624) { 3 }).copyOf(AacLcEncoder.pcmBytes(2)), frame)
    }

    @Test
    fun shortMonoPromptAfterMediaStopIsSentAtTtsEndWithoutNewMusic() {
        val frame =
            firstFrame { bridge ->
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Pcm(ByteArray(2960) { 1 }, 48_000, 2))
                bridge.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(CarLifeProtocol.MEDIA_STOP))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Pcm(ByteArray(568) { 2 }, 48_000, 1))
                bridge.submit(CarLifeChannel.TTS, CarLifeAudioEvent.Stop(CarLifeProtocol.NAVI_TTS_END))
            }
        assertArrayEquals(ByteArray(1136) { 2 }.copyOf(AacLcEncoder.pcmBytes(2)), frame)
    }

    private fun firstFrame(submit: (CarLifeAudioBridge) -> Unit): ByteArray {
        val result = CompletableFuture<ByteArray>()
        val encoder =
            object : AacEncoder {
                override val inputDrops = 0L

                override fun start() = true

                override fun encode(
                    pcm: ByteArray,
                    size: Int,
                ): List<ByteArray> {
                    result.complete(pcm.copyOf(size))
                    return emptyList()
                }

                override fun stop() = Unit
            }
        val sender = AudioSender("127.0.0.1", 5000, ByteArray(32), {}, codec = AudioCodec.AAC_LC)
        val bridge = CarLifeAudioBridge(sender, 48_000) {}
        try {
            assertTrue(sender.startStream(null) { encoder })
            assertTrue(bridge.start())
            submit(bridge)
            return result.get(2, TimeUnit.SECONDS)
        } finally {
            bridge.stop()
            sender.stop()
        }
    }
}
