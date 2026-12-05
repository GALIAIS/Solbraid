package com.galiais.agent.engine.mobile

import androidx.compose.runtime.Immutable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

enum class DeferredInstallPhase {
    /** 已完成编译与签名校验，等待当前运行的 Agent 回合结束。 */
    WAITING_FOR_IDLE,
    /** 所有 Agent 已空闲，短暂等待会话记录落盘后自动触发安装。 */
    SETTLING,
    /** 弹窗确认模式下正在等待用户确认安装。 */
    CONFIRMING,
    /** 正在交由看门狗或系统安装器执行更新重启。 */
    INSTALLING,
}

@Immutable
data class PendingSelfBuildInstall(
    val id: String,
    val guestApkPath: String,
    val stagedApkPath: String,
    val fileName: String,
    val requireConfirmation: Boolean,
    val details: String,
    val phase: DeferredInstallPhase,
    val queuedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 延迟自更新安装协调器：
 * 当 Agent 在运行回合中调用 `solbraid_self_build(action="build_and_apply")` 时，
 * 先同步完成编译与签名校验，并将已校验的暂存 APK 交由本协调器托管；
 * 等全部 Agent 回合自然结束且连续空闲 [settleDelayMs] 毫秒（确保会话与步骤清单完整落盘）后，
 * 再自动触发看门狗安装重启（或在弹窗模式下弹出确认窗口），根治重装中断导致「Agent 已停止」的问题。
 */
class SelfBuildInstallCoordinator(
    private val scope: CoroutineScope,
    private val agentBusyFlow: StateFlow<Boolean>,
    private val settleDelayMs: Long = 2_000L,
    private val executeInstall: suspend (PendingSelfBuildInstall) -> Unit,
    private val onCleanupStaged: (String) -> Unit = { path -> runCatching { File(path).delete() } },
    private val onNotify: (String) -> Unit = {},
) {
    private val lock = Any()
    private val pendingFlow = MutableStateFlow<PendingSelfBuildInstall?>(null)
    val pendingInstall: StateFlow<PendingSelfBuildInstall?> = pendingFlow.asStateFlow()

    private var current: PendingSelfBuildInstall? = null
    private var watcherJob: Job? = null
    private var triggeredId: String? = null

    fun schedule(install: PendingSelfBuildInstall) {
        val stalePath: String?
        synchronized(lock) {
            watcherJob?.cancel()
            watcherJob = null
            stalePath = current?.takeIf { triggeredId != it.id }?.stagedApkPath
            val initialPhase = if (agentBusyFlow.value) {
                DeferredInstallPhase.WAITING_FOR_IDLE
            } else {
                DeferredInstallPhase.SETTLING
            }
            val queued = install.copy(phase = initialPhase)
            current = queued
            pendingFlow.value = queued
            watcherJob = scope.launch {
                watchUntilIdleAndTrigger(queued)
            }
        }
        if (stalePath != null && stalePath != install.stagedApkPath) {
            onCleanupStaged(stalePath)
        }
    }

    /** 用户在横幅点击「立即安装」时跳过等待直接触发。 */
    fun installNow(id: String? = null): Boolean {
        val target: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            item
        }
        scope.launch { triggerExecution(target) }
        return true
    }

    /** 取消尚未开始安装的待安装任务（同时清理 cache 暂存副本，保留原始编译产物）。 */
    fun cancel(reason: String? = null, id: String? = null): Boolean {
        val removed: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            current = null
            pendingFlow.value = null
            item
        }
        onCleanupStaged(removed.stagedApkPath)
        if (!reason.isNullOrBlank()) onNotify(reason)
        return true
    }

    private suspend fun watchUntilIdleAndTrigger(initial: PendingSelfBuildInstall) {
        try {
            while (true) {
                if (agentBusyFlow.value) {
                    updatePhase(initial.id, DeferredInstallPhase.WAITING_FOR_IDLE)
                    agentBusyFlow.first { !it }
                }
                updatePhase(initial.id, DeferredInstallPhase.SETTLING)
                val becameBusyAgain = if (settleDelayMs > 0L) {
                    withTimeoutOrNull(settleDelayMs) {
                        agentBusyFlow.first { it }
                        true
                    } ?: false
                } else {
                    agentBusyFlow.value
                }
                if (!becameBusyAgain) break
            }
            triggerExecution(initial)
        } catch (cancel: CancellationException) {
            throw cancel
        }
    }

    private fun updatePhase(id: String, phase: DeferredInstallPhase) {
        synchronized(lock) {
            val item = current ?: return
            if (item.id != id || triggeredId == id) return
            val updated = item.copy(phase = phase)
            current = updated
            pendingFlow.value = updated
        }
    }

    private suspend fun triggerExecution(initial: PendingSelfBuildInstall) {
        val active: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return
            if (item.id != initial.id || triggeredId == item.id) return
            triggeredId = item.id
            val nextPhase = if (item.requireConfirmation) {
                DeferredInstallPhase.CONFIRMING
            } else {
                DeferredInstallPhase.INSTALLING
            }
            val updated = item.copy(phase = nextPhase)
            current = updated
            pendingFlow.value = updated
            updated
        }
        try {
            executeInstall(active)
        } catch (cancel: CancellationException) {
            onCleanupStaged(active.stagedApkPath)
            throw cancel
        } catch (err: Exception) {
            onCleanupStaged(active.stagedApkPath)
            val msg = err.message.orEmpty()
            val userDeclined = active.requireConfirmation && ("拒绝" in msg || "超时" in msg || "取消" in msg)
            onNotify(
                if (userDeclined) "已暂缓安装，编译好的 APK 已保留在本地"
                else "自动安装未完成：${msg.ifBlank { "未知错误" }}",
            )
        } finally {
            synchronized(lock) {
                if (current?.id == active.id) {
                    current = null
                    pendingFlow.value = null
                }
            }
        }
    }
}
