package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.ModelOption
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

    private val reported = ModelOption("gpt-6.1-sol", "GPT 6.1 Sol",
        efforts = listOf("low", "medium", "high", "xhigh", "max", "ultra"), defaultEffort = "low")

    @Test fun reportedCapabilitiesKeepHighestEffortsForOpenAiProviders() {
        for (protocol in listOf(ProviderProtocol.OPENAI_RESPONSES, ProviderProtocol.OPENAI_CHAT)) {
            val option = provider(protocol).modelOption(reported.id, listOf(reported))
            assertEquals(reported.efforts, option.efforts)
            assertEquals("low", option.defaultEffort)
        }
    }

    @Test fun aliasesResolveCapabilitiesFromTheUpstreamModel() {
        val custom = provider().copy(models = listOf("s2a-model"), modelMap = mapOf("s2a-model" to reported.id))
        val option = custom.modelOption("s2a-model", listOf(reported))
        assertEquals("s2a-model", option.id)
        assertEquals(reported.id, option.resolvedModel)
        assertEquals(reported.efforts, option.efforts)
        assertEquals(reported.efforts, custom.modelOption("s2a-model", listOf(option)).efforts)
    }

    @Test fun explicitLimitsAndDisabledReasoningOverrideReportedCapabilities() {
        for (allowed in listOf(listOf("high", "max"), emptyList())) {
            val option = provider().copy(modelEfforts = mapOf(reported.id to allowed)).modelOption(reported.id, listOf(reported))
            assertEquals(allowed, option.efforts)
            assertNull(option.defaultEffort)
        }
    }

    @Test fun modelCapabilitiesAreNotExpandedBeyondTheReportedLevels() {
        val limited = reported.copy(efforts = listOf("low", "medium", "high", "xhigh"))
        assertEquals(limited.efforts, provider().modelOption(limited.id, listOf(limited)).efforts)
        assertTrue(provider().modelOption(reported.id, listOf(reported.copy(efforts = emptyList()))).efforts.isEmpty())
    }

    @Test fun highestOverrideSurvivesProviderReload() {
        val configured = provider().copy(modelEfforts = mapOf(reported.id to listOf("max", "ultra")))
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        assertEquals(listOf("max", "ultra"), restored.modelOption(reported.id, listOf(reported)).efforts)
    }

    @Test fun managedCatalogKeepsItsOwnModelsAndCapabilities() {
        val managed = reported.copy(id = "managed-model", label = "Managed model", efforts = listOf("high"),
            defaultEffort = "high", contextWindow = 200_000L)
        val custom = provider().copy(catalogOptions = listOf(managed))
        assertEquals(listOf(managed), custom.configuredModels(listOf(reported)))
    }

    @Test fun managedCatalogDoesNotEnableUnreportedReasoning() {
        val managed = reported.copy(efforts = emptyList(), defaultEffort = null)
        assertEquals(listOf(managed), provider().copy(catalogOptions = listOf(managed)).configuredModels(listOf(reported)))
    }

    @Test fun manualModelListUsesNativeCapabilitiesWithoutAddingModels() {
        val custom = provider().copy(models = listOf("s2a-model"), modelMap = mapOf("s2a-model" to reported.id))
        val result = custom.configuredModels(listOf(reported, reported.copy(id = "unconfigured")))
        assertEquals(listOf("s2a-model"), result.map { it.id })
        assertEquals(reported.efforts, result.single().efforts)
    }

    @Test fun mappedOverridesApplyToManualAndManagedCatalogs() {
        val alias = reported.copy(id = "alias", resolvedModel = reported.id)
        val custom = provider().copy(models = listOf(alias.id), modelMap = mapOf(alias.id to reported.id),
            modelEfforts = mapOf(reported.id to listOf("max")))
        assertEquals(listOf("max"), custom.configuredModels(listOf(reported)).single().efforts)
        val managed = custom.copy(catalogOptions = listOf(alias)).configuredModels().single()
        assertEquals(listOf("max"), managed.efforts)
        assertNull(managed.defaultEffort)
    }
}
