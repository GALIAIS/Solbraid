package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.ProviderRequestOptions
import com.galiais.agent.engine.providerParameterFields
import org.json.JSONObject

internal class ProviderRequestOptionsDraft(initial: ProviderRequestOptions) {
    var streamMode by mutableStateOf(initial.streamMode)
    val fields = mutableStateMapOf<String, String>().apply {
        val obj = JSONObject(initial.parametersJson)
        obj.keys().forEach { put(it, obj.get(it).toString()) }
    }
    val overrides = mutableStateMapOf<String, String>().apply {
        val obj = JSONObject(initial.overridesJson)
        obj.keys().forEach { put(it, obj.getJSONObject(it).toString(2)) }
    }
    fun build() = ProviderRequestOptions.fromFields(streamMode, fields, overrides)

    val configuredCount: Int
        get() = (if (streamMode != "auto") 1 else 0) +
            fields.values.count { it.isNotBlank() } +
            overrides.values.count { it.isNotBlank() }
}

@Composable
internal fun ProviderRequestOptionsEditor(draft: ProviderRequestOptionsDraft, initiallyOpen: Boolean, enabled: Boolean) {
    val count = draft.configuredCount
    ProviderAccordionCard(
        title = "请求参数",
        subtitle = "输出传输模式、采样参数与协议级 JSON 覆写",
        badge = if (count > 0) "已配 $count 项" else null,
        icon = GaliaisIcons.Filter,
        initiallyOpen = initiallyOpen,
    ) {
        Text(
            "适用于使用此服务商的所有 Agent。留空沿用 Agent 默认值；显式设置在协议转换后生效。",
            style = MaterialTheme.typography.labelSmall,
            color = G.inkSubtle,
        )
        Text("输出传输模式", style = MaterialTheme.typography.labelMedium, color = G.ink)
        SegmentedPillBar(
            options = listOf("auto" to "跟随 Agent", "stream" to "流式", "non_stream" to "非流式"),
            selected = draft.streamMode,
            onSelect = { if (enabled) draft.streamMode = it },
        )
        Text(
            "流式逐步返回内容；非流式等待完整响应后显示，均保留工具调用与用量统计。",
            style = MaterialTheme.typography.labelSmall,
            color = G.inkSubtle,
        )
        for (field in providerParameterFields) {
            if (field.choices.isNotEmpty()) {
                AgentOptionChips(
                    title = field.label,
                    options = listOf("" to "跟随 Agent") + field.choices,
                    selected = draft.fields[field.key].orEmpty(),
                    onSelect = { if (enabled) draft.fields[field.key] = it.orEmpty() },
                )
                Text(field.hint, style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
            } else {
                val value = draft.fields[field.key].orEmpty()
                val error = remember(value) {
                    if (value.isBlank()) null else runCatching { ProviderRequestOptions.fromFields("auto", mapOf(field.key to value), emptyMap()) }.exceptionOrNull()?.message
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { draft.fields[field.key] = it },
                    enabled = enabled,
                    label = { Text(field.label) },
                    placeholder = { Text("跟随 Agent") },
                    supportingText = { Text(error ?: field.hint) },
                    isError = error != null,
                    singleLine = field.key != "stop",
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        val overrideCount = draft.overrides.values.count { it.isNotBlank() }
        ProviderAccordionCard(
            title = "协议参数 JSON",
            subtitle = "按实际使用的上游协议合并覆盖（JSON Schema / safetySettings 等）",
            badge = if (overrideCount > 0) "已配 $overrideCount 项" else null,
            icon = GaliaisIcons.Code,
            initiallyOpen = draft.overrides.isNotEmpty(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderProtocol.entries.forEach { protocol ->
                    val value = draft.overrides[protocol.id].orEmpty()
                    val error = remember(value) {
                        if (value.isBlank()) null else runCatching { ProviderRequestOptions.fromFields("auto", emptyMap(), mapOf(protocol.id to value)) }.exceptionOrNull()?.message
                    }
                    OutlinedTextField(
                        value = value,
                        onValueChange = { draft.overrides[protocol.id] = it },
                        enabled = enabled,
                        label = { Text("${protocol.shortLabel} 参数 JSON") },
                        placeholder = { Text("{}") },
                        isError = error != null,
                        supportingText = error?.let { message -> { Text(message) } },
                        minLines = 2,
                        maxLines = 8,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
