package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import org.junit.Assert.*
import org.junit.Test

class ProviderModelEffortsTest {
    private fun provider(protocol: ProviderProtocol = ProviderProtocol.OPENAI_RESPONSES) = CustomProvider(
        "test", "Test", protocol, "https://example.com/v1", ProviderAuthMode.NONE, listOf("gpt-6.1-sol"),
    )

    @Test fun effortOverridesSurviveSerializationIncludingExplicitlyDisabledModels() {
        val configured = provider().copy(modelEfforts = mapOf("gpt-6.1-sol" to listOf("high", "xhigh"), "no-thinking" to emptyList()))
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        assertEquals(listOf("high", "xhigh"), restored.reasoningEffortsFor("gpt-6.1-sol"))
        assertTrue(restored.reasoningEffortsFor("no-thinking").isEmpty())
        assertTrue(restored.reasoningEffortsFor("new-model").contains("xhigh"))
    }

    @Test fun suggestionsFollowSelectedProviderProtocol() {
        assertTrue(provider().reasoningEffortsFor("gpt-6.1-sol").contains("xhigh"))
        assertFalse(provider(ProviderProtocol.GOOGLE_GEMINI).reasoningEffortsFor("gemini-3-pro").contains("xhigh"))
        assertTrue(provider(ProviderProtocol.ANTHROPIC_MESSAGES).reasoningEffortsFor("claude-opus").contains("max"))
    }
}
