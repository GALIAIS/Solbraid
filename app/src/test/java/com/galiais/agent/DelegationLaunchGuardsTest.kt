package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.canResumeDelegationChild
import com.galiais.agent.engine.validateDelegationTrust
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationLaunchGuardsTest {
    private val cwd = "/home/agent/workspace/project"
    private val parent = ConversationKey(EngineKind.CODEX, "parent")
    private val child = ConversationState(
        summary = ConversationSummary(
            ConversationKey(EngineKind.CODEX, "child"), "Child", "", cwd, 1L, parent = parent,
        ),
        loaded = true,
        running = false,
    )

    @Test fun idleChildCanResumeWhenCurrentRunOwnsReservation() {
        // The coordinator excludes the current run, not all existing reservations.
        assertTrue(canResumeDelegationChild(child, parent, ownedByAnotherRun = false))
    }

    @Test fun anotherReservationBlocksResumeEvenBeforeRunningFlagIsSet() {
        assertFalse(canResumeDelegationChild(child, parent, ownedByAnotherRun = true))
    }

    @Test fun runningChildCannotResumeEvenForCurrentOwner() {
        assertFalse(canResumeDelegationChild(child.copy(running = true), parent, ownedByAnotherRun = false))
    }

    @Test fun deletedOrReparentedChildCannotResume() {
        assertFalse(canResumeDelegationChild(null, parent, ownedByAnotherRun = false))
        assertFalse(canResumeDelegationChild(child.copy(summary = child.summary.copy(parent = null)), parent, false))
        assertFalse(canResumeDelegationChild(child, ConversationKey(EngineKind.CODEX, "other-parent"), false))
    }

    @Test fun automaticClaudeLaunchCannotRestoreRevokedTrust() {
        assertNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, setOf(cwd), manuallyApproved = false))
        assertNotNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, emptySet(), manuallyApproved = false))
        assertNotNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, setOf("$cwd/other"), manuallyApproved = false))
    }

    @Test fun explicitManualApprovalCanAuthorizeDisplayedClaudeDirectory() {
        assertNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, emptySet(), manuallyApproved = true))
    }

    @Test fun nonClaudeLaunchDoesNotRequireClaudeProjectTrust() {
        assertNull(validateDelegationTrust(EngineKind.CODEX, cwd, emptySet(), manuallyApproved = false))
        assertNull(validateDelegationTrust(EngineKind.of("antigravity"), cwd, emptySet(), manuallyApproved = false))
    }
}
