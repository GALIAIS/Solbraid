package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ArtifactInspectionTest {
    private fun message(id: String, content: String = id) = TimelineItem.AgentMessage(id,
        "<antArtifact identifier=\"same\" type=\"text/html\" title=\"Preview\">$content</antArtifact>")

    @Test fun pagesPublishEarlyDeduplicateAndKeepChronologicalVersions() = runBlocking {
        val cache = ArtifactHistoryCache()
        val published = mutableListOf<List<ChatArtifact>>()
        var requests = 0
        val loader: suspend (String) -> ConversationHistoryPage = { cursor ->
            requests++
            if (cursor == "first") ConversationHistoryPage(listOf(message("middle"), message("loaded")), "older")
            else {
                assertEquals(1, published.size)
                ConversationHistoryPage(listOf(message("old"), message("middle")), null)
            }
        }
        cache.read("first", setOf("loaded"), loader) { artifacts, _ -> published += artifacts }
        assertEquals(listOf("middle"), published.first().map { it.sourceItemId })
        assertEquals(listOf("old", "middle"), published.last().map { it.sourceItemId })
        val merged = numberArtifactVersions(published.last() + extractArtifactsFromItems(listOf(message("loaded"))))
        assertEquals(listOf(1, 2, 3), merged.map { it.version })
        cache.read("first", setOf("loaded"), loader) { _, _ -> }
        assertEquals(2, requests)
    }

    @Test fun cancellationAndFailureKeepSuccessfulPagesForRetry() = runBlocking {
        val cache = ArtifactHistoryCache()
        val waiting = CompletableDeferred<Unit>()
        val job = launch {
            cache.read("first", emptySet(), { cursor ->
                if (cursor == "first") ConversationHistoryPage(listOf(message("recent")), "next")
                else { waiting.complete(Unit); awaitCancellation() }
            }) { _, _ -> }
        }
        waiting.await()
        job.cancelAndJoin()
        try {
            cache.read("first", emptySet(), { assertEquals("next", it); error("offline") }) { _, _ -> }
            fail("Expected failure")
        } catch (_: IllegalStateException) { }
        var results = emptyList<ChatArtifact>()
        cache.read("first", emptySet(), { assertEquals("next", it); ConversationHistoryPage(listOf(message("old")), null) }) { arts, _ -> results = arts }
        assertEquals(listOf("old", "recent"), results.map { it.sourceItemId })
    }

    @Test fun cursorCyclesTerminate() = runBlocking {
        try {
            ArtifactHistoryCache().read("same", emptySet(), { ConversationHistoryPage(emptyList(), "same") }) { _, _ -> }
            fail("Expected cycle detection")
        } catch (_: IllegalStateException) { }
    }

    @Test fun equalHashArtifactTextDoesNotReuseStaleContent() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val first = extractArtifactsFromItems(listOf(message("same-item", "Aa"))).single()
        val second = extractArtifactsFromItems(listOf(message("same-item", "BB"))).single()
        assertEquals("Aa", first.content)
        assertEquals("BB", second.content)
    }
}
