package com.galiais.agent.ui

internal data class DiffLine(val kind: Char, val text: String, val oldNumber: Int?, val newNumber: Int?)
internal data class DiffSummary(val added: Int, val removed: Int, val firstChangedLine: Int, val lineCount: Int, val maxLineNumber: Int)

/** Only offsets and line numbers are retained; visible rows materialize their text on demand. */
internal class IndexedDiff(val source: String, private val index: IntArray, val summary: DiffSummary) {
    val size: Int get() = index.size / 5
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
