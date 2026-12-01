package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** 服务商上游协议。本地网关在需要时自动完成 Codex(Responses) / Claude(Anthropic) / Antigravity(Gemini) 与以下 4 种协议的双向转换。 */
enum class ProviderProtocol(
    val id: String,
    val label: String,
    val shortLabel: String,
    val defaultAuth: ProviderAuthMode,
    val hint: String,
) {
    OPENAI_RESPONSES(
        "openai_responses", "OpenAI Responses API", "Responses",
        ProviderAuthMode.BEARER,
        "POST /responses（Codex 原生直通，Claude 自动转换）",
    ),
    OPENAI_CHAT(
        "openai_chat", "OpenAI Chat Completions", "Chat 兼容",
        ProviderAuthMode.BEARER,
        "POST /chat/completions（兼容 DeepSeek / Kimi / Qwen / OpenRouter / Ollama 等）",
    ),
    ANTHROPIC_MESSAGES(
        "anthropic_messages", "Anthropic Messages API", "Anthropic",
        ProviderAuthMode.X_API_KEY,
        "POST /v1/messages（Claude Code 原生直通，Codex 自动转换）",
    ),
    GOOGLE_GEMINI(
        "google_gemini", "Google Gemini API", "Gemini",
        ProviderAuthMode.X_GOOG_API_KEY,
        "POST /models/{model}:streamGenerateContent（Antigravity 直通，Codex/Claude 自动转换）",
    );

    fun resolvedEndpointPreview(rawBaseUrl: String, preserveBase: Boolean = false): String = providerEndpointPreview(rawBaseUrl, this, preserveBase)

    companion object {
        fun of(id: String): ProviderProtocol = entries.firstOrNull { it.id == id } ?: OPENAI_CHAT
    }
}

enum class ProviderAuthMode(val id: String, val label: String) {
    BEARER("bearer", "Authorization: Bearer"),
    X_API_KEY("x-api-key", "x-api-key"),
    X_GOOG_API_KEY("x-goog-api-key", "x-goog-api-key"),
    API_KEY_HEADER("api-key", "api-key（Azure 等）"),
    NONE("none", "无需认证（本地 / 免费节点）");

    companion object {
        fun of(id: String): ProviderAuthMode = entries.firstOrNull { it.id == id } ?: BEARER
    }
}

/** 融合 Magpie 多协议端点、密钥池故障转移、计费与费率倍数的统一服务商配置。 */
data class CustomProvider(
    val id: String,
    val name: String,
    val protocol: ProviderProtocol,
    val baseUrl: String,
    val authMode: ProviderAuthMode,
    val models: List<String>,
    val modelMap: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val queryParams: Map<String, String> = emptyMap(),
    val hasApiKey: Boolean = false,
    val chatUrl: String = "",
    val responsesUrl: String = "",
    val anthropicUrl: String = "",
    val geminiUrl: String = "",
    val extraBodyJson: String = "",
    val billingKind: String = "", // "" | "plan" | "payg" | "free"
    val priceRate: Double = 1.0,
    val keyPoolCount: Int = 0,
    val anthropicAuthFallback: Boolean = true,
    val enabled: Boolean = true,
    val customProtocolId: String = "",
    val modelEfforts: Map<String, List<String>> = emptyMap(),
    val catalogOptions: List<ModelOption> = emptyList(),
    val autoDetectProtocol: Boolean = false,
    val requestOptions: ProviderRequestOptions = ProviderRequestOptions(),
) {
    /** Explicit overrides take precedence, followed by reported model capabilities and protocol suggestions. */
    fun reasoningEffortsFor(model: String, reported: List<String>? = null): List<String> =
        modelEfforts[model] ?: modelMap[model]?.let { modelEfforts[it] } ?: reported ?: when (protocol) {
        ProviderProtocol.OPENAI_RESPONSES, ProviderProtocol.OPENAI_CHAT -> listOf("low", "medium", "high", "xhigh")
        ProviderProtocol.ANTHROPIC_MESSAGES -> listOf("low", "medium", "high", "max")
        ProviderProtocol.GOOGLE_GEMINI -> listOf("low", "medium", "high")
    }
    /** Managed catalogs remain authoritative; manual models may inherit native capabilities. */
    fun configuredModels(catalog: List<ModelOption> = emptyList()): List<ModelOption> =
        if (catalogOptions.isNotEmpty()) catalogOptions.map { modelOption(it.id, catalogOptions) }
        else models.map { modelOption(it, catalog) }

    fun modelOption(model: String, catalog: List<ModelOption> = emptyList()): ModelOption {
        val target = modelMap[model] ?: model
        val native = catalog.selectedModel(model) ?: catalog.selectedModel(target)
        val efforts = reasoningEffortsFor(model, native?.reasoningEfforts())
        return (native ?: ModelOption(model, model, name)).copy(
            id = model,
            resolvedModel = if (target != model) target else native?.resolvedModel,
            efforts = efforts,
            defaultEffort = native?.defaultEffort?.takeIf { it in efforts },
        )
    }
    /** 实际下发至 provider-gateway 的协议标识（优先插件自定义协议 `plugin:<id>`）。 */
    val wireProtocolId: String
        get() = customProtocolId.trim().takeIf { it.startsWith("plugin:") } ?: protocol.id
    /** 注册到 Codex config.toml [model_providers.<key>] 时的唯一标识。 */
    val codexProviderId: String get() = CODEX_PREFIX + id
    /** 是否为多服务商路由组映射出的虚拟服务商。 */
    val isRoutingGroup: Boolean get() = id.startsWith(GROUP_PREFIX)

    fun supportedProtocolsSummary(): String {
        if (isRoutingGroup) return "路由组"
        if (customProtocolId.startsWith("plugin:")) return "插件:${customProtocolId.removePrefix("plugin:")}"
        val list = buildList {
            if (responsesUrl.isNotBlank() || protocol == ProviderProtocol.OPENAI_RESPONSES) add("Responses")
            if (chatUrl.isNotBlank() || protocol == ProviderProtocol.OPENAI_CHAT) add("Chat")
            if (anthropicUrl.isNotBlank() || protocol == ProviderProtocol.ANTHROPIC_MESSAGES) add("Anthropic")
            if (geminiUrl.isNotBlank() || protocol == ProviderProtocol.GOOGLE_GEMINI) add("Gemini")
        }.distinct()
        return if (list.isEmpty()) protocol.shortLabel else list.joinToString(" · ")
    }

    fun displayTypeBadge(): String = when {
        isRoutingGroup -> "路由组"
        customProtocolId.startsWith("plugin:") -> "插件:${customProtocolId.removePrefix("plugin:")}"
        else -> protocol.shortLabel
    }

    fun billingLabel(): String = when (billingKind) {
        "plan" -> "订阅套餐"
        "payg" -> "按量计费"
        "free" -> "免费"
        else -> ""
    }

    fun toMetadataJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("protocol", wireProtocolId)
        .put("customProtocolId", customProtocolId)
        .put("autoDetectProtocol", autoDetectProtocol)
        .put("requestOptions", requestOptions.toJson())
        .put("baseUrl", baseUrl)
        .put("authMode", authMode.id)
        .put("models", JSONArray(models))
        .put("modelMap", JSONObject(modelMap))
        .put("modelEfforts", JSONObject().apply { modelEfforts.forEach { (model, efforts) -> put(model, JSONArray(efforts)) } })
        .put("headers", JSONObject(headers))
        .put("queryParams", JSONObject(queryParams))
        .put("chatUrl", chatUrl)
        .put("responsesUrl", responsesUrl)
        .put("anthropicUrl", anthropicUrl)
        .put("geminiUrl", geminiUrl)
        .put("extraBodyJson", extraBodyJson)
        .put("billingKind", billingKind)
        .put("priceRate", priceRate)
        .put("keyPoolCount", keyPoolCount)
        .put("anthropicAuthFallback", anthropicAuthFallback)
        .put("enabled", enabled)

    fun toGatewayJson(apiKey: String?, apiKeys: List<String> = emptyList()): JSONObject = toMetadataJson().apply {
        val mergedKeys = buildList {
            apiKeys.map { it.trim() }.filter { it.isNotEmpty() }.forEach { if (it !in this) add(it) }
            apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it !in this) add(0, it) }
        }
        if (mergedKeys.isNotEmpty()) {
            put("apiKey", mergedKeys.first())
            put("apiKeys", JSONArray(mergedKeys))
        }
    }

    companion object {
        const val CODEX_PREFIX = "galiais_"
        const val GROUP_PREFIX = "group_"

        fun fromCodexProviderId(codexId: String?): String? =
            codexId?.takeIf { it.startsWith(CODEX_PREFIX) }?.removePrefix(CODEX_PREFIX)?.takeIf { it.isNotEmpty() }

        fun fromJson(obj: JSONObject, hasApiKey: Boolean, keyPoolCount: Int = 0): CustomProvider {
            val modelMap = linkedMapOf<String, String>()
            obj.optJSONObject("modelMap")?.let { mm -> mm.keys().forEach { k -> val v = mm.optString(k).trim(); if (k.isNotBlank() && v.isNotBlank()) modelMap[k.trim()] = v } }
            val headers = linkedMapOf<String, String>()
            obj.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            val queryParams = linkedMapOf<String, String>()
            obj.optJSONObject("queryParams")?.let { q -> q.keys().forEach { k -> queryParams[k] = q.optString(k) } }
            val rawProto = obj.optString("protocol")
            val customProto = obj.optString("customProtocolId").ifBlank { if (rawProto.startsWith("plugin:")) rawProto else "" }
            return CustomProvider(
                id = obj.getString("id"),
                name = obj.optString("name", obj.getString("id")),
                protocol = ProviderProtocol.of(rawProto),
                baseUrl = obj.optString("baseUrl"),
                authMode = ProviderAuthMode.of(obj.optString("authMode")),
                models = obj.arr("models").strings().filter { it.isNotBlank() }.distinct(),
                modelMap = modelMap,
                modelEfforts = obj.optJSONObject("modelEfforts")?.let { entries ->
                    entries.keys().asSequence().associateWith { key -> entries.arr(key).strings().filter { it in REASONING_EFFORT_VALUES }.distinct() }
                }.orEmpty(),
                headers = headers,
                queryParams = queryParams,
                hasApiKey = hasApiKey,
                chatUrl = obj.optString("chatUrl", ""),
                responsesUrl = obj.optString("responsesUrl", ""),
                anthropicUrl = obj.optString("anthropicUrl", ""),
                geminiUrl = obj.optString("geminiUrl", ""),
                extraBodyJson = obj.optString("extraBodyJson", ""),
                billingKind = obj.optString("billingKind", ""),
                priceRate = obj.optDouble("priceRate", 1.0).takeIf { it.isFinite() && it >= 0.0 } ?: 1.0,
                keyPoolCount = keyPoolCount.coerceAtLeast(obj.optInt("keyPoolCount", if (hasApiKey) 1 else 0)),
                anthropicAuthFallback = obj.optBoolean("anthropicAuthFallback", true),
                enabled = obj.optBoolean("enabled", true),
                customProtocolId = customProto,
                autoDetectProtocol = obj.optBoolean("autoDetectProtocol", false),
                requestOptions = ProviderRequestOptions.fromJson(obj.optJSONObject("requestOptions")),
            )
        }
    }
}

/** Magpie 风格跨服务商路由组：按故障转移 / 轮询 / 最低费率自动调度多个服务商与模型。 */
data class RoutingTarget(
    val providerId: String,
    val model: String,
    val weight: Int = 1,
) {
    fun toJson(): JSONObject = JSONObject().put("providerId", providerId).put("model", model).put("weight", weight)
    companion object {
        fun fromJson(obj: JSONObject) = RoutingTarget(
            providerId = obj.getString("providerId"),
            model = obj.optString("model"),
            weight = obj.optInt("weight", 1).coerceAtLeast(1),
        )
    }
}

data class RoutingGroup(
    val id: String,
    val name: String,
    val strategy: String = "failover", // "failover" | "round_robin" | "cheapest"
    val targets: List<RoutingTarget> = emptyList(),
) {
    /** 暴露给引擎的虚拟服务商 ID。 */
    val virtualProviderId: String get() = CustomProvider.GROUP_PREFIX + id
    val codexProviderId: String get() = CustomProvider.CODEX_PREFIX + virtualProviderId

    fun strategyLabel(): String = when (strategy) {
        "round_robin" -> "轮询均衡"
        "cheapest" -> "最低费率优先"
        else -> "主备故障转移"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("strategy", strategy)
        .put("targets", JSONArray().apply { targets.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(obj: JSONObject) = RoutingGroup(
            id = obj.getString("id"),
            name = obj.optString("name", obj.getString("id")),
            strategy = obj.optString("strategy", "failover").takeIf { it in setOf("failover", "round_robin", "cheapest") } ?: "failover",
            targets = obj.arr("targets").objects().mapNotNull { runCatching { RoutingTarget.fromJson(it) }.getOrNull() },
        )
    }
}

/** 协议网关返回的单个服务商实时运行健康快照（密钥冷却与自适应鉴权学习状态）。 */
data class ProviderHealthSnapshot(
    val providerId: String,
    val enabled: Boolean = true,
    val keyCount: Int = 0,
    val coolingCount: Int = 0,
    val maxCooldownSec: Int = 0,
    val learnedAnthropicAuth: String? = null,
) {
    val hasCoolingKeys: Boolean get() = coolingCount > 0 && maxCooldownSec > 0
}

/** 密钥展示脱敏，避免界面明文暴露已保存的备用 API Key。 */
fun maskApiKey(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.length <= 8) return "••••" + trimmed.takeLast(minOf(4, trimmed.length))
    return trimmed.take(4) + "••••" + trimmed.takeLast(4)
}

private fun isPrivateHost(host: String): Boolean {
    val lower = host.lowercase()
    if (lower in setOf("localhost", "::1", "[::1]") || lower.endsWith(".local")) return true
    if (!Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}").matches(lower)) return false
    val octets = lower.split('.').map { it.toInt() }
    if (octets.any { it !in 0..255 }) return false
    return octets[0] == 127 || octets[0] == 10 ||
        (octets[0] == 192 && octets[1] == 168) ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 100 && octets[1] in 64..127)
}

/** 校验并规范化服务商地址：远端必须为 HTTPS，本机/局域网允许 HTTP。 */
fun validateProviderBaseUrl(raw: String): String {
    val rawTrimmed = raw.trim()
    require(rawTrimmed.isNotEmpty()) { "请填写 API 地址" }
    val hasScheme = rawTrimmed.contains("://")
    var trimmed = if (hasScheme) {
        val schemeEnd = rawTrimmed.indexOf("://") + 3
        rawTrimmed.substring(0, schemeEnd) + rawTrimmed.substring(schemeEnd).trimEnd('/')
    } else {
        rawTrimmed.trimEnd('/')
    }
    require(trimmed.isNotEmpty()) { "请填写 API 地址" }
    if (!hasScheme) {
        val host = runCatching { URI("http://$trimmed").host }.getOrNull() ?: error("API 地址缺少主机名")
        trimmed = (if (isPrivateHost(host)) "http://" else "https://") + trimmed
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: error("API 地址格式无效")
    val host = uri.host ?: error("API 地址缺少主机名")
    val allowedScheme = uri.scheme == "https" || (uri.scheme == "http" && isPrivateHost(host))
    require(allowedScheme) { "远端服务商地址必须使用 https://（仅本机或局域网允许 http://）" }
    require(uri.port == -1 || uri.port in 1..65535) { "API 地址端口无效" }
    require(uri.userInfo == null && uri.fragment == null) { "API 地址不能包含账号密码或片段" }
    require(uri.query == null) { "请在查询参数栏填写参数，API 地址仅保留路径" }
    return trimmed
}

fun validateOptionalEndpointUrl(raw: String): String {
    val t = raw.trim()
    return if (t.isEmpty()) "" else validateProviderBaseUrl(t)
}

fun newProviderId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)

internal val MANAGED_PROVIDER_ID = Regex("mp_[0-9a-f]{32}")

internal fun parseProviderCatalog(entries: JSONArray): List<CustomProvider> =
    (0 until entries.length()).map { index ->
        val entry = entries.getJSONObject(index)
        val id = entry.getString("id")
        require(MANAGED_PROVIDER_ID.matches(id)) { "服务商目录标识无效" }
        val models = entry.getJSONArray("models")
        val options = entry.arr("options").objects().map { opt ->
            ModelOption(opt.getString("id"), opt.getString("label"), efforts = opt.arr("efforts").strings(),
                contextWindow = opt.optLong("context").takeIf { it > 0L })
        }
        CustomProvider(id, entry.getString("name"), ProviderProtocol.OPENAI_RESPONSES, "http://127.0.0.1",
            ProviderAuthMode.NONE, (0 until models.length()).map(models::getString).distinct(), catalogOptions = options)
    }

/** 导出服务商与路由组为便携 JSON（默认不含明文 API Key，确保安全分享与备份）。 */
fun exportProvidersBundleJson(providers: List<CustomProvider>, groups: List<RoutingGroup>): String =
    JSONObject()
        .put("schema", "solbraid.providers.v1")
        .put("exportedAt", System.currentTimeMillis())
        .put("providers", JSONArray().apply { providers.forEach { put(it.toMetadataJson()) } })
        .put("routingGroups", JSONArray().apply { groups.forEach { put(it.toJson()) } })
        .toString(2)

private val SAFE_PROVIDER_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")

private fun sanitizeImportedProvider(obj: JSONObject): CustomProvider {
    val rawId = obj.optString("id").trim()
    val safeId = if (SAFE_PROVIDER_ID_REGEX.matches(rawId)) rawId else newProviderId()
    val copy = JSONObject(obj.toString()).put("id", safeId)
    val p = CustomProvider.fromJson(copy, hasApiKey = false)
    return p.normalizedEndpoints(previous = p)
}

/** 从 JSON 文本导入服务商配置（兼容单条对象、数组或完整 bundle），校验所有协议端点 URL 与服务商 ID。 */
fun parseProvidersBundleJson(raw: String): Pair<List<CustomProvider>, List<RoutingGroup>> {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "剪贴板内容为空" }
    val providers = mutableListOf<CustomProvider>()
    val groups = mutableListOf<RoutingGroup>()
    if (trimmed.startsWith("[")) {
        JSONArray(trimmed).objects().forEach { obj ->
            providers += sanitizeImportedProvider(obj)
        }
    } else {
        val root = JSONObject(trimmed)
        if (root.has("providers")) {
            root.arr("providers").objects().forEach { obj ->
                providers += sanitizeImportedProvider(obj)
            }
            root.arr("routingGroups").objects().forEach { obj ->
                runCatching { RoutingGroup.fromJson(obj) }.getOrNull()?.let { groups += it }
            }
        } else if (root.has("baseUrl")) {
            providers += sanitizeImportedProvider(root)
        }
    }
    require(providers.isNotEmpty() || groups.isNotEmpty()) { "未在 JSON 中找到有效的服务商配置" }
    return providers to groups
}
