package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.normalizedEndpoints
import com.galiais.agent.engine.suggestedProviderAuth
import com.galiais.agent.engine.maskApiKey
import com.galiais.agent.engine.newProviderId
import com.galiais.agent.engine.suggestProtocolForUrl
import com.galiais.agent.engine.validateProviderBaseUrl
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener

internal data class ProviderFormValidation(
    val nameError: String? = null,
    val baseUrlError: String? = null,
    val customProtocolError: String? = null,
    val priceRateError: String? = null,
    val extraBodyJsonError: String? = null,
) {
    val isValid: Boolean get() =
        nameError == null && baseUrlError == null && customProtocolError == null &&
            priceRateError == null && extraBodyJsonError == null
}

internal fun validateProviderForm(
    name: String,
    baseUrl: String,
    protocol: ProviderProtocol,
    customProtocolId: String,
    billingKind: String,
    priceRateText: String,
    extraBodyJson: String,
): ProviderFormValidation {
    // This validator returns a normalized URL on success and throws on invalid input.
    val baseUrlError = try {
        validateProviderBaseUrl(baseUrl)
        null
    } catch (error: Exception) {
        error.message ?: "请输入有效的服务商地址"
    }
    val translatorId = customProtocolId.trim()
    // Custom translators currently use plugin:<id>; the enum only has built-in protocols.
    val missingTranslator = (protocol.name == "CUSTOM" && translatorId.isEmpty()) ||
        (customProtocolId.isNotEmpty() && translatorId.isEmpty()) ||
        (translatorId.startsWith("plugin:") && translatorId.removePrefix("plugin:").isBlank())
    val priceRate = priceRateText.trim().toDoubleOrNull()
    val invalidPriceRate = billingKind !in setOf("plan", "free") &&
        (priceRate == null || !priceRate.isFinite() || priceRate < 0.0)
    val extraBody = extraBodyJson.trim()
    val invalidExtraBody = extraBody.isNotEmpty() && runCatching {
        val input = JSONTokener(extraBody)
        JSONObject(input)
        require(input.nextClean() == '\u0000') // Reject trailing data after the object, too.
    }.isFailure
    return ProviderFormValidation(
        nameError = if (name.trim().isEmpty()) "请输入服务商名称" else null,
        baseUrlError = baseUrlError,
        customProtocolError = if (missingTranslator) "请选择自定义协议转换器" else null,
        priceRateError = if (invalidPriceRate) "倍率须为大于等于 0 的数字" else null,
        extraBodyJsonError = if (invalidExtraBody) "扩展请求体须为合法 JSON 对象（例如 {\"temperature\": 0.7}）" else null,
    )
}

internal fun addUniqueModelId(existing: List<String>, rawInput: String): Pair<List<String>, Boolean> {
    val modelId = rawInput.trim()
    if (modelId.isEmpty() || existing.any { it.trim() == modelId }) return existing to false
    return (existing + modelId) to true
}

private fun parseModelMap(text: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val arrowIdx = line.indexOf("->")
        if (arrowIdx > 0) {
            val k = line.substring(0, arrowIdx).trim()
            val v = line.substring(arrowIdx + 2).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) result[k] = v
            continue
        }
        val eqIdx = line.indexOf('=')
        if (eqIdx > 0) {
            val k = line.substring(0, eqIdx).trim()
            val v = line.substring(eqIdx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) result[k] = v
        }
    }
    return result
}

private fun formatPairs(map: Map<String, String>, sep: String): String =
    map.entries.joinToString("\n") { "${it.key}$sep${it.value}" }

private fun parsePairs(text: String, sep: Char): Map<String, String> {
    val result = linkedMapOf<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val idx = line.indexOf(sep)
        if (idx > 0) result[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
    }
    return result
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderEditorDialog(
    app: GaliaisApplication,
    initial: CustomProvider?,
    onDismiss: () -> Unit,
    onSaved: (CustomProvider) -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val pluginTranslators = remember(hostPlugins) { if (hostPlugins.safeMode) emptyList() else hostPlugins.translators }
    val scope = rememberCoroutineScope()
    val id = remember(initial) { initial?.id ?: newProviderId() }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var protocol by remember(initial) { mutableStateOf(initial?.protocol ?: ProviderProtocol.OPENAI_CHAT) }
    var autoDetectProtocol by remember(initial) { mutableStateOf(initial?.autoDetectProtocol ?: true) }
    var authManuallySelected by remember(initial) { mutableStateOf(initial != null && !initial.autoDetectProtocol) }
    var customProtocolId by remember(initial) { mutableStateOf(initial?.customProtocolId ?: "") }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var authMode by remember(initial) { mutableStateOf(initial?.authMode ?: ProviderAuthMode.BEARER) }
    var apiKey by remember(initial) { mutableStateOf("") }
    val backupKeys = remember(initial) {
        mutableStateListOf<String>().apply {
            initial?.let { addAll(app.settings.providerApiKeys(it.id).drop(1)) }
        }
    }
    var newBackupKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var clearKey by remember(initial) { mutableStateOf(false) }
    var chatUrl by remember(initial) { mutableStateOf(initial?.chatUrl ?: "") }
    var responsesUrl by remember(initial) { mutableStateOf(initial?.responsesUrl ?: "") }
    var anthropicUrl by remember(initial) { mutableStateOf(initial?.anthropicUrl ?: "") }
    var geminiUrl by remember(initial) { mutableStateOf(initial?.geminiUrl ?: "") }
    var billingKind by remember(initial) { mutableStateOf(initial?.billingKind ?: "") }
    var priceRateText by remember(initial) {
        mutableStateOf(
            when {
                initial == null -> "1.0"
                initial.billingKind in setOf("plan", "free") -> "0.0"
                else -> initial.priceRate.toString()
            },
        )
    }
    val requestOptions = remember(initial) { ProviderRequestOptionsDraft(initial?.requestOptions ?: com.galiais.agent.engine.ProviderRequestOptions()) }
    var extraBodyJson by remember(initial) { mutableStateOf(initial?.extraBodyJson ?: "") }
    val currentSettings by app.settings.state.collectAsState()
    var setCodexDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.codexProviderId == initial.id) }
    var setClaudeDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.claudeProviderId == initial.id) }
    var setAgyDefault by remember(initial) { mutableStateOf(initial != null && currentSettings.agentProviders["antigravity"] == initial.id) }
    val models = remember(initial) {
        mutableStateListOf<String>().apply {
            addAll(initial?.models.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        }
    }
    var newModel by remember { mutableStateOf("") }
    var modelInputError by remember { mutableStateOf<String?>(null) }
    var modelMapText by remember(initial) { mutableStateOf(initial?.modelMap?.let { formatPairs(it, " -> ") } ?: "") }
    var headersText by remember(initial) { mutableStateOf(initial?.headers?.let { formatPairs(it, ": ") } ?: "") }
    var queryText by remember(initial) { mutableStateOf(initial?.queryParams?.let { formatPairs(it, "=") } ?: "") }
    var protocolMenu by remember { mutableStateOf(false) }
    var authMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>?>(null) }
    var lastRemoteCatalog by remember(initial) { mutableStateOf<List<String>>(emptyList()) }
    var managingSelectedModels by remember { mutableStateOf(false) }
    var detectedSetup by remember(initial) { mutableStateOf<Triple<String, CustomProvider, org.json.JSONObject>?>(null) }
    val suggestedProtocol = remember(baseUrl, protocol, customProtocolId, autoDetectProtocol) {
        if (customProtocolId.startsWith("plugin:") || autoDetectProtocol) null
        else suggestProtocolForUrl(baseUrl)?.takeIf { it != protocol }
    }
    var saveAttempted by remember(initial) { mutableStateOf(false) }
    var nameEdited by remember(initial) { mutableStateOf(false) }
    var baseUrlEdited by remember(initial) { mutableStateOf(false) }
    var customProtocolEdited by remember(initial) { mutableStateOf(false) }
    var priceRateEdited by remember(initial) { mutableStateOf(false) }
    var extraBodyJsonEdited by remember(initial) { mutableStateOf(false) }
    val validation = remember(name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson) {
        validateProviderForm(name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson)
    }
    val nameError = validation.nameError.takeIf { nameEdited || saveAttempted }
    val baseUrlError = validation.baseUrlError.takeIf { baseUrlEdited || saveAttempted }
    val customProtocolError = validation.customProtocolError.takeIf { customProtocolEdited || saveAttempted }
    val priceRateError = validation.priceRateError.takeIf { priceRateEdited || saveAttempted }
    val extraBodyJsonError = validation.extraBodyJsonError.takeIf { extraBodyJsonEdited || saveAttempted }
    val validationSummary = if (saveAttempted && !validation.isValid) {
        listOfNotNull(validation.nameError, validation.baseUrlError, validation.customProtocolError,
            validation.priceRateError, validation.extraBodyJsonError).joinToString("\n")
    } else null

    fun syncBillingDefaults(kind: String) {
        billingKind = kind
        priceRateText = if (kind in setOf("plan", "free")) "0.0" else if (priceRateText == "0.0" || priceRateText == "0" || priceRateText.isBlank()) "1.0" else priceRateText
    }

    fun addBackupKeyInput() {
        val entries = newBackupKey.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (entries.isEmpty()) return
        for (entry in entries) {
            if (entry !in backupKeys && backupKeys.size < 31) backupKeys.add(entry)
        }
        newBackupKey = ""
        clearKey = false
    }

    fun resolvedPool(): List<String>? {
        if (clearKey) return emptyList()
        val existingPrimary = if (apiKey.isBlank()) initial?.let { app.settings.providerApiKey(it.id) } else apiKey.trim()
        val pendingExtras = newBackupKey.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val extras = (backupKeys + pendingExtras).distinct()
        val combined = buildList {
            if (!existingPrimary.isNullOrBlank()) add(existingPrimary)
            extras.forEach { if (it !in this) add(it) }
        }
        val hadPool = (initial?.keyPoolCount ?: 0) > 1
        return if (apiKey.isNotBlank() || extras.isNotEmpty() || hadPool) combined else null
    }

    fun draftProvider(): CustomProvider {
        val effectiveRate = if (billingKind in setOf("plan", "free")) 0.0
        else priceRateText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
        val cleanExtra = extraBodyJson.trim()
        if (cleanExtra.isNotEmpty()) org.json.JSONObject(cleanExtra) // 校验合法 JSON 对象
        return CustomProvider(
            id = id,
            name = name.trim().ifEmpty { protocol.shortLabel },
            protocol = protocol,
            baseUrl = validateProviderBaseUrl(baseUrl),
            authMode = authMode,
            models = models.distinct(),
            modelMap = parseModelMap(modelMapText),
            modelEfforts = initial?.modelEfforts.orEmpty(),
            headers = parsePairs(headersText, ':'),
            queryParams = parsePairs(queryText, '='),
            hasApiKey = (initial?.hasApiKey == true && !clearKey) || apiKey.isNotBlank() || backupKeys.isNotEmpty(),
            chatUrl = if (protocol == ProviderProtocol.OPENAI_CHAT) "" else chatUrl.trim(),
            responsesUrl = if (protocol == ProviderProtocol.OPENAI_RESPONSES) "" else responsesUrl.trim(),
            anthropicUrl = if (protocol == ProviderProtocol.ANTHROPIC_MESSAGES) "" else anthropicUrl.trim(),
            geminiUrl = if (protocol == ProviderProtocol.GOOGLE_GEMINI) "" else geminiUrl.trim(),
            extraBodyJson = cleanExtra,
            requestOptions = requestOptions.build(),
            billingKind = billingKind,
            priceRate = effectiveRate,
            anthropicAuthFallback = true,
            enabled = initial?.enabled ?: true,
            customProtocolId = customProtocolId.trim(),
            autoDetectProtocol = autoDetectProtocol && customProtocolId.isBlank(),
        )
    }

    fun setupSignature(): String = org.json.JSONObject()
        .put("baseUrl", validateProviderBaseUrl(baseUrl)).put("protocol", protocol.id)
        .put("autoDetect", autoDetectProtocol).put("customProtocol", customProtocolId).put("authMode", authMode.id)
        .put("headers", org.json.JSONObject(parsePairs(headersText, ':'))).put("query", org.json.JSONObject(parsePairs(queryText, '=')))
        .put("apiKey", apiKey).put("clearKey", clearKey).put("pool", org.json.JSONArray(resolvedPool().orEmpty()))
        .toString()

    suspend fun preparedProvider(): CustomProvider {
        val draft = draftProvider()
        if (!autoDetectProtocol || customProtocolId.isNotBlank() || suggestProtocolForUrl(baseUrl) != null ||
            (initial != null && initial.baseUrl == draft.baseUrl && initial.protocol == draft.protocol)) return draft.normalizedEndpoints(previous = initial)
        val signature = setupSignature()
        detectedSetup?.takeIf { it.first == signature }?.second?.let {
            return draft.copy(protocol = it.protocol, baseUrl = it.baseUrl, authMode = it.authMode).normalizedEndpoints(previous = initial)
        }
        check(runtime.ready) { "启动运行环境后可自动识别此地址，或手动选择接口协议" }
        statusError = false
        statusText = "正在识别接口协议与地址…"
        val result = app.conversations.detectProvider(draft, apiKey.ifBlank { null }, resolvedPool())
        check(setupSignature() == signature) { "配置已更改，请重新检测" }
        val resolved = draft.copy(
            protocol = ProviderProtocol.of(result.getString("protocol")),
            baseUrl = result.getString("baseUrl"),
            authMode = ProviderAuthMode.of(result.getString("authMode")),
        ).normalizedEndpoints(previous = initial)
        protocol = resolved.protocol
        authMode = resolved.authMode
        detectedSetup = Triple(setupSignature(), resolved, result)
        return resolved
    }

    GaliaisSheet(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (initial == null) "添加自定义服务商" else "编辑服务商",
                        style = MaterialTheme.typography.titleLarge,
                        color = G.ink,
                    )
                    Text(
                        if (initial == null) "选择常用预设或自定义端点与协议" else formatProviderHost(initial.baseUrl),
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { if (!busy) onDismiss() }) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
            }
            Hairline()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 580.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (initial == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("常用预设模板", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, fontWeight = FontWeight.Medium)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(PROVIDER_QUICK_PRESETS, key = { it.id }) { preset ->
                                val active = baseUrl.trim().trimEnd('/').equals(preset.baseUrl.trimEnd('/'), ignoreCase = true)
                                SelectableChip(
                                    text = preset.label,
                                    selected = active,
                                    onClick = {
                                        name = preset.name
                                        baseUrl = preset.baseUrl
                                        protocol = preset.protocol
                                        autoDetectProtocol = false
                                        customProtocolId = ""
                                        authMode = preset.authMode
                                        authManuallySelected = true
                                        detectedSetup = null
                                        responsesUrl = ""; chatUrl = ""; anthropicUrl = ""; geminiUrl = ""
                                        if (models.isEmpty() && preset.starterModels.isNotEmpty()) {
                                            models.addAll(preset.starterModels)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                // 卡片 1：基础连接与认证
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                        Text("基础连接与鉴权", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                        OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(80); nameEdited = true },
                    label = { Text("服务商名称") },
                    isError = nameError != null,
                    supportingText = if (nameError != null) { { Text(nameError, color = G.danger) } } else null,
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )

                // 协议选择器
                Box {
                    val activeTranslator = pluginTranslators.firstOrNull { "plugin:${it.id}" == customProtocolId }
                    val protoLabel = if (customProtocolId.startsWith("plugin:")) {
                        "插件协议：${activeTranslator?.name ?: customProtocolId.removePrefix("plugin:")}"
                    } else if (autoDetectProtocol) "自动识别" else protocol.label
                    PickerField(
                        label = "接口协议",
                        value = protoLabel,
                        onClick = { protocolMenu = true },
                        modifier = Modifier.semantics { customProtocolError?.let { error(it) } },
                    )
                    GaliaisDropdownMenu(expanded = protocolMenu, onDismissRequest = { protocolMenu = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(
                                title = "自动识别",
                                subtitle = "根据地址匹配，必要时在线检测",
                                selected = autoDetectProtocol && customProtocolId.isBlank(),
                                onClick = {
                                    customProtocolEdited = true
                                    autoDetectProtocol = true
                                    customProtocolId = ""
                                    protocol = suggestProtocolForUrl(baseUrl) ?: ProviderProtocol.OPENAI_CHAT
                                    if (!authManuallySelected) authMode = suggestedProviderAuth(baseUrl, protocol)
                                    protocolMenu = false
                                },
                            )
                            ProviderProtocol.entries.forEach { item ->
                                GaliaisMenuRow(
                                    title = item.label,
                                    selected = !autoDetectProtocol && customProtocolId.isBlank() && protocol == item,
                                    onClick = {
                                        customProtocolEdited = true
                                        protocol = item
                                        autoDetectProtocol = false
                                        customProtocolId = ""
                                        authMode = item.defaultAuth
                                        protocolMenu = false
                                    },
                                )
                            }
                            if (pluginTranslators.isNotEmpty()) {
                                Hairline(Modifier.padding(vertical = 2.dp))
                                pluginTranslators.forEach { tr ->
                                    val wire = "plugin:${tr.id}"
                                    GaliaisMenuRow(
                                        title = "插件：${tr.name} ($wire)",
                                        subtitle = tr.description.ifBlank { "由插件 ${tr.pluginId} 热注册" },
                                        selected = customProtocolId == wire,
                                        onClick = {
                                            customProtocolEdited = true
                                            customProtocolId = wire
                                            autoDetectProtocol = false
                                            protocolMenu = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                customProtocolError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = G.danger)
                }
                val activePluginTranslator = remember(pluginTranslators, customProtocolId) {
                    pluginTranslators.firstOrNull { "plugin:${it.id}" == customProtocolId }
                }
                Text(
                    if (customProtocolId.startsWith("plugin:")) "通过本地插件控制通道实时翻译 Codex / Claude / 兼容接口协议（$customProtocolId）"
                    else if (autoDetectProtocol) "填写服务商地址和 API Key，保存或检测时自动配置接口。" else protocol.hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkSubtle,
                )
                if (customProtocolId.startsWith("plugin:") && activePluginTranslator == null) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                        Text(
                            "当前绑定的插件协议（$customProtocolId）未加载，所属插件可能已卸载、停用或处于安全模式；请重新启用对应插件或在上方切换为其他协议。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.warning,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { raw ->
                        baseUrlEdited = true
                        val next = raw.trim()
                        if (next != baseUrl) {
                            baseUrl = next
                            detectedSetup = null
                            if (autoDetectProtocol) {
                                protocol = suggestProtocolForUrl(next) ?: ProviderProtocol.OPENAI_CHAT
                                if (!authManuallySelected) authMode = suggestedProviderAuth(next, protocol)
                            }
                            // 修改主 Base URL 时清空预设自带的多协议覆盖端点，防止旧厂商地址静默劫持请求。
                            responsesUrl = ""
                            chatUrl = ""
                            anthropicUrl = ""
                            geminiUrl = ""
                        }
                    },
                    label = { Text("服务商地址") },
                    placeholder = { Text("api.example.com") },
                    isError = baseUrlError != null,
                    supportingText = {
                        Text(baseUrlError ?: "支持域名、基础地址或完整接口地址", color = if (baseUrlError != null) G.danger else G.inkMuted)
                    },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                val detected = detectedSetup?.takeIf { runCatching { it.first == setupSignature() }.getOrDefault(false) }?.second
                val endpointPreview = when {
                    customProtocolId.startsWith("plugin:") -> ""
                    detected != null -> detected.protocol.resolvedEndpointPreview(detected.baseUrl)
                    autoDetectProtocol && suggestProtocolForUrl(baseUrl) == null -> ""
                    else -> protocol.resolvedEndpointPreview(baseUrl,
                        preserveBase = initial?.baseUrl?.trim()?.trimEnd('/') == baseUrl.trim().trimEnd('/'))
                }.let { preview ->
                    if (requestOptions.streamMode == "non_stream") preview.replace(":streamGenerateContent", ":generateContent") else preview
                }
                if (endpointPreview.isNotEmpty()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            endpointPreview,
                            fontFamily = Mono,
                            fontSize = 11.sp,
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
                suggestedProtocol?.let { suggested ->
                    Surface(
                        onClick = {
                            protocol = suggested
                            customProtocolId = ""
                            authMode = suggested.defaultAuth
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = G.accentContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "检测到该地址更匹配「${suggested.label}」，点击切换",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.onAccentContainer,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            Text("切换 →", style = MaterialTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                // 认证方式
                Box {
                    PickerField(
                        label = "认证方式",
                        value = authMode.label,
                        onClick = { authMenu = true },
                    )
                    GaliaisDropdownMenu(expanded = authMenu, onDismissRequest = { authMenu = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            ProviderAuthMode.entries.forEach { item ->
                                GaliaisMenuRow(
                                    title = item.label,
                                    selected = authMode == item,
                                    onClick = { authMode = item; authManuallySelected = true; authMenu = false },
                                )
                            }
                        }
                    }
                }

                if (authMode != ProviderAuthMode.NONE) {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it.trim(); if (it.isNotBlank()) clearKey = false },
                        label = { Text(if (initial?.hasApiKey == true && !clearKey) "API Key（留空保留原密钥）" else "API Key") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            if (apiKey.isNotEmpty()) {
                                IconButton(
                                    onClick = { showKey = !showKey },
                                    modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp).semantics {
                                        role = Role.Button
                                        contentDescription = if (showKey) "隐藏 API Key" else "显示 API Key"
                                    },
                                ) {
                                    Icon(
                                        if (showKey) GaliaisIcons.EyeOff else GaliaisIcons.Eye,
                                        contentDescription = null,
                                        tint = G.inkMuted,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (initial?.hasApiKey == true && apiKey.isBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(8.dp))
                                .toggleable(clearKey, role = Role.Checkbox) { clearKey = it }
                                .padding(vertical = 2.dp),
                        ) {
                            GaliaisCheckbox(clearKey)
                            Text("清除已保存的密钥", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    }
                }
                    }
                }

                // 卡片 2：模型列表与在线检测
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("已启用模型（${models.size}）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink, modifier = Modifier.weight(1f))
                            if (models.isNotEmpty() || lastRemoteCatalog.isNotEmpty()) {
                                TagPill(
                                    text = if (lastRemoteCatalog.isNotEmpty()) "选择模型 (${models.size}/${lastRemoteCatalog.size})" else "管理已选 (${models.size})",
                                    fg = G.accent,
                                    bg = G.accentContainer,
                                    onClick = { managingSelectedModels = true },
                                )
                            }
                            if (models.size >= 2) {
                                TagPill("清空", fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border, onClick = { models.clear() })
                            }
                        }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newModel,
                        onValueChange = { newModel = it; modelInputError = null },
                        label = { Text("手动添加模型 ID") },
                        isError = modelInputError != null,
                        supportingText = if (modelInputError != null) { { Text(modelInputError.orEmpty(), color = G.danger) } } else null,
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (newModel.isNotBlank()) G.accent else G.surfaceSubtle)
                            .semantics { contentDescription = "添加模型" }
                            .clickable(enabled = newModel.isNotBlank(), role = Role.Button) {
                                val (updated, added) = addUniqueModelId(models, newModel)
                                if (added) {
                                    models.add(updated.last())
                                    newModel = ""
                                    modelInputError = null
                                } else {
                                    modelInputError = "模型 ID 已存在"
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GaliaisIcons.Add,
                            contentDescription = null,
                            tint = if (newModel.isNotBlank()) G.onAccent else G.inkSubtle,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (models.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(9.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(0.5.dp, G.border),
                    ) {
                        Text(
                            "尚未选择模型。点击下方「拉取并选择模型」从服务商按需勾选需要的模型，或手动添加模型 ID。",
                            style = MaterialTheme.typography.bodySmall,
                            color = G.inkMuted,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(10.dp))
                            .clickable(role = Role.Button) { managingSelectedModels = true },
                        shape = D.shape(10.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(0.75.dp, G.border),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val previewModels = models.take(4)
                            previewModels.forEach { m ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        m,
                                        modifier = Modifier.weight(1f),
                                        fontFamily = Mono,
                                        fontSize = 11.5.sp,
                                        color = G.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .clickable(role = Role.Button) { models.remove(m) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(GaliaisIcons.Close, contentDescription = "移除模型 $m", tint = G.inkMuted, modifier = Modifier.size(11.dp))
                                    }
                                }
                            }
                            if (models.size > previewModels.size) {
                                Hairline(Modifier.padding(vertical = 2.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "另有 ${models.size - previewModels.size} 个已选模型（共 ${models.size} 个）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.accent,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        "点击管理 / 勾选 →",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = G.accent,
                                    )
                                }
                            }
                        }
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton(
                        text = "拉取并选择模型",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank(),
                        onClick = {
                            busy = true; statusText = null
                            scope.launch {
                                try {
                                    val prepared = preparedProvider()
                                    val res = detectedSetup?.takeIf { it.first == setupSignature() }?.third
                                        ?: app.conversations.testProvider(prepared, apiKey.ifBlank { null }, resolvedPool())
                                    val ms = res.optInt("latencyMs")
                                    val remoteArr = res.optJSONArray("models")
                                    val list = buildList {
                                        if (remoteArr != null) {
                                            for (i in 0 until remoteArr.length()) {
                                                val m = remoteArr.optString(i).trim()
                                                if (m.isNotEmpty()) add(m)
                                            }
                                        }
                                    }
                                    if (list.isEmpty()) {
                                        statusText = "连接正常（${ms}ms），未获取到模型列表，可手动填写模型 ID"
                                        statusError = false
                                    } else {
                                        lastRemoteCatalog = list
                                        fetchedModels = list
                                        statusText = "${prepared.protocol.shortLabel} - 已拉取 ${list.size} 个可用模型 (${ms}ms)，请按需勾选"
                                        statusError = false
                                    }
                                } catch (error: Exception) { statusText = "连接失败：${error.message}"; statusError = true }
                                busy = false
                            }
                        },
                    )
                    SecondaryPillButton(
                        text = "推理实测 Ping",
                        enabled = runtime.ready && !busy && baseUrl.isNotBlank(),
                        onClick = {
                            busy = true; statusText = null
                            scope.launch {
                                try {
                                    val res = app.conversations.pingProvider(preparedProvider(), apiKey.ifBlank { null }, models.firstOrNull(), resolvedPool())
                                    val m = res.optString("mappedModel").ifBlank { res.optString("model") }
                                    val ttft = res.optInt("ttftMs")
                                    val ms = res.optInt("latencyMs")
                                    val prev = res.optString("preview")
                                    statusText = "实测成功（$m）· TTFT ${ttft}ms / 总 ${ms}ms" + if (prev.isNotBlank()) " · 「$prev」" else ""
                                    statusError = false
                                } catch (error: Exception) { statusText = "推理实测失败：${error.message}"; statusError = true }
                                busy = false
                            }
                        },
                    )
                }

                if (!runtime.ready) {
                    Text("启动运行环境后可在线拉取模型与推理实测。", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle)
                }
                if (busy) {
                    GaliaisProgressBar(thin = true)
                }
                (validationSummary ?: statusText)?.let {
                    val isError = validationSummary != null || statusError
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = D.shape(10.dp),
                        color = if (isError) G.dangerTint else G.successTint,
                    ) {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = if (isError) G.danger else G.success, modifier = Modifier.padding(10.dp))
                    }
                }
                    }
                }

                // 卡片 3：默认绑定 Agent
                CrispCard(padding = PaddingValues(13.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("设为默认服务商", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                        AgentRouteBindingRow(
                            isCodex = setCodexDefault,
                            isClaude = setClaudeDefault,
                            isAgy = setAgyDefault,
                            onToggleCodex = { setCodexDefault = !setCodexDefault },
                            onToggleClaude = { setClaudeDefault = !setClaudeDefault },
                            onToggleAgy = { setAgyDefault = !setAgyDefault },
                        )
                    }
                }

                val mapCount = remember(modelMapText) { parseModelMap(modelMapText).size }
                ProviderAccordionCard(
                    title = "模型别名映射",
                    subtitle = "将客户端请求的模型名自动改写为上游模型（支持 * 通配符）",
                    badge = if (mapCount > 0) "已配 $mapCount 条" else null,
                    icon = GaliaisIcons.SwapHoriz,
                    initiallyOpen = modelMapText.isNotBlank(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("每行填写「原模型 -> 目标模型」，支持通配符 *。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        val firstModel = models.firstOrNull().orEmpty()
                        if (firstModel.isNotBlank()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                TagPill("Claude 别名 → $firstModel", fg = G.claude, bg = G.claudeTint, onClick = {
                                    val snippet = "claude-opus-* -> $firstModel\nclaude-sonnet-* -> $firstModel\nclaude-haiku-* -> $firstModel"
                                    modelMapText = if (modelMapText.isBlank()) snippet else "$modelMapText\n$snippet"
                                })
                                TagPill("GPT/Codex 别名 → $firstModel", fg = G.codex, bg = G.codexTint, onClick = {
                                    val snippet = "gpt-* -> $firstModel"
                                    modelMapText = if (modelMapText.isBlank()) snippet else "$modelMapText\n$snippet"
                                })
                            }
                        }
                        OutlinedTextField(
                            value = modelMapText,
                            onValueChange = { modelMapText = it },
                            label = { Text("模型映射表（如 claude-sonnet-* -> deepseek-chat）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                val extraEndpointCount = listOf(
                    if (protocol == ProviderProtocol.OPENAI_RESPONSES) "" else responsesUrl,
                    if (protocol == ProviderProtocol.OPENAI_CHAT) "" else chatUrl,
                    if (protocol == ProviderProtocol.ANTHROPIC_MESSAGES) "" else anthropicUrl,
                    if (protocol == ProviderProtocol.GOOGLE_GEMINI) "" else geminiUrl,
                ).count { it.isNotBlank() }
                ProviderAccordionCard(
                    title = "多协议直通端点",
                    subtitle = "留空则由主协议自动翻译；服务商提供独立端点时可填写",
                    badge = if (extraEndpointCount > 0) "已配 $extraEndpointCount 个" else null,
                    icon = GaliaisIcons.Link,
                    initiallyOpen = false,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("留空时使用主协议转换。服务商提供其他协议的独立地址时，可在此填写。", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        if (protocol != ProviderProtocol.OPENAI_RESPONSES) {
                            OutlinedTextField(value = responsesUrl, onValueChange = { responsesUrl = it.trim() }, label = { Text("OpenAI Responses 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.OPENAI_CHAT) {
                            OutlinedTextField(value = chatUrl, onValueChange = { chatUrl = it.trim() }, label = { Text("OpenAI Chat 兼容地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.ANTHROPIC_MESSAGES) {
                            OutlinedTextField(value = anthropicUrl, onValueChange = { anthropicUrl = it.trim() }, label = { Text("Anthropic Messages 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                        if (protocol != ProviderProtocol.GOOGLE_GEMINI) {
                            OutlinedTextField(value = geminiUrl, onValueChange = { geminiUrl = it.trim() }, label = { Text("Google Gemini 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                if (!customProtocolId.startsWith("plugin:")) {
                    ProviderRequestOptionsEditor(requestOptions, initial?.requestOptions?.configured == true, !busy)
                }

                val hasAdvancedCustom = backupKeys.isNotEmpty() || headersText.isNotBlank() || queryText.isNotBlank() || extraBodyJson.isNotBlank() || billingKind.isNotBlank()
                val advBadgeCount = listOf(backupKeys.isNotEmpty(), billingKind.isNotBlank(), extraBodyJson.isNotBlank(), headersText.isNotBlank(), queryText.isNotBlank()).count { it }
                ProviderAccordionCard(
                    title = "多 Key 池 · 计费与请求定制",
                    subtitle = "备用 Key 轮换、用量计费倍率、默认请求体与请求头",
                    badge = if (advBadgeCount > 0) "已配 $advBadgeCount 项" else null,
                    icon = GaliaisIcons.Gear,
                    initiallyOpen = hasAdvancedCustom,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (authMode != ProviderAuthMode.NONE) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("备用 API Key 池（${backupKeys.size} 个，遇 429/5xx 自动冷却切换）", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                                if (backupKeys.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        backupKeys.forEachIndexed { idx, secret ->
                                            Surface(
                                                shape = D.shape(999.dp),
                                                color = G.surfaceSubtle,
                                                border = BorderStroke(0.75.dp, G.border),
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .widthIn(max = 320.dp)
                                                        .padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                                ) {
                                                    Text(
                                                        "#${idx + 2} ${maskApiKey(secret)}",
                                                        modifier = Modifier.weight(1f, fill = false),
                                                        fontFamily = Mono,
                                                        fontSize = 11.5.sp,
                                                        color = G.ink,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Box(
                                                        modifier = Modifier
                                                            .size(24.dp)
                                                            .clip(CircleShape)
                                                            .semantics { contentDescription = "移除备用密钥" }
                                                            .clickable(role = Role.Button) { backupKeys.removeAt(idx) },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Icon(GaliaisIcons.Close, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(12.dp))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = newBackupKey,
                                        onValueChange = { newBackupKey = it },
                                        label = { Text("新增备用 Key（支持多行粘贴）") },
                                        singleLine = false,
                                        maxLines = 2,
                                        visualTransformation = PasswordVisualTransformation(),
                                        shape = D.fieldShape,
                                        colors = galiaisTextFieldColors(),
                                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                        modifier = Modifier.weight(1f),
                                    )
                                    SecondaryPillButton("加入", enabled = newBackupKey.isNotBlank(), onClick = ::addBackupKeyInput)
                                }
                            }
                            Hairline()
                        }
                        AgentOptionChips(
                            title = "计费类型（用于用量中心估算）",
                            options = listOf("" to "自动", "plan" to "订阅套餐", "payg" to "按量计费", "free" to "免费"),
                            selected = billingKind,
                            onSelect = { syncBillingDefaults(it ?: ""); priceRateEdited = true },
                        )
                        if (billingKind !in setOf("plan", "free")) {
                            OutlinedTextField(
                                value = priceRateText,
                                onValueChange = { priceRateText = it.trim(); priceRateEdited = true },
                                label = { Text("费用倍率（默认 1.0，中转折扣可填 0.5）") },
                                isError = priceRateError != null,
                                supportingText = if (priceRateError != null) { { Text(priceRateError, color = G.danger) } } else null,
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Hairline()
                        OutlinedTextField(
                            value = extraBodyJson,
                            onValueChange = { extraBodyJson = it; extraBodyJsonEdited = true },
                            label = { Text("默认请求体 JSON（可选）") },
                            isError = extraBodyJsonError != null,
                            supportingText = {
                                Text(
                                    extraBodyJsonError ?: "只补充 Agent 未提供的字段。需要覆盖参数时，请使用上方请求参数设置。",
                                    color = if (extraBodyJsonError != null) G.danger else G.inkMuted,
                                )
                            },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("自定义请求头（每行 Key: Value）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = queryText,
                            onValueChange = { queryText = it },
                            label = { Text("查询参数（每行 key=value，如 api-version）") },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Hairline()
            validationSummary?.let { errSummary ->
                Text(
                    errSummary.lineSequence().firstOrNull().orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = G.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecondaryPillButton("取消", onClick = onDismiss, enabled = !busy)
                PrimaryPillButton(
                    text = "保存",
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                    onClick = save@{
                        saveAttempted = true
                        if (!validation.isValid) return@save
                        busy = true; statusText = null
                        scope.launch {
                            try {
                                val saved = preparedProvider()
                                app.conversations.saveProvider(saved, apiKey.ifBlank { null }, clearKey, resolvedPool())
                                if (setCodexDefault) app.settings.setCodexProvider(saved.id)
                                else if (currentSettings.codexProviderId == saved.id) app.settings.setCodexProvider(null)
                                if (setClaudeDefault) app.settings.setClaudeProvider(saved.id)
                                else if (currentSettings.claudeProviderId == saved.id) app.settings.setClaudeProvider(null)
                                if (setAgyDefault) app.settings.setAgentProvider("antigravity", saved.id)
                                else if (currentSettings.agentProviders["antigravity"] == saved.id) app.settings.setAgentProvider("antigravity", null)
                                onSaved(saved)
                            } catch (error: Exception) {
                                statusText = error.message
                                statusError = true
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }

    val activeModelPickerCatalog = fetchedModels ?: if (managingSelectedModels) (lastRemoteCatalog + models).distinct() else null
    activeModelPickerCatalog?.let { remote ->
        RemoteModelPickerDialog(
            remote = remote,
            existing = models.toSet(),
            onDismiss = {
                fetchedModels = null
                managingSelectedModels = false
            },
        ) { chosen ->
            val remoteSet = remote.map { it.trim() }.toHashSet()
            val manualKept = models.filterNot { it.trim() in remoteSet }
            models.clear()
            models.addAll((manualKept + chosen).distinct())
            fetchedModels = null
            managingSelectedModels = false
        }
    }
}

@Composable
internal fun RemoteModelPickerDialog(remote: List<String>, existing: Set<String>, onDismiss: () -> Unit, onConfirm: (List<String>) -> Unit) {
    val uniqueRemote = remember(remote) { remote.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    var query by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    val selected = remember(uniqueRemote) {
        mutableStateListOf<String>().apply {
            addAll(existing.map { it.trim() }.filter { it in uniqueRemote }.distinct())
        }
    }
    val filtered = remember(uniqueRemote, query, selectedOnly, selected.size) {
        val q = query.trim().lowercase()
        val base = if (selectedOnly) uniqueRemote.filter { it in selected } else uniqueRemote
        if (q.isEmpty()) base else base.filter { it.lowercase().contains(q) }
    }
    val dynamicFamilies = remember(uniqueRemote) {
        inferRemoteModelFamilies(uniqueRemote).ifEmpty { listOf("gpt", "claude", "gemini", "deepseek", "qwen") }
    }
    GaliaisSheetScaffold(
        title = "选择与管理模型",
        subtitle = "已勾选 ${selected.size} / 共 ${uniqueRemote.size} 个模型（仅保存勾选的模型）",
        onDismiss = onDismiss,
        scrollable = false,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存所选 (${selected.size})",
                modifier = Modifier.weight(1f),
                enabled = true,
                onClick = { onConfirm(selected.toList()) },
            )
        },
    ) {
        SearchBar(
            value = query,
            onValueChange = { query = it },
            placeholder = "按模型 ID 或系列搜索…",
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item {
                SelectableChip(
                    text = "仅看已选 (${selected.size})",
                    selected = selectedOnly,
                    onClick = { selectedOnly = !selectedOnly },
                )
            }
            items(dynamicFamilies) { family ->
                SelectableChip(
                    text = family,
                    selected = query.equals(family, ignoreCase = true),
                    onClick = { query = if (query.equals(family, ignoreCase = true)) "" else family },
                )
            }
            item {
                TagPill("全选筛选结果", fg = G.accent, bg = G.accentContainer, onClick = {
                    val existingSelection = selected.toHashSet()
                    selected.addAll(filtered.filterNot(existingSelection::contains))
                })
            }
            if (selected.isNotEmpty()) {
                item {
                    TagPill("取消全选", fg = G.inkMuted, bg = G.surfaceSubtle, border = G.border, onClick = { selected.clear() })
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            items(filtered, key = { it }) { id ->
                val checked = id in selected
                val alreadyAdded = id in existing
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(D.shape(9.dp))
                        .background(if (checked) G.accentContainer.copy(alpha = if (G.dark) 0.25f else 0.45f) else G.surfaceSubtle.copy(alpha = 0.35f))
                        .toggleable(checked, role = Role.Checkbox) { if (it) selected.add(id) else selected.remove(id) }
                        .padding(vertical = 6.dp, horizontal = 8.dp),
                ) {
                    GaliaisCheckbox(checked)
                    Text(
                        id,
                        fontFamily = Mono,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (alreadyAdded) {
                        TagPill("已有", fg = G.inkSubtle, bg = G.surface)
                    }
                }
            }
        }
    }
}
