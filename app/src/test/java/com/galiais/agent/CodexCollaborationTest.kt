package com.galiais.agent

import com.galiais.agent.engine.CodexTurnMode
import com.galiais.agent.engine.effectiveCodexCollaborationMode
import org.junit.Assert.*
import org.junit.Test

class CodexCollaborationTest {
    @Test fun inheritedPlanModeIsExplicitInTheTurnRequest() {
        val displayed = effectiveCodexCollaborationMode(null, "plan")
        val request = CodexTurnMode(null, "plan").toJson("test-model", null)
        assertEquals("plan", displayed)
        assertEquals(displayed, request.getString("mode"))
        val settings = request.getJSONObject("settings")
        assertEquals("test-model", settings.getString("model"))
        assertTrue(settings.has("reasoning_effort"))
        assertTrue(settings.isNull("reasoning_effort"))
        assertTrue(settings.has("developer_instructions"))
        assertTrue(settings.isNull("developer_instructions"))
    }

    @Test fun conversationOverridesDefaultsAndPreservesServerDefinedModes() {
        for (mode in listOf("default", "plan", "pair-review")) {
            val turn = CodexTurnMode(mode, if (mode == "plan") "default" else "plan")
            assertEquals(mode, turn.mode)
            assertEquals(mode, turn.toJson("test-model", "high").getString("mode"))
            assertEquals("high", turn.toJson("test-model", "high").getJSONObject("settings").getString("reasoning_effort"))
        }
        assertEquals("default", CodexTurnMode(null, "default").mode)
        assertEquals("plan", effectiveCodexCollaborationMode("", "plan"))
    }

    @Test fun nextTurnSelectionDoesNotChangeTheSubmittedPlanMode() {
        val submitted = CodexTurnMode("plan", "default")
        assertFalse(submitted.matchesSelection("default", "default"))
        assertEquals("plan", submitted.mode)
        assertTrue(submitted.matchesSelection("plan", "plan"))

        val execution = CodexTurnMode("default", "default")
        assertFalse(execution.matchesSelection("plan", "default"))
        assertEquals("default", execution.mode)
    }

    @Test fun lateServerSettingsDoNotOverwriteANewGlobalDefault() {
        val inherited = CodexTurnMode(null, "plan")
        assertTrue(inherited.matchesSelection(null, "plan"))
        assertFalse(inherited.matchesSelection(null, "default"))
        assertFalse(inherited.matchesSelection("default", "plan"))
        assertEquals("plan", inherited.mode)

        val explicit = CodexTurnMode("plan", "default")
        assertTrue(explicit.matchesSelection("plan", "plan"))
    }
}
