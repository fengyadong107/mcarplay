package com.mcarplay.app.carmic

import com.mcarplay.app.carlife.CarLifeSessionLease
import com.mcarplay.app.carmic.MicFieldCheck.Answer
import com.mcarplay.app.carmic.MicFieldCheck.Page
import com.mcarplay.app.carmic.MicFieldCheck.Phase
import com.mcarplay.app.carmic.MicFieldCheck.State
import com.mcarplay.app.carmic.MicFieldCheck.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicFieldCheckTest {
    private val logs = mutableListOf<String>()
    private val check = MicFieldCheck { logs.add(it) }
    private val lease = CarLifeSessionLease()
    private val nextLease = CarLifeSessionLease()
    private val binding = "private-receiver-id"
    private val disabled = State(lease)
    private val enabled = State(lease, enabled = true)
    private val saved = State(lease, binding, remembered = true, enabled = true)
    private val returned = State(nextLease, binding, remembered = true, automatic = true, enabled = true)
    private val offline = State(null)

    @Test
    fun tenStepsLogEachResultImmediatelyThenSummarizeWithoutIdentityAndReset() {
        assertFalse(check.inProgress)
        val rounds =
            listOf(
                Triple(disabled, Answer.HINT_ONCE, "unauthorized result=hint_once"),
                Triple(enabled, Answer.OK, "screen_weather result=ok"),
                Triple(enabled, Answer.NO_REPLY, "screen_time result=no_reply"),
                Triple(enabled, Answer.NOT_RECOGNIZED, "screen_math result=not_recognized"),
                Triple(enabled, Answer.NO_UI, "wheel_short result=no_ui"),
                Triple(enabled, Answer.SKIPPED, "wheel_2s result=skipped"),
                Triple(enabled, Answer.OK, "wheel_4s result=ok"),
                Triple(disabled, Answer.STILL_CAPTURING, "screen_off result=still_capturing"),
                Triple(saved, Answer.OK, "screen_on result=ok"),
                Triple(returned, Answer.OK, "reconnect result=ok"),
            )
        rounds.forEachIndexed { index, (state, answer, expected) ->
            val page = check.resume()
            assertTrue(check.inProgress)
            assertEquals(Phase.ASK, check.phase(page, state))
            assertTrue(check.record(page, answer, index * 1_000L, state))
            assertEquals(if (index == rounds.lastIndex) 11 else index + 1, logs.size)
            assertEquals("CAR-MIC: MIC_CHECK step=${index + 1} item=$expected", logs[index])
            assertEquals(index != rounds.lastIndex, check.inProgress)
        }
        assertEquals(
            "CAR-MIC: MIC_CHECK event=finished completed=10 answered=9 skipped=1 unauthorized=hint_once " +
                "screen_weather=ok screen_time=no_reply screen_math=not_recognized wheel_short=no_ui " +
                "wheel_2s=skipped wheel_4s=ok screen_off=still_capturing screen_on=ok reconnect=ok",
            logs.last(),
        )
        assertFalse(logs.any { binding in it })
        val restart = check.resume()
        assertEquals(Step.UNAUTHORIZED, restart.step)
        assertTrue(check.record(restart, null, 10_000L, disabled))
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=0 answered=0 skipped=0", logs.last())
    }

    @Test
    fun resumedPageRejectsOldClicksAndDoubleTapCannotAnswerTheNextStep() {
        val old = check.resume()
        val first = check.resume()
        assertFalse(check.record(old, Answer.HINT_ONCE, 0L, disabled))
        assertFalse(check.record(first, Answer.OK, 0L, disabled))
        assertTrue(logs.isEmpty())
        assertTrue(check.record(first, Answer.NO_HINT, 0L, disabled))
        val next = check.resume()
        assertEquals(Step.SCREEN_WEATHER, next.step)
        assertFalse(check.record(next, Answer.NO_UI, 100L, enabled))
        assertFalse(check.record(first, Answer.NO_HINT, 1_000L, disabled))
        assertEquals(1, logs.size)
        assertTrue(check.record(next, null, 1_000L, enabled))
        assertFalse(check.inProgress)
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=1 answered=1 skipped=0 unauthorized=no_hint", logs.last())
        assertFalse(check.record(next, null, 2_000L, enabled))
        assertEquals(2, logs.size)
        assertEquals(Step.UNAUTHORIZED, check.resume().step)
    }

    @Test
    fun replacingControlsOnTheSamePageBlocksFeedbackForExactlyHalfASecond() {
        val page = check.resume()
        assertEquals(Phase.DISABLE, check.phase(page, enabled))
        assertEquals(Phase.ASK, check.phase(page, disabled))
        check.onControlsChanged(1_000L)
        assertFalse(check.canAct(page, 1_499L))
        assertFalse(check.record(page, Answer.HINT_ONCE, 1_499L, disabled))
        assertTrue(logs.isEmpty())
        assertTrue(check.canAct(page, 1_500L))
        assertTrue(check.record(page, Answer.HINT_ONCE, 1_500L, disabled))
    }

    @Test
    fun earlyEndCountsOnlyAcceptedAnswersAndSkipsAcrossResumeThenResets() {
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 0L, disabled))
        val paused = check.resume()
        assertFalse(check.record(paused, Answer.SKIPPED, 499L, enabled))
        val resumed = check.resume()
        assertEquals(Step.SCREEN_WEATHER, resumed.step)
        assertFalse(check.record(paused, Answer.SKIPPED, 500L, enabled))
        assertTrue(check.record(resumed, Answer.NO_REPLY, 500L, enabled))
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 1_000L, enabled))
        assertTrue(check.record(check.resume(), null, 1_500L, offline))
        assertEquals(4, logs.size)
        assertEquals(
            "CAR-MIC: MIC_CHECK event=ended completed=3 answered=1 skipped=2 " +
                "unauthorized=skipped screen_weather=no_reply screen_time=skipped",
            logs.last(),
        )

        assertTrue(check.record(check.resume(), Answer.SKIPPED, 2_000L, offline))
        assertTrue(check.record(check.resume(), null, 2_500L, offline))
        assertEquals("CAR-MIC: MIC_CHECK event=ended completed=1 answered=0 skipped=1 unauthorized=skipped", logs.last())
    }

    @Test
    fun promptRequiresNoAuthorizationAndScreenAndWheelRequireEnabledMic() {
        val prompt = check.resume()
        assertEquals(Phase.DISABLE, check.phase(prompt, enabled))
        assertFalse(check.record(prompt, Answer.HINT_ONCE, 0L, enabled))
        assertEquals(Phase.ASK, check.phase(prompt, disabled))
        assertEquals(
            listOf(Answer.HINT_ONCE, Answer.NO_HINT, Answer.HINT_REPEATED, Answer.STILL_CAPTURING),
            prompt.answers(Phase.ASK),
        )
        assertTrue(check.record(prompt, Answer.HINT_REPEATED, 0L, disabled))
        repeat(6) {
            val page = check.resume()
            val now = (it + 1) * 500L
            assertEquals(Phase.ENABLE, check.phase(page, disabled))
            assertEquals(listOf(Answer.ENABLE_FAILED), page.answers(Phase.ENABLE))
            assertFalse(check.record(page, Answer.OK, now, disabled))
            assertFalse(check.record(page, Answer.ENABLE_FAILED, now, enabled))
            assertTrue(check.record(page, Answer.OK, now, enabled))
        }
    }

    @Test
    fun lostAuthorizationAfterSpeakingPromptRemainsInterruptedAcrossResumeOnTheSameSession() {
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 0L, disabled))
        val page = check.resume()
        assertEquals(Phase.ASK, check.phase(page, enabled))
        assertEquals(Phase.INTERRUPTED, check.phase(page, disabled))
        assertFalse(check.record(page, Answer.OK, 500L, disabled))
        assertFalse(check.record(page, Answer.ENABLE_FAILED, 500L, disabled))
        val resumed = check.resume()
        assertEquals(Step.SCREEN_WEATHER, resumed.step)
        assertEquals(Phase.INTERRUPTED, check.phase(resumed, disabled))
        assertFalse(check.record(page, Answer.INTERRUPTED, 500L, disabled))
        assertTrue(check.record(resumed, Answer.INTERRUPTED, 500L, disabled))
        assertEquals("CAR-MIC: MIC_CHECK step=2 item=screen_weather result=interrupted", logs.last())
        assertEquals(Phase.ENABLE, check.phase(check.resume(), disabled))
    }

    @Test
    fun newSessionOnTheSameSpeakingStepNeedsAuthorizationInsteadOfInheritingAnInterruption() {
        assertTrue(check.record(check.resume(), Answer.SKIPPED, 0L, disabled))
        val page = check.resume()
        assertEquals(Phase.ASK, check.phase(page, enabled))
        val replacement = State(nextLease)
        assertEquals(Phase.ENABLE, check.phase(page, replacement))
        assertFalse(check.record(page, Answer.INTERRUPTED, 500L, replacement))
        assertTrue(check.record(page, Answer.ENABLE_FAILED, 500L, replacement))
    }

    @Test
    fun pendingStopWarningOrLostSessionBlocksFeedbackEvenOnAnAlreadyOpenPage() {
        val prompt = check.resume()
        val blocked =
            listOf(
                State(lease, stopping = true) to Phase.STOPPING,
                State(lease, warning = true) to Phase.WARNING,
                offline to Phase.OFFLINE,
            )
        blocked.forEach { (state, phase) ->
            assertEquals(phase, check.phase(prompt, state))
            assertTrue(prompt.answers(phase).isEmpty())
            assertFalse(check.record(prompt, Answer.HINT_ONCE, 0L, state))
        }
        assertTrue(logs.isEmpty())
        assertTrue(check.record(prompt, Answer.HINT_ONCE, 0L, disabled))
    }

    @Test
    fun switchedOffStepDistinguishesExpectedSilenceFromUnexpectedCaptureOrRecognition() {
        repeat(7) { assertTrue(check.record(check.resume(), Answer.SKIPPED, it * 1_000L, enabled)) }
        val off = check.resume()
        assertEquals(Step.SCREEN_OFF, off.step)
        assertEquals(Phase.DISABLE, check.phase(off, enabled))
        assertFalse(check.record(off, Answer.NOT_RECOGNIZED, 7_000L, enabled))
        assertEquals(
            listOf(Answer.NOT_RECOGNIZED, Answer.STILL_CAPTURING, Answer.STILL_RECOGNIZED, Answer.NO_UI),
            off.answers(check.phase(off, disabled)),
        )
        assertFalse(check.record(off, Answer.OK, 7_000L, disabled))
        assertTrue(check.record(off, Answer.NOT_RECOGNIZED, 7_000L, disabled))
        assertEquals("CAR-MIC: MIC_CHECK step=8 item=screen_off result=not_recognized", logs.last())
        val on = check.resume()
        assertEquals(Step.SCREEN_ON, on.step)
        assertEquals(Phase.ENABLE, check.phase(on, disabled))
        assertFalse(check.record(on, Answer.OK, 8_000L, disabled))
        assertFalse(check.record(on, Answer.STILL_RECOGNIZED, 8_000L, enabled))
        assertTrue(check.record(on, Answer.OK, 8_000L, enabled))
        assertEquals(Phase.NOT_SAVED, check.phase(check.resume(), enabled))
    }

    private fun MicFieldCheck.reconnectPage(
        state: State = saved,
        answer: Answer = Answer.OK,
    ): Page {
        repeat(8) { assertTrue(record(resume(), Answer.SKIPPED, it * 500L, disabled)) }
        val on = resume()
        assertEquals(Step.SCREEN_ON, on.step)
        assertTrue(record(on, answer, 4_000L, state))
        return resume().also { assertEquals(Step.RECONNECT, it.step) }
    }

    @Test
    fun reconnectNeedsAMatchingSavedIdentityAndEnabledOriginalSessionEvenIfMemoryExistsLater() {
        val invalid =
            listOf(
                State(lease, binding, enabled = true) to Answer.OK,
                State(lease, remembered = true, enabled = true) to Answer.OK,
                State(lease, " ", remembered = true, enabled = true) to Answer.OK,
                State(lease, binding, remembered = true) to Answer.ENABLE_FAILED,
                State(lease, binding, remembered = true) to Answer.SKIPPED,
                State(null, binding, remembered = true, enabled = true) to Answer.SKIPPED,
            )
        invalid.forEach { (original, answer) ->
            val run = MicFieldCheck {}
            val page = run.reconnectPage(original, answer)
            assertFalse(run.beginReconnect(page, saved))
            assertEquals(Phase.NOT_SAVED, run.phase(page, returned))
            assertFalse(run.record(page, Answer.OK, 4_500L, returned))
        }
    }

    @Test
    fun reconnectConfirmationResumesOnceOnANewSessionEvenIfScreenOnFeedbackWasSkipped() {
        val stale = check.reconnectPage(answer = Answer.SKIPPED)
        val page = check.resume()
        assertFalse(check.shouldResume(nextLease))
        assertFalse(check.beginReconnect(stale, saved))
        assertFalse(check.beginReconnect(page, offline))
        assertFalse(check.beginReconnect(page, returned))
        assertEquals(Phase.RECONNECT, check.phase(page, saved))
        assertTrue(check.beginReconnect(page, saved))
        assertFalse(check.beginReconnect(page, saved))
        assertFalse(check.shouldResume(lease))
        assertFalse(check.shouldResume(null))
        assertTrue(check.shouldResume(nextLease))
        val resumed = check.resume()
        assertEquals(Step.RECONNECT, resumed.step)
        assertFalse(check.shouldResume(nextLease))
        assertFalse(check.shouldResume(CarLifeSessionLease()))
        assertFalse(check.record(page, Answer.OK, 4_500L, returned))
        assertTrue(check.record(resumed, Answer.OK, 4_500L, returned))
        assertFalse(check.inProgress)
        assertEquals("CAR-MIC: MIC_CHECK step=10 item=reconnect result=ok", logs[9])
    }

    @Test
    fun sameSessionOrMissingConsentCannotCountAsAutomaticStandby() {
        val page = check.reconnectPage()
        val sameSession = State(lease, binding, remembered = true, automatic = true, enabled = true)
        assertEquals(Phase.RECONNECT, check.phase(page, sameSession))
        assertFalse(check.record(page, Answer.OK, 4_500L, sameSession))
        val forgotten = State(lease, binding, enabled = true)
        assertEquals(Phase.NOT_SAVED, check.phase(page, forgotten))
        assertFalse(check.beginReconnect(page, forgotten))
        val unsaved = State(nextLease, binding, automatic = true, enabled = true)
        assertEquals(Phase.NOT_SAVED, check.phase(page, unsaved))
        assertFalse(check.record(page, Answer.OK, 4_500L, unsaved))
        val forgottenWhileOffline = State(nextLease, binding)
        assertEquals(Phase.NOT_SAVED, check.phase(page, forgottenWhileOffline))
        assertFalse(check.record(page, Answer.NO_STANDBY, 4_500L, forgottenWhileOffline))
        assertFalse(check.record(page, Answer.OK, 4_500L, forgottenWhileOffline))
        assertEquals(9, logs.size)
        assertTrue(check.record(page, Answer.OK, 4_500L, returned))
    }

    @Test
    fun reconnectKeepsWrongOrUnknownCarNotReadyAndManualFeedbackSeparateFromSuccess() {
        val other = State(nextLease, "other-private-id", remembered = true, automatic = true, enabled = true)
        val unknown = State(nextLease, remembered = true, automatic = true, enabled = true)
        val waiting = State(nextLease, binding, remembered = true)
        val interrupted = State(nextLease, binding, remembered = true, automatic = true)
        val manual = State(nextLease, binding, remembered = true, enabled = true)
        val cases =
            listOf(
                Triple(other, Phase.UNVERIFIED, Answer.UNVERIFIED),
                Triple(unknown, Phase.UNVERIFIED, Answer.UNVERIFIED),
                Triple(waiting, Phase.WAIT_AUTO, Answer.NO_STANDBY),
                Triple(interrupted, Phase.INTERRUPTED, Answer.INTERRUPTED),
                Triple(manual, Phase.MANUAL, Answer.MANUAL),
            )
        cases.forEach { (state, phase, answer) ->
            val run = MicFieldCheck { logs.add(it) }
            val page = run.reconnectPage()
            assertEquals(phase, run.phase(page, state))
            assertEquals(listOf(answer), page.answers(phase))
            assertFalse(run.record(page, Answer.OK, 4_500L, state))
            if (answer != Answer.NO_STANDBY) assertFalse(run.record(page, Answer.NO_STANDBY, 4_500L, state))
            assertTrue(run.record(page, answer, 4_500L, state))
            assertFalse(run.inProgress)
            assertTrue(logs.last().endsWith(" reconnect=${answer.name.lowercase()}"))
        }
        assertFalse(logs.any { binding in it || "other-private-id" in it })
    }

    @Test
    fun offlineReconnectCanFailSkipOrEndEarlyWithoutReopeningOnALateConnection() {
        val cases =
            listOf(
                Answer.RECONNECT_FAILED to "event=finished completed=10 answered=2 skipped=8",
                Answer.SKIPPED to "event=finished completed=10 answered=1 skipped=9",
                null to "event=ended completed=9 answered=1 skipped=8",
            )
        cases.forEach { (answer, expected) ->
            val run = MicFieldCheck { logs.add(it) }
            val page = run.reconnectPage()
            assertTrue(run.beginReconnect(page, saved))
            assertEquals(Phase.OFFLINE, run.phase(page, offline))
            assertFalse(run.record(page, Answer.OK, 4_500L, offline))
            assertTrue(run.record(page, answer, 4_500L, offline))
            assertFalse(run.inProgress)
            assertFalse(run.shouldResume(nextLease))
            assertTrue(logs.last().startsWith("CAR-MIC: MIC_CHECK $expected "))
            assertEquals(answer != null, " reconnect=" in logs.last())
            assertFalse(binding in logs.last())

            repeat(9) { assertTrue(run.record(run.resume(), Answer.SKIPPED, 5_000L + it * 500L, offline)) }
            assertEquals(Phase.NOT_SAVED, run.phase(run.resume(), returned))
        }
    }
}
