package com.galiais.agent

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.reasoningActivityLabel
import com.galiais.agent.ui.turnActivityLabel
import org.junit.Assert.*
import org.junit.Test

class ActivityStatusTest {
    private fun label(vararg items: TimelineItem, running: Boolean = true, paused: Boolean = false, focus: String? = null): String? {
        val block = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("user", "Task")) + items, emptyMap(), running).last()
        return turnActivityLabel(block, focus, paused)
    }

    @Test fun summariesFollowTheLatestHeadingOrPlainParagraph() {
        assertEquals("Checking results", reasoningActivityLabel("**Inspecting files**\nFirst part\n\n## Checking results\nSecond part"))
        assertEquals("Reviewing the result", reasoningActivityLabel("Reading the input\n\nReviewing the result"))
        assertEquals("Reviewing README.md", reasoningActivityLabel("Reviewing `README.md`"))
        assertNull(reasoningActivityLabel("**Incomplete heading"))
        assertNull(reasoningActivityLabel(" \n "))
    }

    @Test fun aFinishedTrailingItemAndOldFocusDoNotHideAnActiveCommand() {
        val command = TimelineItem.CommandRun("command", "cat README.md", null, "", null, ItemStatus.RUNNING)
        val finished = TimelineItem.ToolCall("tool", "search", "{}", "Done", ItemStatus.COMPLETED)
        assertEquals("正在读取文件", label(command, finished, focus = "Old plan focus"))
        assertEquals("正在运行命令", label(command.copy(command = "npm test"), finished))
        assertEquals("正在处理", label(command.copy(status = ItemStatus.COMPLETED), finished))
    }

    @Test fun currentActivitySupersedesReasoning() {
        val reasoning = TimelineItem.Reasoning("reason", "**Inspecting files**", streaming = true)
        assertEquals("Inspecting files", label(reasoning))
        assertEquals("正在编辑文件", label(reasoning, TimelineItem.FileEdit("edit", emptyList(), ItemStatus.RUNNING)))
        assertEquals("正在查看图片", label(reasoning, TimelineItem.ToolCall("image", "view_image", "{}", null, ItemStatus.RUNNING)))
        assertEquals("正在回复", label(reasoning, TimelineItem.AgentMessage("answer", "Reply", streaming = true, phase = "final_answer")))
    }

    @Test fun waitingAndCompletionOverrideStaleRunningItems() {
        val reasoning = TimelineItem.Reasoning("reason", "Checking files", streaming = true)
        assertEquals("等待确认", label(reasoning, paused = true))
        assertNull(label(reasoning, running = false))
        assertNull(label(reasoning, running = false, paused = true))
    }
}
