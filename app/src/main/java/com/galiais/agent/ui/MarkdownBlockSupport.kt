package com.galiais.agent.ui

import androidx.compose.ui.text.style.TextAlign
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.HardLineBreak

internal const val DEFAULT_MATH_TOKEN_PREFIX = "\uE000SM"
internal const val MATH_TOKEN_SUFFIX = '\uE001'

internal enum class ProtectedMathKind { INLINE, DISPLAY }

internal data class ProtectedMathItem(
    val kind: ProtectedMathKind,
    val tex: String,
)

internal data class ProtectedMarkdown(
    val markdown: String,
    val mathItems: List<ProtectedMathItem>,
    val tokenPrefix: String = DEFAULT_MATH_TOKEN_PREFIX,
)

private val CURRENCY_AFTER_DOLLAR_RE = Regex("""^\d+(?:[.,]\d+)?(?:\s|$|[.,;?!%kKmMbB元万亿/])""")

private fun chooseMathTokenPrefix(markdown: String): String {
    if (DEFAULT_MATH_TOKEN_PREFIX !in markdown && MATH_TOKEN_SUFFIX !in markdown) {
        return DEFAULT_MATH_TOKEN_PREFIX
    }
    var n = 0
    while (true) {
        val candidate = "\uE000SM${n}_"
        if (candidate !in markdown) return candidate
        n++
    }
}

private fun isEscapedAt(text: String, index: Int): Boolean {
    var bs = 0
    var p = index - 1
    while (p >= 0 && text[p] == '\\') { bs++; p-- }
    return bs % 2 == 1
}

private fun findClosingBacktickSpan(text: String, start: Int, tickLen: Int): Int {
    var i = start
    val len = text.length
    while (i < len) {
        if (text[i] == '\n' && i + 1 < len && text[i + 1] == '\n') return -1
        if (text[i] == '`') {
            var run = 0
            while (i + run < len && text[i + run] == '`') run++
            if (run == tickLen) return i + run
            i += run
            continue
        }
        i++
    }
    return -1
}

/**
 * 在 CommonMark 解析前保护围栏代码与行内代码之外的 LaTeX 公式（`$$...$$`、`\[...\]`、`\(...\)`、`$...$`），
 * 避免 CommonMark 将 `\(`/`\[` 当作转义字符吃掉或将公式中的 `_`/`*`/`\\` 误解析为斜体与硬换行。
 */
internal fun protectMathInMarkdown(markdown: String, enabled: Boolean = true): ProtectedMarkdown {
    if (!enabled || markdown.length < 3) return ProtectedMarkdown(markdown, emptyList())
    if ('$' !in markdown && "\\(" !in markdown && "\\[" !in markdown) {
        return ProtectedMarkdown(markdown, emptyList())
    }
    val prefix = chooseMathTokenPrefix(markdown)
    val items = ArrayList<ProtectedMathItem>()
    val out = StringBuilder(markdown.length + 32)
    val len = markdown.length
    var i = 0
    var atLineStart = true
    var prevLineBlank = true
    var inFence = false
    var fenceChar = ' '
    var fenceLen = 0
    var inTableLine = false

    fun currentLineHasTablePipe(pos: Int): Boolean {
        var lineStart = pos
        while (lineStart > 0 && markdown[lineStart - 1] != '\n') lineStart--
        var lineEnd = markdown.indexOf('\n', pos)
        if (lineEnd < 0) lineEnd = len
        val trimmed = markdown.substring(lineStart, lineEnd).trim()
        return trimmed.startsWith("|") || trimmed.endsWith("|")
    }

    while (i < len) {
        if (atLineStart) {
            var lineEnd = markdown.indexOf('\n', i)
            if (lineEnd < 0) lineEnd = len
            val line = markdown.substring(i, lineEnd)
            val trimmed = line.trim()
            if (!inFence) {
                val leadSpaces = line.takeWhile { it == ' ' }.length
                if (leadSpaces <= 3) {
                    val rest = line.substring(leadSpaces)
                    if (rest.startsWith("```") || rest.startsWith("~~~")) {
                        val ch = rest[0]
                        val run = rest.takeWhile { it == ch }.length
                        // CommonMark: 反引号围栏的 info string 不能包含反引号
                        val info = rest.substring(run)
                        if (ch == '~' || '`' !in info) {
                            inFence = true
                            fenceChar = ch
                            fenceLen = run
                            out.append(line)
                            if (lineEnd < len) { out.append('\n'); i = lineEnd + 1 } else i = len
                            prevLineBlank = false
                            continue
                        }
                    }
                }
                if (prevLineBlank && (line.startsWith("    ") || line.startsWith("\t"))) {
                    out.append(line)
                    if (lineEnd < len) { out.append('\n'); i = lineEnd + 1 } else i = len
                    continue
                }
            } else {
                val leadSpaces = line.takeWhile { it == ' ' }.length
                if (leadSpaces <= 3) {
                    val rest = line.substring(leadSpaces)
                    val run = rest.takeWhile { it == fenceChar }.length
                    if (run >= fenceLen && rest.substring(run).isBlank()) {
                        inFence = false
                        fenceLen = 0
                    }
                }
                out.append(line)
                if (lineEnd < len) { out.append('\n'); i = lineEnd + 1 } else i = len
                prevLineBlank = false
                continue
            }
            if (trimmed.isEmpty()) {
                out.append(line)
                if (lineEnd < len) { out.append('\n'); i = lineEnd + 1 } else i = len
                prevLineBlank = true
                inTableLine = false
                continue
            }
            prevLineBlank = false
            inTableLine = trimmed.startsWith("|") || trimmed.endsWith("|")
            atLineStart = false
        }

        val ch = markdown[i]
        if (ch == '\n') {
            out.append('\n')
            i++
            atLineStart = true
            continue
        }
        // 行内代码 span 完整跳过
        if (ch == '`' && !isEscapedAt(markdown, i)) {
            var run = 0
            while (i + run < len && markdown[i + run] == '`') run++
            val closeEnd = findClosingBacktickSpan(markdown, i + run, run)
            if (closeEnd > 0) {
                out.append(markdown, i, closeEnd)
                i = closeEnd
                continue
            }
            out.append(markdown, i, i + run)
            i += run
            continue
        }
        // 1. 块级公式 $$...$$
        if (ch == '$' && i + 1 < len && markdown[i + 1] == '$' && !isEscapedAt(markdown, i)) {
            var close = i + 2
            var found = -1
            while (close + 1 < len) {
                if (markdown[close] == '$' && markdown[close + 1] == '$' && !isEscapedAt(markdown, close)) {
                    found = close
                    break
                }
                close++
            }
            if (found > i + 2) {
                val tex = markdown.substring(i + 2, found).trim()
                if (tex.isNotEmpty()) {
                    val idx = items.size
                    items.add(ProtectedMathItem(ProtectedMathKind.DISPLAY, tex))
                    out.append(prefix).append('D').append(idx).append(MATH_TOKEN_SUFFIX)
                    i = found + 2
                    continue
                }
            }
        }
        // 2. 块级公式 \[...\]
        if (ch == '\\' && i + 1 < len && markdown[i + 1] == '[' && !isEscapedAt(markdown, i)) {
            var close = i + 2
            var found = -1
            while (close + 1 < len) {
                if (markdown[close] == '\\' && markdown[close + 1] == ']' && !isEscapedAt(markdown, close)) {
                    found = close
                    break
                }
                close++
            }
            if (found > i + 2) {
                val afterClose = found + 2
                val looksLikeEscapedLink = afterClose < len && markdown[afterClose] == '('
                val tex = markdown.substring(i + 2, found).trim()
                if (!looksLikeEscapedLink && tex.isNotEmpty()) {
                    val idx = items.size
                    items.add(ProtectedMathItem(ProtectedMathKind.DISPLAY, tex))
                    out.append(prefix).append('D').append(idx).append(MATH_TOKEN_SUFFIX)
                    i = afterClose
                    continue
                }
            }
        }
        // 3. 行内公式 \(...\)
        if (ch == '\\' && i + 1 < len && markdown[i + 1] == '(' && !isEscapedAt(markdown, i)) {
            var close = i + 2
            var found = -1
            while (close + 1 < len) {
                if (markdown[close] == '\n' && markdown[close + 1] == '\n') break
                if (markdown[close] == '\\' && markdown[close + 1] == ')' && !isEscapedAt(markdown, close)) {
                    found = close
                    break
                }
                close++
            }
            if (found > i + 2) {
                val tex = markdown.substring(i + 2, found).trim()
                if (tex.isNotEmpty()) {
                    val idx = items.size
                    items.add(ProtectedMathItem(ProtectedMathKind.INLINE, tex))
                    out.append(prefix).append('I').append(idx).append(MATH_TOKEN_SUFFIX)
                    i = found + 2
                    continue
                }
            }
        }
        // 4. 行内公式 $...$
        if (ch == '$' && !isEscapedAt(markdown, i) &&
            !(i + 1 < len && markdown[i + 1] == '$') &&
            i + 1 < len && !markdown[i + 1].isWhitespace()
        ) {
            val restPreview = markdown.substring(i + 1, minOf(len, i + 24))
            if (!CURRENCY_AFTER_DOLLAR_RE.containsMatchIn(restPreview)) {
                val stopOnPipe = inTableLine || currentLineHasTablePipe(i)
                var close = i + 1
                var found = -1
                while (close < len) {
                    val c = markdown[close]
                    if (c == '\n') break
                    if (stopOnPipe && c == '|' && !isEscapedAt(markdown, close)) break
                    if (c == '$' && !isEscapedAt(markdown, close)) {
                        val prevWs = markdown[close - 1].isWhitespace()
                        val nextDigit = close + 1 < len && markdown[close + 1].isDigit()
                        val nextDollar = close + 1 < len && markdown[close + 1] == '$'
                        if (!prevWs && !nextDigit && !nextDollar) {
                            found = close
                            break
                        }
                    }
                    close++
                }
                if (found > i + 1) {
                    val tex = markdown.substring(i + 1, found).trim()
                    if (tex.isNotEmpty()) {
                        val idx = items.size
                        items.add(ProtectedMathItem(ProtectedMathKind.INLINE, tex))
                        out.append(prefix).append('I').append(idx).append(MATH_TOKEN_SUFFIX)
                        i = found + 1
                        continue
                    }
                }
            }
        }
        out.append(ch)
        i++
    }
    return if (items.isEmpty()) ProtectedMarkdown(markdown, emptyList()) else ProtectedMarkdown(out.toString(), items, prefix)
}

internal sealed interface ParagraphSegment {
    data class InlineNodes(val nodes: List<Node>) : ParagraphSegment
    data class DisplayMath(val tex: String) : ParagraphSegment
}

internal fun splitParagraphDisplayMath(
    paragraph: Paragraph,
    mathContext: ProtectedMarkdown?,
): List<ParagraphSegment> {
    if (mathContext == null || mathContext.mathItems.none { it.kind == ProtectedMathKind.DISPLAY }) {
        return emptyList()
    }
    val prefix = mathContext.tokenPrefix
    val displayPrefix = "${prefix}D"
    val segments = ArrayList<ParagraphSegment>()
    val inlineBuf = ArrayList<Node>()
    var foundDisplay = false

    fun flushInline() {
        var start = 0
        var end = inlineBuf.size
        while (start < end && (inlineBuf[start] is SoftLineBreak || inlineBuf[start] is HardLineBreak)) start++
        while (end > start && (inlineBuf[end - 1] is SoftLineBreak || inlineBuf[end - 1] is HardLineBreak)) end--
        if (start < end) {
            segments.add(ParagraphSegment.InlineNodes(inlineBuf.subList(start, end).toList()))
        }
        inlineBuf.clear()
    }

    var child = paragraph.firstChild
    while (child != null) {
        if (child is org.commonmark.node.Text && child.literal.contains(displayPrefix)) {
            val lit = child.literal
            var cursor = 0
            while (cursor < lit.length) {
                val start = lit.indexOf(displayPrefix, cursor)
                if (start < 0) break
                val end = lit.indexOf(MATH_TOKEN_SUFFIX, start + displayPrefix.length)
                if (end < 0) break
                val idx = lit.substring(start + displayPrefix.length, end).toIntOrNull()
                val item = idx?.let { mathContext.mathItems.getOrNull(it) }
                if (item != null && item.kind == ProtectedMathKind.DISPLAY) {
                    val before = lit.substring(cursor, start)
                    if (before.isNotBlank()) inlineBuf.add(org.commonmark.node.Text(before))
                    flushInline()
                    segments.add(ParagraphSegment.DisplayMath(item.tex))
                    foundDisplay = true
                    cursor = end + 1
                } else {
                    break
                }
            }
            if (cursor < lit.length) {
                val rem = lit.substring(cursor)
                if (rem.isNotBlank() || inlineBuf.isNotEmpty()) inlineBuf.add(org.commonmark.node.Text(rem))
            }
        } else {
            inlineBuf.add(child)
        }
        child = child.next
    }
    flushInline()
    return if (foundDisplay) segments else emptyList()
}

internal sealed interface RenderedBlock {
    data class Standard(val node: Node) : RenderedBlock
    data class Details(
        val summaryMarkdown: String,
        val initiallyOpen: Boolean,
        val bodyNodes: List<Node>,
        val leadingBodyMarkdown: String = "",
        val trailingBodyMarkdown: String = "",
    ) : RenderedBlock
}

private val DETAILS_OPEN_RE = Regex("""<details\b([^>]*)>""", RegexOption.IGNORE_CASE)
private val DETAILS_CLOSE_RE = Regex("""</details\s*>""", RegexOption.IGNORE_CASE)
private val SUMMARY_RE = Regex("""<summary\b[^>]*>([\s\S]*?)</summary\s*>""", RegexOption.IGNORE_CASE)
private val HTML_COMMENT_RE = Regex("""<!--[\s\S]*?-->""")
private val RAW_HTML_DOC_RE = Regex(
    """<(?:!doctype|html|head|body|script|style|iframe|form|canvas|video|audio|svg)\b""",
    RegexOption.IGNORE_CASE,
)
private val ONLY_HR_RE = Regex("""^(?:\s*<hr\b[^>]*/?\s*>\s*)+$""", RegexOption.IGNORE_CASE)
private val ONLY_BR_RE = Regex("""^(?:\s*</?br\b[^>]*/?\s*>\s*)+$""", RegexOption.IGNORE_CASE)
private val ONLY_EMPTY_ANCHOR_RE = Regex("""^(?:\s*<a\b[^>]*?(?:id|name)\s*=[^>]*>(?:\s*</a\s*>)?\s*)+$""", RegexOption.IGNORE_CASE)
private val PRE_BLOCK_RE = Regex(
    """^\s*<pre\b[^>]*>\s*(?:<code\b([^>]*)>([\s\S]*?)</code\s*>|([\s\S]*?))\s*</pre\s*>\s*$""",
    RegexOption.IGNORE_CASE,
)
private val HTML_TABLE_RE = Regex("""^\s*<table\b[^>]*>([\s\S]*?)</table\s*>\s*$""", RegexOption.IGNORE_CASE)
private val HTML_TR_RE = Regex("""<tr\b[^>]*>([\s\S]*?)</tr\s*>""", RegexOption.IGNORE_CASE)
private val HTML_CELL_RE = Regex("""<(th|td)\b([^>]*)>([\s\S]*?)</\1\s*>""", RegexOption.IGNORE_CASE)
private val HTML_THEAD_RE = Regex("""<thead\b[^>]*>([\s\S]*?)</thead\s*>""", RegexOption.IGNORE_CASE)
private val HTML_IMG_TAG_RE = Regex("""<img\b([^>]*?)/?\s*>""", RegexOption.IGNORE_CASE)
private val HTML_FIGCAPTION_RE = Regex("""<figcaption\b[^>]*>([\s\S]*?)</figcaption\s*>""", RegexOption.IGNORE_CASE)
private val HTML_KNOWN_BLOCK_OPEN_RE = Regex(
    """^<\s*(?:p|div|center|h[1-6]|blockquote|ul|ol|li|dl|dt|dd|figure|figcaption|section|article|header|footer|aside|b|strong|i|em|u|ins|s|del|strike|code|kbd|sup|sub|mark|small|big|span|font|a|img|br|hr)\b""",
    RegexOption.IGNORE_CASE,
)

/** 将 CommonMark 解析出的顶层/嵌套块列表中跨空行拆开的 `<details>...</details>` 与单块 `<details>` 合并为原生可折叠块。 */
internal fun groupMarkdownBlocks(nodes: List<Node>): List<RenderedBlock> {
    if (nodes.isEmpty()) return emptyList()
    val out = ArrayList<RenderedBlock>(nodes.size)
    var i = 0
    while (i < nodes.size) {
        val node = nodes[i]
        if (node is HtmlBlock) {
            val raw = HTML_COMMENT_RE.replace(node.literal, "").trim()
            val openMatch = DETAILS_OPEN_RE.find(raw)
            if (openMatch != null && raw.substring(0, openMatch.range.first).isBlank()) {
                val openAttrs = parseHtmlTag("<details ${openMatch.groupValues[1]}>")?.attrs.orEmpty()
                val initiallyOpen = "open" in openAttrs
                val afterOpen = raw.substring(openMatch.range.last + 1)
                val sameBlockClose = DETAILS_CLOSE_RE.find(afterOpen)
                if (sameBlockClose != null) {
                    val inner = afterOpen.substring(0, sameBlockClose.range.first).trim()
                    val summaryMatch = SUMMARY_RE.find(inner)
                    val summary = summaryMatch?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "查看详情" }
                    val body = if (summaryMatch != null) {
                        (inner.substring(0, summaryMatch.range.first) + "\n" + inner.substring(summaryMatch.range.last + 1)).trim()
                    } else inner
                    out.add(RenderedBlock.Details(summaryMarkdown = summary, initiallyOpen = initiallyOpen, bodyNodes = emptyList(), leadingBodyMarkdown = body))
                    i++
                    continue
                }
                val summaryMatch = SUMMARY_RE.find(afterOpen)
                val summary = summaryMatch?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "查看详情" }
                val leadBody = if (summaryMatch != null) {
                    afterOpen.substring(summaryMatch.range.last + 1).trim()
                } else afterOpen.trim()
                val bodyNodes = ArrayList<Node>()
                var trailingBody = ""
                var depth = 1
                var j = i + 1
                while (j < nodes.size && depth > 0) {
                    val cur = nodes[j]
                    if (cur is HtmlBlock) {
                        val curRaw = cur.literal
                        val opens = DETAILS_OPEN_RE.findAll(curRaw).count()
                        val closes = DETAILS_CLOSE_RE.findAll(curRaw).toList()
                        if (opens > 0) depth += opens
                        if (closes.isNotEmpty()) {
                            if (depth <= closes.size) {
                                val closingMatch = closes[depth - 1]
                                trailingBody = curRaw.substring(0, closingMatch.range.first).trim()
                                depth = 0
                                j++
                                break
                            } else {
                                depth -= closes.size
                            }
                        }
                    }
                    bodyNodes.add(cur)
                    j++
                }
                out.add(
                    RenderedBlock.Details(
                        summaryMarkdown = summary,
                        initiallyOpen = initiallyOpen,
                        bodyNodes = bodyNodes,
                        leadingBodyMarkdown = leadBody,
                        trailingBodyMarkdown = trailingBody,
                    ),
                )
                i = j
                continue
            }
            if (DETAILS_CLOSE_RE.matches(raw)) {
                i++
                continue
            }
        }
        out.add(RenderedBlock.Standard(node))
        i++
    }
    return out
}

internal data class ParsedHtmlTableCell(
    val content: String,
    val isHeader: Boolean,
    val alignment: TextAlign,
)

internal data class ParsedHtmlTableRow(
    val cells: List<ParsedHtmlTableCell>,
    val isHeaderRow: Boolean,
)

internal data class HtmlFragmentItem(
    val inlineMarkdown: String,
    val align: TextAlign = TextAlign.Start,
    val headingLevel: Int = 0,
    val isQuote: Boolean = false,
)

internal sealed interface ParsedHtmlBlock {
    data object Empty : ParsedHtmlBlock
    data object HorizontalRule : ParsedHtmlBlock
    data class LineBreaks(val count: Int) : ParsedHtmlBlock
    data class HtmlTable(val rows: List<ParsedHtmlTableRow>) : ParsedHtmlBlock
    data class CodeSnippet(val code: String, val language: String?) : ParsedHtmlBlock
    data class ImageBlock(
        val src: String,
        val alt: String,
        val caption: String?,
        val align: TextAlign,
    ) : ParsedHtmlBlock
    data class RichFragment(val items: List<HtmlFragmentItem>) : ParsedHtmlBlock
    data class RawCodeFallback(val html: String) : ParsedHtmlBlock
}

private val HTML_LANG_CLASS_RE = Regex("""(?:language-|lang-)([a-zA-Z0-9_+-]+)""", RegexOption.IGNORE_CASE)
private val HTML_BLOCK_SEGMENT_RE = Regex(
    """<(h[1-6]|p|div|center|blockquote)\b([^>]*)>([\s\S]*?)</\1\s*>""",
    RegexOption.IGNORE_CASE,
)

internal fun normalizeHtmlCellContent(raw: String): String {
    val noComments = HTML_COMMENT_RE.replace(raw, "")
    return noComments
        .replace(Regex("""\r\n?"""), "\n")
        .replace(Regex("""\s*\n\s*"""), " ")
        .replace(Regex("""\s*(</?br\b[^>]*/?\s*>)\s*""", RegexOption.IGNORE_CASE), "$1")
        .trim()
}

private fun parseHtmlTableBlock(innerHtml: String): List<ParsedHtmlTableRow> {
    val theadRanges = HTML_THEAD_RE.findAll(innerHtml).map { it.range }.toList()
    val rows = ArrayList<ParsedHtmlTableRow>()
    for (trMatch in HTML_TR_RE.findAll(innerHtml)) {
        val inThead = theadRanges.any { r -> trMatch.range.first >= r.first && trMatch.range.last <= r.last }
        val trBody = trMatch.groupValues[1]
        val cells = ArrayList<ParsedHtmlTableCell>()
        for (cellMatch in HTML_CELL_RE.findAll(trBody)) {
            val tagName = cellMatch.groupValues[1].lowercase()
            val attrs = parseHtmlTag("<$tagName ${cellMatch.groupValues[2]}>")?.attrs.orEmpty()
            val isHeader = tagName == "th" || inThead
            val align = parseHtmlAlignment(attrs) ?: TextAlign.Start
            val content = normalizeHtmlCellContent(cellMatch.groupValues[3])
            cells.add(ParsedHtmlTableCell(content = content, isHeader = isHeader, alignment = align))
        }
        if (cells.isNotEmpty()) {
            rows.add(ParsedHtmlTableRow(cells = cells, isHeaderRow = inThead || cells.all { it.isHeader }))
        }
    }
    return rows
}

private fun tryParseStandaloneImage(cleanHtml: String): ParsedHtmlBlock.ImageBlock? {
    val imgMatches = HTML_IMG_TAG_RE.findAll(cleanHtml).toList()
    if (imgMatches.size != 1) return null
    val imgMatch = imgMatches[0]
    val captionMatch = HTML_FIGCAPTION_RE.find(cleanHtml)
    // 移除 <img ...>、<figcaption>...</figcaption> 以及外层包装标签后不应残留正文
    var remainder = cleanHtml.replace(imgMatch.value, "")
    if (captionMatch != null) remainder = remainder.replace(captionMatch.value, "")
    remainder = remainder.replace(Regex("""</?(?:p|div|center|figure|a)\b[^>]*>""", RegexOption.IGNORE_CASE), "").trim()
    if (remainder.isNotEmpty()) return null

    val imgTag = parseHtmlTag("<img ${imgMatch.groupValues[1]}>") ?: return null
    val src = imgTag.attrs["src"]?.trim().orEmpty()
    if (src.isEmpty()) return null
    val alt = imgTag.attrs["alt"]?.trim().orEmpty()
        .ifBlank { imgTag.attrs["title"]?.trim().orEmpty() }
    val caption = captionMatch?.groupValues?.get(1)?.let(::normalizeHtmlCellContent)?.takeIf { it.isNotBlank() }
    val outerTag = Regex("""^<\s*(p|div|center|figure)\b([^>]*)>""", RegexOption.IGNORE_CASE).find(cleanHtml)
    val align = when {
        outerTag?.groupValues?.get(1)?.equals("center", ignoreCase = true) == true -> TextAlign.Center
        outerTag != null -> parseHtmlAlignment(parseHtmlTag("<${outerTag.groupValues[1]} ${outerTag.groupValues[2]}>")?.attrs.orEmpty()) ?: TextAlign.Start
        else -> parseHtmlAlignment(imgTag.attrs) ?: TextAlign.Start
    }
    return ParsedHtmlBlock.ImageBlock(src = src, alt = alt, caption = caption, align = align)
}

internal fun classifyHtmlBlock(rawHtml: String): ParsedHtmlBlock {
    val trimmedRaw = rawHtml.removeSuffix("\n").trim()
    if (trimmedRaw.isEmpty()) return ParsedHtmlBlock.Empty
    val noComments = HTML_COMMENT_RE.replace(trimmedRaw, "").trim()
    if (noComments.isEmpty()) return ParsedHtmlBlock.Empty
    if (DETAILS_CLOSE_RE.matches(noComments)) return ParsedHtmlBlock.Empty
    if (RAW_HTML_DOC_RE.containsMatchIn(noComments)) {
        return ParsedHtmlBlock.RawCodeFallback(trimmedRaw)
    }
    if (ONLY_HR_RE.matches(noComments)) return ParsedHtmlBlock.HorizontalRule
    if (ONLY_BR_RE.matches(noComments)) {
        val count = Regex("""</?br\b""", RegexOption.IGNORE_CASE).findAll(noComments).count().coerceIn(1, 4)
        return ParsedHtmlBlock.LineBreaks(count)
    }
    if (ONLY_EMPTY_ANCHOR_RE.matches(noComments)) return ParsedHtmlBlock.Empty

    PRE_BLOCK_RE.matchEntire(noComments)?.let { m ->
        val codeAttrs = m.groupValues[1]
        val rawBody = if (m.groups[2] != null) m.groupValues[2] else m.groupValues[3]
        val lang = HTML_LANG_CLASS_RE.find(codeAttrs)?.groupValues?.get(1)?.lowercase()
        val decoded = decodeHtmlEntities(rawBody).removePrefix("\n").removeSuffix("\n")
        return ParsedHtmlBlock.CodeSnippet(code = decoded, language = lang)
    }

    HTML_TABLE_RE.matchEntire(noComments)?.let { m ->
        val parsedRows = parseHtmlTableBlock(m.groupValues[1])
        if (parsedRows.isNotEmpty()) return ParsedHtmlBlock.HtmlTable(parsedRows)
    }

    tryParseStandaloneImage(noComments)?.let { return it }

    if (!HTML_KNOWN_BLOCK_OPEN_RE.containsMatchIn(noComments)) {
        return ParsedHtmlBlock.RawCodeFallback(trimmedRaw)
    }

    // 拆解顶层常见块级标签（<h1>..<h6>、<p>、<div>、<center>、<blockquote>）保留对齐与语义；
    // 若出现同类标签嵌套则保留完整片段交由内联 HTML 栈安全处理。
    val matches = HTML_BLOCK_SEGMENT_RE.findAll(noComments).toList()
    val hasSameTagNesting = matches.any { seg ->
        val tagName = seg.groupValues[1].lowercase()
        Regex("""<$tagName\b""", RegexOption.IGNORE_CASE).containsMatchIn(seg.groupValues[3])
    }
    val items = ArrayList<HtmlFragmentItem>()
    if (hasSameTagNesting) {
        val outerAlign = Regex("""^<\s*(div|center|p)\b([^>]*)>""", RegexOption.IGNORE_CASE).find(noComments)?.let { m ->
            if (m.groupValues[1].equals("center", ignoreCase = true)) TextAlign.Center
            else parseHtmlAlignment(parseHtmlTag("<${m.groupValues[1]} ${m.groupValues[2]}>")?.attrs.orEmpty())
        } ?: TextAlign.Start
        val flat = normalizeHtmlCellContent(noComments)
        if (flat.isNotEmpty()) items.add(HtmlFragmentItem(inlineMarkdown = flat, align = outerAlign))
    } else {
        var cursor = 0
        for (seg in matches) {
            if (seg.range.first > cursor) {
                val between = normalizeHtmlCellContent(noComments.substring(cursor, seg.range.first))
                if (between.isNotEmpty()) items.add(HtmlFragmentItem(inlineMarkdown = between))
            }
            val tagName = seg.groupValues[1].lowercase()
            val attrs = parseHtmlTag("<$tagName ${seg.groupValues[2]}>")?.attrs.orEmpty()
            val align = if (tagName == "center") TextAlign.Center else (parseHtmlAlignment(attrs) ?: TextAlign.Start)
            val headingLevel = if (tagName.length == 2 && tagName[0] == 'h' && tagName[1] in '1'..'6') {
                tagName[1] - '0'
            } else 0
            val inner = normalizeHtmlCellContent(seg.groupValues[3])
            if (inner.isNotEmpty()) {
                items.add(
                    HtmlFragmentItem(
                        inlineMarkdown = inner,
                        align = align,
                        headingLevel = headingLevel,
                        isQuote = tagName == "blockquote",
                    ),
                )
            }
            cursor = seg.range.last + 1
        }
        if (cursor < noComments.length) {
            val tail = normalizeHtmlCellContent(noComments.substring(cursor))
            if (tail.isNotEmpty()) items.add(HtmlFragmentItem(inlineMarkdown = tail))
        }
    }
    return if (items.isEmpty()) ParsedHtmlBlock.Empty else ParsedHtmlBlock.RichFragment(items)
}
