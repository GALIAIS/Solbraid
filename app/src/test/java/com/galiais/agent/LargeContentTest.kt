package com.galiais.agent

import com.galiais.agent.ui.TextLineIndex
import com.galiais.agent.ui.files.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.system.measureNanoTime

class LargeContentTest {
    @Test fun textIndexPreservesBlankLinesCrLfAndUnicodeAcrossBoundedRows() {
        val source = "a\r\n\r\nb\r" + "😀".repeat(13) + "\n"
        val index = TextLineIndex.build(source, maxRowChars = 5)
        assertEquals(5, index.lineCount)
        val reconstructed = (0 until index.size).groupBy { index.lineNumber(it) }.values.map { rows ->
            rows.joinToString("") { source.substring(index.start(it), index.end(it)) }
        }
        assertEquals(listOf("a", "", "b", "😀".repeat(13), ""), reconstructed)
        for (row in 0 until index.size) {
            assertTrue(index.end(row) - index.start(row) <= 5)
            val part = source.substring(index.start(row), index.end(row))
            assertFalse(part.firstOrNull()?.isLowSurrogate() == true)
            assertFalse(part.lastOrNull()?.isHighSurrogate() == true)
        }
    }

    @Test(timeout = 10_000) fun hugeLineAndHundredThousandLinesRemainFullyAddressable() {
        val source = "x".repeat(1_000_000) + "\n" + (1..100_000).joinToString("\n") { "line $it" }
        lateinit var index: TextLineIndex
        val elapsed = measureNanoTime { index = TextLineIndex.build(source) }
        assertEquals(100_001, index.lineCount)
        assertEquals("line 100000", source.substring(index.start(index.size - 1), index.end(index.size - 1)))
        assertTrue((0 until index.size).all { index.end(it) - index.start(it) <= 2048 })
        println("CONTENT_BENCH chars=${source.length} rows=${index.size} index_ms=${elapsed / 1_000_000}")
    }

    @Test fun indexingAndSearchHonorCancellation() {
        var checks = 0
        try {
            TextLineIndex.build("x".repeat(100_000), checkCancelled = { if (++checks == 2) throw CancellationException() })
            fail("Expected cancellation")
        } catch (_: CancellationException) { assertEquals(2, checks) }
        try {
            findMatchRanges("a".repeat(100_000), "(a+)+b", true, true, checkCancelled = { throw CancellationException() })
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
    }

    @Test fun jsonRowLimitStopsWideTraversalAndSearchFindsLateArrayEntries() {
        val array = JSONArray()
        repeat(50_000) { array.put(if (it == 49_999) "needle" else it) }
        var visits = 0
        assertEquals(1500, flattenJsonTree(array, emptyMap(), "", checkCancelled = { visits++ }).size)
        assertTrue(visits <= 1501)
        val found = flattenJsonTree(array, emptyMap(), "needle")
        assertEquals("$[49999]", found.last().path)
        assertEquals("needle", found.last().valuePreview)
        assertEquals(1, flattenJsonTree(array, mapOf("$" to true), "").size)
    }

    @Test fun jsonSearchSkipsUnrelatedBranchesBeforeLateNestedMatch() {
        val array = JSONArray()
        repeat(10_000) { array.put(JSONObject().put("value", if (it == 9999) "needle" else "unrelated")) }
        val rows = flattenJsonTree(array, emptyMap(), "needle")
        assertEquals(3, rows.size)
        assertEquals("needle", rows.last().valuePreview)
        assertEquals(2, rows.last().depth)
    }

    @Test fun jsonPathsDoNotCollideAndDeepTreesDoNotRecurse() {
        val obj = JSONObject().put("a.b", 1).put("a", JSONObject().put("b", 2))
        val paths = flattenJsonTree(obj, emptyMap(), "").map { it.path }
        assertEquals(paths.size, paths.toSet().size)
        var deep: Any = "leaf"
        repeat(10_000) { deep = JSONArray().put(deep) }
        val rows = flattenJsonTree(deep, emptyMap(), "")
        assertEquals(129, rows.size)
        assertFalse(rows.last().expandable)
    }

    @Test fun outlineStopsAtLimitAndHandlesLongWhitespace() {
        val source = (1..100_000).joinToString("\n") { "public suspend fun f$it() {}" }
        var visited = 0
        val symbols = extractCodeSymbols(source, "kotlin") { visited++ }
        assertEquals(150, symbols.size)
        assertEquals(150, visited)
        assertEquals("f150", symbols.last().label)
        assertTrue(extractCodeSymbols(" ".repeat(100_000) + "!", "kotlin").isEmpty())
    }

    @Test(timeout = 5000) fun pathologicalRegexStopsWithinBudgetAndReplacementIsAtomic() {
        var limited = false
        findMatchRanges("a".repeat(20_000), "(a+)+b", true, true, budgetNanos = 1, onLimit = { limited = true })
        assertTrue(limited)
        try {
            replaceEditorMatches("a".repeat(20_000), "(a+)+b", "changed", true, true, budgetNanos = 1)
            fail("Expected the expensive replacement to abort")
        } catch (_: SearchBudgetExceeded) { }
        assertEquals("two:one", replaceEditorMatches("one:two", "(.*):(.*)", "\$2:\$1", true, true))
        assertEquals(listOf(0..1, 3..4), findMatchRanges("Ab ab", "ab", false, false))
    }
}
