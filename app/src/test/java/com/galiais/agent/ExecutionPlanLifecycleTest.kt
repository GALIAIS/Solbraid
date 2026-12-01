package com.galiais.agent

import com.galiais.agent.engine.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ExecutionPlanLifecycleTest {
    private val engines = listOf(EngineKind.CODEX, EngineKind.CLAUDE, EngineKind.of("antigravity"))
    private val active = listOf(PlanStep("Inspect", "completed"), PlanStep("Verify", "in_progress"))
    private val done = active.map { it.copy(status = "completed") }
    private fun state(engine: EngineKind) = ConversationState(
        ConversationSummary(ConversationKey(engine, "thread"), "Title", "", null, 0),
        items = listOf(TimelineItem.UserMessage("u", "Task")), loaded = true, running = true,
        plan = active, planExplanation = "Check the change",
    )
    private fun ConversationState.output() = (items.first() as TimelineItem.UserMessage).executionPlan

    @Test fun completedPlansBecomeOneTurnOutputBeforeTheFinalAnswer() {
        for (engine in engines) {
            val running = state(engine)
            assertTrue(running.hasLiveExecutionPlan)
            assertNull(running.output())
            val complete = running.copy(plan = done).finalizeExecutionPlan(running)
            assertFalse(complete.hasLiveExecutionPlan)
            assertEquals(done, complete.output()?.steps)
            val stopped = complete.copy(running = false).finalizeExecutionPlan(complete)
            assertSame(complete.output(), stopped.output())
            assertSame(stopped, stopped.finalizeExecutionPlan(stopped))
        }
    }

    @Test fun stopAndFailurePreserveActualStatusesAndRemoveTheDock() {
        val running = state(EngineKind.CODEX)
        val stopped = running.copy(running = false, plan = emptyList()).finalizeExecutionPlan(running)
        assertFalse(stopped.hasLiveExecutionPlan)
        assertEquals(active, stopped.output()?.steps)
        val failed = running.copy(plan = listOf(PlanStep("Inspect", "failed"), PlanStep("Verify", "skipped")))
            .finalizeExecutionPlan(running)
        assertFalse(failed.hasLiveExecutionPlan)
        assertEquals(listOf("failed", "skipped"), failed.output()?.steps?.map { it.status })
    }

    @Test fun nextTurnDoesNotInheritOrOverwriteThePreviousOutput() {
        val running = state(EngineKind.CLAUDE)
        val complete = running.copy(plan = done, running = false).finalizeExecutionPlan(running)
        val submitted = complete.copy(items = complete.items + TimelineItem.UserMessage("next", "Next task"))
            .finalizeExecutionPlan(complete)
        val next = submitted.copy(running = true).finalizeExecutionPlan(submitted)
        assertFalse(next.hasLiveExecutionPlan)
        assertTrue(next.plan.isEmpty())
        assertEquals(done, next.output()?.steps)
        assertNull((next.items.last() as TimelineItem.UserMessage).executionPlan)
        val newPlan = next.copy(plan = active).finalizeExecutionPlan(next)
        assertTrue(newPlan.hasLiveExecutionPlan)
        assertEquals(done, newPlan.output()?.steps)
    }

    @Test fun explicitClearDoesNotManufactureACompletedOutput() {
        val running = state(EngineKind.CODEX)
        val cleared = running.copy(plan = emptyList()).finalizeExecutionPlan(running)
        assertFalse(cleared.hasLiveExecutionPlan)
        assertNull(cleared.output())
    }

    @Test fun finalSnapshotsSurviveRestartAndRemainScopedToTheirConversationAndTurn() {
        val directory = Files.createTempDirectory("execution-plans-").toFile()
        try {
            for (engine in engines) {
                val running = state(engine)
                val complete = running.copy(plan = done).finalizeExecutionPlan(running)
                val user = complete.items.first() as TimelineItem.UserMessage
                val key = running.summary.key
                ExecutionPlanStore(directory).save(key, user)
                val store = ExecutionPlanStore(directory)
                val restored = store.restore(key, user.copy(executionPlan = null))
                assertEquals(user, restored)
                assertNull(store.restore(key.copy(id = "other"), user.copy(executionPlan = null)).executionPlan)
                assertNull(store.restore(key, user.copy(id = "other", executionPlan = null)).executionPlan)
                val history = complete.copy(running = false, items = listOf(restored), plan = active)
                    .finalizeExecutionPlan(state(engine).copy(loaded = false, running = false, items = emptyList(), plan = emptyList()))
                assertEquals(done, history.output()?.steps)
                store.delete(key)
                assertNull(store.restore(key, user.copy(executionPlan = null)).executionPlan)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun providerReloadAndAcknowledgementKeepLocalExecutionOutput() {
        val running = state(EngineKind.CODEX)
        val complete = running.copy(plan = done, running = false).finalizeExecutionPlan(running)
        val echo = TimelineItem.UserMessage("u", "Task")
        val restored = complete.mergeHistoryItems(complete, listOf(echo)).single() as TimelineItem.UserMessage
        assertEquals(done, restored.executionPlan?.steps)
        val reloaded = complete.copy(items = listOf(restored), plan = active)
            .finalizeExecutionPlan(complete, restoringHistory = true)
        assertEquals(done, reloaded.output()?.steps)
        assertFalse(reloaded.hasLiveExecutionPlan)
    }
}
