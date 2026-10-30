package dev.egarcia.harness.agent

import dev.egarcia.harness.diag.GuideRecorder
import dev.egarcia.harness.diag.RunRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideRunStateTest {
    @Test
    fun linesTellTheStoryOfASession() {
        val s = GuideRunState().begin("check recalls")
            .withStep(GuideStep(1, "e1", null, "Tap Search", "It opens the lookup"))
            .finished(AgentResult.Done("You found it", 2))
        assertTrue(s.running)
        assertEquals(listOf(LineKind.USER, LineKind.QUESTION, LineKind.RESULT), s.lines.map { it.kind })
        assertEquals("Step 1: Tap Search\nIt opens the lookup", s.lines[1].text)
        assertEquals("You found it", s.lines[2].text)
    }

    @Test
    fun stepWithoutWhyHasNoTrailingLine() {
        val s = GuideRunState().begin("t").withStep(GuideStep(1, null, null, "Swipe up", null))
        assertEquals("Step 1: Swipe up", s.lines.last().text)
    }

    @Test
    fun beginKeepsEarlierLinesAndResetsResult() {
        val first = GuideRunState().begin("a").finished(AgentResult.Stopped("stuck", 3))
        val second = first.begin("b")
        assertNull(second.result)
        assertEquals(3, second.lines.size)
        assertEquals(LineKind.ERROR, first.lines.last().kind)
    }

    @Test
    fun recorderEmitsOneGuideRecordAndKeepsTaskTextOnlyWhenDetailed() {
        val out = mutableListOf<RunRecord>()
        var now = 1_000L
        val plain = GuideRecorder("r1", 12, null, null, { out += it }, { now })
        plain.onStep(); plain.onStep(); now += 4_000
        plain.finish(AgentResult.Done("secret summary", 2))
        plain.finish(AgentResult.Done("again", 2)) // second finish ignored
        assertEquals(1, out.size)
        with(out.single()) {
            assertEquals("guide", mode); assertEquals("done", result); assertEquals(4_000L, durationMs)
            assertFalse(detailed); assertNull(task); assertNull(summary)
        }
        val detailed = GuideRecorder("r2", 5, "check recalls", null, { out += it }, { now })
        detailed.aborted("stopped_by_user")
        with(out.last()) { assertEquals("stopped", result); assertEquals("check recalls", task); assertEquals("stopped_by_user", reason) }
    }
}
