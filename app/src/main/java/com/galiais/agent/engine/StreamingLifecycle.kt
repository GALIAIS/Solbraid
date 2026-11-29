package com.galiais.agent.engine

import org.json.JSONObject

internal fun codexHistoryItemIsStreaming(turnStatus: String, item: JSONObject, lastItem: Boolean): Boolean =
    turnStatus == "inProgress" && lastItem && item.isNull("completedAtMs") &&
        item.optString("status") !in setOf("completed", "failed", "interrupted") &&
        item.optString("type") in setOf("agentMessage", "reasoning", "plan")

/** A completed block may receive trailing text, but must never become live again. */
internal fun TimelineItem.appendStreamingText(delta: String, summaryIndex: Int? = null): TimelineItem = when (this) {
    is TimelineItem.AgentMessage -> copy(text = text + delta)
    is TimelineItem.Reasoning -> if (summaryIndex != null) {
        val parts = summaryParts.orEmpty()
        copy(summaryParts = parts + (summaryIndex to (parts[summaryIndex].orEmpty() + delta)))
    } else copy(text = text + if (text.endsWith("\n\n")) delta.trimStart('\n') else delta)
    else -> this
}

internal fun TimelineItem.finishStreaming(endedAt: Long): TimelineItem = when {
    this is TimelineItem.AgentMessage && streaming -> copy(streaming = false)
    this is TimelineItem.Reasoning && streaming -> copy(streaming = false, completedAtMs = completedAtMs ?: endedAt)
    this is TimelineItem.Plan && streaming -> copy(streaming = false)
    else -> this
}

/** Anthropic indices are scoped to a message; a tool block also ends preceding text. */
internal fun claudeStreamBoundaryMatches(itemId: String, messageId: String, eventType: String, index: Int): Boolean {
    val prefix = "$messageId:"
    if (!itemId.startsWith(prefix)) return false
    val blockIndex = itemId.removePrefix(prefix).toIntOrNull() ?: return false
    return when (eventType) {
        "content_block_start" -> blockIndex < index
        "content_block_stop" -> blockIndex == index
        "message_stop" -> true
        else -> false
    }
}
