package com.galiais.agent.ui.files

import org.json.JSONArray
import org.json.JSONObject

internal data class JsonTreeRow(val path: String, val depth: Int, val keyLabel: String, val valuePreview: String, val expandable: Boolean)

/** Iterators bound memory to tree depth; reaching the row limit stops visiting siblings too.
 * Search emits only matching paths and their ancestors, so unrelated containers cannot exhaust
 * the display budget before a late match is visited. */
internal fun flattenJsonTree(
    parsed: Any?, collapsed: Map<String, Boolean>, query: String,
    limit: Int = 1500, checkCancelled: () -> Unit = {},
): List<JsonTreeRow> {
    data class Entry(val node: Any?, val path: String, val key: String, val depth: Int)
    data class Frame(val entries: Iterator<Entry>, val parent: JsonTreeRow?)
    val stack = java.util.ArrayDeque<Frame>()
    stack.add(Frame(listOf(Entry(parsed, "$", "$", 0)).iterator(), null))
    val out = ArrayList<JsonTreeRow>()
    val emitted = HashSet<String>()
    val q = query.trim()
    fun emit(row: JsonTreeRow) {
        if (out.size < limit && emitted.add(row.path)) out += row
    }
    while (stack.isNotEmpty() && out.size < limit) {
        checkCancelled()
        val frame = stack.peekLast()!!
        if (!frame.entries.hasNext()) { stack.removeLast(); continue }
        val (node, path, key, depth) = frame.entries.next()
        val container = node is JSONObject || node is JSONArray
        val atDepthLimit = depth >= 128
        val preview = when (node) {
            is JSONObject -> "{ ${node.length()} 键 }"
            is JSONArray -> "[ ${node.length()} 项 ]"
            else -> node?.toString() ?: "null"
        }
        val row = JsonTreeRow(path, depth, key, preview.take(240) + if (container && atDepthLimit) "（层级过深，请查看源码）" else "", container && !atDepthLimit)
        if (q.isEmpty()) emit(row)
        else if (key.contains(q, true) || (!container && preview.contains(q, true))) {
            for (ancestor in stack) ancestor.parent?.let(::emit)
            emit(row)
        }
        if (container && !atDepthLimit && (collapsed[path] != true || q.isNotEmpty())) {
            val children = when (node) {
                is JSONObject -> node.keys().asSequence().map { k ->
                    Entry(node.opt(k), "$path[${JSONObject.quote(k)}]", k, depth + 1)
                }
                is JSONArray -> (0 until node.length()).asSequence().map { i -> Entry(node.opt(i), "$path[$i]", "[$i]", depth + 1) }
                else -> emptySequence()
            }
            stack.add(Frame(children.iterator(), row))
        }
    }
    return out
}
