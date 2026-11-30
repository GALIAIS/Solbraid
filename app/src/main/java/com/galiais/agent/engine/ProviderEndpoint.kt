package com.galiais.agent.engine

import java.net.URI

private val generationEndpoint = Regex("/models/[^/]+:(?:streamGenerateContent|generateContent|countTokens)$", RegexOption.IGNORE_CASE)
private val completionEndpoint = Regex("/(?:chat/completions|responses|messages|models)$", RegexOption.IGNORE_CASE)

private fun ProviderPreset.endpoints(): List<Pair<ProviderProtocol, String>> = listOf(
    protocol to baseUrl,
    ProviderProtocol.OPENAI_CHAT to chatUrl,
    ProviderProtocol.OPENAI_RESPONSES to responsesUrl,
    ProviderProtocol.ANTHROPIC_MESSAGES to anthropicUrl,
    ProviderProtocol.GOOGLE_GEMINI to geminiUrl,
) + regions.flatMap { region -> listOf(
    ProviderProtocol.OPENAI_CHAT to region.chatUrl,
    ProviderProtocol.OPENAI_RESPONSES to region.responsesUrl,
    ProviderProtocol.ANTHROPIC_MESSAGES to region.anthropicUrl,
    ProviderProtocol.GOOGLE_GEMINI to region.geminiUrl,
) }

private val presetEndpoints by lazy { providerPresets.flatMap { it.endpoints() }.filter { it.second.isNotBlank() } }

/** Match the parsed host and path, never a provider name embedded in another host. */
fun suggestProtocolForUrl(rawUrl: String): ProviderProtocol? {
    val uri = runCatching { URI(validateProviderBaseUrl(rawUrl)) }.getOrNull() ?: return null
    val path = uri.rawPath.orEmpty().trimEnd('/').lowercase()
    return when {
        path.endsWith("/chat/completions") -> ProviderProtocol.OPENAI_CHAT
        path.endsWith("/responses") -> ProviderProtocol.OPENAI_RESPONSES
        path.endsWith("/messages") || Regex("(?:^|/)anthropic(?:/|$)").containsMatchIn(path) -> ProviderProtocol.ANTHROPIC_MESSAGES
        generationEndpoint.containsMatchIn(path) -> ProviderProtocol.GOOGLE_GEMINI
        "compatible-mode" in path -> ProviderProtocol.OPENAI_CHAT
        uri.host.equals("generativelanguage.googleapis.com", true) ->
            if (path.endsWith("/openai")) ProviderProtocol.OPENAI_CHAT else ProviderProtocol.GOOGLE_GEMINI
        path.isEmpty() -> providerPresets.firstOrNull { preset ->
            val address = URI(preset.baseUrl)
            uri.host.equals(address.host, true) && uri.port == address.port
        }?.protocol ?: presetEndpoints.firstOrNull { (_, address) ->
            val endpoint = URI(address)
            uri.host.equals(endpoint.host, true) && uri.port == endpoint.port
        }?.first
        else -> presetEndpoints.mapNotNull { (protocol, address) ->
            val preset = URI(address)
            val prefix = preset.rawPath.orEmpty().trimEnd('/').lowercase()
            if (uri.host.equals(preset.host, true) && uri.port == preset.port &&
                (path == prefix || path.startsWith("$prefix/"))) protocol to prefix.length else null
        }.maxByOrNull { it.second }?.first
    }
}

/** Accept an origin, API root, model-list URL or complete generation endpoint. */
fun normalizeProviderEndpoint(rawUrl: String, protocol: ProviderProtocol): String {
    val uri = URI(validateProviderBaseUrl(rawUrl))
    var path = uri.rawPath.orEmpty().trimEnd('/')
    if (path.isEmpty()) {
        path = presetEndpoints.firstOrNull { (kind, address) ->
            val preset = URI(address)
            kind == protocol && uri.host.equals(preset.host, true) && uri.port == preset.port
        }?.second?.let { URI(it).rawPath.orEmpty() }.orEmpty()
        if (path.isEmpty()) path = if (protocol == ProviderProtocol.GOOGLE_GEMINI) "/v1beta" else "/v1"
    }
    return "${uri.scheme}://${uri.rawAuthority}$path"
}

fun providerEndpointPreview(rawUrl: String, protocol: ProviderProtocol, preserveBase: Boolean = false): String {
    val base = runCatching { if (preserveBase) validateProviderBaseUrl(rawUrl) else normalizeProviderEndpoint(rawUrl, protocol) }.getOrNull() ?: return ""
    val path = URI(base).rawPath.orEmpty()
    val root = generationEndpoint.replace(base, "").let { completionEndpoint.replace(it, "") }
    val suffix = when (protocol) {
        ProviderProtocol.OPENAI_CHAT -> "/chat/completions"
        ProviderProtocol.OPENAI_RESPONSES -> "/responses"
        ProviderProtocol.ANTHROPIC_MESSAGES -> if (root.endsWith("/v1") || path.endsWith("/messages")) "/messages" else "/v1/messages"
        ProviderProtocol.GOOGLE_GEMINI -> "/models/{model}:streamGenerateContent"
    }
    return "POST $root$suffix"
}

fun suggestedProviderAuth(rawUrl: String, protocol: ProviderProtocol): ProviderAuthMode {
    val uri = runCatching { URI(validateProviderBaseUrl(rawUrl)) }.getOrNull() ?: return protocol.defaultAuth
    return providerPresets.firstOrNull { preset ->
        preset.endpoints().filter { it.second.isNotBlank() }.any { (kind, address) ->
            val endpoint = URI(address)
            kind == protocol && uri.host.equals(endpoint.host, true) && uri.port == endpoint.port
        }
    }?.authMode ?: protocol.defaultAuth
}

fun CustomProvider.normalizedEndpoints(previous: CustomProvider? = null): CustomProvider {
    fun unchanged(address: String, oldAddress: String?) = oldAddress != null && address.trim().trimEnd('/') == oldAddress.trim().trimEnd('/')
    fun optional(address: String, kind: ProviderProtocol, oldAddress: String?) = when {
        address.isBlank() -> ""
        unchanged(address, oldAddress) -> validateProviderBaseUrl(address)
        else -> normalizeProviderEndpoint(address, kind)
    }
    return copy(
        baseUrl = if (customProtocolId.startsWith("plugin:") || unchanged(baseUrl, previous?.baseUrl)) validateProviderBaseUrl(baseUrl) else normalizeProviderEndpoint(baseUrl, protocol),
        chatUrl = optional(chatUrl, ProviderProtocol.OPENAI_CHAT, previous?.chatUrl),
        responsesUrl = optional(responsesUrl, ProviderProtocol.OPENAI_RESPONSES, previous?.responsesUrl),
        anthropicUrl = optional(anthropicUrl, ProviderProtocol.ANTHROPIC_MESSAGES, previous?.anthropicUrl),
        geminiUrl = optional(geminiUrl, ProviderProtocol.GOOGLE_GEMINI, previous?.geminiUrl),
    )
}
