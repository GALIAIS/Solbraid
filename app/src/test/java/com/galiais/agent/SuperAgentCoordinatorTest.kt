package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SuperAgentCoordinatorTest {
    private class Host : SuperAgentHost {
        override val settingsState = MutableStateFlow(SettingsState(trustedProjects = setOf("/repo"), maxParallelWorkers = 2))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override var hubAvailable = true
        val saved = linkedMapOf<String, JSONObject>()
        val calls = mutableListOf<String>()
        val created = mutableListOf<Pair<ConversationKey, CreateOptions>>()
        val runs = linkedMapOf<ConversationKey, CompletableDeferred<String>>()
        var preparation: CompletableDeferred<Unit>? = null
        var diffGate: CompletableDeferred<Unit>? = null
        var preparing = 0
        var maxPreparing = 0
        var failDelete = false
        var failEffort = false
        var failDiff = false
        var mergeOk = true
        var cleanupPending = false
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method
            return when (method) {
                "tickets/list" -> jsonOf("tickets" to JSONArray(saved.values.toList()))
                "tickets/save" -> { val t = params.getJSONObject("ticket"); saved[t.getString("id")] = t; jsonOf("ok" to true) }
                "tickets/delete" -> { if (failDelete) error("disk failure"); saved.remove(params.getString("ticketId")); jsonOf("ok" to true) }
                "worktree/prepare" -> {
                    preparing++; maxPreparing = maxOf(maxPreparing, preparing)
                    try {
                        preparation?.await()
                        val id = params.getString("ticketId")
                        jsonOf("isolated" to true, "repoRoot" to "/repo", "worktreePath" to "/managed/$id",
                            "targetCwd" to "/managed/$id", "branch" to "ticket-$id", "baseBranch" to "main", "baseCommit" to "base")
                    } finally { preparing-- }
                }
                "worktree/diff", "workspace/diff" -> {
                    diffGate?.await()
                    if (failDiff) error("diff unavailable")
                    jsonOf("diff" to "@@ -1 +1 @@\n-old\n+new\n", "files" to JSONArray(listOf("file.txt")), "added" to 1, "removed" to 1)
                }
                "worktree/merge" -> jsonOf("ok" to mergeOk, "cleanupPending" to cleanupPending, "message" to if (mergeOk) "merged" else "conflict")
                "worktree/discard" -> jsonOf("ok" to true)
                else -> error("Unexpected RPC $method")
            }
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey {
            val key = ConversationKey(engine, "child-${created.size}")
            created += key to options
            conversations.value += key to ConversationState(ConversationSummary(key, "", "", cwd, 0), loaded = true)
            return key
        }
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            val deferred = CompletableDeferred<String>()
            runs[key] = deferred
            conversations.value += key to conversations.value.getValue(key).copy(running = true)
            return try { deferred.await() } finally { conversations.value += key to conversations.value.getValue(key).copy(running = false) }
        }
        override suspend fun interrupt(key: ConversationKey) { calls += "interrupt:${key.engine.id}"; runs[key]?.completeExceptionally(IllegalStateException("interrupted")) }
        override suspend fun setEffort(key: ConversationKey, effort: String) { if (failEffort) error("unsupported effort") }
        override fun title(key: ConversationKey, title: String) { }
        override fun trust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects + cwd) }
        override fun untrust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects - cwd) }
        override fun notify(message: String) { }
        override fun warn(message: String, error: Exception) { }
    }
    private suspend fun scenario(test: suspend (Host, SuperAgentCoordinator) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = Host()
        val coordinator = SuperAgentCoordinator(host, scope)
        try { coordinator.loadPersisted(); test(host, coordinator) } finally { scope.cancel() }
    }
    private fun SuperAgentCoordinator.ticket(id: String) = tickets.value.single { it.id == id }

    @Test fun allThreeEnginesCompleteUsingTheirOwnRoutingAndFreshResults() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig(engineId, "provider-$engineId", "model-$engineId", "high")))
                val t = c.dispatchTicket(engineId, "Implement fixture", "/repo")
                val child = c.ticket(t.id).childConversation!!
                assertEquals(engineId, child.engine.id)
                assertEquals("provider-$engineId", h.created.last().second.providerId)
                assertEquals("model-$engineId", h.created.last().second.model)
                assertFalse(h.created.last().second.allowDelegation)
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                h.runs.getValue(child).complete("$engineId completed")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertEquals("$engineId completed", c.ticket(t.id).summary)
                assertEquals(listOf("file.txt"), c.ticket(t.id).filesChanged)
                assertTrue(c.mergeTicket(t.id).first)
                assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun queueRespectsSlotsAndSerializesWorktreePreparation() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val tickets = (1..4).map { c.dispatchTicket("$it", "task", "/repo") }
            assertEquals(1, h.preparing)
            assertEquals(0, h.created.size)
            gate.complete(Unit)
            assertEquals(1, h.maxPreparing)
            assertEquals(2, h.created.size)
            assertEquals(2, c.tickets.value.count { it.stage == TicketStage.QUEUED })
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 3)
            assertEquals(3, h.created.size)
            h.runs.values.first().complete("done")
            assertEquals(4, h.created.size)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(tickets.first().id).stage)
        }
    }

    @Test fun approvalsCancelAndRetryKeepTheSameChildAndIsolation() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                val t = c.dispatchTicket("test", "task", "/repo", engineOverride = EngineKind.of(engineId))
                val child = c.ticket(t.id).childConversation!!
                h.requests.value = listOf(PendingRequest.CommandApproval(child.engine, "approval", child, "test", "/repo", null))
                assertEquals(TicketStage.AWAITING_ANSWER, c.ticket(t.id).stage)
                h.requests.value = emptyList()
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                assertTrue(c.cancelTicket(t.id).first)
                assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
                val creates = h.created.size
                c.retryTicket(t.id, "retry instruction")
                assertEquals(creates, h.created.size)
                assertEquals(child, c.ticket(t.id).childConversation)
                h.runs.getValue(child).complete("retry complete")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertTrue(c.discardTicket(t.id).first)
                assertEquals(TicketStage.DISCARDED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun nonIsolatedTicketsReadWorkspaceDiffAndNeverRemoveTheWorkspace() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("direct", "task", "/repo", isolatedWorktree = false)
            h.runs.values.single().complete("done")
            assertTrue("workspace/diff" in h.calls)
            assertNull(c.ticket(t.id).diffWarning)
            assertTrue(c.discardTicket(t.id).first)
            assertFalse("worktree/prepare" in h.calls)
            assertFalse("worktree/discard" in h.calls)
        }
    }

    @Test fun deletionFailureIsRetryableAndDoesNotSuppressFuturePersistence() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("test", "task", "/repo")
            h.runs.values.single().complete("done")
            h.failDelete = true
            assertFalse(c.removeTicket(t.id).first)
            assertNotNull(c.ticket(t.id).error)
            assertTrue(h.saved.containsKey(t.id))
            h.failDelete = false
            assertTrue(c.removeTicket(t.id).first)
            assertTrue(c.tickets.value.isEmpty())
            assertFalse(h.saved.containsKey(t.id))
        }
    }

    @Test fun effortFailureRetainsTheCreatedChildForRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig("codex", effort = "invalid")))
            h.failEffort = true
            val t = c.dispatchTicket("test", "task", "/repo")
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).childConversation)
            h.failEffort = false
            c.retryTicket(t.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
        }
    }

    @Test fun restoreMarksEveryUnfinishedExecutionBlocked() {
        for (stage in listOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
            val original = WorkTicket("id", "title", "task", repoCwd = "/repo", stage = stage)
            val restored = WorkTicket.fromJson(original.toJson())
            assertEquals(TicketStage.BLOCKED_FAILED, restored.stage)
            assertNotNull(restored.error)
        }
    }

    @Test fun emptyTurnCannotReturnThePreviousTasksAnswer() {
        val items = listOf(TimelineItem.UserMessage("u1", "old"), TimelineItem.AgentMessage("a1", "old reply"), TimelineItem.UserMessage("u2", "new"))
        assertEquals("", latestTaskReply(items))
        assertEquals("new reply", latestTaskReply(items + TimelineItem.AgentMessage("a2", "new reply")))
    }

    @Test fun defaultOfficialAndRoutingGroupProvidersSurvivePersistenceAndDispatch() = runBlocking {
        scenario { h, c ->
            for (provider in listOf(null, "", "group:fixture")) {
                val route = RoleRouteConfig.fromJson(RoleRouteConfig("codex", providerId = provider).toJson(), "codex")
                assertEquals(provider, route.providerId)
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to route))
                val t = c.dispatchTicket("routing", "task", "/repo")
                assertEquals(provider, h.created.last().second.providerId)
                assertEquals(provider, WorkTicket.fromJson(c.ticket(t.id).toJson()).providerId)
                h.runs.values.last().complete("done")
            }
        }
    }

    @Test fun cancellingDuringPreparationRetainsOwnershipAndNeverStartsAChild() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val t = c.dispatchTicket("prepare", "task", "/repo")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            assertFalse(stopped.isCompleted)
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).isolated)
            assertEquals("/managed/${t.id}", c.ticket(t.id).worktreePath)
            assertTrue(h.created.isEmpty())
            assertTrue(c.discardTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
        }
    }

    @Test fun cancellingWhileReadingDiffCannotPublishSuccessfulCompletion() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("diff", "task", "/repo")
            val gate = CompletableDeferred<Unit>(); h.diffGate = gate
            h.runs.values.single().complete("done")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
        }
    }

    @Test fun runtimeResetBlocksRunningAndQueuedTicketsUntilExplicitRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 1)
            val first = c.dispatchTicket("running", "task", "/repo")
            val queued = c.dispatchTicket("queued", "task", "/repo")
            c.resetActiveJobs()
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
            c.loadPersisted()
            assertEquals(1, h.created.size)
            c.retryTicket(first.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("resumed")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
        }
    }

    @Test fun claudeTrustIsCheckedAgainAfterWorktreePreparation() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(trustedProjects = emptySet())
            val untrusted = c.dispatchTicket("untrusted", "task", "/repo", engineOverride = EngineKind.CLAUDE)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertFalse("worktree/prepare" in h.calls)
            h.trust("/repo")
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            c.retryTicket(untrusted.id)
            h.untrust("/repo")
            gate.complete(Unit)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertTrue(c.ticket(untrusted.id).isolated)
            assertTrue(h.created.isEmpty())
        }
    }

    @Test fun diffFailureAndMergeConflictKeepReviewRecoverableAndCleanupCanRetry() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("review", "task", "/repo")
            h.failDiff = true
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).diffWarning)
            h.failDiff = false
            assertNull(c.refreshTicketDiff(t.id)?.diffWarning)
            h.mergeOk = false
            assertFalse(c.mergeTicket(t.id).first)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            h.mergeOk = true; h.cleanupPending = true
            assertTrue(c.mergeTicket(t.id).first)
            assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).cleanupPending)
            assertTrue(c.removeTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
            assertTrue(c.tickets.value.isEmpty())
        }
    }
}
