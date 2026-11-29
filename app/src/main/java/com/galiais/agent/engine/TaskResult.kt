package com.galiais.agent.engine

/** A successful empty turn must never return an earlier task's answer. */
internal fun latestTaskReply(items: List<TimelineItem>): String {
    for (item in items.asReversed()) {
        if (item is TimelineItem.UserMessage) break
        if (item is TimelineItem.AgentMessage && item.text.isNotBlank()) return item.text
    }
    return ""
}
