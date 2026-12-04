package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.shouldShowDelegationNavigationBar
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DelegationConfigurationTest {
    private val cwd = "/home/agent/workspace/project"
    private val key = ConversationKey(EngineKind.CODEX, "parent-1")
    private val parent = ConversationState(
        summary = ConversationSummary(key, "Parent", "", cwd, 1L),
        providerId = "custom", model = "parent-model", effort = "high",
        approvalPolicy = "on-request", approvalsReviewer = "user", reasoningSummary = "detailed",
        serviceTier = "fast", collaborationMode = "plan", webSearch = "cached",
    )
    private val settings = SettingsState(
        codexProviderId = "other", codexModel = "global-model", codexEffort = "low",
        codexServiceTier = "global-tier", approvalPolicy = "never", approvalsReviewer = "auto_review",
        reasoningSummary = "none", codexCollaborationMode = "default", codexWebSearch = "live",
        claudeModel = "claude-target", claudeEffort = "medium", claudeFastMode = true,
    )
    private fun resolve(
        state: ConversationState = parent,
        defaults: SettingsState = settings,
        target: EngineKind? = null,
        provider: String? = null,
        model: String? = null,
        effort: String? = null,
        session: DelegationOverride? = null,
    ) = resolveDelegationLaunchConfig(state.summary.key.engine, state, defaults, cwd,
        target, provider, model, effort, session)

    @Test fun omittedParametersInheritAllApplicableParentSettings() {
        val cfg = resolve()
        assertEquals(EngineKind.CODEX, cfg.target)
        assertEquals("custom", cfg.providerId)
        assertEquals("parent-model", cfg.model)
        assertEquals("high", cfg.effort)
        assertEquals("on-request", cfg.permissionMode)
        assertEquals("user", cfg.approvalsReviewer)
        assertEquals("detailed", cfg.reasoningSummary)
        assertEquals("fast", cfg.serviceTier)
        assertEquals("plan", cfg.collaborationMode)
        assertEquals("cached", cfg.webSearch)
        assertTrue(cfg.inheritsParent)
        assertTrue(cfg.inheritConfiguration)
    }

    @Test fun officialParentDoesNotPickGlobalCustomProvider() {
        val cfg = resolve(state = parent.copy(providerId = null))
        assertEquals("", cfg.providerId)
        assertEquals("parent-model", cfg.model)
    }

    @Test fun nullInheritedModelSettingsStayNullInsteadOfUsingGlobals() {
        val cfg = resolve(state = parent.copy(model = null, effort = null, serviceTier = null, reasoningSummary = null))
        assertNull(cfg.model)
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
        assertEquals(settings.reasoningSummary, cfg.reasoningSummary)
        assertTrue(cfg.inheritConfiguration)
    }

    @Test fun explicitThenSessionThenGlobalThenParentPriority() {
        val global = settings.copy(delegationDefaultModel = "global-child", delegationDefaultEffort = "medium")
        assertEquals("global-child", resolve(defaults = global).model)
        val session = DelegationOverride(model = "session-child", effort = "low")
        val sessionCfg = resolve(defaults = global, session = session)
        assertEquals("session-child", sessionCfg.model)
        assertEquals("low", sessionCfg.effort)
        val explicit = resolve(defaults = global, session = session, model = "explicit-child", effort = "max")
        assertEquals("explicit-child", explicit.model)
        assertEquals("max", explicit.effort)
        assertNull(resolve(defaults = global, session = session, model = "explicit-child").effort)
        assertEquals("parent-model", resolve(defaults = global, session = DelegationOverride()).model)
    }

    @Test fun explicitAgentDoesNotLeakOtherAgentsGlobalRoute() {
        val global = settings.copy(delegationDefaultAgent = "claude", delegationDefaultProviderId = "anthropic",
            delegationDefaultModel = "claude-child", delegationDefaultEffort = "max")
        val cfg = resolve(defaults = global, target = EngineKind.CODEX)
        assertEquals("custom", cfg.providerId)
        assertEquals("parent-model", cfg.model)
        assertEquals("high", cfg.effort)
    }

    @Test fun crossEngineUsesTargetDefaultsWithoutParentOptions() {
        val cfg = resolve(target = EngineKind.CLAUDE)
        assertEquals("", cfg.providerId)
        assertEquals("claude-target", cfg.model)
        assertEquals("medium", cfg.effort)
        assertEquals(true, cfg.fastMode)
        assertNull(cfg.serviceTier)
        assertNull(cfg.collaborationMode)
        assertNull(cfg.webSearch)
        assertEquals("default", cfg.permissionMode)
        assertFalse(cfg.inheritsParent)
    }

    @Test fun changingModelDropsIncompatibleParentEffortAndTier() {
        val cfg = resolve(model = "different-model")
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
        assertFalse(cfg.inheritsParent)
        assertEquals("on-request", cfg.permissionMode)
    }

    @Test fun changingClaudeModelDropsFastModeAndEffort() {
        val claude = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "claude-parent")),
            model = "claude-old", fastMode = true, permissionMode = "acceptEdits")
        val inherited = resolve(state = claude)
        assertEquals(true, inherited.fastMode)
        assertEquals("high", inherited.effort)
        val changed = resolve(state = claude, model = "claude-new")
        assertNull(changed.fastMode)
        assertNull(changed.effort)
        assertEquals("acceptEdits", changed.permissionMode)
    }

    @Test fun explicitOfficialProviderDoesNotRetainCustomModel() {
        val cfg = resolve(provider = "")
        assertEquals("", cfg.providerId)
        assertNull(cfg.model)
        assertNull(cfg.effort)
        assertNull(cfg.serviceTier)
    }

    @Test fun untrustedClaudeCannotInheritBypass() {
        val fullAccess = parent.copy(approvalPolicy = "never")
        assertEquals("default", resolve(state = fullAccess, target = EngineKind.CLAUDE).permissionMode)
        assertEquals("bypassPermissions", resolve(state = fullAccess,
            defaults = settings.copy(trustedProjects = setOf(cwd)), target = EngineKind.CLAUDE).permissionMode)
        assertFalse(shouldAutoApproveDelegation(EngineKind.CODEX, fullAccess, settings,
            EngineKind.CLAUDE, cwd, sessionAutoApproved = true))
    }

    @Test fun editedApprovalUsesFrozenParentAndSettings() {
        val original = resolve()
        val snapshot = DelegationApprovalSnapshot(EngineKind.CODEX, parent, settings, cwd, original, false)
        val changedParent = parent.copy(model = "changed", effort = "max", approvalPolicy = "never")
        val changedSettings = settings.copy(claudeModel = "later-default")
        assertNotEquals(snapshot.original.model, resolve(state = changedParent).model)
        val edited = snapshot.edited(DelegationOverride(model = "approved-model"))
        assertEquals("approved-model", edited.model)
        assertEquals("on-request", edited.permissionMode)
        assertEquals("custom", edited.providerId)
        assertNull(edited.effort)
        assertEquals("claude-target", snapshot.edited(DelegationOverride(agentId = "claude")).model)
        assertEquals("later-default", resolve(defaults = changedSettings, target = EngineKind.CLAUDE).model)
    }

    @Test fun resumeSnapshotKeepsChildRouteDespiteParentAndGlobalChanges() {
        val child = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "child"), parent = key),
            providerId = "child-provider", model = "child-model", effort = "medium", fastMode = false)
        val original = resolve(state = child).copy(inheritsParent = false)
        val snapshot = DelegationApprovalSnapshot(EngineKind.CLAUDE, child, settings, cwd, original, true)
        val cfg = snapshot.edited(DelegationOverride("claude", "child-provider", "child-model", "medium"))
        assertEquals(EngineKind.CLAUDE, cfg.target)
        assertEquals("child-provider", cfg.providerId)
        assertEquals("child-model", cfg.model)
        assertEquals("medium", cfg.effort)
        assertFalse(cfg.inheritsParent)
    }

    @Test fun deletedDisabledAndIncompatibleProvidersAreRejected() {
        val provider = CustomProvider(id = "anthropic", name = "Anthropic", baseUrl = "https://example.com",
            protocol = ProviderProtocol.ANTHROPIC_MESSAGES, authMode = ProviderAuthMode.X_API_KEY,
            models = listOf("claude-test"))
        val state = settings.copy(providers = listOf(provider))
        assertNull(validateDelegationProvider(state, EngineKind.CLAUDE, provider.id))
        assertNotNull(validateDelegationProvider(state, EngineKind.CODEX, provider.id))
        assertNotNull(validateDelegationProvider(state, EngineKind.CLAUDE, "deleted"))
        assertNotNull(validateDelegationProvider(state.copy(providers = listOf(provider.copy(enabled = false))),
            EngineKind.CLAUDE, provider.id))
        assertNull(validateDelegationProvider(state, EngineKind.CODEX, ""))
    }

    @Test fun allSupportedEffortNamesNormalize() {
        for (effort in REASONING_EFFORT_VALUES) assertEquals(effort, normalizeDelegationEffort(" ${effort.uppercase()} "))
        for (effort in listOf(null, "", "inherit", "turbo")) assertNull(normalizeDelegationEffort(effort))
    }

    @Test fun parentRelationshipSurvivesJsonRoundTripAcrossEngines() {
        val child = parent.copy(summary = parent.summary.copy(key = ConversationKey(EngineKind.CLAUDE, "child"), parent = key))
        val restored = ConversationOptions.fromJson(JSONObject(ConversationOptions.from(child).toJson().toString()))
        assertEquals(key, restored.parent)
        assertEquals(key, restored.applyTo(child.copy(summary = child.summary.copy(parent = null))).summary.parent)
        assertEquals(child.model, restored.model)
        assertEquals(child.effort, restored.effort)
    }

    @Test fun legacyOptionsPreserveNativeParentRelationship() {
        val state = parent.copy(summary = parent.summary.copy(parent = ConversationKey(EngineKind.CLAUDE, "native-parent")))
        val legacy = ConversationOptions.fromJson(JSONObject().put("version", 1).put("model", "legacy"))
        assertEquals(state.summary.parent, legacy.applyTo(state).summary.parent)
        assertEquals("legacy", legacy.applyTo(state).model)
        assertNull(legacy.applyTo(parent).summary.parent)
    }

    @Test fun selfParentIsNotRestored() {
        val options = ConversationOptions.from(parent).copy(parent = key)
        assertNull(options.applyTo(parent).summary.parent)
    }

    @Test fun malformedParentMetadataIsRejected() {
        val invalid = listOf<Any>("parent", JSONObject().put("engine", "codex").put("id", ""),
            JSONObject().put("engine", "../bad").put("id", "p1"),
            JSONObject().put("engine", "codex").put("id", "bad\nvalue"))
        for (value in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                ConversationOptions.fromJson(JSONObject().put("version", 2).put("parent", value))
            }
        }
    }

    @Test fun delegationNavigationBarOnlyShowsInChildOrWhenSubagentsActive() {
        assertFalse(shouldShowDelegationNavigationBar(parent = null, activeRunsCount = 0))
        assertTrue(shouldShowDelegationNavigationBar(parent = key, activeRunsCount = 0))
        assertTrue(shouldShowDelegationNavigationBar(parent = null, activeRunsCount = 1))
        assertTrue(shouldShowDelegationNavigationBar(parent = key, activeRunsCount = 2))
    }
}
