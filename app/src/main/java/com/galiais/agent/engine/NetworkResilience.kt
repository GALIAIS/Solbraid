package com.galiais.agent.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_AGENT_NETWORK_RETRIES = 3

internal const val NETWORK_CONTINUATION_PROMPT =
    "上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。"

private val WHITESPACE_COLLAPSE_RE = Regex("\\s+")

/** 判断某条用户消息是否属于断连自动续跑下发的内部合成提示词（不应在聊天时间线中渲染为真实用户气泡）。 */
internal fun isSyntheticNetworkContinuationPrompt(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.startsWith("上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求") ||
        s.startsWith("上一轮请求在流式传输或生成大工具调用时连接中断")
}

private fun isCommittedTurnBoundaryItem(item: TimelineItem): Boolean =
    item is TimelineItem.CommandRun ||
        item is TimelineItem.FileEdit ||
        item is TimelineItem.ToolCall ||
        item is TimelineItem.Delegation ||
        item is TimelineItem.Plan ||
        item is TimelineItem.InteractionReceipt

/**
 * 当单步流式请求因断连/EOF 触发内部重试或外层重连时，回滚当前未提交步骤（即最后一个已落地工具/计划卡之后）
 * 产生的全部思考块与半截回复文本，保留前序已落地工具步骤的思考与输出，杜绝多次重试叠加成重复推理墙和重复回复。
 *
 * [uncommittedItemIds] 用于显式标出尚未真正提交/执行的流式条目（如 Claude 流式 `tool_use` 占位卡或
 * Codex 尚未收到 `item/completed` 的流式条目）：这些条目既不会充当已提交边界，也会随回滚一并移除。
 */
internal fun discardUncommittedTurnStepItems(
    items: List<TimelineItem>,
    discardThought: Boolean = true,
    discardMessage: Boolean = true,
    uncommittedItemIds: Set<String> = emptySet(),
): List<TimelineItem> {
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
    if (lastUserIdx < 0 || lastUserIdx >= items.lastIndex) return items
    val lastCommittedIdx = items.withIndex().indexOfLast { (idx, item) ->
        idx > lastUserIdx &&
            isCommittedTurnBoundaryItem(item) &&
            item.id !in uncommittedItemIds
    }.coerceAtLeast(lastUserIdx)
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx <= lastUserIdx) {
            out += item
            continue
        }
        if (item.id in uncommittedItemIds) {
            changed = true
            continue
        }
        if (idx <= lastCommittedIdx) {
            out += item
            continue
        }
        val drop = when (item) {
            is TimelineItem.Reasoning -> discardThought
            is TimelineItem.AgentMessage -> discardMessage
            else -> false
        }
        if (drop) {
            changed = true
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/**
 * 对回合内已完结的推理块与助手回复执行幂等去重：
 * 1) 过滤文本完全相同的重复 Reasoning 块；
 * 2) 同一步骤（中间无已落地工具/计划卡）内，若截断前缀思考被更完整的重试思考包含（前缀长度 >= 24），保留完整版本并移除残缺前缀；
 * 3) 助手回复仅按消息 ID 合并重放，不裁剪不同消息中的重复文本。
 *
 * [allTurns]=false 时仅处理最后一个真实用户回合（适合流式热路径）；[allTurns]=true 时逐轮清洗整页历史。
 */
internal fun deduplicateTurnReasoningAndReplies(
    items: List<TimelineItem>,
    allTurns: Boolean = false,
): List<TimelineItem> {
    if (items.size <= 1) return items
    if (!allTurns) {
        val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
        if (lastUserIdx < 0 || lastUserIdx >= items.lastIndex) return items
        val tail = items.subList(lastUserIdx + 1, items.size)
        val dedupedTail = deduplicateTurnSlice(tail)
        if (dedupedTail === tail) return items
        val out = ArrayList<TimelineItem>(lastUserIdx + 1 + dedupedTail.size)
        for (i in 0..lastUserIdx) out += items[i]
        out.addAll(dedupedTail)
        return out
    }
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    var segmentStart = 0
    for (i in items.indices) {
        if (items[i] is TimelineItem.UserMessage) {
            if (i > segmentStart) {
                val seg = items.subList(segmentStart, i)
                val deduped = deduplicateTurnSlice(seg)
                if (deduped !== seg) changed = true
                out.addAll(deduped)
            }
            out += items[i]
            segmentStart = i + 1
        }
    }
    if (segmentStart < items.size) {
        val seg = items.subList(segmentStart, items.size)
        val deduped = deduplicateTurnSlice(seg)
        if (deduped !== seg) changed = true
        out.addAll(deduped)
    }
    return if (changed) out else items
}

private fun deduplicateTurnSlice(slice: List<TimelineItem>): List<TimelineItem> {
    if (slice.size <= 1) return slice
    val seenReasoning = HashSet<String>()
    val stepReasoningEntries = ArrayList<Pair<Int, String>>()
    val agentMessageIndices = HashMap<String, Int>()
    var changed = false
    val out = ArrayList<TimelineItem?>(slice.size)
    for (item in slice) {
        when (item) {
            is TimelineItem.Reasoning -> {
                if (item.streaming) {
                    out += item
                } else {
                    val norm = item.summaryText.trim().replace(WHITESPACE_COLLAPSE_RE, " ")
                    if (norm.isEmpty()) {
                        out += item
                    } else if (norm in seenReasoning) {
                        changed = true
                    } else if (norm.length >= 24 && stepReasoningEntries.any { (_, priorNorm) -> priorNorm.startsWith(norm) }) {
                        // 当前块是同一步骤已有更完整思考的截断前缀，直接丢弃。
                        changed = true
                    } else {
                        // 若同一步骤此前残留了被本块完整覆盖的截断前缀，移除旧残缺前缀并保留更完整的重试版本。
                        val superseded = stepReasoningEntries.filter { (_, priorNorm) ->
                            priorNorm.length >= 24 && norm.startsWith(priorNorm)
                        }
                        if (superseded.isNotEmpty()) {
                            for ((priorIdx, _) in superseded) {
                                out[priorIdx] = null
                            }
                            stepReasoningEntries.removeAll(superseded.toSet())
                            changed = true
                        }
                        seenReasoning.add(norm)
                        stepReasoningEntries.add(out.size to norm)
                        out += item
                    }
                }
            }
            is TimelineItem.AgentMessage -> {
                val priorIndex = item.id.takeIf { it.isNotBlank() }?.let(agentMessageIndices::get)
                if (priorIndex == null) {
                    if (item.id.isNotBlank()) agentMessageIndices[item.id] = out.size
                    out += item
                } else {
                    val prior = out[priorIndex] as? TimelineItem.AgentMessage
                    if (prior?.streaming != false || !item.streaming) out[priorIndex] = item
                    changed = true
                }
            }
            else -> {
                if (isCommittedTurnBoundaryItem(item)) {
                    stepReasoningEntries.clear()
                }
                out += item
            }
        }
    }
    return if (changed) out.filterNotNull() else slice
}

private val NON_RETRYABLE_ERROR_RE = Regex(
    """\b(400|401|402|403|404|422)\b|invalid[_\s-]?api[_\s-]?key|unauthorized|forbidden|authentication\s*(error|failed)|permission[_\s-]?denied|insufficient[_\s-]?quota|credit\s*balance|billing|payment\s*required|context[_\s-]?length|maximum\s*context|prompt\s*is\s*too\s*long|invalid[_\s-]?request|model[_\s-]?not[_\s-]?found|not[_\s-]?found[_\s-]?error|user[_\s-]?(cancel|interrupt|abort)|aborted\s*by\s*user|turn\s*interrupted|session\s*interrupted|interrupted\s*by\s*user|cancelled\s*by\s*user|canceled\s*by\s*user""",
    RegexOption.IGNORE_CASE,
)

private val RETRYABLE_NETWORK_ERROR_RE = Regex(
    """unexpected\s*eof|\beof\b|econnreset|econnrefused|econnaborted|etimedout|epipe|ehostunreach|enetunreach|enetdown|enonet|enotfound|eai_again|eperm|und_err_socket|und_err_connect_timeout|und_err_headers_timeout|und_err_body_timeout|und_err_closed|hpe_invalid_eof_state|err_stream_premature_close|premature\s*close|socket\s*hang\s*up|connection\s*(reset|closed|refused|aborted|dropped|lost|terminated|timed?\s*out)|stream\s*(disconnected|closed|reset|error|interrupted|reading\s*error|ended\s*unexpectedly|idle\s*timeout)|reconnecting|failed\s*to\s*reconnect|disconnected\s*before|http2:|goaway|rst_stream|protocol_error|enhance_your_calm|tls\s*handshake|ssl\s*(error|handshake|eof|unexpected)|fetch\s*failed|error\s*sending\s*request|network\s*(error|timeout|unreachable|changed|disconnected|is\s*unreachable)|no\s*route\s*to\s*host|broken\s*pipe|timed?\s*out|timeout|overloaded|\b(408|429|500|502|503|504|520|521|522|523|524|529)\b|bad\s*gateway|service\s*unavailable|gateway\s*timeout|rate\s*limit|too\s*many\s*requests|网络|连接已断开|连接被重置|连接超时|流式连接|超时|代理|断网""",
    RegexOption.IGNORE_CASE,
)

private val NETWORK_WAIT_REQUIRED_RE = Regex(
    """\b(eperm|econnaborted|enetunreach|ehostunreach|enetdown|enonet|enotfound|eai_again)\b|operation\s*not\s*permitted|network\s*is\s*unreachable|no\s*route\s*to\s*host|no\s*internet|offline|temporary\s*failure\s*in\s*name\s*resolution|getaddrinfo|dns\s*(lookup|resolution|error|failed)|域名解析|网络不可达|无网络|网络被系统限制""",
    RegexOption.IGNORE_CASE,
)

private val TRANSIENT_NETWORK_FOCUS_RE = Regex(
    """网络波动|正在重试|自动重试|自动重连|正在重连|等待网络|等待锁屏解除|切换至\s*HTTP/1\.1|重建连接|后台网络受限|HTTP/2\s*流|流式连接|连接超时|连接被|域名解析|网络不可达|上游服务|上游网关|服务端限流""",
    RegexOption.IGNORE_CASE,
)

/** 判断 [text] 是否属于瞬态网络波动/重连提示（恢复正常输出后必须立即清除，不得残留到后续步骤）。 */
internal fun isTransientNetworkStatusFocus(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.isNotEmpty() && TRANSIENT_NETWORK_FOCUS_RE.containsMatchIn(s)
}

/** 当会话重新收到模型输出、思考、工具调用或步骤更新时，立即清除此前残留的网络波动/重试状态文字。 */
internal fun clearTransientNetworkFocusIfPresent(repo: ConversationRepository, key: ConversationKey) {
    val current = repo.state(key)?.focusText ?: return
    if (isTransientNetworkStatusFocus(current)) {
        repo.update(key) { st ->
            if (isTransientNetworkStatusFocus(st.focusText)) st.copy(focusText = null) else st
        }
    }
}

internal fun isRetryableAgentNetworkError(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    // 明确属于鉴权/计费/上下文超限/参数错误/用户主动取消的错误绝不自动重试。
    if (NON_RETRYABLE_ERROR_RE.containsMatchIn(text)) return false
    return RETRYABLE_NETWORK_ERROR_RE.containsMatchIn(text)
}

internal fun needsNetworkRecoveryWait(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    return NETWORK_WAIT_REQUIRED_RE.containsMatchIn(text)
}

internal fun computeAgentRetryDelayMs(attemptIndex: Int): Long = when (attemptIndex.coerceAtLeast(0)) {
    0 -> 2_500L
    1 -> 5_000L
    else -> 10_000L
}

internal fun formatAgentNetworkReason(raw: String?): String {
    val s = raw?.trim().orEmpty()
    val lower = s.lowercase()
    return when {
        lower.contains("eperm") || lower.contains("operation not permitted") ->
            "网络访问被系统限制（可能处于锁屏省电或网络切换）"
        lower.contains("enetunreach") || lower.contains("ehostunreach") || lower.contains("network is unreachable") || lower.contains("no route to host") ->
            "当前网络不可达"
        lower.contains("enotfound") || lower.contains("eai_again") || lower.contains("getaddrinfo") || lower.contains("name resolution") ->
            "域名解析失败"
        lower.contains("http2") || lower.contains("goaway") || lower.contains("rst_stream") ->
            "HTTP/2 流式连接中断"
        lower.contains("unexpected eof") || lower.contains("premature close") || lower.contains("und_err_socket") || lower.contains("stream disconnected") || lower.contains("stream closed") ->
            "流式连接意外断开"
        lower.contains("econnreset") || lower.contains("connection reset") || lower.contains("socket hang up") || lower.contains("broken pipe") ->
            "网络连接被对端重置"
        lower.contains("econnrefused") || lower.contains("connection refused") ->
            "连接被拒绝（请检查代理或目标服务）"
        lower.contains("tls") || lower.contains("ssl") ->
            "TLS 握手或加密连接异常"
        lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests") ->
            "上游服务触发限流"
        lower.contains("529") || lower.contains("overloaded") ->
            "上游模型服务暂时过载"
        lower.contains("502") || lower.contains("503") || lower.contains("504") || lower.contains("bad gateway") || lower.contains("service unavailable") || lower.contains("gateway timeout") ->
            "上游网关暂时不可用"
        lower.contains("timeout") || lower.contains("timed out") || lower.contains("etimedout") ->
            "网络请求超时"
        else -> "网络连接波动"
    }
}

/**
 * 统一跨引擎网络恢复门控：系统网络回调、代理变化或前台恢复时调用 [notifyRecovered]，
 * 立即唤醒正在等待断网恢复的 Codex / Claude Code 等原生引擎重试协程。
 */
object NetworkRecoveryGate {
    private val recoveryFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    fun notifyRecovered() {
        recoveryFlow.tryEmit(Unit)
    }

    fun hasUsableNetwork(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            // 不强制要求 NET_CAPABILITY_VALIDATED，避免国内网络或代理/VPN 下误判为离线。
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    /**
     * 等待网络恢复或退避延时结束。
     * @return true 表示可以继续重试；false 表示用户已取消或等待超时。
     */
    suspend fun awaitRecovery(
        context: Context? = null,
        minDelayMs: Long = 2_500L,
        maxWaitMs: Long = 10 * 60_000L,
        pollIntervalMs: Long = 3_000L,
        settleDelayMs: Long = 600L,
        isCancelled: () -> Boolean = { false },
        hasNetwork: () -> Boolean = { context == null || hasUsableNetwork(context) },
        clockMs: () -> Long = System::currentTimeMillis,
    ): Boolean {
        if (isCancelled()) return false
        val deadline = clockMs() + maxWaitMs.coerceAtLeast(minDelayMs)
        if (!hasNetwork()) {
            while (!isCancelled()) {
                val remaining = deadline - clockMs()
                if (remaining <= 0L) return false
                val waitSlice = minOf(pollIntervalMs, remaining)
                withTimeoutOrNull(waitSlice) { recoveryFlow.first() }
                if (isCancelled()) return false
                if (hasNetwork()) {
                    if (settleDelayMs > 0L) delay(settleDelayMs)
                    return !isCancelled()
                }
            }
            return false
        }
        // 网络表面可用但刚发生 socket 异常：执行退避等待，若期间收到系统网络恢复事件则提前唤醒。
        if (minDelayMs > 0L) {
            val wokeEarly = withTimeoutOrNull(minDelayMs) {
                recoveryFlow.first()
                true
            } == true
            if (isCancelled()) return false
            if (wokeEarly && settleDelayMs > 0L) delay(settleDelayMs)
        }
        return !isCancelled()
    }
}
