package com.galiais.agent.engine

import org.json.JSONObject

internal fun effectiveCodexCollaborationMode(selectedMode: String?, defaultMode: String): String =
    selectedMode?.takeIf { it.isNotBlank() } ?: defaultMode

/** Keeps the submitted turn independent of options selected for the next turn. */
internal data class CodexTurnMode(
    val selectedMode: String?,
    val defaultMode: String,
    val mode: String = effectiveCodexCollaborationMode(selectedMode, defaultMode),
) {
    fun matchesSelection(selectedMode: String?, defaultMode: String): Boolean =
        this.selectedMode == selectedMode && (selectedMode != null || this.defaultMode == defaultMode)

    fun toJson(model: String, effort: String?): JSONObject = jsonOf(
        "mode" to mode,
        "settings" to jsonOf("model" to model)
            .put("reasoning_effort", effort ?: JSONObject.NULL)
            .put("developer_instructions", JSONObject.NULL),
    )
}
