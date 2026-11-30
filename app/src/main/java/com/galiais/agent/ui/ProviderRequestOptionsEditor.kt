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
}

@Composable
internal fun ProviderRequestOptionsEditor(draft: ProviderRequestOptionsDraft, initiallyOpen: Boolean, enabled: Boolean) {
    Collapsible(title = "请求参数", initiallyOpen = initiallyOpen) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("适用于使用此服务商的所有 Agent。留空沿用 Agent 默认值；显式设置在协议转换后生效。模型支持的参数和范围以服务商为准。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
            AgentOptionChips(
                title = "输出传输模式",
                options = listOf("auto" to "跟随 Agent", "stream" to "流式", "non_stream" to "非流式"),
                selected = draft.streamMode,
                onSelect = { if (enabled) draft.streamMode = it ?: "auto" },
            )
            Text("流式逐步返回内容；非流式等待完整响应后显示。两种模式均保留工具调用和用量信息。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
            for (field in providerParameterFields) {
                if (field.choices.isNotEmpty()) {
                    AgentOptionChips(title = field.label, options = listOf("" to "跟随 Agent") + field.choices,
                        selected = draft.fields[field.key].orEmpty(), onSelect = { if (enabled) draft.fields[field.key] = it.orEmpty() })
                    Text(field.hint, style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                } else {
                    val value = draft.fields[field.key].orEmpty()
                    val error = remember(value) {
                        if (value.isBlank()) null else runCatching { ProviderRequestOptions.fromFields("auto", mapOf(field.key to value), emptyMap()) }.exceptionOrNull()?.message
                    }
                    OutlinedTextField(value = value, onValueChange = { draft.fields[field.key] = it }, enabled = enabled,
                        label = { Text(field.label) }, placeholder = { Text("跟随 Agent") },
                        supportingText = { Text(error ?: field.hint) }, isError = error != null,
                        singleLine = field.key != "stop", shape = D.fieldShape, colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                }
            }
            Collapsible(title = "协议参数 JSON", initiallyOpen = draft.overrides.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("按实际使用的上游协议生效，覆盖上方同名参数并合并嵌套对象。可设置 JSON Schema、logit_bias、safetySettings 等。会话内容、模型、工具定义和传输模式由对应设置管理。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                    ProviderProtocol.entries.forEach { protocol ->
                        val value = draft.overrides[protocol.id].orEmpty()
                        val error = remember(value) {
                            if (value.isBlank()) null else runCatching { ProviderRequestOptions.fromFields("auto", emptyMap(), mapOf(protocol.id to value)) }.exceptionOrNull()?.message
                        }
                        OutlinedTextField(value = value, onValueChange = { draft.overrides[protocol.id] = it }, enabled = enabled,
                            label = { Text("${protocol.shortLabel} 参数 JSON") }, placeholder = { Text("{}") },
                            isError = error != null, supportingText = error?.let { message -> { Text(message) } },
                            minLines = 2, maxLines = 8, shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}
