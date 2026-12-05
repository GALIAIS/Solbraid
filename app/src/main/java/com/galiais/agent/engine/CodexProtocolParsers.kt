package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val REMOVED_CODEX_FEATURES = setOf("js_repl", "undo")
private val DESKTOP_ONLY_CODEX_FEATURES = setOf("respect_system_proxy", "elevated_windows_sandbox", "windows_sandbox")

private data class CuratedCodexFeatureMeta(
    val displayName: String,
    val description: String,
)

private val CURATED_CODEX_FEATURES: Map<String, CuratedCodexFeatureMeta> = linkedMapOf(
    "memories" to CuratedCodexFeatureMeta("长期记忆（Memories）", "跨会话沉淀项目经验与偏好，并在新会话中自动参考"),
    "multi_agent_v2" to CuratedCodexFeatureMeta("多代理协作 v2", "允许 Codex 派生并协同多个子代理并行处理复杂任务"),
    "shell_snapshot" to CuratedCodexFeatureMeta("Shell 环境快照", "缓存工作区 Shell 环境变量以加速重复命令执行"),
    "unified_exec" to CuratedCodexFeatureMeta("统一终端执行（PTY）", "使用持久化 PTY 终端会话执行命令，支持交互与后台任务"),
    "code_mode" to CuratedCodexFeatureMeta("Code Mode 工具编排", "允许在沙盒脚本中批量组合多个工具调用以减少轮次"),
    "code_mode_host" to CuratedCodexFeatureMeta("Code Mode 独立宿主", "启用独立的 codex-code-mode-host 宿主进程执行编排脚本"),
    "fast_mode" to CuratedCodexFeatureMeta("快速模式（Fast Mode）", "允许在支持的模型上启用低延迟快速服务档位"),
    "web_search_indexed_default" to CuratedCodexFeatureMeta("默认索引网页搜索", "优先使用高命中率的索引网页搜索通道"),
    "hooks" to CuratedCodexFeatureMeta("原生生命周期 Hooks", "启用工作区与用户目录配置的 Codex 生命周期钩子"),
    "plugins" to CuratedCodexFeatureMeta("原生插件系统", "启用 Codex 原生插件市场与插件工具加载"),
    "suppress_model_change_announcements" to CuratedCodexFeatureMeta("静默模型切换通知", "切换模型时减少系统提示横幅干扰"),
)

internal fun isToggleableCodexFeatureName(name: String): Boolean {
    val clean = name.trim()
    if (clean.isEmpty()) return false
    if (clean in REMOVED_CODEX_FEATURES) return false
    if (clean in DESKTOP_ONLY_CODEX_FEATURES) return false
    if (clean.startsWith("windows_") || clean.startsWith("macos_")) return false
    return true
}

internal fun parseCodexExperimentalFeatures(items: JSONArray): List<ExperimentalFeatureItem> {
    val out = mutableListOf<ExperimentalFeatureItem>()
    for (f in items.objects()) {
        val name = f.str("name")?.takeIf { it.isNotBlank() } ?: continue
        if (!isToggleableCodexFeatureName(name)) continue
        val stage = f.str("stage").orEmpty()
        if (stage == "removed" || stage == "deprecated") continue
        val curated = CURATED_CODEX_FEATURES[name]
        val serverDisplay = f.str("displayName")?.takeIf { it.isNotBlank() }
        val serverDesc = f.str("description")?.takeIf { it.isNotBlank() }
        val include = when {
            curated != null -> true
            stage == "beta" && serverDisplay != null -> true
            else -> false
        }
        if (!include) continue
        out += ExperimentalFeatureItem(
            name = name,
            displayName = serverDisplay ?: curated?.displayName ?: name,
            description = serverDesc ?: curated?.description ?: "",
            enabled = f.optBoolean("enabled", false),
            stage = stage,
        )
    }
    return out
}

internal fun parseCodexRateLimits(
    rlRes: JSONObject?,
    normalizeTimeFn: (Long) -> Long,
): List<RateLimitSummary> {
    if (rlRes == null) return emptyList()
    val list = mutableListOf<RateLimitSummary>()
    val seen = mutableSetOf<String>()
    val formatter = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    fun addWindow(obj: JSONObject?, label: String, dedupeKey: String) {
        if (obj == null) return
        val pct = obj.optInt("usedPercent", -1)
        if (pct < 0) return
        if (!seen.add(dedupeKey)) return
        val resets = obj.optLong("resetsAt", 0L).takeIf { it > 0L }?.let { ts ->
            formatter.format(Date(normalizeTimeFn(ts)))
        }
        list += RateLimitSummary(label = label, usedPercent = pct.coerceIn(0, 100), resetsAt = resets)
    }

    fun windowLabel(prefix: String?, obj: JSONObject?, fallback: String): String {
        val mins = obj?.optInt("windowDurationMins", -1)?.takeIf { it > 0 }
        val winName = when {
            mins == null -> fallback
            mins >= 1440 && mins % 1440 == 0 -> "${mins / 1440} 天窗口"
            mins >= 60 && mins % 60 == 0 -> "${mins / 60} 小时窗口"
            else -> "${mins} 分钟窗口"
        }
        return if (prefix.isNullOrBlank()) winName else "$prefix（$winName）"
    }

    val rl = rlRes.optJSONObject("rateLimits")
    val primaryLimitId = rl?.str("limitId")
    if (rl != null) {
        addWindow(rl.optJSONObject("primary"), windowLabel("短期配额", rl.optJSONObject("primary"), "5 小时窗口"), "primary:${primaryLimitId ?: "default"}")
        addWindow(rl.optJSONObject("secondary"), windowLabel("周配额", rl.optJSONObject("secondary"), "7 天窗口"), "secondary:${primaryLimitId ?: "default"}")
    }

    val byLimitId = rlRes.optJSONObject("rateLimitsByLimitId")
    if (byLimitId != null) {
        val keys = byLimitId.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val snap = byLimitId.optJSONObject(k) ?: continue
            val lid = snap.str("limitId") ?: k
            if (primaryLimitId != null && lid == primaryLimitId) continue
            val bucketTitle = snap.str("limitName") ?: snap.str("normalModelSlug") ?: lid
            addWindow(snap.optJSONObject("primary"), windowLabel(bucketTitle, snap.optJSONObject("primary"), "短期配额"), "bucket:$lid:primary")
            addWindow(snap.optJSONObject("secondary"), windowLabel(bucketTitle, snap.optJSONObject("secondary"), "周配额"), "bucket:$lid:secondary")
        }
    }

    return list
}

internal data class ParsedCodexUsage(
    val sessionCostUsd: Double?,
    val threadTotalTokens: Long?,
    val breakdown: List<Pair<String, String>>,
)

private fun formatCompactTokens(n: Long): String = when {
    n >= 1_000_000L -> String.format(Locale.ROOT, "%.2fM", n / 1_000_000.0)
    n >= 1_000L -> String.format(Locale.ROOT, "%.1fK", n / 1_000.0)
    else -> n.toString()
}

internal fun parseCodexUsageSummary(usageRes: JSONObject?, rlRes: JSONObject? = null): ParsedCodexUsage {
    val breakdown = mutableListOf<Pair<String, String>>()
    var sessionCostUsd: Double? = null
    var threadTotalTokens: Long? = null

    rlRes?.optJSONObject("rateLimitResetCredits")?.let { credits ->
        val count = credits.optLong("availableCount", 0L)
        if (count > 0L) {
            breakdown += "可用配额重置积分" to "${count} 次"
        }
    }

    if (usageRes != null) {
        usageRes.optJSONObject("summary")?.let { s ->
            s.optLong("lifetimeTokens", -1L).takeIf { it >= 0L }?.let {
                breakdown += "账号累计 Token" to formatCompactTokens(it)
            }
            s.optLong("peakDailyTokens", -1L).takeIf { it > 0L }?.let {
                breakdown += "单日峰值 Token" to formatCompactTokens(it)
            }
            s.optLong("currentStreakDays", -1L).takeIf { it > 0L }?.let {
                val longest = s.optLong("longestStreakDays", -1L)
                val valText = if (longest > it) "${it} 天（最高 ${longest} 天）" else "${it} 天"
                breakdown += "连续活跃" to valText
            }
        }

        usageRes.optJSONObject("threadUsage")?.let { tu ->
            val nativeMicros = if (tu.has("nativeUsageUsdMicros") && !tu.isNull("nativeUsageUsdMicros")) {
                tu.optLong("nativeUsageUsdMicros", -1L).takeIf { it >= 0L }
            } else null
            val estMicros = if (tu.has("estimatedUsageUsdMicros") && !tu.isNull("estimatedUsageUsdMicros")) {
                tu.optLong("estimatedUsageUsdMicros", -1L).takeIf { it >= 0L }
            } else null
            val costMicros = nativeMicros ?: estMicros
            if (costMicros != null) {
                sessionCostUsd = costMicros / 1_000_000.0
            }
            var sumTokens = 0L
            tu.optJSONArray("groups")?.objects()?.forEach { g ->
                val model = g.str("model") ?: "未知模型"
                val effort = g.str("reasoningEffort")?.takeIf { it.isNotBlank() }
                val label = if (effort != null) "$model ($effort)" else model
                val total = g.optLong("totalTokens", -1L).takeIf { it >= 0L }
                    ?: ((g.optLong("inputTokens", 0L) + g.optLong("outputTokens", 0L)).takeIf { it > 0L })
                if (total != null) {
                    sumTokens += total
                    breakdown += label to "${formatCompactTokens(total)} tok"
                }
            }
            if (sumTokens > 0L) threadTotalTokens = sumTokens
        }

        // 兼容旧版平铺字段
        if (breakdown.none { it.first == "账号累计 Token" }) {
            usageRes.optLong("totalTokens", -1L).takeIf { it >= 0L }?.let {
                breakdown += "账号累计 Token" to formatCompactTokens(it)
            }
        }
        usageRes.optDouble("totalCostUsd", Double.NaN).takeIf { !it.isNaN() }?.let {
            if (sessionCostUsd == null) sessionCostUsd = it
            breakdown += "累计费用" to String.format(Locale.ROOT, "$%.4f", it)
        }
        usageRes.optJSONArray("byModel")?.objects()?.forEach { row ->
            val m = row.str("model") ?: return@forEach
            val t = row.optLong("totalTokens", row.optLong("inputTokens", 0L) + row.optLong("outputTokens", 0L))
            breakdown += m to "${formatCompactTokens(t)} tok"
        }
    }

    return ParsedCodexUsage(sessionCostUsd, threadTotalTokens, breakdown)
}

internal fun parseCodexDiagnosticsMetrics(obj: JSONObject): List<Pair<String, String>> {
    val metrics = mutableListOf<Pair<String, String>>()
    obj.optJSONObject("process")?.let { proc ->
        val pid = proc.optLong("id", -1L).takeIf { it > 0L } ?: proc.optLong("pid", -1L).takeIf { it > 0L }
        pid?.let { metrics += "PID" to it.toString() }
        proc.optLong("uptimeSeconds", -1L).takeIf { it >= 0L }?.let { metrics += "运行时长" to "${it}s" }
        val rss = proc.optLong("residentMemoryBytes", -1L).takeIf { it > 0L }
            ?: proc.optLong("rssBytes", -1L).takeIf { it > 0L }
        rss?.let { metrics += "常驻内存" to "${it / (1024 * 1024)} MB" }
        proc.optLong("physicalFootprintBytes", -1L).takeIf { it > 0L }?.let {
            metrics += "物理内存占用" to "${it / (1024 * 1024)} MB"
        }
    }
    obj.optJSONArray("gauges")?.objects()?.forEach { g ->
        val name = g.str("name") ?: return@forEach
        val value = g.opt("value")?.toString() ?: ""
        metrics += name to value
    }
    return metrics
}

internal fun parseCodexBackgroundTerminals(res: JSONObject): List<BackgroundTaskEntry> =
    res.arr("data").objects().mapNotNull { item ->
        val id = item.str("processId") ?: item.str("id") ?: item.str("terminalId") ?: return@mapNotNull null
        val cmd = item.str("command").orEmpty()
        val osPid = item.optInt("osPid", -1).takeIf { it > 0 }
        val rssKb = item.optLong("rssKb", -1L).takeIf { it > 0L }
        val statusParts = mutableListOf<String>()
        statusParts += (item.str("status") ?: "running")
        if (osPid != null) statusParts += "PID $osPid"
        if (rssKb != null) statusParts += "${(rssKb / 1024L).coerceAtLeast(1L)} MB"
        BackgroundTaskEntry(
            id = id,
            label = item.str("title") ?: cmd.ifBlank { "后台终端 $id" },
            command = cmd,
            status = statusParts.joinToString(" · "),
            cwd = item.str("cwd"),
        )
    }

internal fun parseCodexGoalText(obj: JSONObject?): String? {
    if (obj == null) return null
    val goalObj = obj.obj("goal")
    if (goalObj != null) {
        return (goalObj.str("objective") ?: goalObj.str("text"))?.takeIf { it.isNotBlank() }
    }
    return (obj.str("objective") ?: obj.str("goal"))?.takeIf { it.isNotBlank() }
}

internal fun parseCodexPredictionText(obj: JSONObject?): String? {
    if (obj == null) return null
    val res = obj.obj("result")
    if (res != null) {
        if (res.str("type") == "completed") {
            return res.str("text")?.takeIf { it.isNotBlank() }
        }
        return null
    }
    return (obj.str("prediction") ?: obj.str("text"))?.takeIf { it.isNotBlank() }
}

internal fun parseCodexAccountSessions(res: JSONObject): List<CodexAccountSessionItem> {
    val activeSessionId = res.str("activeSessionId")
    val arr = res.optJSONArray("sessions") ?: res.optJSONArray("data") ?: return emptyList()
    val out = mutableListOf<CodexAccountSessionItem>()
    for (item in arr.objects()) {
        val sid = item.str("sessionId") ?: item.str("id") ?: continue
        val email = item.str("email")
        val display = item.str("displayName") ?: item.str("label") ?: email ?: sid
        val isActiveSession = item.optBoolean("isActive", false) ||
            item.optBoolean("active", false) ||
            item.optBoolean("isCurrent", false) ||
            (activeSessionId != null && sid == activeSessionId)
        val selectedWs = item.str("selectedWorkspaceAccountId")
        val workspaces = item.optJSONArray("workspaces")?.objects().orEmpty()
        if (workspaces.isEmpty()) {
            out += CodexAccountSessionItem(
                id = sid,
                label = display,
                email = email,
                active = isActiveSession,
                accountId = selectedWs,
            )
        } else {
            workspaces.forEach { ws ->
                val accId = ws.str("accountId") ?: return@forEach
                val wsName = ws.str("name")?.takeIf { it.isNotBlank() }
                val wsActive = isActiveSession && (selectedWs == null || selectedWs == accId)
                out += CodexAccountSessionItem(
                    id = sid,
                    label = display,
                    email = email,
                    active = wsActive,
                    accountId = accId,
                    workspaceName = if (workspaces.size > 1) wsName ?: ws.str("kind") else wsName,
                )
            }
        }
    }
    return out
}

internal fun parseCodexHooks(res: JSONObject): List<CodexHookSummary> {
    val out = mutableListOf<CodexHookSummary>()
    for (entry in res.arr("data").objects()) {
        val nested = entry.optJSONArray("hooks")
        if (nested != null) {
            for (h in nested.objects()) {
                val event = h.str("eventName") ?: h.str("event") ?: ""
                val matcher = h.str("matcher")?.takeIf { it.isNotBlank() }
                val key = h.str("key") ?: h.str("name") ?: h.str("id") ?: continue
                val handlerType = h.str("handlerType").orEmpty()
                val cmd = when (handlerType) {
                    "command" -> h.str("command").orEmpty()
                    "mcpTool" -> listOfNotNull(h.str("server"), h.str("tool")).joinToString("/")
                    "prompt", "agent" -> handlerType
                    else -> h.str("command").orEmpty()
                }
                val displayName = if (matcher != null) "$key [$matcher]" else key
                out += CodexHookSummary(
                    name = displayName,
                    event = event,
                    command = cmd,
                    enabled = h.optBoolean("enabled", true),
                )
            }
        } else {
            val name = entry.str("name") ?: entry.str("key") ?: entry.str("id") ?: continue
            out += CodexHookSummary(
                name = name,
                event = entry.str("eventName") ?: entry.str("event") ?: entry.str("trigger") ?: "",
                command = entry.str("command").orEmpty(),
                enabled = entry.optBoolean("enabled", true),
            )
        }
    }
    return out
}

internal fun parseCodexHookStarted(params: JSONObject): Pair<String?, String> {
    val run = params.obj("run")
    if (run != null) {
        val id = run.str("id")
        val label = run.str("statusMessage")?.takeIf { it.isNotBlank() }
            ?: run.str("eventName")?.takeIf { it.isNotBlank() }
            ?: run.str("handlerType")?.takeIf { it.isNotBlank() }
            ?: "Hook"
        return id to label
    }
    val id = params.str("hookId")
    val label = params.str("hookName") ?: params.str("event") ?: "Hook"
    return id to label
}

internal fun parseCodexPlugins(listRes: JSONObject, installedRes: JSONObject?): List<CodexPluginSummary> {
    val installedIds = mutableSetOf<String>()
    fun collectInstalled(res: JSONObject?) {
        if (res == null) return
        res.optJSONArray("marketplaces")?.objects()?.forEach { mp ->
            mp.arr("plugins").objects().forEach { p ->
                if (p.optBoolean("installed", true)) {
                    (p.str("id") ?: p.str("name"))?.let { installedIds += it }
                }
            }
        }
        res.optJSONArray("data")?.objects()?.forEach { p ->
            (p.str("id") ?: p.str("name"))?.let { installedIds += it }
        }
    }
    collectInstalled(installedRes)

    val out = mutableListOf<CodexPluginSummary>()
    val marketplaces = listRes.optJSONArray("marketplaces")
    if (marketplaces != null) {
        for (mp in marketplaces.objects()) {
            val mpName = mp.str("name")
            val mpPath = mp.str("path")?.takeIf { it.isNotBlank() }
            for (p in mp.arr("plugins").objects()) {
                val id = p.str("id") ?: p.str("name") ?: continue
                val pluginName = p.str("name") ?: id
                val iface = p.obj("interface")
                val displayName = iface?.str("displayName")?.takeIf { it.isNotBlank() }
                    ?: p.str("displayName")?.takeIf { it.isNotBlank() }
                    ?: pluginName
                val desc = iface?.str("shortDescription")?.takeIf { it.isNotBlank() }
                    ?: iface?.str("longDescription")?.takeIf { it.isNotBlank() }
                    ?: p.str("description").orEmpty()
                val version = p.str("localVersion")?.takeIf { it.isNotBlank() }
                    ?: p.str("version").orEmpty()
                out += CodexPluginSummary(
                    id = id,
                    name = displayName,
                    description = desc,
                    installed = id in installedIds || pluginName in installedIds || p.optBoolean("installed", false),
                    version = version,
                    pluginName = pluginName,
                    marketplacePath = mpPath,
                    remoteMarketplaceName = if (mpPath == null) mpName else null,
                )
            }
        }
        return out
    }

    // 兼容旧版平铺 data[] 响应
    for (p in listRes.arr("data").objects()) {
        val id = p.str("id") ?: p.str("name") ?: continue
        val pluginName = p.str("name") ?: id
        out += CodexPluginSummary(
            id = id,
            name = p.str("displayName") ?: pluginName,
            description = p.str("description").orEmpty(),
            installed = id in installedIds || p.optBoolean("installed", false),
            version = p.str("version").orEmpty(),
            pluginName = pluginName,
        )
    }
    return out
}

internal fun summarizeCodexGuardianAction(action: JSONObject?, review: JSONObject?): String {
    if (action != null) {
        when (action.str("type")) {
            "command" -> action.str("command")?.takeIf { it.isNotBlank() }?.let { return it }
            "execve" -> {
                val argv = action.optJSONArray("argv")?.strings().orEmpty()
                if (argv.isNotEmpty()) return argv.joinToString(" ")
                action.str("program")?.takeIf { it.isNotBlank() }?.let { return it }
            }
            "applyPatch" -> {
                val files = action.optJSONArray("files")?.strings().orEmpty()
                if (files.isNotEmpty()) return "修改文件：${files.joinToString(", ")}"
                return "应用补丁修改"
            }
            "networkAccess" -> {
                val host = action.str("host") ?: action.str("target")
                val proto = action.str("protocol")
                if (!host.isNullOrBlank()) return listOfNotNull("网络访问", proto, host).joinToString(" ")
            }
            "mcpToolCall" -> {
                val server = action.str("server")
                val tool = action.str("toolTitle") ?: action.str("toolName")
                if (!tool.isNullOrBlank()) return if (!server.isNullOrBlank()) "MCP $server/$tool" else "MCP $tool"
            }
            "writeStdin" -> return "向进程 ${action.str("processId") ?: ""} 写入标准输入".trim()
            "requestPermissions" -> return action.str("reason")?.takeIf { it.isNotBlank() } ?: "权限申请"
        }
    }
    return review?.str("actionSummary") ?: review?.str("command") ?: "被 Guardian 拦截的操作"
}

private fun camelToSnake(key: String): String {
    val sb = StringBuilder(key.length + 4)
    for (ch in key) {
        if (ch.isUpperCase()) {
            if (sb.isNotEmpty()) sb.append('_')
            sb.append(ch.lowercaseChar())
        } else {
            sb.append(ch)
        }
    }
    return sb.toString()
}

private fun toSnakeCaseJson(value: Any?): Any? = when (value) {
    is JSONObject -> {
        val out = JSONObject()
        val keys = value.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = value.opt(k)
            val snakeKey = camelToSnake(k)
            val converted = if (k == "type" && v is String) camelToSnake(v) else toSnakeCaseJson(v)
            out.put(snakeKey, converted ?: JSONObject.NULL)
        }
        out
    }
    is JSONArray -> {
        val out = JSONArray()
        for (i in 0 until value.length()) {
            out.put(toSnakeCaseJson(value.opt(i)) ?: JSONObject.NULL)
        }
        out
    }
    else -> value
}

internal fun buildCodexGuardianAssessmentEvent(params: JSONObject): JSONObject {
    params.optJSONObject("event")?.let { return JSONObject(it.toString()) }
    val review = params.obj("review") ?: JSONObject()
    val ev = JSONObject()
    val reviewId = params.str("reviewId") ?: review.str("id")
    if (!reviewId.isNullOrBlank()) ev.put("id", reviewId)
    params.str("targetItemId")?.let { ev.put("target_item_id", it) }
    params.str("turnId")?.let { ev.put("turn_id", it) }
    review.str("status")?.let { ev.put("status", camelToSnake(it)) }
    review.str("riskLevel")?.let { ev.put("risk_level", camelToSnake(it)) }
    review.str("userAuthorization")?.let { ev.put("user_authorization", camelToSnake(it)) }
    review.str("rationale")?.let { ev.put("rationale", it) }
    params.str("decisionSource")?.let { ev.put("decision_source", camelToSnake(it)) }
    params.optJSONObject("action")?.let { act ->
        ev.put("action", toSnakeCaseJson(act))
    }
    return ev
}


/** 解析 Codex `item/autoApprovalReview/started` Guardian 实时审校中提示。 */
internal fun formatCodexAutoApprovalStartedFocus(params: JSONObject): String {
    val action = params.optJSONObject("action")
    val kind = action?.str("type") ?: action?.str("toolName") ?: params.str("actionType") ?: "高危操作"
    return "Guardian 正在审校：$kind…"
}

/** 解析 Codex `account/authRecovery` (started / completed / failed) 认证自愈事件提示。 */
internal fun formatCodexAuthRecoveryNotice(method: String, params: JSONObject): Pair<String, Boolean>? {
    val msg = params.str("message") ?: params.str("reason") ?: ""
    val suffix = if (msg.isNotBlank()) "：${msg.take(140)}" else ""
    return when (method) {
        "account/authRecovery/started" -> ("Codex 认证已过期，正在自动恢复登录态$suffix") to false
        "account/authRecovery/completed" -> ("Codex 认证已自动恢复$suffix") to false
        "account/authRecovery/failed" -> ("Codex 认证自动恢复失败，请重新登录$suffix") to true
        else -> null
    }
}

/** 解析 Codex `hook/completed` 生命周期钩子结果（仅在失败或显式输出反馈时提示）。 */
internal fun formatCodexHookCompletedNotice(params: JSONObject): Pair<String, Boolean>? {
    val name = params.str("hookName") ?: params.str("event") ?: "Hook"
    val ok = params.optBoolean("ok", params.optInt("exitCode", 0) == 0)
    val detail = (params.str("error") ?: params.str("message") ?: params.str("stderr") ?: "").trim().take(140)
    if (ok && detail.isBlank()) return null
    return if (!ok) {
        "Codex Hook「$name」执行失败" + (if (detail.isNotBlank()) "：$detail" else "") to true
    } else {
        "Codex Hook「$name」：$detail" to false
    }
}
