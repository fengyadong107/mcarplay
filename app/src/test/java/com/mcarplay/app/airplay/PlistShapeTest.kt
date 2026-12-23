package com.mcarplay.app.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlistShapeTest {
    @Test
    fun describesStructureWithoutContent() {
        val command =
            linkedMapOf(
                "params" to linkedMapOf("data" to ByteArray(42), "name" to "Passat", "uuid" to 2L, "on" to true),
                "list" to listOf(1L, 2L),
            )
        assertEquals("{params={data=data(42B), name=str(6), uuid=2, on=true}, list=[1, 2]}", PlistShape.describe(command))
    }

    @Test
    fun changeModesShapeKeepsSpeechModeAndResourceNumbers() {
        val params =
            linkedMapOf(
                "resources" to listOf(linkedMapOf("resourceID" to 1L, "transferType" to 3L, "takeConstraint" to 500L)),
                "appStates" to listOf(linkedMapOf("appStateID" to 1L, "entity" to 2L, "speechMode" to 1L)),
            )
        val line = PlistShape.describe(params)
        assertTrue(line, line.contains("speechMode=1"))
        assertTrue(line, line.contains("transferType=3"))
        assertTrue(line, line.contains("entity=2"))
    }

    @Test
    fun longListsAndDeepNestingAreSummarised() {
        assertEquals("list(20)", PlistShape.describe(List(20) { it.toLong() }))
        val deep = mapOf("a" to mapOf("b" to mapOf("c" to mapOf("d" to mapOf("e" to 1L)))))
        assertEquals("{a={b={c={d=dict(1)}}}}", PlistShape.describe(deep))
    }
}
