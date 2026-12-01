package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderEndpointTest {
    @Test fun bareAddressesUseHttpsExceptOnLocalNetworks() {
        assertEquals("https://api.openai.com", validateProviderBaseUrl(" api.openai.com/ "))
        assertEquals("http://localhost:11434", validateProviderBaseUrl("localhost:11434"))
        assertEquals("http://192.168.1.8:1234/v1", validateProviderBaseUrl("192.168.1.8:1234/v1"))
        assertEquals("http://[::1]:11434", validateProviderBaseUrl("[::1]:11434"))
    }

    @Test fun knownHostsAndRegionalEndpointsSupplyProtocolAndApiRoot() {
        val cases = listOf(
            Triple("api.openai.com", ProviderProtocol.OPENAI_RESPONSES, "https://api.openai.com/v1"),
            Triple("api.anthropic.com", ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.anthropic.com/v1"),
            Triple("openrouter.ai", ProviderProtocol.OPENAI_CHAT, "https://openrouter.ai/api/v1"),
            Triple("open.bigmodel.cn", ProviderProtocol.OPENAI_CHAT, "https://open.bigmodel.cn/api/paas/v4"),
            Triple("api.z.ai", ProviderProtocol.OPENAI_CHAT, "https://api.z.ai/api/paas/v4"),
            Triple("generativelanguage.googleapis.com", ProviderProtocol.GOOGLE_GEMINI, "https://generativelanguage.googleapis.com/v1beta"),
        )
        cases.forEach { (address, protocol, normalized) ->
            assertEquals(address, protocol, suggestProtocolForUrl(address))
            assertEquals(address, normalized, normalizeProviderEndpoint(address, protocol))
        }
        assertEquals(ProviderProtocol.OPENAI_CHAT, suggestProtocolForUrl("https://generativelanguage.googleapis.com/v1beta/openai"))
        assertEquals(ProviderAuthMode.BEARER, suggestedProviderAuth("api.minimaxi.com", ProviderProtocol.ANTHROPIC_MESSAGES))
        assertEquals(ProviderAuthMode.NONE, suggestedProviderAuth("127.0.0.1:11434", ProviderProtocol.OPENAI_CHAT))
    }

    @Test fun fullEndpointsOverrideHostDefaultsAndAreNotAppendedTwice() {
        val chat = "https://api.openai.com/v1/chat/completions"
        assertEquals(ProviderProtocol.OPENAI_CHAT, suggestProtocolForUrl(chat))
        assertEquals("POST $chat", ProviderProtocol.OPENAI_CHAT.resolvedEndpointPreview(chat))
        val responses = "https://relay.example/tenant/v1/responses"
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, suggestProtocolForUrl(responses))
        assertEquals("POST $responses", ProviderProtocol.OPENAI_RESPONSES.resolvedEndpointPreview(responses))
        val messages = "https://relay.example/custom/messages"
        assertEquals("POST $messages", ProviderProtocol.ANTHROPIC_MESSAGES.resolvedEndpointPreview(messages))
        assertEquals("POST https://relay.example/chat/completions", ProviderProtocol.OPENAI_CHAT.resolvedEndpointPreview("https://relay.example/chat/completions"))
        assertEquals("POST https://relay.example/v1beta/models/{model}:streamGenerateContent",
            ProviderProtocol.GOOGLE_GEMINI.resolvedEndpointPreview("https://relay.example/v1beta/models/gemini-test:generateContent"))
    }

    @Test fun prefixesAndExplicitVersionsRemainIntact() {
        assertEquals("POST https://relay.example/tenant/api/chat/completions", ProviderProtocol.OPENAI_CHAT.resolvedEndpointPreview("relay.example/tenant/api"))
        assertEquals("POST https://relay.example/v1/messages", ProviderProtocol.ANTHROPIC_MESSAGES.resolvedEndpointPreview("relay.example/v1"))
        assertEquals("POST https://relay.example/anthropic/v1/messages", ProviderProtocol.ANTHROPIC_MESSAGES.resolvedEndpointPreview("relay.example/anthropic"))
        assertEquals("POST https://relay.example/v1/responses", ProviderProtocol.OPENAI_RESPONSES.resolvedEndpointPreview("relay.example/v1/models"))
    }

    @Test fun invalidAddressesAndHostImpersonationAreRejected() {
        for (address in listOf("http://public.example", "https://host.example:99999", "https://user:secret@host.example", "https://host.example/v1?key=secret", "https://host.example/#fragment", "file:///etc/passwd")) {
            assertTrue(address, runCatching { validateProviderBaseUrl(address) }.isFailure)
        }
        assertNull(suggestProtocolForUrl("https://api.openai.com.evil.example"))
        assertNull(suggestProtocolForUrl("https://unknown.example/api.openai.com"))
        assertNull(suggestProtocolForUrl("https://unknown.example/v1"))
    }

    @Test fun automaticSelectionRoundTripsWithoutChangingLegacyOrPluginProtocols() {
        val legacy = CustomProvider.fromJson(JSONObject().put("id", "legacy").put("protocol", "openai_chat").put("baseUrl", "https://relay.example/v1"), false)
        assertFalse(legacy.autoDetectProtocol)
        val automatic = legacy.copy(autoDetectProtocol = true)
        assertTrue(CustomProvider.fromJson(automatic.toMetadataJson(), false).autoDetectProtocol)
        val plugin = legacy.copy(customProtocolId = "plugin:custom", baseUrl = "https://relay.example")
        assertEquals(plugin.baseUrl, plugin.normalizedEndpoints().baseUrl)
        assertEquals("plugin:custom", plugin.normalizedEndpoints().wireProtocolId)
        assertEquals("https://relay.example/v1", legacy.copy(baseUrl = "relay.example").normalizedEndpoints().baseUrl)
    }

    @Test fun existingVersionlessEndpointsSurviveEditingAndImport() {
        val existing = CustomProvider("legacy", "Old name", ProviderProtocol.OPENAI_CHAT, "https://relay.example",
            ProviderAuthMode.BEARER, listOf("model"), responsesUrl = "https://other.example")
        val edited = existing.copy(name = "New name").normalizedEndpoints(previous = existing)
        assertEquals(existing.baseUrl, edited.baseUrl)
        assertEquals(existing.responsesUrl, edited.responsesUrl)
        assertEquals("POST https://relay.example/chat/completions", edited.protocol.resolvedEndpointPreview(edited.baseUrl, preserveBase = true))
        assertEquals("https://new.example/v1", existing.copy(baseUrl = "https://new.example").normalizedEndpoints(previous = existing).baseUrl)
        val imported = parseProvidersBundleJson(existing.toMetadataJson().toString()).first.single()
        assertEquals(existing.baseUrl, imported.baseUrl)
        assertEquals(existing.responsesUrl, imported.responsesUrl)
    }
}
