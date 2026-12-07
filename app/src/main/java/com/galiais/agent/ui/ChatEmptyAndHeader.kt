package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind

/** Keeps phone spacing unchanged and centers the reading column in wider viewports. */
internal fun computeChatReadingHorizontalPaddingDp(
    viewportWidthDp: Float,
    basePaddingDp: Float = 14f,
    maxContentWidthDp: Float = 780f,
): Float {
    if (!viewportWidthDp.isFinite() || viewportWidthDp <= 0f) return basePaddingDp
    val centered = (viewportWidthDp - maxContentWidthDp) / 2f
    return maxOf(basePaddingDp, centered)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatEmptyConversationWelcome(
    engine: EngineKind,
    cwd: String?,
    starterPrompts: List<String>,
    onPickStarter: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentAppIcon(engine = engine, size = 48.dp)
        EngineLabel(engine)
        Text(
            "向 ${engine.label} 描述你的任务",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = G.ink,
            textAlign = TextAlign.Center,
        )
        if (cwd != null) {
            Surface(
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = "当前工作目录：$cwd" },
                shape = D.chipShape,
                color = G.surfaceSubtle,
                border = BorderStroke(D.borderWidth, G.border),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(GaliaisIcons.Folder, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(12.5.dp))
                    Text(
                        projectDisplayName(cwd),
                        fontFamily = Mono,
                        fontSize = 12.sp,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            starterPrompts.forEach { hint ->
                val shape = D.chipShape
                Surface(
                    modifier = Modifier
                        .clip(shape)
                        .clickable(role = Role.Button) { onPickStarter(hint) },
                    shape = shape,
                    color = G.surface,
                    border = BorderStroke(D.borderWidth, G.border),
                ) {
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = G.ink,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ChatMessageSearchBar(
    query: String,
    matchCount: Int,
    snippet: String?,
    activeIndex: Int,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = D.shape(if (D.material) 20.dp else 12.dp),
        color = if (D.material) MaterialTheme.colorScheme.surfaceContainerHigh else G.surface,
        border = if (D.material) null else BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 11.dp, end = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(GaliaisIcons.Search, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(15.dp))
                Box(Modifier.weight(1f).padding(start = 6.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
                    if (query.isEmpty()) {
                        Text("搜索已加载消息…", style = MaterialTheme.typography.bodySmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = G.ink),
                        cursorBrush = SolidColor(G.accent),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "搜索会话消息" },
                    )
                }
                if (query.isNotEmpty()) {
                    Text(
                        if (matchCount > 0) "${activeIndex + 1}/$matchCount" else "无匹配",
                        fontFamily = Mono,
                        fontSize = 11.sp,
                        color = if (matchCount > 0) G.inkMuted else G.inkSubtle,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    Box(
                        modifier = Modifier.size(28.dp).clip(CircleShape)
                            .semantics { contentDescription = "清空搜索" }
                            .clickable(role = Role.Button) { onQueryChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(18.dp).clip(CircleShape).background(G.surfaceSubtle), contentAlignment = Alignment.Center) {
                            Icon(GaliaisIcons.Close, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(10.dp))
                        }
                    }
                }
                IconButton(onClick = onPrevious, enabled = matchCount > 0, modifier = Modifier.size(38.dp)) {
                    Icon(GaliaisIcons.ArrowUp, contentDescription = "上一处匹配", tint = if (matchCount > 0) G.ink else G.inkSubtle, modifier = Modifier.size(15.dp))
                }
                IconButton(onClick = onNext, enabled = matchCount > 0, modifier = Modifier.size(38.dp)) {
                    Icon(GaliaisIcons.ArrowDown, contentDescription = "下一处匹配", tint = if (matchCount > 0) G.ink else G.inkSubtle, modifier = Modifier.size(15.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(38.dp)) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭搜索", tint = G.inkMuted, modifier = Modifier.size(15.dp))
                }
            }
            if (matchCount > 0 && !snippet.isNullOrBlank()) {
                Hairline(Modifier.padding(end = 7.dp))
                Text(
                    snippet,
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp, top = 5.dp, bottom = 7.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 独立订阅远端桌面连接状态的顶栏副行包装，防止远连状态刷新触发 ChatScreen 顶栏整树重组。 */
@Composable
internal fun ChatTopBarStatusRowWithDesktop(
    app: GaliaisApplication,
    key: ConversationKey,
    cwd: String?,
    status: ChatTopBarStatus,
    running: Boolean?,
    turnStartedAt: Long?,
) {
    val remoteState by app.remoteConnections.state.collectAsState()
    val desktopName = remoteState.activeEndpointFor(key.engine.id)?.name
    ChatTopBarStatusRow(
        key = key,
        cwd = cwd,
        status = status,
        running = running,
        turnStartedAt = turnStartedAt,
        remoteDesktopName = desktopName,
    )
}

@Composable
internal fun ChatTopBarStatusRow(
    key: ConversationKey,
    cwd: String?,
    status: ChatTopBarStatus,
    running: Boolean?,
    turnStartedAt: Long?,
    remoteDesktopName: String? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        EngineLabel(key.engine)
        if (!remoteDesktopName.isNullOrBlank()) {
            TagPill("桌面 · ${remoteDesktopName.take(14)}", fg = G.success, bg = G.successTint)
        }
        cwd?.let {
            Text(
                projectDisplayName(it),
                fontFamily = Mono,
                fontSize = 11.sp,
                color = G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        when (status) {
            ChatTopBarStatus.PROVIDER_DELETED -> Text(
                "服务商已删",
                style = MaterialTheme.typography.labelSmall,
                color = G.danger,
                maxLines = 1,
                softWrap = false,
            )
            ChatTopBarStatus.PROVIDER_DISABLED -> Text(
                "已停用",
                style = MaterialTheme.typography.labelSmall,
                color = G.warning,
                maxLines = 1,
                softWrap = false,
            )
            ChatTopBarStatus.AWAITING_APPROVAL -> {
                Box(Modifier.size(5.5.dp).background(G.warning, CircleShape))
                Text("等待确认", style = MaterialTheme.typography.labelSmall, color = G.warning, maxLines = 1, softWrap = false)
            }
            ChatTopBarStatus.RUNNING -> {
                val fallbackTurnStart = remember(key, running) { System.currentTimeMillis() }
                PulsingDot(agentAccent(key.engine), size = 5.5.dp)
                ElapsedTimerText(turnStartedAt ?: fallbackTurnStart)
            }
            ChatTopBarStatus.IDLE -> Unit
        }
    }
}
