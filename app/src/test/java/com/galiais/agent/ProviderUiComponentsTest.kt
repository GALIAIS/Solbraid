package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.validateProviderBaseUrl
import com.galiais.agent.ui.PROVIDER_QUICK_PRESETS
import com.galiais.agent.ui.formatProviderHost
import com.galiais.agent.ui.inferRemoteModelFamilies
import com.galiais.agent.ui.matchesProviderQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderUiComponentsTest {

    @Test
    fun formatsProviderHostCleanlyWhilePreservingHttpWarning() {
        assertEquals("api.openai.com/v1", formatProviderHost("https://api.openai.com/v1/"))
        assertEquals("api.anthropic.com/v1", formatProviderHost("HTTPS://api.anthropic.com/v1"))
        assertEquals("http://127.0.0.1:11434/v1", formatProviderHost("http://127.0.0.1:11434/v1/"))
        assertEquals("", formatProviderHost("   "))
    }

    @Test
    fun allQuickPresetsHaveValidUrlsAndUniqueIds() {
        val ids = PROVIDER_QUICK_PRESETS.map { it.id }
        assertEquals(ids.distinct().size, ids.size)
        for (preset in PROVIDER_QUICK_PRESETS) {
            assertTrue("Preset name should not be blank: ${preset.id}", preset.name.isNotBlank())
            assertTrue("Preset URL should validate: ${preset.id}", validateProviderBaseUrl(preset.baseUrl).isNotBlank())
        }
    }

    @Test
    fun matchesProviderQueryAcrossNameHostProtocolAndModels() {
        val provider = CustomProvider(
            id = "p-deepseek",
            name = "主力 DeepSeek",
            protocol = ProviderProtocol.OPENAI_CHAT,
            baseUrl = "https://api.deepseek.com/v1",
            authMode = ProviderAuthMode.BEARER,
            models = listOf("deepseek-chat", "deepseek-reasoner"),
        )
        assertTrue(matchesProviderQuery(provider, ""))
        assertTrue(matchesProviderQuery(provider, "主力"))
        assertTrue(matchesProviderQuery(provider, "api.deepseek.com"))
        assertTrue(matchesProviderQuery(provider, "reasoner"))
        assertTrue(matchesProviderQuery(provider, "Chat"))
        assertFalse(matchesProviderQuery(provider, "anthropic"))
    }

    @Test
    fun infersDynamicModelFamiliesOrderedByFrequency() {
        val models = listOf(
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "claude-haiku-4-5",
            "gemini-2.5-pro",
            "gemini-2.5-flash",
            "deepseek-r1",
            "custom-internal-model",
        )
        val families = inferRemoteModelFamilies(models)
        assertEquals(listOf("claude", "gemini", "deepseek"), families)
        assertTrue(inferRemoteModelFamilies(emptyList()).isEmpty())
        assertTrue(inferRemoteModelFamilies(listOf("foo-1", "bar-2")).isEmpty())
    }
}
