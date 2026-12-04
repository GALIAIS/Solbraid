package com.galiais.agent

import com.galiais.agent.engine.NetworkRecoveryGate
import com.galiais.agent.engine.computeAgentRetryDelayMs
import com.galiais.agent.engine.formatAgentNetworkReason
import com.galiais.agent.engine.isRetryableAgentNetworkError
import com.galiais.agent.engine.isTransientNetworkStatusFocus
import com.galiais.agent.engine.needsNetworkRecoveryWait
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class NetworkResilienceTest {

    @Test
    fun classifiesRetryableNetworkAndStreamErrors() {
        val retryableSamples = listOf(
            "stream reading error: unexpected EOF",
            "http2: client connection lost",
            "received GOAWAY frame ENHANCE_YOUR_CALM",
            "RST_STREAM: INTERNAL_ERROR",
            "UND_ERR_SOCKET: other side closed",
            "ERR_STREAM_PREMATURE_CLOSE",
            "read ECONNRESET",
            "connect ETIMEDOUT 104.18.1.1:443",
            "write udp 198.18.0.1->1.1.1.1:53: operation not permitted (EPERM)",
            "connect: network is unreachable",
            "TLS handshake timeout",
            "HTTP 429 Too Many Requests",
            "502 Bad Gateway",
            "503 Service Unavailable",
            "504 Gateway Timeout",
            "529 overloaded_error",
            "stream disconnected before completion",
            "网络连接已断开，请重试",
        )
        for (sample in retryableSamples) {
            assertTrue("Expected retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun rejectsNonRetryableAuthQuotaContextAndUserCancelErrors() {
        val nonRetryableSamples = listOf(
            null,
            "",
            "   ",
            "HTTP 401 Unauthorized: invalid_api_key",
            "403 Forbidden: permission_denied",
            "400 Bad Request: invalid_request_error",
            "404 model_not_found",
            "insufficient_quota: please check billing",
            "credit balance is too low",
            "context_length_exceeded: maximum context length",
            "prompt is too long",
            "turn interrupted by user",
            "aborted by user",
            "cancelled by user",
            "SyntaxError: unexpected token",
        )
        for (sample in nonRetryableSamples) {
            assertFalse("Expected non-retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun identifiesErrorsRequiringNetworkRecoveryWait() {
        assertTrue(needsNetworkRecoveryWait("write: operation not permitted (EPERM)"))
        assertTrue(needsNetworkRecoveryWait("connect: network is unreachable"))
        assertTrue(needsNetworkRecoveryWait("no route to host"))
        assertTrue(needsNetworkRecoveryWait("getaddrinfo ENOTFOUND api.openai.com"))
        assertTrue(needsNetworkRecoveryWait("Temporary failure in name resolution"))
        assertFalse(needsNetworkRecoveryWait("stream reading error: unexpected EOF"))
        assertFalse(needsNetworkRecoveryWait("503 Service Unavailable"))
        assertFalse(needsNetworkRecoveryWait("HTTP 429 Too Many Requests"))
    }

    @Test
    fun formatsReadableNetworkReasonsAndProgressiveBackoff() {
        assertEquals("HTTP/2 流式连接中断", formatAgentNetworkReason("http2: received GOAWAY"))
        assertEquals("流式连接意外断开", formatAgentNetworkReason("stream reading error: unexpected EOF"))
        assertEquals("上游模型服务暂时过载", formatAgentNetworkReason("HTTP 529 overloaded"))
        assertEquals("上游服务触发限流", formatAgentNetworkReason("429 Too Many Requests"))
        assertEquals("网络请求超时", formatAgentNetworkReason("ETIMEDOUT"))

        assertEquals(2_500L, computeAgentRetryDelayMs(0))
        assertEquals(5_000L, computeAgentRetryDelayMs(1))
        assertEquals(10_000L, computeAgentRetryDelayMs(2))
        assertEquals(10_000L, computeAgentRetryDelayMs(5))
    }

    @Test
    fun identifiesTransientNetworkFocusStringsWithoutClearingNormalTaskFocus() {
        val transientSamples = listOf(
            "网络波动（流式连接意外断开），Antigravity 正在重试（第 4 次）…",
            "流式连接意外断开，切换至 HTTP/1.1 兼容模式重建连接（第 1/5 次）…",
            "网络连接被对端重置，Codex 正在自动重试…",
            "后台网络受限，等待锁屏解除或网络恢复后自动重连（第 2/5 次）…",
            "正在重连 Claude Code 并继续任务（第 1/3 次）…",
        )
        for (sample in transientSamples) {
            assertTrue("Expected transient network focus: $sample", isTransientNetworkStatusFocus(sample))
        }
        val normalSamples = listOf(
            null,
            "",
            "   ",
            "正在编译调试包",
            "运行全量编译与单元测试验证",
            "Analyzing codebase",
        )
        for (sample in normalSamples) {
            assertFalse("Expected normal focus preserved: $sample", isTransientNetworkStatusFocus(sample))
        }
    }

    @Test
    fun recoveryGateWakesImmediatelyWhenNetworkReturns() = runBlocking {
        val online = AtomicBoolean(false)
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 2_000L,
                maxWaitMs = 15_000L,
                pollIntervalMs = 5_000L,
                settleDelayMs = 20L,
                isCancelled = { false },
                hasNetwork = { online.get() },
            )
        }
        delay(80L)
        online.set(true)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("Gate should return true once network recovers", ok)
        assertTrue("Gate should wake quickly on notifyRecovered() instead of waiting full poll interval (elapsed=${elapsed}ms)", elapsed < 2_500L)
    }

    @Test
    fun recoveryGateWakesEarlyDuringOnlineBackoffAndRespectsCancel() = runBlocking {
        // 1. 取消时立刻返回 false
        val cancelledResult = NetworkRecoveryGate.awaitRecovery(
            context = null,
            minDelayMs = 5_000L,
            maxWaitMs = 10_000L,
            settleDelayMs = 0L,
            isCancelled = { true },
            hasNetwork = { false },
        )
        assertFalse(cancelledResult)

        // 2. 在线退避期间收到网络恢复事件应提前唤醒
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 8_000L,
                maxWaitMs = 15_000L,
                settleDelayMs = 10L,
                isCancelled = { false },
                hasNetwork = { true },
            )
        }
        delay(80L)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue(ok)
        assertTrue("Online backoff should wake early on notifyRecovered() (elapsed=${elapsed}ms)", elapsed < 3_000L)
    }
}
