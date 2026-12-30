package com.mcarplay.app.carmic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicConsentTest {
    private var stored: String? = null
    private val consent = MicConsent({ stored }, { stored = it })
    private val tasks = mutableListOf<() -> Unit>()
    private var current = true
    private var attempts = 0

    private fun projection(car: String = "a") =
        requireNotNull(
            consent.projection(car, { tasks += it }, { current }) {
                attempts++
                true
            },
        )

    private fun dispatch() {
        tasks.single().invoke()
        tasks.clear()
    }

    @Test
    fun defaultsOffAndOnlyPersistsAnExplicitSuccessfulChoice() {
        assertFalse(consent.remembered)
        assertFalse(consent.confirm(null, true) { error("missing receiver") })
        assertFalse(consent.confirm("a", true) { false })
        assertTrue(consent.confirm("a", false) { true })
        assertNull(stored)
        projection().apply {
            videoReady()
            audioSettled()
        }
        dispatch()
        assertEquals(0, attempts)
        assertTrue(consent.confirm("a", true) { true })
        assertEquals("a", stored)
        assertTrue(consent.confirm("a", false) { true })
        assertFalse(consent.remembered)
    }

    @Test
    fun autoStandbyWaitsForBothEventsOncePerConnectionInEitherOrder() {
        stored = "a"
        projection().apply {
            audioSettled()
            audioSettled()
            assertTrue(tasks.isEmpty())
            videoReady()
            dispatch()
            videoReady()
            audioSettled()
            assertTrue(tasks.isEmpty())
        }
        assertEquals(1, attempts)
        projection().apply {
            videoReady()
            assertTrue(tasks.isEmpty())
            audioSettled()
        }
        dispatch()
        assertEquals(2, attempts)
        assertTrue(consent.disable())
        assertNull(stored)
    }

    @Test
    fun anotherCarAStaleSessionOrAnUnknownReceiverCannotInheritStandby() {
        stored = "a"
        assertTrue(consent.remembers("a"))
        assertFalse(consent.remembers("b"))
        assertFalse(consent.remembers(null))
        assertFalse(consent.remembers(""))
        assertNull(consent.projection(null, { error("unexpected task") }, { true }) { error("unknown receiver") })
        projection("b").apply {
            videoReady()
            audioSettled()
        }
        dispatch()
        assertFalse(consent.confirm("b", true) { false })
        assertTrue(consent.confirm("b", false) { true })
        assertFalse(consent.disable())
        assertEquals("a", stored)
        projection().apply {
            videoReady()
            audioSettled()
        }
        current = false
        dispatch()
        assertEquals(0, attempts)
        assertTrue(consent.confirm("b", true) { true })
        assertEquals("b", stored)
    }

    @Test
    fun openingConfirmationCancelsPendingAutoAndOnlyAnExplicitChoiceUpdatesThePreference() {
        stored = "a"
        projection().apply {
            videoReady()
            audioSettled()
        }
        consent.userAction()
        dispatch()
        assertEquals(0, attempts)
        assertEquals("a", stored)
        assertTrue(consent.confirm("a", false) { true })
        assertNull(stored)
        assertTrue(consent.confirm("b", true) { true })
        assertTrue(consent.disable())
        assertNull(stored)
    }

    @Test
    fun aUserActionOrForgettingCancelsQueuedStandbyEvenIfConsentIsGrantedAgain() {
        stored = "a"
        projection().apply {
            videoReady()
            consent.userAction()
            audioSettled()
        }
        dispatch()
        projection().apply {
            videoReady()
            audioSettled()
        }
        consent.forget()
        assertFalse(consent.remembered)
        assertTrue(consent.confirm("a", true) { true })
        dispatch()
        assertEquals(0, attempts)
    }
}
