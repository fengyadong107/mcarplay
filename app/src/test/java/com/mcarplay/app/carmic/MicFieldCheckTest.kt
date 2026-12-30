package com.mcarplay.app.carmic

import com.mcarplay.app.carmic.MicFieldCheck.Answer
import com.mcarplay.app.carmic.MicFieldCheck.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicFieldCheckTest {
    private val logs = mutableListOf<String>()
    private val check = MicFieldCheck { logs.add(it) }

    @Test
    fun eightStepsWriteEachManualResultImmediatelyAndResetAfterTheLast() {
        assertFalse(check.inProgress)
        val rounds =
            listOf(
                Answer.OK to "screen_weather result=ok",
                Answer.NO_REPLY to "screen_time result=no_reply",
                Answer.NOT_RECOGNIZED to "screen_math result=not_recognized",
                Answer.NO_UI to "wheel_short result=no_ui",
                Answer.SKIPPED to "wheel_2s result=skipped",
                Answer.OK to "wheel_4s result=ok",
                Answer.STILL_CAPTURING to "screen_off result=still_capturing",
                Answer.OK to "screen_on result=ok",
            )
        rounds.forEachIndexed { index, (answer, expected) ->
            val page = check.resume()
            assertTrue(check.inProgress)
            assertTrue(check.record(page, answer, index * 1_000L))
            assertEquals(index + 1, logs.size)
            assertEquals("CAR-MIC: MIC_CHECK step=${index + 1} item=$expected", logs.last())
            assertEquals(index != rounds.lastIndex, check.inProgress)
        }
        val restart = check.resume()
        assertEquals(Step.SCREEN_WEATHER, restart.step)
        assertTrue(check.record(restart, null, 8_000L))
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=0 answered=0 skipped=0", logs.last())
    }

    @Test
    fun resumedPageRejectsOldClicksAndDoubleTapCannotAnswerTheNextStep() {
        val old = check.resume()
        val first = check.resume()
        assertFalse(check.record(old, Answer.OK, 0L))
        assertFalse(check.record(first, Answer.STILL_CAPTURING, 0L))
        assertTrue(logs.isEmpty())
        assertTrue(check.record(first, Answer.NO_UI, 0L))
        val next = check.resume()
        assertEquals(Step.SCREEN_TIME, next.step)
        assertFalse(check.record(next, Answer.NO_UI, 100L))
        assertFalse(check.record(first, Answer.OK, 1_000L))
        assertEquals(1, logs.size)
        assertTrue(check.record(next, null, 1_000L))
        assertFalse(check.inProgress)
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=1 answered=1 skipped=0", logs.last())
        assertFalse(check.record(next, null, 2_000L))
        assertEquals(2, logs.size)
        assertEquals(Step.SCREEN_WEATHER, check.resume().step)
    }

    @Test
    fun earlyEndCountsOnlyAcceptedAnswersAndSkipsAcrossResumeThenResets() {
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 0L))
        val paused = check.resume()
        assertFalse(check.record(paused, Answer.SKIPPED, 499L))
        val resumed = check.resume()
        assertEquals(Step.SCREEN_TIME, resumed.step)
        assertFalse(check.record(paused, Answer.SKIPPED, 500L))
        assertTrue(check.record(resumed, Answer.NO_REPLY, 500L))
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 1_000L))
        assertTrue(check.record(check.resume(), null, 1_500L))
        assertEquals(4, logs.size)
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=3 answered=1 skipped=2", logs.last())

        assertTrue(check.record(check.resume(), Answer.SKIPPED, 2_000L))
        assertTrue(check.record(check.resume(), null, 2_500L))
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=1 answered=0 skipped=1", logs.last())
    }

    @Test
    fun switchedOffStepDistinguishesExpectedSilenceFromUnexpectedCaptureOrRecognition() {
        repeat(6) { assertTrue(check.record(check.resume(), Answer.SKIPPED, it * 1_000L)) }
        val off = check.resume()
        assertEquals(Step.SCREEN_OFF, off.step)
        assertTrue(Answer.STILL_CAPTURING in off.answers)
        assertTrue(Answer.STILL_RECOGNIZED in off.answers)
        assertFalse(check.record(off, Answer.OK, 6_000L))
        assertTrue(check.record(off, Answer.NOT_RECOGNIZED, 6_000L))
        assertEquals("CAR-MIC: MIC_CHECK step=7 item=screen_off result=not_recognized", logs.last())
        val on = check.resume()
        assertEquals(Step.SCREEN_ON, on.step)
        assertFalse(check.record(on, Answer.STILL_RECOGNIZED, 7_000L))
        assertTrue(check.record(on, Answer.OK, 7_000L))
        assertFalse(check.inProgress)
    }
}
