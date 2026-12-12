package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.engine.server.MobileServerSnapshot
import com.galiais.agent.engine.server.QuickTransferItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 移动服务器控制台（PurrCat Mobile MCP Server · LAN Web 工作台 · 局域网扫码快传）。 */
@Composable
fun MobileServerConsoleScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val servers = app.mobileServers
    val snap by servers.snapshot.collectAsState()
    val cfg by servers.aclStore.configFlow.collectAsState()
    val tokens by servers.aclStore.tokens.collectAsState()
    val auditLogs by servers.aclStore.auditLog.collectAsState()
    var activeTab by rememberSaveable { mutableIntStateOf(0) }

    SubPageScaffold(
        title = "移动服务器",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (snap.mcpRunning || snap.webRunning) {
                CompactActionButton("全部停止", danger = true, onClick = { servers.stopAll() })
            }
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "MCP 服务", 1 to "LAN 工作台", 2 to "扫码快传"),
            selected = activeTab,
            onSelect = { activeTab = it },
            compact = true,
        )
        AnimatedTabContent(
            targetState = activeTab,
            tabOrder = listOf(0, 1, 2),
            modifier = Modifier.fillMaxWidth(),
            label = "mobileServerTab",
        ) { tab ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(D.space(12.dp)),
            ) {
                when (tab) {
                    0 -> MobileMcpTabSection(app = app, snap = snap, cfg = cfg, tokens = tokens, auditLogs = auditLogs)
                    1 -> LanWebWorkbenchTabSection(app = app, snap = snap)
                    else -> QuickTransferTabSection(app = app, snap = snap)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanWebWorkbenchTabSection(app: GaliaisApplication, snap: MobileServerSnapshot) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var webPortInput by remember { mutableStateOf((if (snap.webPort > 0) snap.webPort else 18766).toString()) }
    var bindLan by remember { mutableStateOf(true) }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    CrispCard(
        background = if (snap.webRunning) G.accentContainer.copy(alpha = 0.22f) else G.surface,
        borderColor = if (snap.webRunning) G.accent.copy(alpha = 0.45f) else G.border,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TagPill(
                    text = if (snap.webRunning) "运行中 · 端口 ${snap.webPort}" else "未启动",
                    fg = if (snap.webRunning) G.success else G.inkMuted,
                    bg = if (snap.webRunning) G.successTint else G.surfaceSubtle,
                )
                if (snap.webRunning) {
                    TagPill("已配对 ${snap.devices.size} 台", fg = G.accent, bg = G.accentContainer)
                }
                Spacer(Modifier.weight(1f))
                CompactActionButton(
                    text = if (snap.webRunning) "停止" else "启动",
                    primary = !snap.webRunning,
                    danger = snap.webRunning,
                    onClick = {
                        if (snap.webRunning) {
                            app.mobileServers.stopWeb()
                        } else {
                            val p = webPortInput.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 18766
                            app.mobileServers.startWeb(port = p, bindLan = bindLan)
                        }
                    },
                )
            }
            if (!snap.webRunning) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = webPortInput,
                        onValueChange = { webPortInput = it.filter(Char::isDigit).take(5) },
                        label = { Text("Web 端口") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    SelectableChip(if (bindLan) "局域网 0.0.0.0" else "仅本机", selected = bindLan, onClick = { bindLan = !bindLan })
                }
            }
            if (snap.webRunning && snap.webUrls.isNotEmpty()) {
                val primaryUrl = snap.webUrls.first()
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("在电脑浏览器中打开", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        QrCodeImageCard(content = primaryUrl, caption = primaryUrl)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("配对码", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                            Text(snap.pairingCode.ifBlank { "------" }, style = SolTextRole.CodeDisplay.style(), fontWeight = FontWeight.Bold, color = G.accent)
                            CompactActionButton("刷新", onClick = {
                                app.mobileServers.webServer.refreshPairingCode(null)
                                app.conversations.notify("配对码已更新")
                            })
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            snap.webUrls.forEach { u ->
                                CompactActionButton("复制 $u", onClick = {
                                    scope.launch {
                                        clipboard.setClipEntry(ClipData.newPlainText("web-url", u).toClipEntry())
                                        app.conversations.notify("已复制 $u")
                                    }
                                })
                            }
                        }
                    }
                }
            }
            Text("可在浏览器中拖放上传、断点续传、批量下载 ZIP、编辑代码和预览音视频，也可同步书签或双向传送剪贴板内容。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    }

    SectionLabel("已配对浏览器设备 · ${snap.devices.size}")
    CrispCard {
        if (snap.devices.isEmpty()) {
            Text("暂无已配对的电脑浏览器会话。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                snap.devices.forEach { dev ->
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink)
                                Text("${dev.remoteIp} · 活跃 ${fmt.format(Date(dev.lastSeenAtMs))}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            }
                            CompactActionButton("踢出", danger = true, onClick = { app.mobileServers.webServer.revokeDevice(dev.id) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickTransferTabSection(app: GaliaisApplication, snap: MobileServerSnapshot) {
    val scope = rememberCoroutineScope()
    var shareText by remember { mutableStateOf("") }
    var activeShare by remember { mutableStateOf<QuickTransferItem?>(null) }
    var showScanner by remember { mutableStateOf(false) }
    var receiving by remember { mutableStateOf(false) }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("局域网扫码传输", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
            Text("在任意文件操作菜单点击「局域网扫码快传」即可生成直传二维码；也可在此快速发送文本或扫码接收其他设备分享的文件。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (!snap.webRunning) {
                PrimaryPillButton("启动局域网传输服务", onClick = { app.mobileServers.startWeb() })
            }
            GaliaisTextField(
                value = shareText,
                onValueChange = { shareText = it },
                label = { Text("要快传的文本 / 密钥 / 代码片段") },
                maxLines = 4,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton("生成文本快传码", enabled = snap.webRunning && shareText.isNotBlank(), modifier = Modifier.weight(1f), onClick = {
                    runCatching { app.mobileServers.webServer.createQuickShareText(shareText) }
                        .onSuccess { activeShare = it }
                        .onFailure { app.conversations.notify("创建快传失败：${it.message}") }
                })
                SecondaryPillButton(if (receiving) "接收中…" else "扫码接收", enabled = !receiving, onClick = { showScanner = true })
            }
        }
    }

    if (snap.quickTransfers.isNotEmpty()) {
        SectionLabel("活跃快传项目 · ${snap.quickTransfers.size}")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                snap.quickTransfers.forEach { item ->
                    Surface(
                        onClick = { activeShare = item },
                        modifier = Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = G.surfaceSubtle,
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TagPill(if (item.kind == "text") "文本" else "文件", fg = G.accent, bg = G.accentContainer)
                            Column(Modifier.weight(1f)) {
                                Text(item.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${formatFileSize(item.size)} · SHA-256 ${item.sha256.take(12)}…", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            }
                            CompactActionButton("二维码", onClick = { activeShare = item })
                        }
                    }
                }
            }
        }
    }

    activeShare?.let { item ->
        QuickTransferQrDialog(app = app, item = item, onDismiss = { activeShare = null })
    }
    if (showScanner) {
        QrScannerDialog(
            title = "扫码接收局域网快传",
            subtitle = "对准另一台 $APP_NAME 的快传二维码，下载并自动校验 SHA-256",
            onDismiss = { showScanner = false },
            onScanned = { raw ->
                showScanner = false
                receiving = true
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val dir = File(app.fileManager.physicalPathFor(FileScope.LINUX_WORKSPACE, FileScope.LINUX_WORKSPACE.defaultRoot), "quick-received").apply { mkdirs() }
                            val dest = File(dir, "transfer_${System.currentTimeMillis()}.bin")
                            app.mobileServers.webServer.receiveQuickTransferFromUrl(raw.trim(), dest)
                        }
                    }.onSuccess { res ->
                        app.conversations.notify("已接收 ${res.file.name} · ${formatFileSize(res.size)} · SHA-256 校验通过")
                    }.onFailure { err ->
                        app.conversations.notify("快传接收失败：${err.message}")
                    }
                    receiving = false
                }
            },
        )
    }
}

/** 通用局域网扫码快传 QR 展示弹窗（供服务器控制台与文件管理器共用）。 */
@Composable
fun QuickTransferQrDialog(app: GaliaisApplication, item: QuickTransferItem, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "局域网快传 · ${item.name}",
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QrCodeImageCard(content = item.url, caption = "${formatFileSize(item.size)} · 10 分钟有效")
                Text(item.url, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("SHA-256: ${item.sha256.take(24)}…", style = SolTextRole.CodeCaption.style(), color = G.accent)
            }
        },
        confirmButton = {
            CompactActionButton("复制链接", primary = true, onClick = {
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText("quick-transfer", item.url).toClipEntry())
                    app.conversations.notify("已复制快传链接")
                }
            })
        },
        dismissButton = { CompactActionButton("关闭", ghost = true, onClick = onDismiss) },
    )
}
