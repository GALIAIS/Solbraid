package com.galiais.agent.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Retains only file edits from inspected pages, never assistant output or image payloads. */
internal class DiffHistoryCache {
    private data class Page(val edits: List<TimelineItem.FileEdit>, val next: String?, val chars: Long)
    private val pages = LinkedHashMap<String, Page>(16, 0.75f, true)
    private var cachedChars = 0L

    suspend fun read(
        initialCursor: String,
        loadedIds: Set<String>,
        load: suspend (String) -> ConversationHistoryPage,
        onPage: (List<FileDiff>, Int) -> Unit,
    ) {
        var cursor: String? = initialCursor
        val seen = hashSetOf<String>()
        val received = ArrayList<List<TimelineItem.FileEdit>>()
        while (cursor != null) {
            currentCoroutineContext().ensureActive()
            val requestCursor = cursor
            check(seen.add(requestCursor)) { "历史分页标识重复" }
            val page = pages[requestCursor] ?: run {
                val raw = load(requestCursor)
                val extracted = withContext(Dispatchers.Default) {
                    // 与当前改动列表一致，只统计已完成的文件改动。
                    val edits = raw.items.filterIsInstance<TimelineItem.FileEdit>().filter { it.status == ItemStatus.COMPLETED }
                    Page(edits, raw.nextCursor, edits.sumOf { item -> item.changes.sumOf { it.diff.length.toLong() } })
                }
                check(extracted.next !in seen) { "历史分页标识重复" }
                pages[requestCursor] = extracted
                cachedChars += extracted.chars
                while (pages.size > 64 || cachedChars > 8 * 1024 * 1024) {
                    val oldest = pages.entries.iterator()
                    cachedChars -= oldest.next().value.chars
                    oldest.remove()
                }
                extracted
            }
            received += page.edits
            val changes = withContext(Dispatchers.Default) {
                // Pages arrive newest first. Keep the newest copy of overlapping item IDs.
                val ids = loadedIds.toMutableSet()
                val uniquePages = received.map { group -> group.filter { ids.add(it.id) } }
                uniquePages.asReversed().flatMap { group -> group.flatMap { it.changes } }
            }
            onPage(changes, received.size)
            cursor = page.next
        }
    }
}
