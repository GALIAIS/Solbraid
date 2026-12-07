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
        assertEquals(ArtifactKind.HTML, first.kind)
        assertEquals(ArtifactKind.HTML, second.kind)
    }

    @Test fun fromMimeOrLangDoesNotMisclassifyTextMimeTypesAsLatex() {
        assertEquals(ArtifactKind.HTML, ArtifactKind.fromMimeOrLang("text/html", null))
        assertEquals(ArtifactKind.HTML, ArtifactKind.fromMimeOrLang("text/html; charset=utf-8", null))
        assertEquals(ArtifactKind.HTML, ArtifactKind.fromMimeOrLang("TEXT/HTML", ""))
        assertEquals(ArtifactKind.HTML, ArtifactKind.fromMimeOrLang("application/xhtml+xml", null))
        assertEquals(ArtifactKind.HTML, ArtifactKind.fromMimeOrLang("application/vnd.ant.html", null))

        assertEquals(ArtifactKind.MARKDOWN, ArtifactKind.fromMimeOrLang("text/markdown", null))
        assertEquals(ArtifactKind.MARKDOWN, ArtifactKind.fromMimeOrLang("text/x-markdown; charset=utf-8", null))
        assertEquals(ArtifactKind.CSV, ArtifactKind.fromMimeOrLang("text/csv", null))
        assertEquals(ArtifactKind.CSV, ArtifactKind.fromMimeOrLang("text/tab-separated-values", null))

        assertEquals(ArtifactKind.CODE, ArtifactKind.fromMimeOrLang("text/plain", null))
        assertEquals(ArtifactKind.CODE, ArtifactKind.fromMimeOrLang("text/javascript", null))
        assertEquals(ArtifactKind.CODE, ArtifactKind.fromMimeOrLang("text/css", null))
        assertEquals(ArtifactKind.CODE, ArtifactKind.fromMimeOrLang("application/vnd.ant.code", "html"))

        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang("text/latex", null))
        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang("text/x-tex", null))
        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang("application/x-latex", null))
        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang("application/x-tex", null))
        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang(null, "latex"))
        assertEquals(ArtifactKind.LATEX, ArtifactKind.fromMimeOrLang(null, "tex"))

        assertEquals(ArtifactKind.MATH, ArtifactKind.fromMimeOrLang("text/math", null))
        assertEquals(ArtifactKind.MATH, ArtifactKind.fromMimeOrLang(null, "katex"))

        assertEquals(ArtifactKind.REACT, ArtifactKind.fromMimeOrLang("application/vnd.ant.react", null))
        assertEquals(ArtifactKind.REACT, ArtifactKind.fromMimeOrLang("text/jsx", null))
        assertEquals(ArtifactKind.REACT, ArtifactKind.fromMimeOrLang("text/tsx", null))

        assertEquals(ArtifactKind.SVG, ArtifactKind.fromMimeOrLang("image/svg+xml", null))
        assertEquals(ArtifactKind.MERMAID, ArtifactKind.fromMimeOrLang("application/vnd.ant.mermaid", null))
        assertEquals(ArtifactKind.CHART, ArtifactKind.fromMimeOrLang("application/vnd.ant.chart", null))
        assertEquals(ArtifactKind.CHART, ArtifactKind.fromMimeOrLang("application/vnd.vegalite.v5+json", null))
    }

    @Test fun htmlAntArtifactExtractsAsHtmlAndIgnoresCodeMentionExamples() {
        val md = """
            说明：修复了 `<antArtifact type="text/html">` 误判问题，也不影响代码块示例：

            ```html
            <antArtifact type="text/html" title="示例"><div>not real</div></antArtifact>
            ```

            <antArtifact identifier="composer-redesign-prototype" type="text/html" title="输入区重构原型">
            <!doctype html>
            <html lang="zh-CN">
            <head><meta charset="utf-8"><style>:root{--surface:#fff;}</style></head>
            <body><button onclick="const s = `ok`">切换</button></body>
            </html>
            </antArtifact>

            收尾说明。
        """.trimIndent()

        val segs = splitMessageSegments("m1", md)
        val artifacts = segs.filterIsInstance<MessageSegment.Artifact>().map { it.artifact }
        assertEquals(1, artifacts.size)
        val art = artifacts.single()
        assertEquals("composer-redesign-prototype", art.identifier)
        assertEquals("输入区重构原型", art.title)
        assertEquals(ArtifactKind.HTML, art.kind)
        assertTrue(art.content.startsWith("<!doctype html>"))

        val texts = segs.filterIsInstance<MessageSegment.Text>().map { it.markdown }
        assertEquals(2, texts.size)
        assertTrue(texts[0].contains("`<antArtifact type=\"text/html\">`"))
        assertTrue(texts[1].contains("收尾说明"))
    }

    @Test fun untypedHtmlArtifactAndToolWidgetResolveToHtml() {
        val untyped = splitMessageSegments(
            "m2",
            "<antArtifact title=\"Bare\"><!doctype html><html><body>hi</body></html></antArtifact>",
        ).filterIsInstance<MessageSegment.Artifact>().single().artifact
        assertEquals(ArtifactKind.HTML, untyped.kind)

        val widget = extractArtifactsFromItems(
            listOf(
                TimelineItem.ToolCall(
                    id = "tc1",
                    name = "show_widget",
                    input = """{"title":"Demo","type":"text/html","html":"<div>hello</div>"}""",
                    result = null,
                    status = ItemStatus.COMPLETED,
                ),
            ),
        ).single()
        assertEquals(ArtifactKind.HTML, widget.kind)
    }

    @Test fun jsPayloadLiteralEscapesUnicodeLineSeparators() {
        val raw = "{\"content\":\"a\u2028b\u2029c\"}"
        val escaped = com.galiais.agent.ui.escapeJsPayloadLiteral(raw)
        assertFalse(escaped.contains('\u2028'))
        assertFalse(escaped.contains('\u2029'))
        assertTrue(escaped.contains("\\u2028"))
        assertTrue(escaped.contains("\\u2029"))
    }
}
