package com.galiais.agent.ui.files

internal data class CodeSymbolItem(val line: Int, val label: String, val kind: String)

private val symbolRegexes = listOf(
    "fn" to Regex("""^\s*+(?:(?:public|private|internal|protected|suspend|inline|override|async|export|default|static|final|pub)\s+)*(?:fun|function|def|fn|func)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
    "cls" to Regex("""^\s*+(?:(?:public|private|internal|protected|data|sealed|enum|abstract|export|default|pub)\s+)*(?:class|interface|object|struct|trait|enum)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
    "md" to Regex("""^(#{1,4})\s+(.+)$"""),
    "json" to Regex("""^\s{0,2}"([^"]{1,48})"\s*:\s*[\{\[]"""),
)

internal fun extractCodeSymbols(text: String, lang: String?, checkCancelled: () -> Unit = {}): List<CodeSymbolItem> {
    val out = ArrayList<CodeSymbolItem>()
    for ((idx, rawLine) in text.lineSequence().withIndex()) {
        if (out.size >= 150) break
        checkCancelled()
        // Declarations are at the start of the line. Avoid regex work on huge minified bodies.
        val line = rawLine.take(4096)
        for ((kind, regex) in symbolRegexes) {
            if (kind == "md" && lang != "markdown") continue
            if (kind == "json" && lang != "json") continue
            val m = regex.find(line) ?: continue
            val label = if (kind == "md") "${m.groupValues[1]} ${m.groupValues[2].trim()}" else m.groupValues[1]
            out += CodeSymbolItem(idx + 1, label, kind)
            break
        }
    }
    return out
}

/** Java regex can backtrack indefinitely even on a worker. Check cancellation and a CPU budget
 * during character access, including failed matches (where findAll never yields a result). */
internal class SearchBudgetExceeded : RuntimeException("正则表达式计算过久，请简化表达式")
private class SearchText(
    private val text: String,
    private val check: () -> Unit,
) : CharSequence {
    override val length: Int get() = text.length
    override fun get(index: Int): Char { check(); return text[index] }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = SearchText(text.substring(startIndex, endIndex), check)
    override fun toString(): String = text
}

internal fun findMatchRanges(
    text: String, query: String, useRegex: Boolean, caseSensitive: Boolean,
    checkCancelled: () -> Unit = {}, budgetNanos: Long = 250_000_000L, onLimit: () -> Unit = {},
): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    checkCancelled()
    val out = ArrayList<IntRange>()
    if (useRegex) {
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = runCatching { Regex(query, options) }.getOrNull() ?: return emptyList()
        val deadline = System.nanoTime() + budgetNanos
        var reads = 0
        val source = SearchText(text) {
            if (++reads % 1024 == 0) {
                checkCancelled()
                if (System.nanoTime() >= deadline) throw SearchBudgetExceeded()
            }
        }
        try {
            for (m in regex.findAll(source)) {
                checkCancelled()
                if (!m.range.isEmpty()) out += m.range
                if (out.size >= 500) break
                if (System.nanoTime() >= deadline) throw SearchBudgetExceeded()
            }
        } catch (_: SearchBudgetExceeded) {
            onLimit()
        } catch (_: StackOverflowError) {
            onLimit()
        }
        return out
    }
    var idx = text.indexOf(query, 0, ignoreCase = !caseSensitive)
    while (idx >= 0 && out.size < 500) {
        checkCancelled()
        out += idx until (idx + query.length)
        idx = text.indexOf(query, idx + query.length, ignoreCase = !caseSensitive)
    }
    return out
}

/** Select whole matches intersecting the inclusive window from sorted, non-overlapping hits. */
internal fun visibleMatchRanges(matches: List<IntRange>, visibleStart: Int, visibleEnd: Int): List<IntRange> {
    if (matches.isEmpty() || visibleStart > visibleEnd) return emptyList()
    var low = 0
    var high = matches.size
    while (low < high) {
        val mid = low + (high - low) / 2
        if (matches[mid].last < visibleStart) low = mid + 1 else high = mid
    }
    val first = low
    high = matches.size
    while (low < high) {
        val mid = low + (high - low) / 2
        if (matches[mid].first <= visibleEnd) low = mid + 1 else high = mid
    }
    return matches.subList(first, low)
}

/** All-or-nothing replacement: a timed-out expression never returns a partially edited document. */
internal fun replaceEditorMatches(text: String, query: String, replacement: String, useRegex: Boolean, caseSensitive: Boolean,
    checkCancelled: () -> Unit = {}, budgetNanos: Long = 1_000_000_000L): String {
    checkCancelled()
    if (query.isEmpty()) return text
    if (!useRegex) return text.replace(query, replacement, ignoreCase = !caseSensitive)
    val deadline = System.nanoTime() + budgetNanos
    fun checkBudget() {
        checkCancelled()
        if (System.nanoTime() >= deadline) throw SearchBudgetExceeded()
    }
    var reads = 0
    val source = SearchText(text) {
        if (++reads % 1024 == 0) checkBudget()
    }
    return try {
        val matcher = Regex(query, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
            .toPattern().matcher(source)
        val result = StringBuffer(text.length)
        while (matcher.find()) {
            checkBudget()
            // Equivalent to match.range.isEmpty() in Find: zero-width matches are not editable hits.
            if (matcher.start() == matcher.end()) continue
            // Keep Java/Kotlin replacement semantics, including numbered and named capture groups.
            matcher.appendReplacement(result, replacement)
        }
        checkBudget()
        matcher.appendTail(result).toString()
    } catch (_: StackOverflowError) { throw SearchBudgetExceeded() }
}
