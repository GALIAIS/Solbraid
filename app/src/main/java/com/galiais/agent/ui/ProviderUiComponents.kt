package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.parseAntigravityUsageWindows
import kotlinx.coroutines.launch

/** 常用服务商一键预设，新建服务商时快速预填协议、地址与默认鉴权方式。 */
@Immutable
internal data class ProviderQuickPreset(
    val id: String,
    val label: String,
    val name: String,
    val baseUrl: String,
    val protocol: ProviderProtocol,
    val authMode: ProviderAuthMode,
    val starterModels: List<String> = emptyList(),
)

internal val PROVIDER_QUICK_PRESETS: List<ProviderQuickPreset> = listOf(
    ProviderQuickPreset("openai", "OpenAI", "OpenAI", "https://api.openai.com/v1", ProviderProtocol.OPENAI_RESPONSES, ProviderAuthMode.BEARER),
    ProviderQuickPreset("anthropic", "Anthropic", "Anthropic", "https://api.anthropic.com/v1", ProviderProtocol.ANTHROPIC_MESSAGES, ProviderAuthMode.X_API_KEY),
    ProviderQuickPreset("gemini", "Gemini", "Google Gemini", "https://generativelanguage.googleapis.com", ProviderProtocol.GOOGLE_GEMINI, ProviderAuthMode.X_GOOG_API_KEY),
    ProviderQuickPreset("deepseek", "DeepSeek", "DeepSeek", "https://api.deepseek.com/v1", ProviderProtocol.OPENAI_CHAT, ProviderAuthMode.BEARER, listOf("deepseek-chat", "deepseek-reasoner")),
    ProviderQuickPreset("openrouter", "OpenRouter", "OpenRouter", "https://openrouter.ai/api/v1", ProviderProtocol.OPENAI_CHAT, ProviderAuthMode.BEARER),
    ProviderQuickPreset("siliconflow", "硅基流动", "硅基流动", "https://api.siliconflow.cn/v1", ProviderProtocol.OPENAI_CHAT, ProviderAuthMode.BEARER),
    ProviderQuickPreset("zhipu", "智谱 GLM", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", ProviderProtocol.OPENAI_CHAT, ProviderAuthMode.BEARER),
    ProviderQuickPreset("ollama", "Ollama 本地", "Ollama 本地", "http://127.0.0.1:11434/v1", ProviderProtocol.OPENAI_CHAT, ProviderAuthMode.NONE),
)

/** 精简展示服务商地址：保留本地/明文 http:// 警示，省略常规 https:// 与尾斜杠，提高卡片扫描效率。 */
internal fun formatProviderHost(baseUrl: String): String {
    val clean = baseUrl.trim().trimEnd('/')
    if (clean.isEmpty()) return ""
    return if (clean.startsWith("https://", ignoreCase = true)) {
        clean.substring(8)
    } else clean
}

/** 按服务商名称、地址、协议或已配模型 ID 进行轻量检索匹配。 */
internal fun matchesProviderQuery(provider: CustomProvider, rawQuery: String): Boolean {
    val q = rawQuery.trim().lowercase()
    if (q.isEmpty()) return true
    return provider.name.lowercase().contains(q) ||
        provider.baseUrl.lowercase().contains(q) ||
        provider.protocol.label.lowercase().contains(q) ||
        provider.protocol.shortLabel.lowercase().contains(q) ||
        provider.models.any { it.lowercase().contains(q) }
}

private val KNOWN_MODEL_FAMILIES = listOf("claude", "gpt", "o3", "o4", "gemini", "deepseek", "qwen", "glm", "kimi", "llama", "mistral")

/** 根据远端实际返回的模型列表动态提取高频模型系列筛选标签，避免出现点击后无结果的空标签。 */
internal fun inferRemoteModelFamilies(models: List<String>, maxCount: Int = 6): List<String> {
    if (models.isEmpty()) return emptyList()
    val lowerModels = models.map { it.lowercase() }
    val matched = KNOWN_MODEL_FAMILIES
        .mapNotNull { family ->
            val cnt = lowerModels.count { it.contains(family) }
            if (cnt > 0) family to cnt else null
        }
        .sortedByDescending { it.second }
        .take(maxCount)
        .map { it.first }
    return matched
}

@Composable
internal fun ProviderBrandAvatar(
    protocol: ProviderProtocol,
    customProtocolId: String = "",
    isRoutingGroup: Boolean = false,
    enabled: Boolean = true,
) {
    val (accent, tint, glyph) = when {
        isRoutingGroup -> Triple(G.accent, G.accentContainer, GaliaisIcons.SwapHoriz)
        customProtocolId.startsWith("plugin:") -> Triple(G.artifact, G.artifactTint, GaliaisIcons.Plug)
        protocol == ProviderProtocol.ANTHROPIC_MESSAGES -> Triple(G.claude, G.claudeTint, GaliaisIcons.Sparkles)
        protocol == ProviderProtocol.GOOGLE_GEMINI -> Triple(G.accent, G.accentContainer, GaliaisIcons.Globe)
        protocol == ProviderProtocol.OPENAI_RESPONSES -> Triple(G.codex, G.codexTint, GaliaisIcons.Cpu)
        else -> Triple(G.codex, G.codexTint, GaliaisIcons.Server)
    }
    val effectiveTint = if (enabled) tint else G.surfaceSubtle
    val effectiveFg = if (enabled) accent else G.inkSubtle
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(D.shape(10.dp))
            .background(effectiveTint)
            .border(0.75.dp, if (enabled) accent.copy(alpha = 0.22f) else G.border, D.shape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = null, tint = effectiveFg, modifier = Modifier.size(17.dp))
    }
}

@Composable
internal fun ProviderStatusDot(
    enabled: Boolean,
    warning: Boolean,
    modifier: Modifier = Modifier,
) {
    val color = when {
        !enabled -> G.inkSubtle.copy(alpha = 0.5f)
        warning -> G.warning
        else -> G.success
    }
    Box(
        modifier = modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color),
    )
}

/** 统一三引擎默认服务商绑定条：带原生引擎图标与清晰选中态，一眼分辨 Codex / Claude / Antigravity 路由归属。 */
@Composable
internal fun AgentRouteBindingRow(
    isCodex: Boolean,
    isClaude: Boolean,
    isAgy: Boolean,
    onToggleCodex: () -> Unit,
    onToggleClaude: () -> Unit,
    onToggleAgy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val agyEngine = remember { EngineKind.of("antigravity") }
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentBindingChip(
            engine = EngineKind.CODEX,
            label = "Codex",
            selected = isCodex,
            accent = G.codex,
            tint = G.codexTint,
            onClick = onToggleCodex,
            modifier = Modifier.weight(1f),
        )
        AgentBindingChip(
            engine = EngineKind.CLAUDE,
            label = "Claude",
            selected = isClaude,
            accent = G.claude,
            tint = G.claudeTint,
            onClick = onToggleClaude,
            modifier = Modifier.weight(1f),
        )
        AgentBindingChip(
            engine = agyEngine,
            label = "Antigravity",
            selected = isAgy,
            accent = G.accent,
            tint = G.accentContainer,
            onClick = onToggleAgy,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AgentBindingChip(
    engine: EngineKind,
    label: String,
    selected: Boolean,
    accent: Color,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .clip(D.shape(9.dp))
            .clickable(role = Role.Checkbox, onClick = onClick),
        shape = D.shape(9.dp),
        color = if (selected) tint else G.surfaceSubtle.copy(alpha = 0.72f),
        border = BorderStroke(if (selected) 1.dp else 0.75.dp, if (selected) accent.copy(alpha = 0.5f) else G.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            AgentAppIcon(engine = engine, size = 14.dp)
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) accent else G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selected) {
                Spacer(Modifier.width(3.dp))
                Icon(GaliaisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(11.dp))
            }
        }
    }
}

/** 顶部当前路由总览条：一屏展示 Codex / Claude / Antigravity 当前实际生效的默认服务商或官方通道。 */
@Composable
internal fun ActiveProviderRoutingOverview(
    codexLabel: String,
    codexCustom: Boolean,
    claudeLabel: String,
    claudeCustom: Boolean,
    agyLabel: String,
    agyCustom: Boolean,
) {
    val agyEngine = remember { EngineKind.of("antigravity") }
    CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        Text("当前默认路由", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoutingOverviewTile(EngineKind.CODEX, "Codex", codexLabel, codexCustom, G.codex, Modifier.weight(1f))
            RoutingOverviewTile(EngineKind.CLAUDE, "Claude", claudeLabel, claudeCustom, G.claude, Modifier.weight(1f))
            RoutingOverviewTile(agyEngine, "Antigravity", agyLabel, agyCustom, G.accent, Modifier.weight(1f))
        }
    }
}

@Composable
private fun RoutingOverviewTile(
    engine: EngineKind,
    engineLabel: String,
    targetLabel: String,
    isCustom: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = D.shape(9.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(D.hairline, if (isCustom) accent.copy(alpha = 0.28f) else G.border),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AgentAppIcon(engine = engine, size = 13.dp)
                Text(engineLabel, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                targetLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isCustom) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isCustom) accent else G.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 带边框、计数徽章与清晰层次的折叠分组卡，取代裸露的 Collapsible 行，保留标题文案与零水波纹交互。 */
@Composable
internal fun ProviderAccordionCard(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    icon: ImageVector? = null,
    initiallyOpen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by remember { mutableStateOf(initiallyOpen) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(13.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (open) G.borderStrong else G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }
                    .padding(horizontal = 13.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, tint = if (open) G.accent else G.inkMuted, modifier = Modifier.size(15.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!badge.isNullOrBlank()) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                        modifier = Modifier
                            .clip(D.chipShape)
                            .background(G.accentContainer)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 14.dp)
            }
            AnimatedExpandable(expanded = open) {
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/** 轻量卡内操作按钮（用于服务商卡片底部：拉取模型 / 实测 Ping / 编辑）。 */
@Composable
internal fun ProviderFooterAction(
    icon: ImageVector,
    label: String,
    loading: Boolean = false,
    enabled: Boolean = true,
    tint: Color = G.inkMuted,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(D.shape(8.dp))
            .clickable(enabled = enabled && !loading, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (loading) {
            StatusProgressArc(G.accent, size = 12.5.dp, strokeWidth = 1.5.dp)
        } else {
            Icon(icon, contentDescription = null, tint = if (enabled) tint else G.inkSubtle, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (enabled && !loading) tint else G.inkSubtle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


@Composable
internal fun AgentMultiAccountPoolCard(
    app: com.galiais.agent.GaliaisApplication,
    agentId: String,
    refreshTrigger: Int = 0,
    onAccountChanged: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val accountVersion by app.conversations.hub.accountSwitchVersion.collectAsState()
    val scope = rememberCoroutineScope()
    var poolJson by remember(agentId) { mutableStateOf<org.json.JSONObject?>(null) }
    var quotaJson by remember(agentId) { mutableStateOf<org.json.JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    var quotaLoading by remember(agentId) { mutableStateOf(false) }
    var forceNextQuotaRefresh by remember(agentId) { mutableStateOf(false) }
    var lastObservedAccountVersion by remember(agentId) { mutableLongStateOf(accountVersion) }
    var localTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(runtime.ready, agentId, refreshTrigger, localTick, accountVersion) {
        if (!runtime.ready) {
            poolJson = null
            quotaJson = null
            quotaLoading = false
            return@LaunchedEffect
        }
        val accountChanged = accountVersion != lastObservedAccountVersion
        lastObservedAccountVersion = accountVersion
        if (accountChanged) {
            quotaJson = null
        }
        val forceLive = forceNextQuotaRefresh || accountChanged
        forceNextQuotaRefresh = false
        runCatching {
            val res = app.conversations.hub.listAccountPools(agentId)
            poolJson = res.optJSONObject("pool")
        }
        quotaLoading = true
        try {
            runCatching {
                val qRes = app.conversations.hub.refreshAccountQuotas(
                    agentId = agentId,
                    fast = false,
                    force = forceLive,
                )
                quotaJson = qRes.optJSONObject("quotas")?.optJSONObject(agentId)
                qRes.optJSONObject("pools")?.optJSONObject(agentId)?.let { poolJson = it }
            }
        } finally {
            quotaLoading = false
        }
    }

    if (!runtime.ready) return
    val accountsArr = poolJson?.optJSONArray("accounts")
    val accountList = remember(poolJson) {
        buildList {
            if (accountsArr != null) {
                for (i in 0 until accountsArr.length()) {
                    accountsArr.optJSONObject(i)?.let { add(it) }
                }
            }
        }
    }
    val pendingSwitch = poolJson?.optJSONObject("pendingSwitch")
    val liveObj = poolJson?.optJSONObject("live")
    val accent = when (agentId) {
        "codex" -> G.codex
        "claude" -> G.claude
        else -> G.accent
    }
    val tint = when (agentId) {
        "codex" -> G.codexTint
        "claude" -> G.claudeTint
        else -> G.accentContainer
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        "多账号池与额度（${accountList.size}）",
                        style = MaterialTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val liveSummary = buildString {
                        val email = liveObj?.optString("email").orEmpty()
                        val hash = liveObj?.optString("credHash").orEmpty().take(8)
                        if (email.isNotBlank()) append("当前凭据: $email")
                        else if (liveObj?.optBoolean("exists") == true) append("当前凭据已生效")
                        else append("未检测到在用凭据")
                        if (hash.isNotBlank()) append(" [$hash]")
                    }
                    Text(liveSummary, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                }
                TagPill(
                    text = if (busy || quotaLoading) "同步中…" else "刷新额度",
                    fg = accent,
                    bg = tint,
                    onClick = if (!busy && !quotaLoading) ({
                        busy = true
                        quotaLoading = true
                        scope.launch {
                            try {
                                runCatching {
                                    app.conversations.hub.refreshAccountQuotas(
                                        agentId = agentId,
                                        fast = false,
                                        force = true,
                                    )
                                }.onSuccess { qRes ->
                                    quotaJson = qRes.optJSONObject("quotas")?.optJSONObject(agentId)
                                    qRes.optJSONObject("pools")?.optJSONObject(agentId)?.let { poolJson = it }
                                }
                            } finally {
                                busy = false
                                quotaLoading = false
                            }
                        }
                    }) else null,
                )
            }

            if (pendingSwitch != null) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "已备份原账号，请完成新账号登录后点击「确认入池」或回滚。",
                            style = MaterialTheme.typography.labelSmall,
                            color = G.warning,
                            modifier = Modifier.weight(1f),
                        )
                        TagPill("确认入池", fg = G.onAccent, bg = accent, onClick = {
                            scope.launch {
                                runCatching { app.conversations.hub.completeAccountAdd(agentId) }
                                    .onSuccess { res ->
                                        if (res.optBoolean("ok")) {
                                            app.conversations.notify("新账号已入池")
                                            quotaJson = null
                                            invalidateUsageQuotaCache()
                                            forceNextQuotaRefresh = true
                                            localTick++
                                            onAccountChanged()
                                        } else {
                                            app.conversations.notify(res.optString("error", "未检测到新凭据"))
                                        }
                                    }
                                    .onFailure { app.conversations.notify("入池失败：${it.message}") }
                            }
                        })
                        CompactActionButton(text = "回滚", danger = true, onClick = {
                            scope.launch {
                                runCatching { app.conversations.hub.rollbackAccountAdd(agentId) }
                                    .onSuccess {
                                        app.conversations.notify("已回滚恢复原账号凭据")
                                        quotaJson = null
                                        invalidateUsageQuotaCache()
                                        forceNextQuotaRefresh = true
                                        localTick++
                                        onAccountChanged()
                                    }
                            }
                        })
                    }
                }
            }

            if (accountList.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    accountList.forEach { acc ->
                        val key = acc.optString("key")
                        val alias = acc.optString("alias").ifBlank { acc.optString("email").ifBlank { key } }
                        val email = acc.optString("email")
                        val tier = acc.optString("tier")
                        val isActive = acc.optBoolean("isActive")
                        val needsReauth = acc.optBoolean("needsReauth")
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(9.dp),
                            color = if (isActive) tint.copy(alpha = 0.55f) else G.surfaceSubtle,
                            border = BorderStroke(D.borderWidth, if (isActive) accent.copy(alpha = 0.45f) else G.border),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(alias, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (isActive) TagPill("当前使用", fg = accent, bg = G.surface)
                                        if (tier.isNotBlank()) TagPill(tier, fg = G.inkMuted, bg = G.surface)
                                        if (needsReauth) TagPill("需重登", fg = G.danger, bg = G.dangerTint)
                                    }
                                    if (email.isNotBlank() && email != alias) {
                                        Text(email, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (!isActive && !needsReauth) {
                                    TagPill("快切", fg = G.onAccent, bg = accent, onClick = if (!busy) ({
                                        busy = true
                                        scope.launch {
                                            runCatching { app.conversations.hub.switchAccount(agentId, key) }
                                                .onSuccess {
                                                    app.conversations.notify("已切换至账号：$alias")
                                                    // 立即清空旧账号额度展示与全局用量缓存，并强制从云端拉取新账号实时配额
                                                    quotaJson = null
                                                    invalidateUsageQuotaCache()
                                                    forceNextQuotaRefresh = true
                                                    localTick++
                                                    onAccountChanged()
                                                }
                                                .onFailure { app.conversations.notify("切换已拦截：${it.message}") }
                                            busy = false
                                        }
                                    }) else null)
                                }
                                if (!isActive) {
                                    CompactActionButton(text = "移除", danger = true, onClick = {
                                        scope.launch {
                                            runCatching { app.conversations.hub.removeAccount(agentId, key) }
                                                .onSuccess {
                                                    invalidateUsageQuotaCache()
                                                    localTick++
                                                }
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill("纳管当前凭据", fg = accent, bg = tint, onClick = {
                    scope.launch {
                        runCatching { app.conversations.hub.completeAccountAdd(agentId) }
                            .onSuccess { res ->
                                if (res.optBoolean("ok")) {
                                    app.conversations.notify("已存入多账号池")
                                    localTick++
                                } else {
                                    app.conversations.notify(res.optString("error", "未检测到有效凭据"))
                                }
                            }
                    }
                })
                CompactActionButton(text = "新增隔离账号", onClick = {
                    scope.launch {
                        runCatching { app.conversations.hub.prepareAccountAdd(agentId, clearLive = true) }
                            .onSuccess {
                                app.conversations.notify("已备份当前账号，请登录新账号")
                                localTick++
                                onAccountChanged()
                            }
                            .onFailure { app.conversations.notify("准备新增失败：${it.message}") }
                    }
                })
            }

            if (quotaLoading && quotaJson == null) {
                Hairline()
                Text("正在同步当前账号实时额度…", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
            }
            quotaJson?.let { q ->
                Hairline()
                val quotaWindows = parseAntigravityUsageWindows(q)
                val qEmail = q.optString("email").orEmpty().takeIf { it.isNotBlank() && it != "null" }
                if (quotaWindows.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (qEmail != null) {
                            Text("当前账号云端额度 · $qEmail", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                        }
                        quotaWindows.forEach { rl ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(rl.label, style = MaterialTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                    Text(
                                        rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""),
                                        fontFamily = Mono,
                                        fontSize = 11.sp,
                                        color = if (rl.usedPercent >= 85) G.danger else G.inkMuted,
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { rl.progressFraction() },
                                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                                    color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else accent,
                                    trackColor = G.surfaceSubtle,
                                )
                            }
                        }
                    }
                }
                val fivePct = if (q.has("fiveHourUsedPercent") && !q.isNull("fiveHourUsedPercent")) q.optInt("fiveHourUsedPercent", -1) else -1
                val weekPct = if (q.has("weeklyUsedPercent") && !q.isNull("weeklyUsedPercent")) q.optInt("weeklyUsedPercent", -1) else -1
                val fiveTok = q.optLong("fiveHourTokens", 0L)
                val fiveReq = q.optInt("fiveHourRequests", 0)
                val weekTok = q.optLong("weeklyTokens", 0L)
                val weekReq = q.optInt("weeklyRequests", 0)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(Modifier.weight(1f), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("5 小时窗口", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            Text(
                                if (fivePct >= 0) "已用 $fivePct% (剩余 ${100 - fivePct}%)" else "${fiveReq} 次请求",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (fivePct >= 85) G.danger else G.ink,
                            )
                            Text("累计 ${formatCompactTokens(fiveTok)} tok", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                    Surface(Modifier.weight(1f), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("7 天周窗口", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            Text(
                                if (weekPct >= 0) "已用 $weekPct% (剩余 ${100 - weekPct}%)" else "${weekReq} 次请求",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (weekPct >= 85) G.danger else G.ink,
                            )
                            Text("累计 ${formatCompactTokens(weekTok)} tok", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }
}

private fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(java.util.Locale.US, "%.2fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(java.util.Locale.US, "%.1fK", tokens / 1_000.0)
    else -> tokens.toString()
}

@Composable
internal fun AgyHiddenModelRouterCard(
    app: com.galiais.agent.GaliaisApplication,
    onChanged: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    var cfgJson by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(runtime.ready) {
        if (!runtime.ready) {
            cfgJson = null
            return@LaunchedEffect
        }
        runCatching {
            val res = app.conversations.hub.getAgyHiddenRouterConfig()
            cfgJson = res.optJSONObject("config")
        }
    }

    if (!runtime.ready) return
    val enabled = cfgJson?.optBoolean("enabled", true) ?: true
    val running = cfgJson?.optBoolean("running", false) ?: false
    val endpoint = cfgJson?.optString("endpoint").orEmpty()
    val overrideTarget = cfgJson?.optString("overrideAllModelsTo").orEmpty()
    val hiddenArr = cfgJson?.optJSONArray("hiddenModels")
    val hiddenList = remember(cfgJson) {
        buildList {
            if (hiddenArr != null) {
                for (i in 0 until hiddenArr.length()) {
                    hiddenArr.optJSONObject(i)?.let { add(it) }
                }
            }
        }
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("隐藏模型路由", style = MaterialTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                        TagPill(
                            text = if (enabled && running) "运行中" else if (enabled) "已启用" else "已关闭",
                            fg = if (enabled) G.success else G.inkMuted,
                            bg = if (enabled) G.successTint else G.surfaceSubtle,
                        )
                    }
                    Text(
                        if (endpoint.isNotBlank()) "路由网关：$endpoint"
                        else "自动解锁 Argon / Hydrogen / Carbon / Neon / Opus 5.5",
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                    )
                }
                GaliaisSwitch(
                    checked = enabled,
                    onCheckedChange = { next ->
                        if (busy) return@GaliaisSwitch
                        busy = true
                        scope.launch {
                            runCatching {
                                val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("enabled", next))
                                cfgJson = res.optJSONObject("config")
                                onChanged()
                            }
                            busy = false
                        }
                    },
                )
            }

            if (enabled && hiddenList.isNotEmpty()) {
                Text("路由模式（按会话模型可在对话中自选）：", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip(
                        text = "按会话所选模型",
                        selected = overrideTarget.isBlank(),
                        onClick = {
                            scope.launch {
                                runCatching {
                                    val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("overrideAllModelsTo", ""))
                                    cfgJson = res.optJSONObject("config")
                                }
                            }
                        },
                    )
                    hiddenList.forEach { m ->
                        val id = m.optString("id")
                        val badge = m.optString("badge").ifBlank { m.optString("name") }
                        val active = overrideTarget.equals(id, ignoreCase = true) ||
                            overrideTarget.equals(m.optString("placeholderId"), ignoreCase = true)
                        SelectableChip(
                            text = badge,
                            selected = active,
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        val res = app.conversations.hub.updateAgyHiddenRouterConfig(org.json.JSONObject().put("overrideAllModelsTo", id))
                                        cfgJson = res.optJSONObject("config")
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
