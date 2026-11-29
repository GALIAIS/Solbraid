package com.galiais.agent.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Historical pages retain extracted artifacts only; the drawer can open before any IO finishes. */
internal class ArtifactHistoryCache {
    private data class Page(val artifacts: List<ChatArtifact>, val next: String?, val chars: Long)
    private val pages = LinkedHashMap<String, Page>(16, 0.75f, true)
    private var cachedChars = 0L

    suspend fun read(
        initialCursor: String,
        loadedIds: Set<String>,
        load: suspend (String) -> ConversationHistoryPage,
        onPage: (List<ChatArtifact>, Int) -> Unit,
    ) {
        var cursor: String? = initialCursor
        val seen = hashSetOf<String>()
        val received = ArrayList<List<ChatArtifact>>()
        while (cursor != null) {
            currentCoroutineContext().ensureActive()
            val request = cursor
            check(seen.add(request)) { "历史分页标识重复" }
            val page = pages[request] ?: run {
                val raw = load(request)
                val extracted = withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    val artifacts = raw.items.flatMap { item -> context.ensureActive(); extractArtifactsFromItems(listOf(item)) }
                    Page(artifacts, raw.nextCursor, artifacts.sumOf { it.content.length.toLong() })
                }
                check(extracted.next !in seen) { "历史分页标识重复" }
                pages[request] = extracted
                cachedChars += extracted.chars
                while (pages.size > 64 || cachedChars > 8 * 1024 * 1024) {
                    val oldest = pages.entries.iterator()
                    cachedChars -= oldest.next().value.chars
                    oldest.remove()
                }
                extracted
            }
            received += page.artifacts
            val artifacts = withContext(Dispatchers.Default) {
                val ids = hashSetOf<String>()
                received.map { group -> group.filter { it.sourceItemId !in loadedIds && ids.add(it.id) } }
                    .asReversed().flatten()
            }
            onPage(artifacts, received.size)
            cursor = page.next
        }
    }
}

internal fun numberArtifactVersions(artifacts: List<ChatArtifact>): List<ChatArtifact> {
    val versions = HashMap<String, Int>()
    return artifacts.map { artifact ->
        val version = (versions[artifact.identifier] ?: 0) + 1
        versions[artifact.identifier] = version
        if (artifact.version == version) artifact else artifact.copy(version = version)
    }
}
