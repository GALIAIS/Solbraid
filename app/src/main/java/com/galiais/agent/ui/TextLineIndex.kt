package com.galiais.agent.ui

/** Keeps source offsets only. Even a minified megabyte-long line has bounded layout work. */
internal class TextLineIndex private constructor(
    val source: String,
    private val starts: IntArray,
    private val ends: IntArray,
    private val numbers: IntArray,
    val lineCount: Int,
) {
    val size: Int get() = starts.size
    fun start(row: Int): Int = starts[row]
    fun end(row: Int): Int = ends[row]
    fun lineNumber(row: Int): Int = numbers[row]
    fun isContinuation(row: Int): Boolean = row > 0 && numbers[row] == numbers[row - 1]

    companion object {
        fun build(source: String, maxRowChars: Int = 2048, checkCancelled: () -> Unit = {}): TextLineIndex {
            require(maxRowChars >= 2)
            var starts = IntArray(128)
            var ends = IntArray(128)
            var numbers = IntArray(128)
            var size = 0
            fun add(start: Int, end: Int, number: Int) {
                if (size == starts.size) {
                    starts = starts.copyOf(size * 2)
                    ends = ends.copyOf(size * 2)
                    numbers = numbers.copyOf(size * 2)
                }
                starts[size] = start; ends[size] = end; numbers[size] = number
                size++
            }
            var rowStart = 0
            var line = 1
            var i = 0
            while (i < source.length) {
                if (i % 4096 == 0) checkCancelled()
                val c = source[i]
                if (c == '\r' || c == '\n') {
                    add(rowStart, i, line++)
                    if (c == '\r' && i + 1 < source.length && source[i + 1] == '\n') i++
                    rowStart = ++i
                } else if (i - rowStart >= maxRowChars) {
                    // Never cut a supplementary Unicode character in half.
                    val end = if (source[i - 1].isHighSurrogate() && c.isLowSurrogate()) i - 1 else i
                    add(rowStart, end, line)
                    rowStart = end
                } else i++
            }
            add(rowStart, source.length, line)
            checkCancelled()
            return TextLineIndex(source, starts.copyOf(size), ends.copyOf(size), numbers.copyOf(size), line)
        }
    }
}
