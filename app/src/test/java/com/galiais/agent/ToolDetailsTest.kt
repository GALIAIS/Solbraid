package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolDetailsTest {
    @Test fun statusOnlyUpdatesKeepInputsOutputsAndToolNames() {
        val original = TimelineItem.ToolCall("t", "read_file", "{\"Path\":\"/workspace/sample.txt\"}", "File content", ItemStatus.RUNNING)
        val update = TimelineItem.ToolCall("t", "工具调用", "{}", null, ItemStatus.COMPLETED)
        assertEquals(original.copy(status = ItemStatus.COMPLETED), update.preserveToolDetails(original))
    }

    @Test fun repeatedClaudeAnnouncementsDoNotEraseCompletedResultsOrRestartTools() {
        val finished = TimelineItem.ToolCall("t", "Read", "{\"file_path\":\"sample.txt\"}", "File content", ItemStatus.COMPLETED)
        val announced = finished.copy(result = null, input = "{}", status = ItemStatus.RUNNING)
        assertEquals(finished, announced.preserveToolDetails(finished, preserveStatus = true))
        val command = TimelineItem.CommandRun("c", "cat sample.txt", "/workspace", "OUT", 0, ItemStatus.COMPLETED)
        assertEquals(command, command.copy(command = "", output = "", cwd = null, exitCode = null, status = ItemStatus.RUNNING)
            .preserveToolDetails(command, preserveStatus = true))
    }

    @Test fun structuredResultsKeepBothOutputStreamsAndErrors() {
        assertEquals("OUT\nstderr:\nERR", toolValueText(JSONObject().put("stdout", "OUT").put("stderr", "ERR")))
        assertTrue(toolValueText(JSONObject().put("error", JSONObject().put("message", "Access denied"))).contains("Access denied"))
        assertTrue(toolValueText(JSONObject().put("stdout", "").put("stderr", "").put("error", "Access denied")).contains("Access denied"))
        assertEquals("false", toolValueText(false))
    }

    @Test fun embeddedResourcesAndCodexContentItemsRemainReadable() {
        val content = JSONArray().put(JSONObject().put("type", "inputText").put("text", "CODEX_OUTPUT"))
            .put(JSONObject().put("type", "resource").put("resource", JSONObject().put("text", "RESOURCE_OUTPUT")))
        assertEquals("CODEX_OUTPUT\nRESOURCE_OUTPUT", toolOutputText(content))
        assertEquals("same", toolOutputText("same", JSONArray().put(JSONObject().put("type", "text").put("text", "same"))))
    }

    @Test fun stringEncodedAcpArgumentsCanBeClassifiedWithoutLosingTheOriginalText() {
        assertEquals("cat sample.txt", toolInputObject("{\"CommandLine\":\"cat sample.txt\"}")?.getString("CommandLine"))
        assertNull(toolInputObject("unstructured arguments"))
    }
}
