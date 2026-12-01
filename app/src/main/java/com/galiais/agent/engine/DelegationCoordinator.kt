package com.galiais.agent.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal const val MAX_DELEGATION_TASK_CHARS = 100_000
internal const val MAX_CONCURRENT_DELEGATIONS_PER_PARENT = 6
private const val MAX_DELEGATION_RESULT_CHARS = 60_000
private val VALID_RESUME_SESSION_ID = Regex("^[a-zA-Z0-9._-]{1,128}$")
private val ALLOWED_DELEGATION_EFFORTS = setOf("low", "medium", "high", "xhigh", "max")

internal data class DelegationLiveTelemetry(
    val toolCount: Int = 0,
    val fileEditCount: Int = 0,
    val liveActivity: String? = null,
    val awaitingApproval: Boolean = false,
)

internal fun normalizeDelegationEffort(raw: String?): String? {
    val clean = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return clean.takeIf { it in ALLOWED_DELEGATION_EFFORTS }
}

internal fun cleanDelegationText(raw: String?, maxLen: Int): String? =
    raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }?.take(maxLen)

internal fun validateDelegationRequest(
    delegationEnabled: Boolean,
    parent: ConversationKey?,
    parentIsChild: Boolean,
    targetAvailable: Boolean,
    task: String,
    activeCountForParent: Int,
    rawEffort: String? = null,
    resumeSessionId: String? = null,
): String? = when {
    !delegationEnabled -> "用户已在设置中关闭跨 Agent 委派"
    parent == null -> "委派请求缺少来源会话"
    parentIsChild -> "子代理会话不允许再次嵌套委派"
    !targetAvailable -> "目标 Agent 不存在或未就绪"
    task.isBlank() || task.length > MAX_DELEGATION_TASK_CHARS -> "委派任务描述无效或超过长度上限"
    activeCountForParent >= MAX_CONCURRENT_DELEGATIONS_PER_PARENT ->
        "当前会话并行委派数已达上限（最多 $MAX_CONCURRENT_DELEGATIONS_PER_PARENT 个），请等待部分子代理完成后再派发"
    !rawEffort.isNullOrBlank() && normalizeDelegationEffort(rawEffort) == null -> "无效的推理强度：$rawEffort"
    !resumeSessionId.isNullOrBlank() && !VALID_RESUME_SESSION_ID.matches(resumeSessionId.trim()) -> "无效的子代理会话 ID"
    else -> null
}

/**
 * 与 Claude Code 子代理体验对齐的智能授权判定：
 * - 若目标为 Claude Code 且工作目录尚未信任，始终要求人工确认一次（防止静默信任未知项目配置/钩子）；
 * - 若用户已在本会话点击「本会话允许」，或父会话本身已处于完全访问/免确认模式，则自动放行并行派发。
 */
internal fun shouldAutoApproveDelegation(
    from: EngineKind,
    parentState: ConversationState?,
    settings: SettingsState,
    target: EngineKind,
    resolvedCwd: String,
    sessionAutoApproved: Boolean,
): Boolean {
    if (target == EngineKind.CLAUDE && resolvedCwd !in settings.trustedProjects) return false
    if (sessionAutoApproved) return true
    return when (from.id) {
        "codex" -> (parentState?.approvalPolicy ?: settings.approvalPolicy) == "never"
        "claude" -> (parentState?.permissionMode ?: settings.claudePermissionMode) == "bypassPermissions"
        "antigravity" -> (parentState?.permissionMode ?: settings.antigravityPermissionMode) == "bypass"
        else -> parentState?.permissionMode == "bypass"
    }
}

internal fun resolveDelegationProviderId(
    settings: SettingsState,
    target: EngineKind,
    requestedModel: String?,
): String? {
    val cleanModel = requestedModel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val defaultPid = settings.agentProviders[target.id]
    val defaultProvider = settings.provider(defaultPid)?.takeIf { it.enabled }
    if (defaultProvider != null && (defaultProvider.models.isEmpty() || cleanModel in defaultProvider.models)) {
        return defaultProvider.id
    }
    return settings.providers.firstOrNull { provider ->
        provider.enabled && cleanModel in provider.models && provider.supportsAgent(target.id)
    }?.id
}

private fun CustomProvider.supportsAgent(agentId: String): Boolean = when (agentId) {
    "codex" -> protocol in setOf(ProviderProtocol.OPENAI_RESPONSES, ProviderProtocol.OPENAI_CHAT)
    "claude" -> protocol in setOf(ProviderProtocol.ANTHROPIC_MESSAGES, ProviderProtocol.OPENAI_CHAT, ProviderProtocol.OPENAI_RESPONSES)
    else -> true
}

internal fun summarizeDelegationChildProgress(
    childState: ConversationState?,
    baselineItemCount: Int,
    awaitingApproval: Boolean,
): DelegationLiveTelemetry {
    val items = childState?.items.orEmpty()
    val turnItems = if (baselineItemCount in 0..items.size) items.drop(baselineItemCount) else items
    var toolCount = 0
    val editedPaths = linkedSetOf<String>()
    for (item in turnItems) {
        when (item) {
            is TimelineItem.CommandRun -> toolCount++
            is TimelineItem.ToolCall -> toolCount++
            is TimelineItem.FileEdit -> {
                toolCount++
                item.changes.forEach { change ->
                    if (change.path.isNotBlank()) editedPaths += change.path
                }
            }
            else -> Unit
        }
    }
    val liveActivity = when {
        awaitingApproval -> "等待审批确认"
        else -> {
            val active = turnItems.lastOrNull { item ->
                when (item) {
                    is TimelineItem.CommandRun -> item.status == ItemStatus.RUNNING
                    is TimelineItem.FileEdit -> item.status == ItemStatus.RUNNING
                    is TimelineItem.ToolCall -> item.status == ItemStatus.RUNNING
                    is TimelineItem.Reasoning -> item.streaming
                    is TimelineItem.AgentMessage -> item.streaming
                    is TimelineItem.Plan -> item.streaming
                    else -> false
                }
            }
            when (active) {
                is TimelineItem.CommandRun -> {
                    val cmd = active.command.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(48)
                    if (cmd.isNullOrBlank()) "正在执行命令" else "正在运行：$cmd"
                }
                is TimelineItem.FileEdit -> {
                    val path = active.changes.lastOrNull()?.path?.substringAfterLast('/')
                    if (path.isNullOrBlank()) "正在编辑文件" else "正在编辑：$path"
                }
                is TimelineItem.ToolCall -> {
                    val name = active.name.trim().take(36)
                    if (name.isBlank()) "正在调用工具" else "正在调用：$name"
                }
                is TimelineItem.Plan -> "正在制定计划"
                is TimelineItem.Reasoning -> "正在深度思考"
                is TimelineItem.AgentMessage -> "正在汇总回复"
                else -> childState?.focusText?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                    ?: if (childState?.running == true) "正在处理任务" else null
            }
        }
    }
    return DelegationLiveTelemetry(
        toolCount = toolCount,
        fileEditCount = editedPaths.size,
        liveActivity = liveActivity,
        awaitingApproval = awaitingApproval,
    )
}

internal fun formatDelegationDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

internal fun formatDelegationResultForParent(
    target: EngineKind,
    child: ConversationKey,
    rawResult: String,
    durationMs: Long,
    toolCount: Int,
    fileEditCount: Int,
): Pair<String, String> {
    val body = rawResult.ifBlank { "${target.label} 已完成，但没有返回文字结果" }
    val bounded = if (body.length > MAX_DELEGATION_RESULT_CHARS) {
        body.take(MAX_DELEGATION_RESULT_CHARS) + "\n…（结果过长，已截断；完整内容见子会话）"
    } else body
    val meta = buildString {
        append("\n\n---\n[子代理元信息] agent=").append(target.id)
        append(" · session_id=").append(child.id)
        append(" · 耗时=").append(formatDelegationDuration(durationMs))
        if (toolCount > 0) append(" · 工具=").append(toolCount)
        if (fileEditCount > 0) append(" · 文件=").append(fileEditCount)
        append("（如需沿用该子代理上下文继续追问，下次委派传入 resume_session_id=\"")
        append(child.id)
        append("\"）")
    }
    return bounded to (bounded + meta)
}

/**
 * 跨引擎委派协调器（对标 Claude Code 子代理架构）：
 * - 无总执行时长上限（生命周期仅由子代理完成、用户取消、父会话中断或运行环境断开控制）；
 * - 支持同会话最多 6 个子代理并行执行、同引擎隔离派生（深度固定为 1，杜绝递归）与 `resume_session_id` 上下文续跑；
 * - 支持 `description` / `model` / `effort` 覆盖、会话级免重复确认、自定义拒绝原因透传及实时子代理遥测（耗时/工具数/文件数/待审批透出）。
 */
class DelegationCoordinator(private val repo: ConversationRepository) {
    private class ActiveRun(
        val parent: ConversationKey,
        val request: PendingRequest.Delegation,
        val itemId: String,
        val startedAtMs: Long,
        var job: Job? = null,
        var child: ConversationKey? = null,
        var responded: Boolean = false,
    )

    private val active = mutableMapOf<String, ActiveRun>()
    private val accepted = mutableSetOf<String>()
    private val sessionAutoApproved = mutableSetOf<ConversationKey>()

    fun requested(
        from: EngineKind,
        requestId: Any,
        parent: ConversationKey?,
        target: EngineKind,
        task: String,
        cwd: String?,
        description: String? = null,
        model: String? = null,
        effort: String? = null,
        resumeSessionId: String? = null,
    ) {
        val token = "${from.id}:$requestId"
        if (token in accepted) return
        val parentState = parent?.let(repo::state)
        val settingsState = repo.settings.state.value
        val activeCount = parent?.let { p -> active.values.count { it.parent == p } } ?: 0
        val targetAvailable = AgentCatalog.find(target.id) != null || repo.hub.isInstalled(target.id)
        val reason = validateDelegationRequest(
            delegationEnabled = settingsState.delegationEnabled,
            parent = parent,
            parentIsChild = parentState?.summary?.parent != null,
            targetAvailable = targetAvailable,
            task = task,
            activeCountForParent = activeCount,
            rawEffort = effort,
            resumeSessionId = resumeSessionId,
        )
        if (reason != null) { respond(from, requestId, reason, false); return }
        val resolvedParent = parent!!
        val resolvedCwd = cwd?.trim()?.takeIf { it.isNotEmpty() } ?: parentState?.summary?.cwd ?: settingsState.defaultCwd
        val cleanDesc = cleanDelegationText(description, 120)
        val cleanModel = cleanDelegationText(model, 120)
        val cleanEffort = normalizeDelegationEffort(effort)
        val cleanResume = resumeSessionId?.trim()?.takeIf { it.isNotEmpty() }?.take(128)
        val req = PendingRequest.Delegation(
            engine = from,
            requestId = requestId,
            conversation = resolvedParent,
            target = target,
            task = task,
            cwd = resolvedCwd,
            description = cleanDesc,
            model = cleanModel,
            effort = cleanEffort,
            resumeSessionId = cleanResume,
        )
        if (shouldAutoApproveDelegation(from, parentState, settingsState, target, resolvedCwd, resolvedParent in sessionAutoApproved)) {
            startRun(resolvedParent, req)
        } else {
            repo.addRequest(req)
        }
    }

    fun resolve(request: PendingRequest.Delegation, decision: Decision) {
        val parent = request.conversation ?: return
        when (decision) {
            is Decision.Allow -> startRun(parent, request)
            is Decision.AllowForSession -> {
                sessionAutoApproved += parent
                startRun(parent, request)
                autoApproveQueuedForParent(parent)
            }
            is Decision.Deny -> {
                val feedback = decision.reason.trim().takeIf { it.isNotEmpty() }
                val message = if (feedback != null && feedback != "用户拒绝") "用户拒绝了委派：$feedback" else "用户拒绝了委派"
                respond(request.engine, request.requestId, message, false)
                if (decision.interrupt) repo.interrupt(parent)
            }
            else -> respond(request.engine, request.requestId, "用户拒绝了委派", false)
        }
    }

    private fun autoApproveQueuedForParent(parent: ConversationKey) {
        val settingsState = repo.settings.state.value
        val parentState = repo.state(parent)
        val queued = repo.requests.value.filterIsInstance<PendingRequest.Delegation>()
            .filter { it.conversation == parent }
        for (req in queued) {
            val resolvedCwd = req.cwd ?: parentState?.summary?.cwd ?: settingsState.defaultCwd
            if (shouldAutoApproveDelegation(req.engine, parentState, settingsState, req.target, resolvedCwd, sessionAutoApproved = true)) {
                repo.removeRequest(req.engine, req.requestId)
                startRun(parent, req)
            }
        }
    }

    private fun startRun(parent: ConversationKey, request: PendingRequest.Delegation) {
        val activeCount = active.values.count { it.parent == parent }
        if (activeCount >= MAX_CONCURRENT_DELEGATIONS_PER_PARENT) {
            respond(request.engine, request.requestId, "当前会话并行委派数已达上限（最多 $MAX_CONCURRENT_DELEGATIONS_PER_PARENT 个），请稍后重试", false)
            return
        }
        val token = "${request.engine.id}:${request.requestId}"
        if (!accepted.add(token)) return
        val itemId = "delegation-${request.requestId}"
        val entry = ActiveRun(parent, request, itemId, System.currentTimeMillis())
        active[itemId] = entry
        entry.job = repo.scope.launch { run(parent, entry) }
    }

    /** 取消指定委派卡片（[itemId] 非空）或取消父会话全部进行中的委派（[itemId] 为空）。 */
    suspend fun cancel(parent: ConversationKey, itemId: String? = null) {
        val targets = if (itemId != null) {
            listOfNotNull(active[itemId]?.takeIf { it.parent == parent })
        } else {
            active.values.filter { it.parent == parent }.toList()
        }
        if (itemId == null) {
            val pending = repo.requests.value.filterIsInstance<PendingRequest.Delegation>()
                .filter { it.conversation == parent }
            for (req in pending) {
                repo.removeRequest(req.engine, req.requestId)
                respond(req.engine, req.requestId, "用户取消了委派", false)
            }
        }
        for (entry in targets) {
            active.remove(entry.itemId, entry)
            entry.job?.cancel()
            val child = entry.child
            if (child != null) try { repo.adapter(child.engine).interrupt(child) } catch (_: Exception) { }
            val elapsed = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation) {
                    it.copy(
                        result = "已取消委派",
                        status = ItemStatus.DECLINED,
                        durationMs = elapsed,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else it
            }
            finish(entry, "用户取消了委派", false)
            accepted -= "${entry.request.engine.id}:${entry.request.requestId}"
        }
    }

    fun clearSession(parent: ConversationKey) {
        sessionAutoApproved -= parent
    }

    fun reset() {
        for (entry in active.values.toList()) {
            entry.job?.cancel()
            val elapsed = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            repo.mutateItem<TimelineItem>(entry.parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation && it.status == ItemStatus.RUNNING) {
                    it.copy(
                        result = "运行环境已重置，委派中断",
                        status = ItemStatus.FAILED,
                        durationMs = elapsed,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else it
            }
        }
        active.clear()
        accepted.clear()
        sessionAutoApproved.clear()
    }

    private suspend fun run(parent: ConversationKey, entry: ActiveRun) {
        val request = entry.request
        val resumed = !request.resumeSessionId.isNullOrBlank()
        repo.upsertItem(
            parent,
            TimelineItem.Delegation(
                id = entry.itemId,
                target = request.target,
                task = request.task,
                child = null,
                result = null,
                status = ItemStatus.RUNNING,
                description = request.description,
                model = request.model,
                effort = request.effort,
                resumed = resumed,
                startedAtMs = entry.startedAtMs,
                liveActivity = if (resumed) "正在恢复子代理上下文" else "正在创建子代理会话",
            ),
        )
        var observerJob: Job? = null
        var baselineItems = 0
        try {
            val cwd = request.cwd ?: repo.settings.state.value.defaultCwd
            // 用户在确认弹层中已看到工作目录；委派给 Claude 需要信任该项目。
            if (request.target == EngineKind.CLAUDE) repo.settings.trust(cwd)
            val child = resolveOrCreateChild(parent, request, cwd)
            entry.child = child
            baselineItems = repo.state(child)?.items?.size ?: 0
            val titleLabel = request.description ?: request.task.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: "子任务"
            if (!resumed) {
                repo.update(child) { it.copy(summary = it.summary.copy(title = "子代理：$titleLabel", parent = parent)) }
            }
            if (!request.effort.isNullOrBlank()) {
                runCatching { repo.adapter(request.target).setEffort(child, request.effort) }
            }
            val effectiveModel = repo.state(child)?.model ?: request.model
            val effectiveEffort = repo.state(child)?.effort ?: request.effort
            repo.mutateItem<TimelineItem>(parent, entry.itemId, {
                TimelineItem.Delegation(
                    id = entry.itemId,
                    target = request.target,
                    task = request.task,
                    child = child,
                    result = null,
                    status = ItemStatus.RUNNING,
                    description = request.description,
                    model = effectiveModel,
                    effort = effectiveEffort,
                    resumed = resumed,
                    startedAtMs = entry.startedAtMs,
                    liveActivity = "正在执行任务",
                )
            }) { existing ->
                if (existing is TimelineItem.Delegation) {
                    existing.copy(
                        child = child,
                        model = effectiveModel,
                        effort = effectiveEffort,
                        liveActivity = "正在执行任务",
                    )
                } else existing
            }
            observerJob = repo.scope.launch {
                combine(repo.conversations, repo.requests) { all, reqs ->
                    summarizeDelegationChildProgress(
                        childState = all[child],
                        baselineItemCount = baselineItems,
                        awaitingApproval = reqs.any { it.conversation == child },
                    )
                }.distinctUntilChanged().conflate().collect { telemetry ->
                    repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) { existing ->
                        if (existing is TimelineItem.Delegation && existing.status == ItemStatus.RUNNING) {
                            existing.copy(
                                toolCount = telemetry.toolCount,
                                fileEditCount = telemetry.fileEditCount,
                                liveActivity = telemetry.liveActivity,
                                awaitingApproval = telemetry.awaitingApproval,
                            )
                        } else existing
                    }
                    delay(220L)
                }
            }
            // 无固定总时长限制：与普通长轮次一致，持续执行直至子代理完成、出错或被用户/父会话中断。
            val result = repo.adapter(request.target).runTask(child, request.task)
            observerJob.cancel()
            val finalTelemetry = summarizeDelegationChildProgress(
                childState = repo.state(child),
                baselineItemCount = baselineItems,
                awaitingApproval = false,
            )
            val durationMs = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            val (cardText, replyText) = formatDelegationResultForParent(
                target = request.target,
                child = child,
                rawResult = result,
                durationMs = durationMs,
                toolCount = finalTelemetry.toolCount,
                fileEditCount = finalTelemetry.fileEditCount,
            )
            repo.mutateItem<TimelineItem>(parent, entry.itemId, {
                TimelineItem.Delegation(
                    id = entry.itemId,
                    target = request.target,
                    task = request.task,
                    child = child,
                    result = cardText,
                    status = ItemStatus.COMPLETED,
                    description = request.description,
                    model = effectiveModel,
                    effort = effectiveEffort,
                    resumed = resumed,
                    startedAtMs = entry.startedAtMs,
                    durationMs = durationMs,
                    toolCount = finalTelemetry.toolCount,
                    fileEditCount = finalTelemetry.fileEditCount,
                )
            }) { existing ->
                if (existing is TimelineItem.Delegation) {
                    existing.copy(
                        child = child,
                        result = cardText,
                        status = ItemStatus.COMPLETED,
                        durationMs = durationMs,
                        toolCount = finalTelemetry.toolCount,
                        fileEditCount = finalTelemetry.fileEditCount,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else existing
            }
            finish(entry, replyText, true)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val message = error.message ?: "委派失败"
            val durationMs = (System.currentTimeMillis() - entry.startedAtMs).coerceAtLeast(0L)
            val finalTelemetry = entry.child?.let { child ->
                summarizeDelegationChildProgress(repo.state(child), baselineItems, awaitingApproval = false)
            }
            repo.mutateItem<TimelineItem>(parent, entry.itemId, { null }) {
                if (it is TimelineItem.Delegation) {
                    it.copy(
                        result = message,
                        status = ItemStatus.FAILED,
                        durationMs = durationMs,
                        toolCount = finalTelemetry?.toolCount ?: it.toolCount,
                        fileEditCount = finalTelemetry?.fileEditCount ?: it.fileEditCount,
                        liveActivity = null,
                        awaitingApproval = false,
                    )
                } else it
            }
            finish(entry, "委派失败：$message", false)
        } finally {
            observerJob?.cancel()
            active.remove(entry.itemId, entry)
            accepted -= "${request.engine.id}:${request.requestId}"
        }
    }

    private suspend fun resolveOrCreateChild(
        parent: ConversationKey,
        request: PendingRequest.Delegation,
        cwd: String,
    ): ConversationKey {
        val resumeId = request.resumeSessionId?.takeIf { it.isNotBlank() }
        if (resumeId != null) {
            val existingKey = ConversationKey(request.target, resumeId)
            val existingState = repo.state(existingKey)
                ?: error("未找到可复用的 ${request.target.label} 子代理会话（$resumeId）")
            check(existingState.summary.parent == parent) { "不能复用其他会话派生的子代理（$resumeId）" }
            check(!existingState.running && active.values.none { it.child == existingKey }) {
                "该子代理会话正在执行其他任务，请等待完成后再续跑"
            }
            if (!existingState.loaded) repo.adapter(request.target).load(existingKey)
            return existingKey
        }
        val settingsState = repo.settings.state.value
        val resolvedProviderId = resolveDelegationProviderId(settingsState, request.target, request.model)
        return repo.create(
            request.target,
            cwd,
            CreateOptions(
                providerId = resolvedProviderId,
                model = request.model,
                parent = parent,
                allowDelegation = false,
            ),
        )
    }

    private fun finish(entry: ActiveRun, text: String, success: Boolean) {
        if (entry.responded) return
        entry.responded = true
        respond(entry.request.engine, entry.request.requestId, text, success)
    }

    private fun respond(from: EngineKind, requestId: Any, text: String, success: Boolean) {
        try {
            when (from.id) {
                "codex" -> repo.codex.respondToolCall(requestId, text, success)
                "claude" -> repo.claude.respondDelegation(requestId, text, success)
                else -> repo.runtime.hubRespond(requestId, jsonOf("ok" to success, "text" to text))
            }
        } catch (error: Exception) { repo.notify("无法回传委派结果：${error.message}") }
    }
}
