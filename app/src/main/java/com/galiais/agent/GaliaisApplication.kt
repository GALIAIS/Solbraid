package com.galiais.agent

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ComputerUseRepository
import com.galiais.agent.engine.ConversationRepository
import com.galiais.agent.engine.EnvSshRepository
import com.galiais.agent.engine.ExtensionRepository
import com.galiais.agent.engine.RemoteConnectionRepository
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.SuperAgentCoordinator
import com.galiais.agent.engine.ToolchainRepository
import com.galiais.agent.engine.UsbPcBridgeReceiver
import com.galiais.agent.engine.fs.UnifiedFileRepository
import com.galiais.agent.engine.mobile.MobileUseEngine
import java.io.File

class GaliaisApplication : Application() {
    val settings: AppSettings by lazy { AppSettings(this) }
    val runtime: RuntimeClient by lazy { RuntimeClient(this) }
    val conversations: ConversationRepository by lazy { ConversationRepository(runtime, settings) }
    val fileManager: UnifiedFileRepository by lazy { UnifiedFileRepository(this, runtime, settings) }
    val mobileUse: MobileUseEngine by lazy {
        MobileUseEngine(
            app = this,
            runtime = runtime,
            settings = settings,
            fileManager = fileManager,
            agentBusyFlow = conversations.anyAgentRunning,
            onNotify = { conversations.notify(it) },
        )
    }
    val computerUse: ComputerUseRepository by lazy { ComputerUseRepository(runtime) { conversations.notify(it) } }
    val toolchains: ToolchainRepository by lazy { ToolchainRepository(runtime, settings) { conversations.notify(it) } }
    val extensions: ExtensionRepository by lazy { conversations.extensions }
    val envSsh: EnvSshRepository by lazy { conversations.envSsh }
    val remoteConnections: RemoteConnectionRepository by lazy { RemoteConnectionRepository(runtime) { conversations.notify(it) } }
    val superAgent: SuperAgentCoordinator by lazy { conversations.superAgent }
    var network: VmNetworkBroker? = null
        private set
    var networkError: String? = null
        private set

    override fun onCreate() {
        super.onCreate()
        cleanupStaleLeases()
        // 后台异步修剪超额文件预览暂存与过期临时包，避免阻塞冷启动同时根治 cache/file-viewer 失控膨胀
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "solbraid-cache-prune") {
            runCatching { LinuxRuntime.pruneTransientAppCaches(this@GaliaisApplication) }
        }
        // 原生 Root / PRoot 模式已脱离旧 QEMU 方案，不再冷启动常驻 VmNetworkBroker 线程与抽象 Socket。
        runtime.bind()
        conversations.toString() // 立即开始订阅运行服务事件
        registerUsbAutoDetectReceiver()
    }

    private fun registerUsbAutoDetectReceiver() {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(UsbPcBridgeReceiver.ACTION_USB_STATE)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            val receiver = UsbPcBridgeReceiver()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }.onFailure {
            Log.w("GaliaisApp", "注册 USB 插线自动识别监听失败: ${it.message}")
        }
    }

    private fun readPersistedNetworkName(file: File): String? {
        if (!file.isFile) return null
        val text = try { file.readText(Charsets.UTF_8).trim() } catch (_: Exception) { return null }
        return text.takeIf { Regex("^galiais\\.network\\.[a-zA-Z0-9.-]{1,64}$").matches(it) }
    }

    private fun cleanupStaleLeases() {
        val cutoff = System.currentTimeMillis() - 60_000L
        filesDir.listFiles { file ->
            file.isFile && file.name.startsWith("root-session-") && file.name.endsWith(".lease") && file.lastModified() < cutoff
        }?.forEach { runCatching { it.delete() } }
    }
}
