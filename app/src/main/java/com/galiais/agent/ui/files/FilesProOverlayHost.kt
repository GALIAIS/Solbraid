package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Text
import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.WorkspaceFiles
import com.galiais.agent.engine.fs.ClipboardMode
import com.galiais.agent.engine.fs.FileNode
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.FileTab
import com.galiais.agent.engine.fs.compressInPlace
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.engine.fs.pasteClipboard
import com.galiais.agent.engine.server.QuickTransferItem
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisCheckbox
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisMenuRow
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.GitOverviewSheet
import com.galiais.agent.ui.LivePreviewSheet
import com.galiais.agent.ui.QrScannerDialog
import com.galiais.agent.ui.QuickTransferQrDialog
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 统一托管文件管理器 Pro 浮层与双栏状态，避免宿主 FilesScreen 局部寄存器膨胀。 */
@Stable
internal class FilesProState {
    var dualPaneEnabled by mutableStateOf(false)
    var showRemoteVfs by mutableStateOf(false)
    var showInstalledApps by mutableStateOf(false)
    var showSyntaxManager by mutableStateOf(false)
    var showQuickReceiveScanner by mutableStateOf(false)
    var showHeaderMore by mutableStateOf(false)
    var showDiskUsage by mutableStateOf(false)
    var showGit by mutableStateOf(false)
    var showPreview by mutableStateOf(false)
    var showManualPath by mutableStateOf(false)
    var creatingFile by mutableStateOf(false)
    var creatingDir by mutableStateOf(false)
    var creatingSymlink by mutableStateOf(false)
    var renamingNode by mutableStateOf<FileNode?>(null)
    var deleteTargets by mutableStateOf<List<FileRef>?>(null)
    var compressTargets by mutableStateOf<List<FileRef>?>(null)
    var diffTargets by mutableStateOf<Pair<FileRef, FileRef>?>(null)
    var folderCompareDirs by mutableStateOf<Pair<File, File>?>(null)
    var archiveCompareRefs by mutableStateOf<Pair<FileRef, FileRef>?>(null)
    var hexCompareRefs by mutableStateOf<Pair<FileRef, FileRef>?>(null)
    var quickShareItem by mutableStateOf<QuickTransferItem?>(null)
}

@Composable
internal fun FilesProOverlayHost(
    app: GaliaisApplication,
    state: FilesProState,
    activeScope: FileScope,
    currentPath: String,
    legacyFiles: WorkspaceFiles,
    onOpenEditor: (FileRef) -> Unit,
    onReload: () -> Unit,
) {
    val fm = app.fileManager
    val scope = rememberCoroutineScope()
    val currentLocalDir = File(fm.physicalPathFor(activeScope, currentPath)).let {
        if (it.isDirectory) it else File(fm.physicalPathFor(FileScope.LINUX_WORKSPACE, FileScope.LINUX_WORKSPACE.defaultRoot))
    }

    if (state.showDiskUsage) {
        DiskUsageAnalyzerSheet(
            app = app,
            scope = activeScope,
            path = currentPath,
            onOpenDir = { sc, targetPath -> fm.navigate(sc, targetPath) },
            onDismiss = { state.showDiskUsage = false },
        )
    }
    state.diffTargets?.let { (a, b) ->
        TwoFileDiffSheet(
            app = app,
            first = a,
            second = b,
            onSwitchHexCompare = { state.hexCompareRefs = a to b },
            onDismiss = { state.diffTargets = null },
        )
    }
    if (state.showGit) {
        GitOverviewSheet(files = legacyFiles, cwd = currentPath, onNotify = app.conversations::notify, onDismiss = { state.showGit = false; onReload() })
    }
    if (state.showPreview) {
        LivePreviewSheet(app = app, onDismiss = { state.showPreview = false })
    }
    if (state.creatingFile) {
        CreateFileDialog(
            app = app,
            fileScope = activeScope,
            currentDir = currentPath,
            onCreated = { createdRef, openInEditor ->
                state.creatingFile = false
                onReload()
                app.conversations.notify("已创建文件：${createdRef.name}")
                if (openInEditor) onOpenEditor(createdRef)
            },
            onOpenExisting = { existingRef ->
                state.creatingFile = false
                onOpenEditor(existingRef)
            },
            onDismiss = { state.creatingFile = false },
        )
    }
    FilesBasicDialogsHost(app = app, state = state, activeScope = activeScope, currentPath = currentPath, onReload = onReload)

    if (state.showRemoteVfs) {
        RemoteVfsBrowserSheet(
            app = app,
            localDownloadDir = currentLocalDir,
            onDownloaded = onReload,
            onDismiss = { state.showRemoteVfs = false },
        )
    }
    if (state.showInstalledApps) {
        InstalledAppsManagerSheet(
            app = app,
            destDir = currentLocalDir,
            onExtracted = onReload,
            onDismiss = { state.showInstalledApps = false },
        )
    }
    if (state.showSyntaxManager) {
        CustomSyntaxManagerSheet(
            app = app,
            onDismiss = { state.showSyntaxManager = false },
        )
    }
    state.folderCompareDirs?.let { (left, right) ->
        FolderCompareSheet(
            app = app,
            leftDir = left,
            rightDir = right,
            onSynced = onReload,
            onDismiss = { state.folderCompareDirs = null },
        )
    }
    state.archiveCompareRefs?.let { (a, b) ->
        ArchiveCompareSheet(
            app = app,
            first = a,
            second = b,
            onDismiss = { state.archiveCompareRefs = null },
        )
    }
    state.hexCompareRefs?.let { (a, b) ->
        HexCompareSheet(
            app = app,
            first = a,
            second = b,
            onDismiss = { state.hexCompareRefs = null },
        )
    }
    state.quickShareItem?.let { item ->
        QuickTransferQrDialog(
            app = app,
            item = item,
            onDismiss = { state.quickShareItem = null },
        )
    }
    if (state.showQuickReceiveScanner) {
        QrScannerDialog(
            title = "扫码接收文件到当前目录",
            subtitle = "扫描另一台 $APP_NAME 生成的局域网快传二维码并自动校验 SHA-256",
            onDismiss = { state.showQuickReceiveScanner = false },
            onScanned = { url ->
                state.showQuickReceiveScanner = false
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            currentLocalDir.mkdirs()
                            val target = File(currentLocalDir, "received_${System.currentTimeMillis()}.bin")
                            app.mobileServers.webServer.receiveQuickTransferFromUrl(url.trim(), target)
                        }
                    }.onSuccess { res ->
                        app.conversations.notify("已接收 ${res.file.name} · ${formatFileSize(res.size)}")
                        onReload()
                    }.onFailure { err ->
                        app.conversations.notify("扫码接收失败：${err.message}")
                    }
                }
            },
        )
    }
}

/** 触发单文件局域网扫码快传（若 Web 服务未启动则自动拉起并等待端口就绪）。 */
internal suspend fun triggerQuickShareFile(
    app: GaliaisApplication,
    ref: FileRef,
    state: FilesProState,
) {
    val servers = app.mobileServers
    if (servers.webServer.port == 0) {
        servers.startWeb()
        repeat(20) {
            if (servers.webServer.port > 0) return@repeat
            delay(150)
        }
    }
    if (servers.webServer.port == 0) {
        app.conversations.notify("局域网快传服务启动超时，请在 设置 → 移动服务器 中检查")
        return
    }
    runCatching {
        withContext(Dispatchers.IO) {
            val webScope = if (ref.scope == FileScope.ANDROID_STORAGE) FileScope.ANDROID_STORAGE.id else FileScope.LINUX_WORKSPACE.id
            servers.webServer.createQuickShareFile(webScope, ref.path)
        }
    }.onSuccess { item ->
        state.quickShareItem = item
    }.onFailure { err ->
        app.conversations.notify("仅支持快传工作区或手机存储文件：${err.message}")
    }
}

/** 独立拆分的顶部更多菜单内容，防止 FilesScreen 主函数寄存器膨胀。 */
@Composable
internal fun FilesHeaderMoreMenuContent(
    showHidden: Boolean,
    runtimeReady: Boolean,
    activeScope: FileScope,
    tabsCount: Int,
    proState: FilesProState,
    onReload: () -> Unit,
    onToggleHidden: () -> Unit,
    onOpenSecondTab: () -> Unit,
    onMountSaf: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenSsh: () -> Unit,
) {
    val close = { proState.showHeaderMore = false }
    Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        GaliaisMenuRow("刷新当前目录", icon = GaliaisIcons.Refresh, onClick = { close(); onReload() })
        GaliaisMenuRow(if (showHidden) "隐藏 .点文件" else "显示 .点文件", icon = if (showHidden) GaliaisIcons.EyeOff else GaliaisIcons.Eye, onClick = { close(); onToggleHidden() })
        GaliaisMenuRow(
            title = if (proState.dualPaneEnabled) "关闭双栏分屏模式" else "双栏分屏联动模式",
            icon = GaliaisIcons.Layers,
            tintOverride = if (proState.dualPaneEnabled) G.accent else Color.Unspecified,
            onClick = {
                close()
                if (!proState.dualPaneEnabled && tabsCount < 2) onOpenSecondTab()
                proState.dualPaneEnabled = !proState.dualPaneEnabled
            },
        )
        GaliaisMenuRow("远程存储 · WebDAV、S3、FTP", icon = GaliaisIcons.Globe, onClick = { close(); proState.showRemoteVfs = true })
        GaliaisMenuRow("应用管理与 APK 提取", icon = GaliaisIcons.Smartphone, onClick = { close(); proState.showInstalledApps = true })
        GaliaisMenuRow("局域网扫码接收文件", icon = GaliaisIcons.QrCode, onClick = { close(); proState.showQuickReceiveScanner = true })
        GaliaisMenuRow("JSON 语法扩展", icon = GaliaisIcons.Code, onClick = { close(); proState.showSyntaxManager = true })
        GaliaisMenuRow("磁盘空间占用分析", icon = GaliaisIcons.BarChart, onClick = { close(); proState.showDiskUsage = true })
        GaliaisMenuRow("挂载外部目录", icon = GaliaisIcons.FolderSearch, onClick = { close(); onMountSaf() })
        if (runtimeReady && activeScope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) {
            GaliaisMenuRow("在此打开终端", icon = GaliaisIcons.Terminal, onClick = { close(); onOpenTerminal() })
            GaliaisMenuRow("Git 改动与提交", icon = GaliaisIcons.GitBranch, onClick = { close(); proState.showGit = true })
        }
        GaliaisMenuRow("SSH 远程主机", icon = GaliaisIcons.Server, onClick = { close(); onOpenSsh() })
        if (runtimeReady) {
            GaliaisMenuRow("实时 Web 预览", icon = GaliaisIcons.Globe, onClick = { close(); proState.showPreview = true })
        }
    }
}

@Composable
private fun FilesBasicDialogsHost(
    app: GaliaisApplication,
    state: FilesProState,
    activeScope: FileScope,
    currentPath: String,
    onReload: () -> Unit,
) {
    val fm = app.fileManager
    val scope = rememberCoroutineScope()
    if (state.creatingDir) {
        ProSingleInputDialog("新建文件夹", "文件夹名或相对路径", confirmLabel = "创建", onConfirm = { name ->
            scope.launch {
                runCatching { fm.createDirectoryIn(activeScope, currentPath, name) }
                    .onSuccess { app.conversations.notify("已创建目录：$name"); onReload() }
                    .onFailure { app.conversations.notify("创建失败：${it.message}") }
            }
        }) { state.creatingDir = false }
    }
    if (state.creatingSymlink) {
        var linkName by remember { mutableStateOf("") }
        var targetPath by remember { mutableStateOf("") }
        GaliaisAlertDialog(
            onDismissRequest = { state.creatingSymlink = false },
            title = "创建符号链接",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = linkName, onValueChange = { linkName = it }, label = { Text("链接名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                    GaliaisTextField(value = targetPath, onValueChange = { targetPath = it }, label = { Text("指向目标路径") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                CompactActionButton(text = "创建", primary = true, enabled = linkName.isNotBlank() && targetPath.isNotBlank(), onClick = {
                    val ln = linkName.trim(); val tg = targetPath.trim(); state.creatingSymlink = false
                    scope.launch {
                        runCatching { fm.createSymlink(activeScope, currentPath, ln, tg) }
                            .onSuccess { app.conversations.notify("已创建软链接：$ln"); onReload() }
                            .onFailure { app.conversations.notify("创建软链接失败：${it.message}") }
                    }
                })
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { state.creatingSymlink = false }) },
        )
    }
    state.renamingNode?.let { node ->
        ProSingleInputDialog("重命名", "新名称", initialValue = node.name, onConfirm = { next ->
            scope.launch {
                runCatching { fm.rename(node.ref, next) }
                    .onSuccess { app.conversations.notify("已重命名为 $next"); onReload() }
                    .onFailure { app.conversations.notify("重命名失败：${it.message}") }
            }
        }) { state.renamingNode = null }
    }
    state.deleteTargets?.let { refs ->
        val canTrash = refs.all(fm::supportsTrash)
        var moveToTrash by remember(refs) { mutableStateOf(canTrash) }
        GaliaisAlertDialog(
            onDismissRequest = { state.deleteTargets = null },
            title = "确认删除 · ${refs.size} 项",
            titleColor = G.danger,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (refs.size == 1) "即将删除「${refs.first().name}」。" else "将删除选中的 ${refs.size} 项及其目录内容。", style = SolTheme.typography.bodySmall, color = G.ink)
                    if (canTrash) {
                        Row(Modifier.fillMaxWidth().clickable { moveToTrash = !moveToTrash }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GaliaisCheckbox(moveToTrash)
                            Text("移入回收站，可在书签中恢复", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        }
                    } else {
                        Text("此位置不支持回收站，删除后无法恢复。", style = SolTheme.typography.labelSmall, color = G.danger)
                    }
                }
            },
            confirmButton = {
                CompactActionButton(text = if (moveToTrash) "移入回收站" else "永久删除", danger = true, onClick = {
                    val toDelete = refs; val trash = moveToTrash; state.deleteTargets = null
                    scope.launch {
                        var ok = 0; var lastErr: String? = null
                        toDelete.forEach { r -> runCatching { fm.delete(r, moveToTrash = trash) }.onSuccess { ok++ }.onFailure { lastErr = it.message } }
                        if (lastErr != null) app.conversations.notify("已删除 $ok 项，失败：$lastErr")
                        else app.conversations.notify(if (trash) "已移入回收站 · $ok 项" else "已永久删除 $ok 项")
                        onReload()
                    }
                })
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { state.deleteTargets = null }) },
        )
    }
    state.compressTargets?.let { refs ->
        val defaultName = if (refs.size == 1) "${refs.first().name}.zip" else "archive.zip"
        ProSingleInputDialog("压缩为 ZIP", "压缩包文件名", initialValue = defaultName, confirmLabel = "开始压缩", onConfirm = { zipName ->
            scope.launch {
                runCatching { fm.compressInPlace(refs, activeScope, currentPath, zipName) }
                    .onSuccess { created -> app.conversations.notify("已压缩为：${created.name}"); onReload() }
                    .onFailure { app.conversations.notify("压缩失败：${it.message}") }
            }
        }) { state.compressTargets = null }
    }
    if (state.showManualPath) {
        ProSingleInputDialog("跳转到指定路径", "输入 ${activeScope.shortLabel} 中的绝对路径", initialValue = currentPath, confirmLabel = "前往", onConfirm = { target ->
            fm.navigate(activeScope, target)
        }) { state.showManualPath = false }
    }
}

@Composable
private fun ProSingleInputDialog(
    title: String,
    label: String,
    initialValue: String = "",
    confirmLabel: String = "确定",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(initialValue) }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        text = {
            GaliaisTextField(value = value, onValueChange = { value = it }, label = { Text(label) }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth().imePadding())
        },
        confirmButton = { CompactActionButton(text = confirmLabel, primary = true, enabled = value.isNotBlank(), onClick = { val v = value.trim(); onDismiss(); onConfirm(v) }) },
        dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = onDismiss) },
    )
}

/** 独立拆分的双栏联动宿主机（与 FilesScreen 解耦局部寄存器）。 */
@Composable
internal fun FilesDualPaneDock(
    app: GaliaisApplication,
    proState: FilesProState,
    tabs: List<FileTab>,
    activeTabId: String,
    activeScope: FileScope,
    path: String,
    selectedPaths: Set<String>,
    visibleEntries: List<FileNode>,
    reloadKey: Int,
    onClearSelection: () -> Unit,
    onReload: () -> Unit,
) {
    if (!proState.dualPaneEnabled) return
    val peerTab = tabs.firstOrNull { it.id != activeTabId } ?: return
    val fm = app.fileManager
    val scope = rememberCoroutineScope()
    DualPaneSecondaryStrip(
        app = app,
        peerTab = peerTab,
        selectedCount = selectedPaths.size,
        reloadKey = reloadKey,
        onFocusPeer = { fm.selectTab(peerTab.id) },
        onSyncPeerToCurrent = {
            fm.selectTab(peerTab.id)
            fm.navigate(activeScope, path)
            fm.selectTab(activeTabId)
            app.conversations.notify("已将对侧窗口同步至当前目录")
        },
        onCopyToPeer = {
            val refs = visibleEntries.filter { it.path in selectedPaths }.map { it.ref }
            onClearSelection()
            if (refs.isNotEmpty()) {
                fm.setClipboard(ClipboardMode.COPY, refs)
                scope.launch {
                    runCatching { fm.pasteClipboard(peerTab.scope, peerTab.path) }
                        .onSuccess { n -> app.conversations.notify("已复制 $n 项到对侧窗口"); onReload() }
                        .onFailure { app.conversations.notify("跨栏复制失败：${it.message}") }
                }
            }
        },
        onMoveToPeer = {
            val refs = visibleEntries.filter { it.path in selectedPaths }.map { it.ref }
            onClearSelection()
            if (refs.isNotEmpty()) {
                fm.setClipboard(ClipboardMode.CUT, refs)
                scope.launch {
                    runCatching { fm.pasteClipboard(peerTab.scope, peerTab.path) }
                        .onSuccess { n -> app.conversations.notify("已移动 $n 项到对侧窗口"); onReload() }
                        .onFailure { app.conversations.notify("跨栏移动失败：${it.message}") }
                }
            }
        },
        onComparePanes = {
            val left = File(fm.physicalPathFor(activeScope, path))
            val right = File(fm.physicalPathFor(peerTab.scope, peerTab.path))
            if (left.isDirectory && right.isDirectory) proState.folderCompareDirs = left to right
            else app.conversations.notify("双栏对比需要两侧均为本地目录")
        },
        onNavigatePeer = { targetPath ->
            fm.selectTab(peerTab.id)
            fm.navigate(peerTab.scope, targetPath)
            fm.selectTab(activeTabId)
        },
        onCloseDualPane = { proState.dualPaneEnabled = false },
    )
}

internal fun dispatchSelectedDiff(
    app: GaliaisApplication,
    selectedNodes: List<FileNode>,
    proState: FilesProState,
    onTextDiff: (Pair<FileRef, FileRef>) -> Unit,
) {
    val files = selectedNodes.filter { !it.isDirectory }.map { it.ref }
    val dirs = selectedNodes.filter { it.isDirectory }.map { it.ref }
    if (dirs.size == 2 && files.isEmpty()) {
        val l = File(app.fileManager.physicalPathFor(dirs[0].scope, dirs[0].path))
        val r = File(app.fileManager.physicalPathFor(dirs[1].scope, dirs[1].path))
        if (l.isDirectory && r.isDirectory) proState.folderCompareDirs = l to r
        else app.conversations.notify("文件夹对比仅支持本地目录")
    } else if (files.size == 2) {
        val archiveExts = setOf("zip", "apk", "apks", "xapk", "jar", "aar")
        val e1 = files[0].name.substringAfterLast('.', "").lowercase()
        val e2 = files[1].name.substringAfterLast('.', "").lowercase()
        if (e1 in archiveExts && e2 in archiveExts) proState.archiveCompareRefs = files[0] to files[1]
        else onTextDiff(files[0] to files[1])
    }
}
