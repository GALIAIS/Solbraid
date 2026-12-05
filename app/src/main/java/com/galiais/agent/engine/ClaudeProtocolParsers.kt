package com.galiais.agent.engine

import org.json.JSONObject
import java.util.Locale
import kotlin.math.round

internal fun parseClaudeRateLimitWindows(rl: JSONObject?): List<RateLimitSummary> {
    if (rl == null) return emptyList()
    val windows = mutableListOf<RateLimitSummary>()

    fun formatIsoReset(iso: String?): String? =
        iso?.takeIf { it.isNotBlank() }?.replace('T', ' ')?.substringBefore('.')?.removeSuffix("Z")?.take(16)

    fun parseOne(w: JSONObject?, label: String) {
        if (w == null || w.isNull("utilization")) return
        val util = w.optDouble("utilization", Double.NaN)
        if (util.isNaN() || util < 0.0) return
        val pct = round(util).toInt().coerceIn(0, 100)
        val precise = if (w.has("utilization_precise") && !w.isNull("utilization_precise")) {
            w.optDouble("utilization_precise", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }?.coerceIn(0.0, 100.0)
        } else null
        windows += RateLimitSummary(
            label = label,
            usedPercent = pct,
            resetsAt = formatIsoReset(w.str("resets_at")),
            usedPercentPrecise = precise,
        )
    }

    parseOne(rl.optJSONObject("five_hour"), "5 小时滚动配额")
    parseOne(rl.optJSONObject("seven_day"), "7 天总配额")
    parseOne(rl.optJSONObject("seven_day_sonnet"), "7 天 Sonnet 配额")
    parseOne(rl.optJSONObject("seven_day_opus"), "7 天 Opus 配额")
    parseOne(rl.optJSONObject("seven_day_oauth_apps"), "7 天 OAuth 应用配额")

    rl.optJSONArray("model_scoped")?.objects()?.forEach { mw ->
        val name = mw.str("display_name")?.takeIf { it.isNotBlank() } ?: return@forEach
        parseOne(mw, "7 天 $name 配额")
    }

    rl.optJSONObject("extra_usage")?.let { extra ->
        if (extra.optBoolean("is_enabled", false) && !extra.isNull("utilization")) {
            val util = extra.optDouble("utilization", Double.NaN)
            if (!util.isNaN() && util >= 0.0) {
                val used = extra.optDouble("used_credits", Double.NaN).takeIf { !it.isNaN() }
                val limit = extra.optDouble("monthly_limit", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
                val currency = extra.str("currency") ?: "USD"
                val suffix = if (used != null && limit != null) {
                    String.format(Locale.ROOT, " (%.2f/%.2f %s)", used, limit, currency)
                } else ""
                windows += RateLimitSummary(
                    label = "额外用量额度$suffix",
                    usedPercent = round(util).toInt().coerceIn(0, 100),
                    usedPercentPrecise = util.coerceIn(0.0, 100.0),
                )
            }
        }
    }

    return windows
}

internal fun extractClaudeCacheWrite1h(usage: JSONObject?): Long {
    if (usage == null) return 0L
    val nested = usage.optJSONObject("cache_creation")?.optLong("ephemeral_1h_input_tokens", 0L) ?: 0L
    if (nested > 0L) return nested
    return usage.optLong("cacheCreationEphemeral1hInputTokens", 0L).coerceAtLeast(0L)
}

internal fun formatClaudeStartupFailure(
    reason: String,
    detail: String,
    invalidConfigFile: JSONObject? = null,
): String {
    val cleanDetail = detail.trim().take(240)
    return when (reason) {
        "org_signin_ended" ->
            "Claude Code 组织登录已结束（请重新登录目标组织或个人账号，切勿先执行退出登录以免丢失本地凭据与 MCP 授权）。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "consumer_terms_review_in_terminal" ->
            "账号尚未确认新版 Anthropic 使用条款：请在原生终端运行一次 `claude` 确认条款后再继续。"
        "consumer_terms_accept_on_web" ->
            "账号需在 claude.ai 网页端确认新版使用条款后再继续。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "resume_target_not_found" ->
            "未找到待恢复的 Claude Code 会话记录（可能已被删除或目录不可访问），请新建会话。"
        "sideload_flags_disabled" ->
            "管理员托管策略禁用了外部插件/MCP 加载（disableSideloadFlags），请关闭自定义插件或 MCP 后重试。"
        "config_file_invalid" -> {
            val filePath = invalidConfigFile?.str("file_path") ?: invalidConfigFile?.str("path")
            val backupPath = invalidConfigFile?.str("backup_path")
            buildString {
                append("Claude Code 配置文件 JSON 格式损坏，需先修复后再启动")
                if (!filePath.isNullOrBlank()) append("：$filePath")
                if (!backupPath.isNullOrBlank()) append("（备份：$backupPath）")
            }
        }
        "cli_version_too_old" ->
            "当前 Claude Code CLI 版本过低，已被组织策略拒绝，请在设置 → 运行环境中更新版本。"
        "org_pin_api_key_conflict", "provider_not_allowed", "org_pin_mismatch", "org_verify_failed" ->
            "Claude Code 认证方式与组织托管策略冲突（$reason）：$cleanDetail"
        "gateway_signin_required", "gateway_access_denied" ->
            "网关鉴权未通过（$reason），请重新登录网关账号：$cleanDetail"
        "cwd_unavailable", "temp_dir_unusable" ->
            "工作目录或临时目录不可用（$reason），请检查路径权限：$cleanDetail"
        else -> "Claude Code 启动失败（$reason）：$cleanDetail"
    }
}


/** 解析 Claude Code 原生 `rate_limit_event` 实时推送事件（对齐 SDK 0.3.336 SDKRateLimitEvent）。 */
internal fun formatClaudeRateLimitEventNotice(message: JSONObject): Pair<String, Boolean>? {
    val info = message.optJSONObject("rate_limit_info") ?: message
    val status = info.str("status")?.lowercase().orEmpty()
    if (status.isBlank() || status == "allowed") return null
    val limitType = info.str("rate_limit_type") ?: info.str("rateLimitType") ?: ""
    val typeLabel = when (limitType) {
        "five_hour" -> "5 小时窗口"
        "seven_day" -> "7 天总窗口"
        "seven_day_sonnet" -> "7 天 Sonnet 窗口"
        "seven_day_opus" -> "7 天 Opus 窗口"
        "overage" -> "额外用量额度"
        else -> limitType.ifBlank { "订阅配额" }
    }
    val pct = info.optDouble("utilization", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }
        ?.let { "（已用 ${round(it * if (it <= 1.0) 100.0 else 1.0).toInt().coerceIn(0, 100)}%）" } ?: ""
    val reset = (info.str("resets_at") ?: info.str("resetsAt"))
        ?.takeIf { it.isNotBlank() }?.replace('T', ' ')?.substringBefore('.')?.removeSuffix("Z")?.take(16)
        ?.let { "，重置于 $it" } ?: ""
    return when (status) {
        "rejected", "blocked" -> "Claude 配额已触顶（$typeLabel$pct$reset）" to true
        "allowed_warning", "warning" -> "Claude 配额接近上限（$typeLabel$pct$reset）" to false
        else -> "Claude 限额状态更新：$status（$typeLabel$pct$reset）" to false
    }
}

/** 解释 Claude Code Prompt Cache 断链原因（覆盖 16 项原生缓存失效诊断）。 */
internal fun formatClaudeCacheBreakReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "thinking_display_changed" -> "思考展示模式变更导致缓存失效"
        "tools_changed" -> "工具列表或 MCP 工具变更导致缓存失效"
        "system_prompt_changed" -> "系统提示词变更导致缓存失效"
        "model_changed" -> "模型切换导致缓存失效"
        "effort_changed" -> "推理强度变更导致缓存失效"
        "ttl_expired", "cache_expired" -> "Prompt Cache TTL 过期"
        "compact", "compaction" -> "上下文压缩重置前缀缓存"
        "mcp_servers_changed" -> "MCP 服务器配置变化导致缓存失效"
        "betas_changed" -> "Beta 特性头变化导致缓存失效"
        "fast_mode_changed" -> "Fast Mode 切换导致缓存失效"
        else -> "缓存重建（$clean）"
    }
}

/** 格式化 Claude Code `compact_result` 压缩结果提示。 */
internal fun formatClaudeCompactResultNotice(message: JSONObject): Pair<String, Boolean>? {
    val status = message.str("status")?.lowercase().orEmpty()
    val err = message.str("error") ?: message.str("reason") ?: ""
    return when {
        status == "failed" || status == "error" || message.optBoolean("is_error", false) ->
            ("上下文自动压缩失败" + if (err.isNotBlank()) "：${err.take(140)}" else "") to true
        status == "succeeded" || status == "completed" -> {
            val before = message.optLong("pre_tokens", message.optLong("before_tokens", 0L))
            val after = message.optLong("post_tokens", message.optLong("after_tokens", 0L))
            val detail = if (before > 0L && after > 0L) "（${before / 1000}k → ${after / 1000}k tokens）" else ""
            "上下文已完成压缩$detail" to false
        }
        else -> null
    }
}
