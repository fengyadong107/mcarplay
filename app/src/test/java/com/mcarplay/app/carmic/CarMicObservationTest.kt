package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarMicObservationTest {
    private val logs = mutableListOf<String>()
    private val answers = CarMicObservations({ logs.add(it) }, elapsedMs = { 500L })

    @Test
    fun eachAnswerPersistsImmediatelyAndStaleDialogsCannotAlterNextQuestionOrRound() {
        answers.completed(7, CarMicExperiment.C_100, true, "voice-exit")
        assertEquals(500L, answers.pending!!.readyAtMs)
        assertFalse(answers.answer(8, 0, "matched"))
        assertFalse(answers.answer(7, 0, "free text"))
        assertEquals(1, logs.size)
        assertFalse(answers.answer(7, 0, "clipped"))
        assertTrue(logs.last().contains("round=7 mode=C_100 item=recognition result=clipped complete=false"))
        assertFalse(answers.answer(7, 0, "skipped"))
        val resumed = answers.pending!!
        assertEquals(1, resumed.nextIndex)
        assertEquals("reply", resumed.questions[resumed.nextIndex].key)
        assertTrue(answers.answer(resumed.round, resumed.nextIndex, "echo"))
        assertNull(answers.pending)
        assertFalse(answers.answer(7, 1, "echo"))
        assertTrue(logs.last().contains("item=reply result=echo complete=true"))
        assertEquals(3, logs.size)

        answers.completed(8, CarMicExperiment.A1, true, "phrase-complete")
        assertEquals(3_500L, answers.pending!!.readyAtMs)
        assertFalse(answers.answer(7, 0, "matched"))
        assertTrue(answers.answer(8, 0, "skipped"))
        assertNull(answers.pending)
        assertFalse(logs.any { it.contains("free text") || it.contains("今天天气") })
    }

    @Test
    fun captureOnlyAndUncertainReleaseNeverAskForRecognition() {
        answers.completed(1, CarMicExperiment.B0_100, true, "user-stop")
        val capture = answers.pending!!
        assertEquals("capture", capture.questions.single().key)
        assertTrue(answers.answer(1, 0, "quiet_then_speech"))
        answers.completed(2, CarMicExperiment.C_100, true, "voice-exit", releaseWarning = true)
        assertTrue(logs.last().contains("valid=false"))
        val warning = answers.pending!!
        assertTrue(warning.summary.contains("断开投屏"))
        assertEquals("interruption", warning.questions.single().key)
        assertFalse(answers.answer(2, 0, "matched"))
        assertTrue(answers.answer(2, 0, "still_listening"))
        answers.completed(3, CarMicExperiment.A1, false, "injection-incomplete")
        assertEquals(500L, answers.pending!!.readyAtMs)
        assertTrue(answers.answer(3, 0, "exited"))
    }

    @Test
    fun expiredAuthorizationRecordsOneMissedTriggerButLeavingPageClearsIt() {
        var now = 0L
        val gate = CarMicExperimentGate(buildSupported = { true }, clock = { now })
        val controller =
            CarMicExperimentController(
                log = { logs.add(it) },
                client = { null },
                sharedSecret = { null },
                network = { null },
                carLife = { null },
                loadWav = { null },
                onInputSetupAttempt = { error("no setup") },
                gate = gate,
            )
        assertTrue(controller.arm(CarMicExperiment.C_100))
        now = CarMicExperimentGate.TTL_MS
        controller.onVoiceCommand(CarLifeProtocol.MD_MIC_RECOGNITION)
        assertNull(gate.ticket())
        repeat(2) { controller.expireAuthorization() }
        val pending = controller.observations.pending!!
        assertEquals("interruption", pending.questions.single().key)
        assertEquals(1, logs.count { "reason=not-triggered" in it })
        assertFalse(controller.arm(CarMicExperiment.A1))
        assertTrue(controller.observations.answer(pending.round, 0, "no_ui"))
        assertTrue(controller.arm(CarMicExperiment.C_100))
        controller.stopAll("page-left")
        now += CarMicExperimentGate.TTL_MS
        controller.expireAuthorization()
        assertNull(controller.observations.pending)
    }
}
