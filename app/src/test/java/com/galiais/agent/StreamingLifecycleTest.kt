package com.galiais.agent

import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.appendStreamingText
import com.galiais.agent.engine.claudeStreamBoundaryMatches
import com.galiais.agent.engine.codexHistoryItemIsStreaming
import com.galiais.agent.engine.finishStreaming
import com.galiais.agent.ui.STREAM_FINISH_DURATION_MS
import com.galiais.agent.ui.finishingRevealStep
import com.galiais.agent.ui.initialStreamReveal
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class StreamingLifecycleTest {
    @Test
    fun codexResumeKeepsOnlyTheUnfinishedTailLive() {
        for (kind in listOf("agentMessage", "reasoning", "plan")) {
            val item = JSONObject().put("type", kind).put("text", "Already received text")
            assertTrue(codexHistoryItemIsStreaming("inProgress", item, true))
            assertFalse(codexHistoryItemIsStreaming("inProgress", item, false))
            assertFalse(codexHistoryItemIsStreaming("completed", item, true))
            item.put("completedAtMs", 10L)
            assertFalse(codexHistoryItemIsStreaming("inProgress", item, true))
        }
        assertFalse(codexHistoryItemIsStreaming("inProgress", JSONObject().put("type", "agentMessage").put("status", "completed"), true))
    }
    @Test
    fun claudeClosesIndividualBlocksBeforeTheMessageOrTurnEnds() {
        val thought = TimelineItem.Reasoning("msg:0", "thinking", true, startedAtMs = 10L)
        val reply = TimelineItem.AgentMessage("msg:1", "reply", true)
        val unrelated = TimelineItem.AgentMessage("msg-other:1", "other", true)
        fun boundary(items: List<TimelineItem>, event: String, index: Int, now: Long) = items.map {
            if (claudeStreamBoundaryMatches(it.id, "msg", event, index)) it.finishStreaming(now) else it
        }
        val blockStopped = boundary(listOf(thought, reply, unrelated), "content_block_stop", 0, 30L)
        assertFalse((blockStopped[0] as TimelineItem.Reasoning).streaming)
        assertEquals(20L, (blockStopped[0] as TimelineItem.Reasoning).durationMs)
        assertTrue((blockStopped[1] as TimelineItem.AgentMessage).streaming)
        // A tool block starts without a text stop event: prior text must still settle.
        val toolStarted = boundary(blockStopped, "content_block_start", 2, 40L)
        assertFalse((toolStarted[1] as TimelineItem.AgentMessage).streaming)
        assertSame(unrelated, toolStarted[2])
        val messageStopped = boundary(toolStarted, "message_stop", -1, 50L)
        assertEquals(30L, (messageStopped[0] as TimelineItem.Reasoning).completedAtMs)
        assertSame(unrelated, messageStopped[2])
    }

    @Test
    fun completedCodexReasoningAndRepliesAcceptTailDataWithoutRestartingAnimations() {
        val liveThought = TimelineItem.Reasoning("reason", "", true, mapOf(0 to "First"), 10L)
        val thought = liveThought.finishStreaming(30L).appendStreamingText(" tail", summaryIndex = 0) as TimelineItem.Reasoning
        assertEquals("First tail", thought.summaryText)
        assertFalse(thought.streaming)
        assertEquals(30L, thought.completedAtMs)
        val reply = TimelineItem.AgentMessage("reply", "Hello", true).finishStreaming(30L)
            .appendStreamingText(" world") as TimelineItem.AgentMessage
        assertEquals("Hello world", reply.text)
        assertFalse(reply.streaming)
        assertTrue((liveThought.appendStreamingText(" live", 1) as TimelineItem.Reasoning).streaming)
    }

    @Test
    fun finishingIsIdempotentAndPreservesContentAcrossAllThreeAgents() {
        for (agent in listOf("codex", "claude", "antigravity")) {
            val items = listOf(
                TimelineItem.AgentMessage("$agent-message", "Partial answer", true),
                TimelineItem.Reasoning("$agent-thought", "Partial thought", true, startedAtMs = 1L),
                TimelineItem.Plan("$agent-plan", "Plan", streaming = true),
                TimelineItem.UserMessage("$agent-user", "Question"),
            )
            val stopped = items.map { it.finishStreaming(10L) }
            assertEquals("Partial answer", (stopped[0] as TimelineItem.AgentMessage).text)
            assertFalse((stopped[0] as TimelineItem.AgentMessage).streaming)
            assertFalse((stopped[1] as TimelineItem.Reasoning).streaming)
            assertFalse((stopped[2] as TimelineItem.Plan).streaming)
            assertSame(items[3], stopped[3])
            stopped.forEach { assertSame(it, it.finishStreaming(20L)) }
        }
    }

    @Test
    fun completedHistoryNeverReplaysFromAStaleVirtualChunkOffset() {
        val text = "Completed 😀 answer"
        assertEquals(text.length, initialStreamReveal(text, false, 1204, 1200))
        assertEquals(text.length, initialStreamReveal(text, false, 0, 1200))
        assertEquals(4, initialStreamReveal(text, true, 1204, 1200))
        assertEquals(0, initialStreamReveal(text, true, 300, 1200))
    }

    @Test
    fun remainingTextFinishesWithinTheDeadlineAtAnyRefreshRate() {
        for (frame in listOf(8.33f, 16.67f, 33.33f)) {
            for (size in listOf(1, 80, 10_000, 100_000)) {
                var remaining = size
                var elapsed = 0f
                while (remaining > 0 && elapsed <= STREAM_FINISH_DURATION_MS + frame) {
                    remaining -= finishingRevealStep(remaining, frame, elapsed)
                    elapsed += frame
                }
                assertEquals("backlog=$size frame=$frame", 0, remaining)
            }
        }
        assertEquals(1000, finishingRevealStep(1000, 1000f, 1000f))
    }
}
