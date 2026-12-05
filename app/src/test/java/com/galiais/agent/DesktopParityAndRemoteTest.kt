package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.DesktopDiscoverySnapshot
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.engine.formatClaudeCacheBreakReason
import com.galiais.agent.engine.formatClaudeCompactResultNotice
import com.galiais.agent.engine.formatClaudeRateLimitEventNotice
import com.galiais.agent.engine.formatCodexAuthRecoveryNotice
import com.galiais.agent.engine.formatCodexAutoApprovalStartedFocus
import com.galiais.agent.engine.formatCodexHookCompletedNotice
import com.galiais.agent.engine.mobile.MobileUiTreeDiff
import com.galiais.agent.engine.mobile.MobileUseLogic
import com.galiais.agent.engine.mobile.UiTreeNode
import com.galiais.agent.ui.isHighRiskApprovalRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopParityAndRemoteTest {
    @Test
    fun mobileUiTreeDiffComputesIncrementalDeltaAndFallsBackOnAppSwitch() {
        val diff = MobileUiTreeDiff()
        val base = listOf(
            UiTreeNode(index = 0, text = "Title", resourceId = "title", className = "android.widget.TextView", left = 0, top = 0, right = 400, bottom = 80),
            UiTreeNode(index = 1, text = "[REDACTED_PASSWORD]", resourceId = "pwd", className = "android.widget.EditText", left = 0, top = 90, right = 400, bottom = 150, editable = true, isPassword = true),
            UiTreeNode(index = 2, text = "Status: Idle", resourceId = "status", className = "android.widget.TextView", left = 0, top = 160, right = 400, bottom = 220),
            UiTreeNode(index = 3, text = "Submit", resourceId = "btn", className = "android.widget.Button", left = 0, top = 240, right = 400, bottom = 310, clickable = true),
            UiTreeNode(index = 4, text = "Help", resourceId = "help", className = "android.widget.TextView", left = 0, top = 320, right = 400, bottom = 380),
        )
        val first = diff.diffOrFull("com.demo.app", base)
        assertEquals("full", first.getString("mode"))
        assertEquals(1, first.getInt("passwordNodesRedacted"))

        val updated = base.map { if (it.index == 2) it.copy(text = "Status: Running") else it }
        val second = diff.diffOrFull("com.demo.app", updated)
        assertEquals("diff", second.getString("mode"))
        assertEquals(1, second.getJSONArray("changed").length())
        assertEquals(4, second.getInt("unchangedCount"))
        assertTrue(second.getInt("savedBytes") > 0)

        val switched = diff.diffOrFull("com.other.app", updated)
        assertEquals("full", switched.getString("mode"))
        assertEquals("no_baseline", switched.getString("fallbackReason"))
    }

    @Test
    fun mobileHardDenyBlocksPasswordManagersAndAllowsNormalApps() {
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.agilebits.onepassword"))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.x8bit.bitwarden"))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.android.systemui.keyguard"))
        assertFalse(MobileUseLogic.isHardDeniedPackage("com.android.chrome"))
    }

    @Test
    fun highRiskApprovalDwellTriggersForDangerousRequestsOnly() {
        val conv = ConversationKey(EngineKind.CLAUDE, "c1")
        assertTrue(isHighRiskApprovalRequest(PendingRequest.CommandApproval(EngineKind.CODEX, "r1", conv, "rm -rf tmp", "/tmp", null)))
        assertTrue(isHighRiskApprovalRequest(PendingRequest.FileApproval(EngineKind.CODEX, "r2", conv, null, emptyList())))
        assertTrue(isHighRiskApprovalRequest(PendingRequest.ToolApproval(EngineKind.CLAUDE, "r3", conv, "Bash", JSONObject(), null, emptyList())))
        assertFalse(isHighRiskApprovalRequest(PendingRequest.ToolApproval(EngineKind.CLAUDE, "r4", conv, "ExitPlanMode", JSONObject(), null, emptyList(), isExitPlanMode = true)))
    }

    @Test
    fun claudeAndCodexProtocolParityParsersHandleNewEvents() {
        val rlBlocked = formatClaudeRateLimitEventNotice(JSONObject("""{"rate_limit_info":{"status":"rejected","rate_limit_type":"five_hour","utilization":1.0}}"""))
        assertNotNull(rlBlocked)
        assertTrue(rlBlocked!!.second)
        assertTrue(rlBlocked.first.contains("5 小时窗口"))

        assertNull(formatClaudeRateLimitEventNotice(JSONObject("""{"rate_limit_info":{"status":"allowed"}}""")))
        assertTrue(formatClaudeCacheBreakReason("thinking_display_changed")!!.contains("思考展示模式"))
        assertTrue(formatClaudeCompactResultNotice(JSONObject("""{"status":"failed","error":"oom"}"""))!!.second)

        assertTrue(formatCodexAutoApprovalStartedFocus(JSONObject("""{"action":{"type":"commandExecution"}}""")).contains("commandExecution"))
        assertTrue(formatCodexAuthRecoveryNotice("account/authRecovery/failed", JSONObject("""{"reason":"expired"}"""))!!.second)
        assertTrue(formatCodexHookCompletedNotice(JSONObject("""{"hookName":"pre-commit","ok":false,"error":"lint failed"}"""))!!.second)
    }

    @Test
    fun remoteEndpointConfigRoundTripsAllThreeDesktopProtocols() {
        val ep = RemoteEndpointConfig(
            id = "ep-1",
            engine = "codex",
            kind = RemoteEndpointKind.CODEX_WS,
            name = "MacBook Codex",
            url = "ws://192.168.1.5:8765",
            accountAuth = true,
            machineName = "MacBook",
            webUrl = "https://chatgpt.com/codex",
            localOnlyGuard = true,
        )
        val parsed = RemoteEndpointConfig.fromJson(ep.toUpsertJson())
        assertNotNull(parsed)
        assertEquals(RemoteEndpointKind.CODEX_WS, parsed!!.kind)
        assertEquals("ws://192.168.1.5:8765", parsed.url)
        assertTrue(parsed.accountAuth)
        assertEquals("MacBook", parsed.machineName)
        assertEquals(RemoteEndpointKind.CLAUDE_CCR, RemoteEndpointKind.of("claude_ccr"))
        assertEquals(RemoteEndpointKind.ANTIGRAVITY_SSH, RemoteEndpointKind.of("antigravity_ssh"))
    }

    @Test
    fun remoteQrParserRecognizesDesktopQrFormatsAndSettingsSearchFindsDesktopConnect() {
        val claude = RemoteQrParser.parse("https://claude.ai/code/cse_desktop01") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.CLAUDE_CCR, claude.endpoint.kind)
        assertEquals("cse_desktop01", claude.endpoint.sessionId)
        assertTrue(claude.endpoint.accountAuth)

        val codex = RemoteQrParser.parse("wss://mac.lan:4500?token=secret-cap") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.CODEX_WS, codex.endpoint.kind)
        assertEquals("wss://mac.lan:4500", codex.endpoint.url)
        assertEquals("secret-cap", codex.endpoint.bearerToken)

        val ssh = RemoteQrParser.parse("ssh://dev@pc.local:2222/home/dev/repo?engine=antigravity") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.ANTIGRAVITY_SSH, ssh.endpoint.kind)
        assertEquals("dev", ssh.endpoint.sshUser)
        assertEquals(2222, ssh.endpoint.sshPort)
        assertEquals("/home/dev/repo", ssh.endpoint.remoteCwd)

        val agyWeb = RemoteQrParser.parse("https://antigravity.google.com/?instance=MyMac") as ParsedRemoteQr.OpenWeb
        assertEquals("antigravity", agyWeb.engine)

        val pcHint = RemoteQrParser.parse("""{"transport":"lan","address":"192.168.1.8","token":"tok"}""")
        assertTrue(pcHint is ParsedRemoteQr.PcAgentHint)

        val disc = EngineDiscoveryState.fromJson(
            "claude",
            JSONObject("""{"engine":"claude","loggedIn":true,"email":"a@b.com","items":[{"id":"cse_1","engine":"claude","kind":"claude_ccr","title":"PC","connectable":true}]}"""),
        )
        assertTrue(disc.loggedIn)
        assertEquals(1, disc.items.size)
        assertEquals("cse_1", DesktopDiscoverySnapshot(claude = disc).forEngine("claude").items.first().id)

        assertTrue(searchSettingsDestinations("扫码").any { it.route == "settings/remote" })
        assertTrue(searchSettingsDestinations("桌面").any { it.route == "settings/remote" })
    }
}
