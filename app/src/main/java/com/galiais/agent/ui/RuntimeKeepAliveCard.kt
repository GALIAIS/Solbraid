package com.galiais.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.KeepAliveDiagnostics
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.SettingsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 系统级保活与低耗能控制中心卡片（双轨：Root chroot 系统级守护 / 免 Root PRoot 极限保活）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RuntimeKeepAliveSection(
    app: GaliaisApplication,
    settings: SettingsState,
    activeMode: String,
    rootAvailable: Boolean?,
    runtimeReady: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag by app.runtime.keepAlive.collectAsState()
    val isProot = activeMode == RUNTIME_MODE_PROOT
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var showDetails by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(activeMode, rootAvailable, runtimeReady) {
        app.runtime.refreshKeepAliveDiagnostics(activeMode)
    }
    DisposableEffect(lifecycleOwner, activeMode) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                app.runtime.refreshKeepAliveDiagnostics(activeMode)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        app.conversations.notify("已复制$label")
    }

    fun launchBatteryExemption() {
        runCatching {
            context.startActivity(RuntimeKeepAliveManager.buildIgnoreBatteryOptimizationsIntent(context))
        }.onFailure {
            runCatching {
                context.startActivity(RuntimeKeepAliveManager.buildBatterySettingsFallbackIntent(context))
            }.onFailure {
                runCatching { context.startActivity(RuntimeKeepAliveManager.buildAppDetailsIntent(context)) }
                    .onFailure { err -> app.conversations.notify("无法打开系统电池设置：${err.message}") }
            }
        }
    }

    SectionLabel("系统级保活与低耗能")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    if (isProot) "免 Root PRoot 极限保活" else "Root chroot 系统级低耗能保活",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                )
                Text(
                    if (isProot) {
                        "配合 Shizuku 或 ADB 调整本应用的电池与后台权限。系统强行停止后需要手动打开应用。"
                    } else {
                        "多控制器 Cgroup 逃逸 + 内核 OOM(-500) 护航 + 零轮询按需内核 WakeLock：空闲 0% 唤醒进入真深睡，杀后台/熄屏执行任务时自动防冻结不断网并在任务结束后立即释放锁。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }

            KeepAliveStatusPills(diag = diag, isProot = isProot, rootAvailable = rootAvailable == true)

            if (busyLabel != null) {
                Text(busyLabel!!, style = MaterialTheme.typography.labelSmall, color = G.accent)
            }
            diag.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = G.warning)
            }

            if (!isProot) {
                // Root chroot 专属操作与细分开关
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = when {
                            busyLabel != null -> "正在处理…"
                            !settings.chrootSystemHardening -> "一键开启系统服务级守护"
                            else -> "立即重新执行系统服务级加固"
                        },
                        icon = GaliaisIcons.ShieldCheck,
                        solid = true,
                        enabled = rootAvailable == true && busyLabel == null,
                        onClick = {
                            scope.launch {
                                busyLabel = "正在启用无挂载系统服务级守护（宿主 OOM -700 + Cgroup 逃逸 + 系统级 Doze 豁免）…"
                                try {
                                    app.settings.setChrootSystemHardening(true)
                                    val msg = app.runtime.setRootSystemHardening(
                                        enabled = true,
                                        disablePhantomKiller = settings.chrootDisablePhantomKiller,
                                        startPowerGuard = settings.chrootPowerGuard,
                                    )
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("系统级加固失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton(
                            text = "刷新诊断",
                            icon = GaliaisIcons.Refresh,
                            enabled = busyLabel == null,
                            onClick = { app.runtime.refreshKeepAliveDiagnostics(activeMode) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = if (diag.ignoringBatteryOptimizations) "电池已豁免" else "电池优化豁免",
                            enabled = busyLabel == null,
                            onClick = ::launchBatteryExemption,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Hairline()

                SettingsToggleRow(
                    title = "无挂载系统服务级守护（零变砖）",
                    subtitle = "不改动 /system 分区；动态赋予宿主 SYSTEM_SERVICE 级 OOM(-700)、sys-whitelist 豁免与子进程 Cgroup 逃逸（关闭即恢复 OOM 0）",
                    checked = settings.chrootSystemHardening,
                    enabled = busyLabel == null,
                    onCheckedChange = { enabled ->
                        app.settings.setChrootSystemHardening(enabled)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (enabled) "正在开启系统服务级守护…" else "正在关闭系统服务级守护并恢复默认优先级…"
                                try {
                                    val msg = app.runtime.setRootSystemHardening(
                                        enabled = enabled,
                                        disablePhantomKiller = settings.chrootDisablePhantomKiller,
                                        startPowerGuard = settings.chrootPowerGuard,
                                    )
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("切换系统服务级守护失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Cpu,
                )
                Hairline()
                SettingsToggleRow(
                    title = "低耗能按需内核守卫",
                    subtitle = "空闲零轮询真深睡；杀后台熄屏执行任务时自动持有内核 WakeLock 并在完成后立即释放",
                    checked = settings.chrootPowerGuard,
                    enabled = busyLabel == null,
                    onCheckedChange = { enabled ->
                        app.settings.setChrootPowerGuard(enabled)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (enabled) "正在启动低耗能内核守卫…" else "正在停止内核守卫…"
                                try {
                                    app.runtime.setRootPowerGuard(enabled)
                                    app.conversations.notify(if (enabled) "低耗能内核守卫已运行" else "已停止内核守卫")
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("切换守卫失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Layers,
                )
                Hairline()
                SettingsToggleRow(
                    title = "解除 Android 12+ 幻影进程上限",
                    subtitle = "影响整机后台子进程策略，关闭后恢复修改前的设置",
                    checked = settings.chrootDisablePhantomKiller,
                    enabled = busyLabel == null,
                    onCheckedChange = { disable ->
                        app.settings.setChrootDisablePhantomKiller(disable)
                        if (rootAvailable == true) {
                            scope.launch {
                                busyLabel = if (disable) "正在解除幻影进程上限…" else "正在恢复原有策略…"
                                try {
                                    val msg = app.runtime.setPhantomKillerRoot(disable)
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("更新幻影进程策略失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Terminal,
                )
                Hairline()
                SettingsToggleRow(
                    title = if (diag.bootDirAvailable) "开机静默预热 (service.d)" else "开机自动恢复运行环境",
                    subtitle = if (diag.bootDirAvailable) {
                        if (diag.bootScriptInstalled) "已安装 /data/adb/service.d/99-solbraid-chroot.sh（开机零 WakeLock 静默就绪）"
                        else "安装 Magisk / KernelSU / APatch 开机脚本，重启手机后无需打开应用即随时秒连"
                    } else {
                        "重启手机后自动恢复 Root 保活策略并尝试拉起环境"
                    },
                    checked = if (diag.bootDirAvailable) diag.bootScriptInstalled else settings.bootAutoStartRuntime,
                    enabled = busyLabel == null && rootAvailable == true,
                    onCheckedChange = { enable ->
                        app.settings.setBootAutoStartRuntime(enable)
                        if (diag.bootDirAvailable) {
                            scope.launch {
                                busyLabel = if (enable) "正在安装开机预热脚本…" else "正在卸载开机预热脚本…"
                                try {
                                    val msg = app.runtime.setRootBootScript(enable)
                                    app.conversations.notify(msg)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("更新开机脚本失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        }
                    },
                    icon = GaliaisIcons.Server,
                )
            } else {
                // 免 Root PRoot 极限保活操作区
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val primaryText = when {
                        !diag.ignoringBatteryOptimizations -> "一键豁免系统电池优化（必选）"
                        diag.shizukuReady -> "通过 Shizuku 调整后台权限"
                        else -> "打开应用电池与后台权限设置"
                    }
                    PrimaryPillButton(
                        text = if (busyLabel != null) "正在应用…" else primaryText,
                        solid = true,
                        enabled = busyLabel == null,
                        onClick = {
                            when {
                                !diag.ignoringBatteryOptimizations -> launchBatteryExemption()
                                diag.shizukuReady -> {
                                    scope.launch {
                                        busyLabel = "正在调整本应用的电池与后台权限…"
                                        try {
                                            val msg = app.runtime.applyProotShizukuBoost()
                                            app.conversations.notify(msg)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("Shizuku 加固失败：${e.message}")
                                        } finally {
                                            busyLabel = null
                                        }
                                    }
                                }
                                else -> runCatching { context.startActivity(RuntimeKeepAliveManager.buildAppDetailsIntent(context)) }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (diag.shizukuReady && !diag.ignoringBatteryOptimizations) {
                            SecondaryPillButton(
                                text = "Shizuku 加固",
                                enabled = busyLabel == null,
                                onClick = {
                                    scope.launch {
                                        busyLabel = "正在通过 Shizuku 执行进阶加固…"
                                        try {
                                            app.conversations.notify(app.runtime.applyProotShizukuBoost())
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("Shizuku 加固失败：${e.message}")
                                        } finally {
                                            busyLabel = null
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        } else if (diag.shizukuInstalled && !diag.shizukuReady) {
                            SecondaryPillButton(
                                text = "授权 Shizuku",
                                enabled = busyLabel == null,
                                onClick = {
                                    if (!app.mobileUse.requestShizukuPermission()) {
                                        app.conversations.notify("请先在 Shizuku 中开启无线调试服务后再授权")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        SecondaryPillButton(
                            text = "复制 ADB 命令",
                            enabled = busyLabel == null,
                            onClick = { copyText("ADB 极限保活命令", RuntimeKeepAliveManager.adbShellBoostCommand(context.packageName)) },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "刷新诊断",
                            enabled = busyLabel == null,
                            onClick = { app.runtime.refreshKeepAliveDiagnostics(activeMode) },
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }

                Hairline()
                SettingsToggleRow(
                    title = "开机自动恢复/通知唤醒",
                    subtitle = "重启手机后自动尝试拉起 PRoot；若被 Android 15 限制则发静默通知一键唤醒",
                    checked = settings.bootAutoStartRuntime,
                    onCheckedChange = app.settings::setBootAutoStartRuntime,
                    icon = GaliaisIcons.Server,
                )
            }

            // 可折叠底层实时遥测与详细指引
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDetails = !showDetails }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (isProot) "查看免 Root 保活上限与 ADB 命令" else "查看守护进程、Cgroup 与内存遥测（${diag.liveCount} 通道）",
                    style = MaterialTheme.typography.labelMedium,
                    color = G.inkMuted,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                AnimatedChevron(expanded = showDetails, tint = G.inkSubtle, size = 14.dp)
            }
            AnimatedExpandable(expanded = showDetails) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    shape = D.shape(10.dp),
                    color = G.surfaceSubtle,
                ) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!isProot) {
                            val wlText = when {
                                diag.kernelWakelockHeld -> "已按需锁定（活跃通道：${diag.activeTurnChannels.ifBlank { "运行中" }}）"
                                diag.guardRunning -> "空闲真深睡（0 WakeLock / 0Hz 阻塞待命 · PID ${diag.guardPid}）"
                                else -> "守卫未运行"
                            }
                            Text("内核电源守卫：$wlText", style = MaterialTheme.typography.labelSmall, color = G.ink)
                            val hostStatus = if (!diag.systemHardeningEnabled) {
                                "已关闭（普通应用级 OOM ${diag.appOomScoreAdj}）"
                            } else if (diag.appProcessHardened) {
                                "SYSTEM_SERVICE 级已生效（PID ${diag.appPid} / OOM ${diag.appOomScoreAdj} / 零系统分区改动）"
                            } else {
                                "待加固（PID ${diag.appPid} / OOM ${diag.appOomScoreAdj}）"
                            }
                            Text("宿主系统服务态：$hostStatus", style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                            if (diag.sampleCgroup.isNotBlank()) {
                                Text("守护 Cgroup：${diag.sampleCgroup}", fontFamily = Mono, fontSize = 11.sp, color = G.inkMuted)
                            }
                            if (diag.channels.isEmpty()) {
                                Text("当前尚无运行中的 chroot 守护通道。", style = MaterialTheme.typography.labelSmall, color = G.inkSubtle)
                            } else {
                                Text(
                                    "活跃通道总内存：${String.format(Locale.US, "%.1f MB", diag.totalRssMb)}",
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    color = G.accent,
                                )
                                diag.channels.forEach { ch ->
                                    Text(
                                        "${ch.name} · PID ${ch.pid} · OOM ${ch.oomScoreAdj} · ${String.format(Locale.US, "%.1f MB", ch.rssMb)} · ${if (ch.escaped) "已逃逸" else "未逃逸"}",
                                        fontFamily = Mono,
                                        fontSize = 10.5.sp,
                                        color = G.inkMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else {
                            Text(
                                "• 空闲态已关闭全部高频轮询并自动释放 Android WakeLock/WifiLock，熄屏功耗接近待机。\n" +
                                    "• 建议在手机「最近任务」下拉锁定 Solbraid，并在系统电池设置中设为「无限制」。\n" +
                                    "• 电脑连接 USB 调试后，可执行下方命令调整本应用的电池与后台权限：",
                                style = MaterialTheme.typography.labelSmall,
                                color = G.inkMuted,
                            )
                            Text(
                                RuntimeKeepAliveManager.adbShellBoostCommand(context.packageName),
                                fontFamily = Mono,
                                fontSize = 10.5.sp,
                                lineHeight = 15.sp,
                                color = G.ink,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeepAliveStatusPills(
    diag: KeepAliveDiagnostics,
    isProot: Boolean,
    rootAvailable: Boolean,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!isProot) {
            TagPill(
                text = when {
                    !diag.systemHardeningEnabled -> "系统服务守护已关"
                    diag.appProcessHardened -> "系统服务级 (OOM ${diag.appOomScoreAdj})"
                    else -> "系统服务待加固"
                },
                fg = if (!diag.systemHardeningEnabled) G.inkMuted else if (diag.appProcessHardened) G.success else G.warning,
                bg = if (!diag.systemHardeningEnabled) G.surfaceSubtle else if (diag.appProcessHardened) G.successTint else G.warningTint,
            )
            if (diag.zeroBrickSafe) {
                TagPill(
                    text = if (diag.bootCircuitTripped) "启动熔断已保护" else "零分区改动防变砖",
                    fg = if (diag.bootCircuitTripped) G.warning else G.accent,
                    bg = if (diag.bootCircuitTripped) G.warningTint else G.accentContainer,
                )
            }
            val cgOk = diag.cgroupEscaped
            TagPill(
                text = if (diag.liveCount == 0) "Cgroup 就绪" else if (cgOk) "Cgroup 已逃逸" else "Cgroup 未逃逸",
                fg = if (cgOk) G.success else if (diag.liveCount == 0) G.inkMuted else G.warning,
                bg = if (cgOk) G.successTint else if (diag.liveCount == 0) G.surfaceSubtle else G.warningTint,
            )
            val oomOk = diag.oomProtected
            TagPill(
                text = if (diag.liveCount == 0) "OOM 待启动" else if (oomOk) "OOM -500 保护" else "OOM 未加固",
                fg = if (oomOk) G.success else if (diag.liveCount == 0) G.inkMuted else G.warning,
                bg = if (oomOk) G.successTint else if (diag.liveCount == 0) G.surfaceSubtle else G.warningTint,
            )
            TagPill(
                text = when {
                    diag.kernelWakelockHeld -> "内核锁活跃中"
                    diag.guardRunning -> "守卫深睡待命"
                    rootAvailable -> "守卫未启动"
                    else -> "需 Root 权限"
                },
                fg = if (diag.kernelWakelockHeld) G.accent else if (diag.guardRunning) G.success else G.inkMuted,
                bg = if (diag.kernelWakelockHeld) G.accentContainer else if (diag.guardRunning) G.successTint else G.surfaceSubtle,
            )
            TagPill(
                text = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) "Doze 不断网" else "Doze 未豁免",
                fg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.success else G.warning,
                bg = if (diag.dozeWhitelisted || diag.ignoringBatteryOptimizations) G.successTint else G.warningTint,
            )
            if (diag.phantomKillerExempt != null) {
                TagPill(
                    text = if (diag.phantomKillerExempt) "幻影进程已解除" else "幻影进程默认限制",
                    fg = if (diag.phantomKillerExempt) G.success else G.inkMuted,
                    bg = if (diag.phantomKillerExempt) G.successTint else G.surfaceSubtle,
                )
            }
            if (diag.bootScriptInstalled) {
                TagPill("service.d 开机预热", fg = G.accent, bg = G.accentContainer)
            }
        } else {
            TagPill(
                text = if (diag.ignoringBatteryOptimizations) "电池优化已豁免" else "受系统电池优化限制",
                fg = if (diag.ignoringBatteryOptimizations) G.success else G.warning,
                bg = if (diag.ignoringBatteryOptimizations) G.successTint else G.warningTint,
            )
            TagPill(
                text = if (diag.backgroundRestricted) "系统已限制后台" else "后台运行允许",
                fg = if (diag.backgroundRestricted) G.danger else G.success,
                bg = if (diag.backgroundRestricted) G.dangerTint else G.successTint,
            )
            TagPill("START_STICKY 自恢复", fg = G.accent, bg = G.accentContainer)
            if (diag.shizukuReady) {
                TagPill("Shizuku 已就绪", fg = G.success, bg = G.successTint)
            } else if (diag.shizukuInstalled) {
                TagPill("Shizuku 待授权", fg = G.warning, bg = G.warningTint)
            }
            if (diag.phantomKillerExempt != null) {
                TagPill(
                    text = if (diag.phantomKillerExempt) "幻影进程已解除" else "幻影进程受限",
                    fg = if (diag.phantomKillerExempt) G.success else G.warning,
                    bg = if (diag.phantomKillerExempt) G.successTint else G.warningTint,
                )
            }
            if (diag.androidWakeLockHeld || diag.wifiLockHeld) {
                TagPill("任务防休眠活跃", fg = G.accent, bg = G.accentContainer)
            } else {
                TagPill("空闲低耗能", fg = G.success, bg = G.successTint)
            }
        }
    }
}
