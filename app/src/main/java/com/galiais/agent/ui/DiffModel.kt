package com.galiais.agent.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf

internal data class DiffLine(val kind: Char, val text: String, val oldNumber: Int?, val newNumber: Int?)
internal data class DiffSummary(val added: Int, val removed: Int, val firstChangedLine: Int, val lineCount: Int, val maxLineNumber: Int)

/** 超过此长度的单行（如压缩 JSON/SVG）自动折行显示，避免撑爆整块横滚宽度与 Skia 字形缓存。 */
internal const val MAX_SYNC_PAN_LINE_CHARS = 4_000

/** 估算文本等宽显示列宽（Tab 计 4 列，非 ASCII 宽字符计 2 列，其余计 1 列）。 */
internal fun estimateTextDisplayColumns(text: CharSequence, start: Int = 0, end: Int = text.length): Int {
    val safeStart = start.coerceIn(0, text.length)
    val safeEnd = end.coerceIn(safeStart, text.length)
    var cols = 0
    for (i in safeStart until safeEnd) {
        val ch = text[i]
        cols += when {
            ch == '\t' -> 4
            ch.code > 0x7F -> 2
            else -> 1
        }
    }
    return cols
}

/** 扫描可见差异行（上限 scanLimit 行）的最大显示列宽，忽略 hunk 头与超长压缩行。 */
internal fun estimateDiffMaxDisplayColumns(parsed: IndexedDiff, visibleCount: Int, scanLimit: Int = 1_500): Int {
    val limit = minOf(parsed.size, visibleCount, scanLimit)
    var maxCols = 0
    for (row in 0 until limit) {
        if (parsed.kindAt(row) == '@') continue
        val len = parsed.lengthAt(row)
        if (len <= 0 || len > MAX_SYNC_PAN_LINE_CHARS) continue
        val cols = estimateTextDisplayColumns(parsed.source, parsed.startAt(row), parsed.endAt(row))
        if (cols > maxCols) maxCols = cols
    }
    return maxCols
}

/** 扫描 Pair<Char, String> 行级差异列表的最大显示列宽。 */
internal fun estimatePairDiffMaxDisplayColumns(lines: List<Pair<Char, String>>, scanLimit: Int = 1_500): Int {
    val limit = minOf(lines.size, scanLimit)
    var maxCols = 0
    for (row in 0 until limit) {
        val text = lines[row].second
        if (text.isEmpty() || text.length > MAX_SYNC_PAN_LINE_CHARS) continue
        val cols = estimateTextDisplayColumns(text)
        if (cols > maxCols) maxCols = cols
    }
    return maxCols
}

/** 为 Pair<Char, String> 行级差异中的相邻删/增块计算行内字符差异区间。 */
internal fun pairedInlineHighlightForPairRow(lines: List<Pair<Char, String>>, row: Int): IntRange? {
    if (row !in lines.indices) return null
    val kind = lines[row].first
    if (kind != '-' && kind != '+') return null
    if (kind == '-') {
        var minusStart = row
        while (minusStart > 0 && lines[minusStart - 1].first == '-') minusStart--
        var minusEnd = row
        while (minusEnd + 1 < lines.size && lines[minusEnd + 1].first == '-') minusEnd++
        val offsetInBlock = row - minusStart
        val plusStart = minusEnd + 1
        var plusEnd = plusStart - 1
        while (plusEnd + 1 < lines.size && lines[plusEnd + 1].first == '+') plusEnd++
        val partnerIdx = plusStart + offsetInBlock
        if (partnerIdx > plusEnd || partnerIdx >= lines.size) return null
        return computeInlineCharHighlights(lines[row].second, lines[partnerIdx].second).first
    } else {
        var plusStart = row
        while (plusStart > 0 && lines[plusStart - 1].first == '+') plusStart--
        val offsetInBlock = row - plusStart
        val minusEnd = plusStart - 1
        if (minusEnd < 0 || lines[minusEnd].first != '-') return null
        var minusStart = minusEnd
        while (minusStart > 0 && lines[minusStart - 1].first == '-') minusStart--
        val partnerIdx = minusStart + offsetInBlock
        if (partnerIdx > minusEnd) return null
        return computeInlineCharHighlights(lines[partnerIdx].second, lines[row].second).second
    }
}

/**
 * 整块同步横向滚动控制器（零重组、无 Layout 阶段状态写入、支持 Column 与 LazyColumn 锁步平移与惯性 Fling）。
 * 容器层统一接管横向手势，单行仅在 placement 阶段读取 scrollPx 平移，彻底消除逐行拖动与多行 maxValue 抢占回弹。
 */
@Stable
internal class SyncedHorizontalScrollController(
    initialContentWidthPx: Int = 0,
) : ScrollableState {
    val scrollPxState = mutableFloatStateOf(0f)
    var viewportWidthPx: Int = 0
        private set
    var contentWidthPx: Int = initialContentWidthPx.coerceAtLeast(0)
        private set

    private val delegate = ScrollableState { delta -> consumeDelta(delta) }

    val scrollPx: Float
        get() = scrollPxState.floatValue

    val maxScrollPx: Float
        get() = (contentWidthPx - viewportWidthPx).coerceAtLeast(0).toFloat()

    override val isScrollInProgress: Boolean
        get() = delegate.isScrollInProgress

    override val canScrollForward: Boolean
        get() = scrollPxState.floatValue < maxScrollPx - 0.5f

    override val canScrollBackward: Boolean
        get() = scrollPxState.floatValue > 0.5f

    override val lastScrolledForward: Boolean
        get() = delegate.lastScrolledForward

    override val lastScrolledBackward: Boolean
        get() = delegate.lastScrolledBackward

    override suspend fun scroll(
        scrollPriority: MutatePriority,
        block: suspend ScrollScope.() -> Unit,
    ) = delegate.scroll(scrollPriority, block)

    override fun dispatchRawDelta(delta: Float): Float = delegate.dispatchRawDelta(delta)

    fun updateEstimatedContentWidth(widthPx: Int) {
        if (widthPx > contentWidthPx) contentWidthPx = widthPx
    }

    fun reportViewportWidth(widthPx: Int) {
        if (widthPx > 0) viewportWidthPx = widthPx
    }

    fun reportContentWidth(widthPx: Int) {
        if (widthPx > contentWidthPx) contentWidthPx = widthPx
    }

    fun clampedScrollPx(currentViewportWidthPx: Int = viewportWidthPx): Float {
        val max = (contentWidthPx - currentViewportWidthPx).coerceAtLeast(0).toFloat()
        return scrollPxState.floatValue.coerceIn(0f, max)
    }

    fun consumeDelta(delta: Float): Float {
        val max = maxScrollPx
        if (max <= 0f) return 0f
        val current = scrollPxState.floatValue.coerceIn(0f, max)
        val next = (current + delta).coerceIn(0f, max)
        scrollPxState.floatValue = next
        return next - current
    }

    fun reset() {
        scrollPxState.floatValue = 0f
    }
}

/** Only offsets and line numbers are retained; visible rows materialize their text on demand. */
internal class IndexedDiff(val source: String, private val index: IntArray, val summary: DiffSummary) {
    val size: Int get() = index.size / 5
    internal fun startAt(row: Int): Int = index[row * 5]
    internal fun endAt(row: Int): Int = index[row * 5 + 1]
    internal fun lengthAt(row: Int): Int = index[row * 5 + 1] - index[row * 5]
    internal fun kindAt(row: Int): Char = index[row * 5 + 2].toChar()
    operator fun get(row: Int): DiffLine {
        require(row in 0 until size)
        val at = row * 5
        return DiffLine(index[at + 2].toChar(), source.substring(index[at], index[at + 1]),
            index[at + 3].takeIf { it >= 0 }, index[at + 4].takeIf { it >= 0 })
    }
}

private val hunkHeader = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*")
private val summaryCache = LinkedHashMap<String, DiffSummary>(64, 0.75f, true)
private var summaryCacheChars = 0

/** Statistics do not construct or cache display rows. Exact keys prevent hash-collision errors. */
internal fun diffSummary(diff: String, checkCancelled: () -> Unit = {}): DiffSummary {
    synchronized(summaryCache) { summaryCache[diff]?.let { return it } }
    val summary = scanDiff(diff, checkCancelled)
    cacheDiffSummary(diff, summary)
    return summary
}

private fun cacheDiffSummary(diff: String, summary: DiffSummary) {
    if (diff.length > 512 * 1024) return
    synchronized(summaryCache) {
        if (summaryCache.put(diff, summary) == null) summaryCacheChars += diff.length
        while (summaryCache.size > 256 || summaryCacheChars > 2 * 1024 * 1024) {
            val eldest = summaryCache.entries.iterator()
            summaryCacheChars -= eldest.next().key.length
            eldest.remove()
        }
    }
}

internal fun indexDiff(diff: String, checkCancelled: () -> Unit = {}): IndexedDiff {
    var index = IntArray(5 * minOf(256, diff.length / 20 + 1))
    var used = 0
    val summary = scanDiff(diff, checkCancelled) { start, end, kind, old, new ->
        if (used + 5 > index.size) index = index.copyOf(maxOf(used + 5, index.size * 2))
        index[used++] = start; index[used++] = end; index[used++] = kind.code
        index[used++] = old; index[used++] = new
    }
    cacheDiffSummary(diff, summary)
    return IndexedDiff(diff, index.copyOf(used), summary)
}

private fun scanDiff(
    diff: String,
    checkCancelled: () -> Unit = {},
    onLine: ((Int, Int, Char, Int, Int) -> Unit)? = null,
): DiffSummary {
    var offset = 0; var rows = 0; var old = 0; var new = 0
    var oldRemaining = 0; var newRemaining = 0
    var added = 0; var removed = 0; var fallbackAdded = 0; var fallbackRemoved = 0
    var firstPlus = 0; var firstHunk = 0; var hadHunk = false
    var maxLineNumber = 0
    while (offset < diff.length) {
        if (rows % 512 == 0) checkCancelled()
        val start = offset
        val newline = diff.indexOf('\n', start).let { if (it < 0) diff.length else it }
        val end = if (newline > start && diff[newline - 1] == '\r') newline - 1 else newline
        offset = newline + 1
        val raw = diff.substring(start, end)
        val inHunk = oldRemaining > 0 || newRemaining > 0
        if (!inHunk && (raw.startsWith("diff ") || raw.startsWith("index ") || raw.startsWith("--- ") || raw.startsWith("+++ "))) continue
        val header = if (raw.startsWith("@@ ")) hunkHeader.matchEntire(raw) else null
        var kind = ' '; var contentStart = start; var oldNumber = -1; var newNumber = -1
        when {
            header != null -> {
                old = header.groupValues[1].toIntOrNull() ?: 0
                new = header.groupValues[3].toIntOrNull() ?: 0
                oldRemaining = header.groupValues[2].let { if (it.isEmpty()) 1 else it.toIntOrNull() ?: 0 }
                newRemaining = header.groupValues[4].let { if (it.isEmpty()) 1 else it.toIntOrNull() ?: 0 }
                hadHunk = true
                if (firstHunk == 0 && new > 0) firstHunk = new
                kind = '@'
            }
            raw.startsWith("+") -> {
                kind = '+'; contentStart++; newNumber = new++
                if (firstPlus == 0 && newNumber > 0) firstPlus = newNumber
                fallbackAdded++; if (inHunk) { added++; newRemaining-- }
            }
            raw.startsWith("-") -> {
                kind = '-'; contentStart++; oldNumber = old++
                fallbackRemoved++; if (inHunk) { removed++; oldRemaining-- }
            }
            raw.startsWith("\\") -> kind = '\\'
            raw.isEmpty() && rows == 0 -> continue
            else -> {
                if (raw.startsWith(" ")) contentStart++
                oldNumber = old++; newNumber = new++
                if (inHunk) { oldRemaining--; newRemaining-- }
            }
        }
        onLine?.invoke(contentStart, end, kind, oldNumber, newNumber)
        maxLineNumber = maxOf(maxLineNumber, oldNumber, newNumber)
        rows++
    }
    return DiffSummary(if (hadHunk) added else fallbackAdded, if (hadHunk) removed else fallbackRemoved,
        firstPlus.takeIf { it > 0 } ?: firstHunk.takeIf { it > 0 } ?: 1, rows, maxLineNumber)
}

internal fun firstChangedNewLine(diff: String): Int = diffSummary(diff).firstChangedLine
fun diffStats(diff: String): Pair<Int, Int> = diffSummary(diff).let { it.added to it.removed }

/** 计算相邻删/增两行的精确字符级差异区间（用于行内词级高亮）。 */
internal fun computeInlineCharHighlights(oldText: String, newText: String): Pair<IntRange?, IntRange?> {
    if (oldText == newText || oldText.length > 500 || newText.length > 500) return null to null
    val minLen = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (suffix < (minLen - prefix) && oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
    if (prefix == 0 && suffix == 0) return null to null
    val oldEnd = oldText.length - suffix
    val newEnd = newText.length - suffix
    val oldRange = if (oldEnd > prefix) prefix until oldEnd else null
    val newRange = if (newEnd > prefix) prefix until newEnd else null
    return oldRange to newRange
}

/** 为连续 `-` 块与紧随的 `+` 块按行配对计算字符级差异区间。 */
internal fun pairedInlineHighlightForRow(parsed: IndexedDiff, row: Int): IntRange? {
    val line = parsed[row]
    if (line.kind != '-' && line.kind != '+') return null
    if (line.kind == '-') {
        var minusStart = row
        while (minusStart > 0 && parsed[minusStart - 1].kind == '-') minusStart--
        var minusEnd = row
        while (minusEnd + 1 < parsed.size && parsed[minusEnd + 1].kind == '-') minusEnd++
        val offsetInBlock = row - minusStart
        val plusStart = minusEnd + 1
        var plusEnd = plusStart - 1
        while (plusEnd + 1 < parsed.size && parsed[plusEnd + 1].kind == '+') plusEnd++
        val partnerIdx = plusStart + offsetInBlock
        if (partnerIdx > plusEnd || partnerIdx >= parsed.size) return null
        return computeInlineCharHighlights(line.text, parsed[partnerIdx].text).first
    } else {
        var plusStart = row
        while (plusStart > 0 && parsed[plusStart - 1].kind == '+') plusStart--
        val offsetInBlock = row - plusStart
        val minusEnd = plusStart - 1
        if (minusEnd < 0 || parsed[minusEnd].kind != '-') return null
        var minusStart = minusEnd
        while (minusStart > 0 && parsed[minusStart - 1].kind == '-') minusStart--
        val partnerIdx = minusStart + offsetInBlock
        if (partnerIdx > minusEnd) return null
        return computeInlineCharHighlights(parsed[partnerIdx].text, line.text).second
    }
}
