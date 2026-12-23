package com.mcarplay.app.carlife

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeVoiceObserverTest {
    @Test
    fun logsEveryVoiceCommandAndSummarisesOrderingIntervals() {
        val observer = CarLifeVoiceObserver()
        val wake = observer.onCommand(CarLifeProtocol.MD_MIC_WAKEUP, ByteArray(0), 10)
        assertTrue(wake, wake.contains("kind=0x10022"))
        assertTrue(wake, wake.contains("withoutRecognition=true"))
        val start = observer.onCommand(CarLifeProtocol.MD_MIC_RECOGNITION, ByteArray(0), 100)
        assertTrue(start, start.contains("kind=0x10024"))
        val prepare = observer.onCommand(CarLifeProtocol.MD_MIC_PREPARE, ByteArray(0), 102)
        assertTrue(prepare, prepare.contains("sinceRecognitionMs=2"))
        val repeat = observer.onCommand(CarLifeProtocol.MD_MIC_RECOGNITION, ByteArray(0), 105)
        assertTrue(repeat, repeat.contains("第2次") && repeat.contains("sinceRecognitionMs=5"))
        val modules =
            observer.onCommand(
                CarLifeProtocol.MD_MODULE_STATUS,
                CarLifeProtocol.pbInt(1, 3) +
                    CarLifeProtocol.pbBytes(2, CarLifeProtocol.pbInt(1, 4) + CarLifeProtocol.pbInt(2, 1)) +
                    CarLifeProtocol.pbBytes(2, CarLifeProtocol.pbInt(1, 4) + CarLifeProtocol.pbInt(2, 1)) +
                    CarLifeProtocol.pbBytes(2, CarLifeProtocol.pbInt(1, 6) + CarLifeProtocol.pbInt(2, 0)),
                120,
            )
        assertTrue(modules, modules.contains("modules=[4(语音)=1×2, 6(麦克风)=0×1]"))
        val wakeAfter = observer.onCommand(CarLifeProtocol.MD_MIC_WAKEUP, ByteArray(0), 3_507)
        assertTrue(wakeAfter, wakeAfter.contains("sinceRecognitionMs=3402"))
        val media = observer.onMediaInit(3_512)
        assertTrue(media.orEmpty(), media.orEmpty().contains("sinceRecognitionMs=3407"))
        assertNull(observer.onMediaInit(4_000))
        val summary = observer.summary()
        assertTrue(summary, summary.contains("0x10024=2"))
        assertTrue(summary, summary.contains("0x10071=1"))
        assertTrue(summary, summary.contains("0x10022=2"))
        assertTrue(summary, summary.contains("0x10026=1"))
        assertTrue(summary, summary.contains("wakeupWithoutRecognition=1"))
        assertTrue(summary, summary.contains("recToPrepareMs=2"))
        assertTrue(summary, summary.contains("recToWakeupMs=3402"))
        assertTrue(summary, summary.contains("recToMediaInitMs=3407"))
    }

    @Test
    fun summaryRecordsZeroRecognitionAndVoiceChannelFrames() {
        val observer = CarLifeVoiceObserver()
        observer.onCommand(CarLifeProtocol.MD_MIC_WAKEUP, ByteArray(0), 5)
        observer.onCommand(CarLifeProtocol.MD_MIC_WAKEUP, ByteArray(0), 10)
        observer.onCommand(CarLifeProtocol.MD_MIC_PREPARE, ByteArray(0), 20)
        val first = observer.onVoiceFrame(CarLifeProtocol.VR_AUDIO_MIC_DATA, 32, 30)
        assertTrue(first.orEmpty(), first.orEmpty().contains("kind=0x58001"))
        assertNull(observer.onVoiceFrame(CarLifeProtocol.VR_AUDIO_MIC_DATA, 32, 31))
        val interrupt = observer.onVoiceFrame(CarLifeProtocol.VR_AUDIO_INTERRUPT, 0, 40)
        assertTrue(interrupt.orEmpty(), interrupt.orEmpty().contains("len=0"))
        val summary = observer.summary()
        assertTrue(summary, summary.contains("0x10024=0"))
        assertTrue(summary, summary.contains("0x10022=2"))
        assertTrue(summary, summary.contains("prepareBeforeRecognition=1"))
        assertTrue(summary, summary.contains("wakeupWithoutRecognition=2"))
        assertTrue(summary, summary.contains("0x58001=2"))
        assertTrue(summary, summary.contains("0x50006=1(empty=1)"))
    }
}
