package com.galiais.agent.island

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.computeStats
import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.classifyCommandRun
import com.galiais.agent.ui.describeToolCall
import com.galiais.agent.ui.reasoningActivityLabel

internal data class IslandCompletionBanner(
    val conversationKey: ConversationKey,
    val engineLabel: String,
    val conversationTitle: String,
    val failed: Boolean,
    val summary: String,
    val elapsedMs: Long,
    val expiresAtMs: Long,
)

/**
 * 纯函数状态投影器：将多会话时间线、待处理审批/提问与完成瞬态收敛为单一 [DynamicIslandState]。
 * 零 Android 依赖，便于单元测试完整覆盖全部优先级与边界场景。
 */
internal object DynamicIslandStateProjector {

    private val whitespaceRe = Regex("\\s+")

    fun project(
        conversations: Map<ConversationKey, ConversationState>,
        requests: List<PendingRequest>,
        config: DynamicIslandConfig,
        activeConversationKey: ConversationKey? = null,
        sessionObservedKeys: Set<ConversationKey> = emptySet(),
        completionBanner: IslandCompletionBanner? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): DynamicIslandState {
        if (!config.enabled) return DynamicIslandState()

        val runningConvs = conversations.values.filter { it.running }

        // 1. 最高优先级：等待操作审批（允许本次 / 拒绝）
        if (config.showApprovalsAndQuestions && requests.isNotEmpty()) {
            val approval = requests.firstOrNull { it !is PendingRequest.UserInput && it !is PendingRequest.Elicitation }
            if (approval != null) {
                val conv = approval.conversation?.let { conversations[it] }
                val allowOnce = approval !is PendingRequest.ToolApproval ||
                    approval.engine.id in setOf("codex", "claude") ||
                    approval.permissionOptions.any { it.kind == "allow_once" }
                val detail = requestDetail(approval)
                val extraCount = if (requests.size > 1) "（共 ${requests.size} 项）" else ""
                return DynamicIslandState(
                    phase = IslandPhase.APPROVAL,
                    conversationKey = approval.conversation,
                    engineLabel = approval.engine.label,
                    conversationTitle = conv?.summary?.title?.ifBlank { "未命名会话" } ?: approval.engine.label,
                    chipText = if (requests.size > 1) "待审批·${requests.size}" else "待审批",
                    title = "${approval.engine.label} · ${approval.title}$extraCount",
                    subtitle = detail,
                    startedAtMs = conv?.turnStartedAt ?: nowMs,
                    activeTaskCount = runningConvs.size,
                    pendingRequestCount = requests.size,
                    approvalAction = IslandApprovalAction(
                        engineId = approval.engine.id,
                        requestId = approval.requestId.toString(),
                        allowOnceSupported = allowOnce,
                    ),
                    updatedAtMs = nowMs,
                )
            }

            // 2a. 同步交互提问 / Elicitation 表单
            val questionReq = requests.first()
            val conv = questionReq.conversation?.let { conversations[it] }
            val extraCount = if (requests.size > 1) "（共 ${requests.size} 项）" else ""
            return DynamicIslandState(
                phase = IslandPhase.QUESTION,
                conversationKey = questionReq.conversation,
                engineLabel = questionReq.engine.label,
                conversationTitle = conv?.summary?.title?.ifBlank { "未命名会话" } ?: questionReq.engine.label,
                chipText = if (requests.size > 1) "待回答·${requests.size}" else "待回答",
                title = "${questionReq.engine.label} · ${questionReq.title}$extraCount",
                subtitle = requestDetail(questionReq),
                startedAtMs = conv?.turnStartedAt ?: nowMs,
                activeTaskCount = runningConvs.size,
                pendingRequestCount = requests.size,
                updatedAtMs = nowMs,
            )
        }

        // 2b. 本次会话中刚收到的异步提问（仅针对 sessionObservedKeys，避免历史旧会话常驻）
        if (config.showApprovalsAndQuestions && sessionObservedKeys.isNotEmpty()) {
            val asyncCandidate = sessionObservedKeys.asSequence()
                .mapNotNull { conversations[it] }
                .filter { !it.running }
                .mapNotNull { conv ->
                    val q = pendingAsyncQuestionText(conv) ?: return@mapNotNull null
                    conv to q
                }
                .maxByOrNull { it.first.summary.updatedAt }
            if (asyncCandidate != null) {
                val (conv, qText) = asyncCandidate
                return DynamicIslandState(
                    phase = IslandPhase.QUESTION,
                    conversationKey = conv.summary.key,
                    engineLabel = conv.summary.key.engine.label,
                    conversationTitle = conv.summary.title.ifBlank { "未命名会话" },
                    chipText = "待回答",
                    title = "${conv.summary.key.engine.label} · 等待你的回复",
                    subtitle = qText,
                    startedAtMs = conv.summary.updatedAt,
                    activeTaskCount = runningConvs.size,
                    pendingRequestCount = 1,
                    updatedAtMs = nowMs,
                )
            }
        }

        // 3. 活跃 Agent 任务执行进度
        if (config.showAgentProgress && runningConvs.isNotEmpty()) {
            val primary = pickPrimaryRunningConversation(runningConvs, activeConversationKey)
            return projectRunningConversation(primary, runningConvs.size, nowMs)
        }

        // 4. 短暂完成 / 异常提示态
        if (config.showCompletionToast && completionBanner != null && nowMs < completionBanner.expiresAtMs) {
            val elapsed = formatCompactElapsed(completionBanner.elapsedMs)
            return DynamicIslandState(
                phase = if (completionBanner.failed) IslandPhase.FAILED else IslandPhase.COMPLETED,
                conversationKey = completionBanner.conversationKey,
                engineLabel = completionBanner.engineLabel,
                conversationTitle = completionBanner.conversationTitle,
                chipText = if (completionBanner.failed) "执行异常" else "已完成",
                title = "${completionBanner.engineLabel} · ${if (completionBanner.failed) "任务异常结束" else "任务已完成"}",
                subtitle = completionBanner.summary.ifBlank {
                    if (elapsed.isNotEmpty()) "用时 $elapsed · 点击查看详情" else "点击查看结果"
                },
                startedAtMs = 0L,
                progressPercent = if (completionBanner.failed) null else 100,
                updatedAtMs = nowMs,
            )
        }

        return DynamicIslandState(phase = IslandPhase.IDLE, updatedAtMs = nowMs)
    }

    private fun pickPrimaryRunningConversation(
        running: List<ConversationState>,
        activeKey: ConversationKey?,
    ): ConversationState {
        if (running.size == 1) return running[0]
        if (activeKey != null) {
            running.firstOrNull { it.summary.key == activeKey }?.let { return it }
        }
        return running
            .sortedWith(compareBy<ConversationState> { it.summary.parent != null }.thenByDescending { it.summary.updatedAt })
            .first()
    }

    private fun projectRunningConversation(
        conv: ConversationState,
        runningCount: Int,
        nowMs: Long,
    ): DynamicIslandState {
        val planStats = if (conv.plan.isNotEmpty()) conv.plan.computeStats() else null
        val progressPercent = planStats?.takeIf { it.total > 0 }?.let {
            (it.settled * 100 / it.total).coerceIn(0, 99)
        }
        val stepSummary = planStats?.takeIf { it.total > 0 }?.let { "${it.settled}/${it.total} 步" }
        val (phase, rawChip, detail) = extractLiveActivity(conv)
        val chip = when {
            runningCount > 1 -> "${rawChip.take(4)}·$runningCount"
            planStats != null && planStats.total > 0 && phase == IslandPhase.TOOL_RUNNING ->
                "${planStats.settled}/${planStats.total}步"
            else -> rawChip
        }.take(7)
        val convTitle = conv.summary.title.ifBlank { "新会话" }
        val countSuffix = if (runningCount > 1) "（$runningCount 个任务）" else ""
        val stepPrefix = stepSummary?.let { "[$it] " }.orEmpty()
        return DynamicIslandState(
            phase = phase,
            conversationKey = conv.summary.key,
            engineLabel = conv.summary.key.engine.label,
            conversationTitle = convTitle,
            chipText = chip,
            title = "${conv.summary.key.engine.label} · ${compactLine(convTitle, 26)}$countSuffix",
            subtitle = compactLine("$stepPrefix$detail", 96),
            startedAtMs = conv.turnStartedAt ?: nowMs,
            progressPercent = progressPercent,
            stepSummary = stepSummary,
            activeTaskCount = runningCount,
            updatedAtMs = nowMs,
        )
    }

    private fun extractLiveActivity(conv: ConversationState): Triple<IslandPhase, String, String> {
        val lastUserIdx = conv.items.indexOfLast { it is TimelineItem.UserMessage }
        val turnItems = if (lastUserIdx >= 0) conv.items.subList(lastUserIdx + 1, conv.items.size) else conv.items
        val activeItem = turnItems.lastOrNull { item ->
            when (item) {
                is TimelineItem.CommandRun -> item.status == ItemStatus.RUNNING
                is TimelineItem.FileEdit -> item.status == ItemStatus.RUNNING
                is TimelineItem.ToolCall -> item.status == ItemStatus.RUNNING
                is TimelineItem.Delegation -> item.status == ItemStatus.RUNNING
                is TimelineItem.Reasoning -> item.streaming
                is TimelineItem.AgentMessage -> item.streaming
                is TimelineItem.Plan -> item.streaming
                else -> false
            }
        }
        return when (activeItem) {
            is TimelineItem.CommandRun -> {
                val kind = classifyCommandRun(activeItem)
                val chip = shortVerbForTool(kind)
                val cmd = compactLine(activeItem.command, 60)
                Triple(IslandPhase.TOOL_RUNNING, chip, if (cmd.isNotEmpty()) "正在执行：$cmd" else "正在运行命令")
            }
            is TimelineItem.FileEdit -> {
                val file = activeItem.changes.firstOrNull()?.path?.substringAfterLast('/').orEmpty()
                val detail = if (file.isNotEmpty()) "正在编辑 $file" else "正在编辑文件"
                Triple(IslandPhase.TOOL_RUNNING, "编辑文件", detail)
            }
            is TimelineItem.ToolCall -> {
                val meta = describeToolCall(activeItem.name, activeItem.input, activeItem.kind)
                val chip = shortVerbForTool(meta.kind)
                val detail = if (meta.summary.isNotBlank()) "${meta.badge} · ${meta.summary}" else "正在调用 ${activeItem.name}"
                Triple(IslandPhase.TOOL_RUNNING, chip, detail)
            }
            is TimelineItem.Delegation -> {
                val sub = activeItem.liveActivity?.takeIf { it.isNotBlank() }
                    ?: "子代理 ${activeItem.target.label} 执行中"
                Triple(IslandPhase.TOOL_RUNNING, "子代理中", sub)
            }
            is TimelineItem.Plan -> Triple(IslandPhase.THINKING, "制定计划", "正在整理实施计划…")
            is TimelineItem.AgentMessage -> {
                val snippet = compactLine(activeItem.text.takeLast(120), 68)
                Triple(IslandPhase.RESPONDING, "回复中", snippet.ifBlank { "正在生成回复…" })
            }
            is TimelineItem.Reasoning -> {
                val label = reasoningActivityLabel(activeItem.summaryText)
                Triple(IslandPhase.THINKING, "思考中", label ?: "正在深度推理…")
            }
            else -> {
                val focus = conv.focusText?.let { compactLine(it, 68) }.orEmpty()
                val inProgressStep = conv.plan.firstOrNull { it.status == "in_progress" }?.step?.let { compactLine(it, 64) }
                Triple(IslandPhase.THINKING, "执行中", inProgressStep ?: focus.ifBlank { "Agent 正在处理任务…" })
            }
        }
    }

    private fun shortVerbForTool(kind: ToolCallKind): String = when (kind) {
        ToolCallKind.READ_FILE -> "读文件"
        ToolCallKind.LIST_DIR -> "看目录"
        ToolCallKind.SEARCH_CODE -> "搜代码"
        ToolCallKind.FIND_FILES -> "找文件"
        ToolCallKind.EDIT_FILE -> "改文件"
        ToolCallKind.DELETE_FILE -> "删文件"
        ToolCallKind.WEB_SEARCH -> "搜网页"
        ToolCallKind.WEB_FETCH -> "读网页"
        ToolCallKind.TERMINAL -> "跑命令"
        ToolCallKind.SUBAGENT -> "子代理"
        ToolCallKind.SKILL -> "用技能"
        ToolCallKind.PLAN_TODO -> "更计划"
        ToolCallKind.IMAGE -> "看图片"
        else -> "用工具"
    }

    internal fun requestDetail(req: PendingRequest): String = when (req) {
        is PendingRequest.CommandApproval -> compactLine(req.command, 96)
        is PendingRequest.FileApproval -> req.changes.joinToString("，") { it.path.substringAfterLast('/') }.ifBlank { "请求修改文件" }
        is PendingRequest.ToolApproval -> compactLine(req.description?.ifBlank { null } ?: req.reason?.ifBlank { null } ?: req.toolName, 96)
        is PendingRequest.Delegation -> compactLine(req.task, 96)
        is PendingRequest.UserInput -> compactLine(req.questions.firstOrNull()?.text ?: "点击进入会话回答", 96)
        is PendingRequest.Elicitation -> compactLine(req.message, 96)
        is PendingRequest.PermissionGrant -> compactLine(req.reason ?: "请求额外权限", 96)
    }

    private fun pendingAsyncQuestionText(conv: ConversationState): String? {
        val lastUserIdx = conv.items.indexOfLast { it is TimelineItem.UserMessage }
        val tail = if (lastUserIdx >= 0) conv.items.subList(lastUserIdx + 1, conv.items.size) else conv.items
        val msg = tail.lastOrNull { it is TimelineItem.AgentMessage && it.questions.isNotEmpty() } as? TimelineItem.AgentMessage
            ?: return null
        return compactLine(msg.questions.firstOrNull()?.text.orEmpty(), 90).takeIf { it.isNotEmpty() }
    }

    internal fun buildCompletionSummary(conv: ConversationState): Pair<Boolean, String> {
        val lastUserIdx = conv.items.indexOfLast { it is TimelineItem.UserMessage }
        val tail = if (lastUserIdx >= 0) conv.items.subList(lastUserIdx + 1, conv.items.size) else conv.items
        val err = tail.lastOrNull { it is TimelineItem.Notice && it.error } as? TimelineItem.Notice
        if (err != null) {
            return true to compactLine(err.text, 88)
        }
        val finalMsg = tail.lastOrNull { it is TimelineItem.AgentMessage && it.text.isNotBlank() } as? TimelineItem.AgentMessage
        val snippet = finalMsg?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.let { compactLine(it, 72) }.orEmpty()
        return false to snippet
    }

    internal fun formatCompactElapsed(ms: Long): String {
        if (ms <= 0L) return ""
        val sec = (ms / 1000L).coerceAtLeast(1L)
        return when {
            sec >= 3600L -> "${sec / 3600L}小时${(sec % 3600L) / 60L}分"
            sec >= 60L -> "${sec / 60L}分${sec % 60L}秒"
            else -> "${sec}秒"
        }
    }

    internal fun compactLine(raw: String, maxChars: Int): String {
        val cleaned = raw
            .replace("**", "")
            .replace("`", "")
            .replace(whitespaceRe, " ")
            .trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }
}
