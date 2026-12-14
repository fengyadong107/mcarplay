package com.mcarplay.app.util

import com.mcarplay.app.diagnostics.RotatingTextFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AsyncLogWriterTest {
    @get:Rule val folder = TemporaryFolder()

    @Test(timeout = 5_000)
    fun stalledDiskDoesNotBlockProducersAndExpiredReadsDoNotRunLater() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lines = mutableListOf<String>()
        AsyncLogWriter(capacity = 2).use { writer ->
            try {
                writer.append("active") {
                    entered.countDown()
                    release.await()
                    lines.add(it)
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                writer.append("second") { lines.add(it) }
                writer.append("third") { lines.add(it) }
                writer.append("overflow") { lines.add(it) }
                assertTrue(writer.storageStatus().contains("debugLogDropped=1"))
                assertNull(writer.readAfterPending(20) { lines.add("expired") })
                assertTrue(writer.storageStatus().contains("debugLogReadFailures=1"))
            } finally {
                release.countDown()
            }
            val saved = writer.readAfterPending { lines.map { it.substringAfter("] ") } }
            assertEquals(listOf("active", "second", "third"), saved)
        }
    }

    @Test
    fun failedWritesDoNotConsumeSequenceAndListenerFailuresDoNotStopTheQueue() {
        val events = mutableListOf<String>()
        val listener: (Long, String) -> Unit = { seq, line ->
            events.add("tap $seq ${line.substringAfter("] ")}")
            if (seq == 1L) error("listener failed")
        }
        AsyncLogWriter().use { writer ->
            writer.append("before tap") { events.add("initial") }
            writer.append("first", listener) { events.add("write first") }
            writer.append("broken", listener) { throw IOException("disk full") }
            writer.append("second", listener) { events.add("write second") }
            assertEquals(
                listOf("initial", "write first", "tap 1 first", "write second", "tap 2 second"),
                writer.readAfterPending { events.toList() },
            )
            assertEquals(2L, writer.lastSeq)
            assertEquals("debugLogDropped=0 debugLogWriteFailures=1 debugLogReadFailures=0", writer.storageStatus())
        }
    }

    @Test
    fun failedWriteReleasesCharacterBudgetAndReadFailureIsRecoverable() {
        AsyncLogWriter(maxPendingChars = 4).use { writer ->
            writer.append("large") { error("oversized message should be dropped") }
            writer.append("fail") { throw IOException() }
            assertNull(writer.readAfterPending<String> { throw IOException() })
            var last = ""
            writer.append("next") { last = it }
            assertEquals("next", writer.readAfterPending { last.substringAfter("] ") })
            assertEquals("debugLogDropped=1 debugLogWriteFailures=1 debugLogReadFailures=1", writer.storageStatus())
        }
    }

    @Test
    fun reportReadsQueuedWritesInOrderAcrossRotation() {
        val file = folder.newFile()
        val log = RotatingTextFile(file, 128)
        val lines = mutableListOf<String>()
        AsyncLogWriter().use { writer ->
            writer.append(DebugFileLog.SESSION_MARKER, write = log::append)
            repeat(4) { n ->
                writer.append("record-$n") {
                    log.append(it)
                    lines.add(it)
                }
            }
            val text = writer.readAfterPending { log.read(256) }.orEmpty()
            assertTrue(text.contains(DebugFileLog.SESSION_MARKER))
            assertFalse(file.readText().contains(DebugFileLog.SESSION_MARKER))
            assertEquals((0..3).map { "record-$it" }, lines.map { it.substringAfter("] ") })
            assertTrue(lines.all { it.matches(Regex("""\[\d{2}:\d{2}:\d{2}\.\d{3}] record-\d""")) })
            assertEquals(lines.joinToString("\n", "\n", "\n"), DebugFileLog.currentSessionSlice(text))
        }
    }
}
