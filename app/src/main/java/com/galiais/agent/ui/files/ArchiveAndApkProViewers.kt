package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.ApkInspectInfo
import com.galiais.agent.engine.fs.ArchiveEngine
import com.galiais.agent.engine.fs.ArchiveExtras
import com.galiais.agent.engine.fs.ArchiveItem
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.extractArchive
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.engine.mobile.ApkInstallBackend
import com.galiais.agent.engine.mobile.ApkInstallCheckStatus
import com.galiais.agent.engine.mobile.ApkInstallPrecheck
import com.galiais.agent.engine.mobile.ApkPackageManager
import com.galiais.agent.engine.mobile.BundleInspection
import com.galiais.agent.engine.mobile.DhizukuBridge
import com.galiais.agent.engine.mobile.DhizukuStatus
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.PrimaryPillButton
import com.galiais.agent.ui.SecondaryPillButton
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

/** 升级版压缩包浏览器（ZIP CRC32 校验 · 包内编辑回写 · 包内视频流式秒播 · 7z/RAR/TAR/ZSTD 常用密码本自动尝试解压）。 */
@OptIn(ExperimentalLayoutApi::class)
private data class ArchiveEntryPreview(val path: String, val text: String, val editable: Boolean)

@Composable
internal fun ArchiveProViewer(app: GaliaisApplication, fileRef: FileRef, file: File, onExtracted: () -> Unit) {
    val scope = rememberCoroutineScope()
    val savedPasswords by app.passwordVault.passwords.collectAsState()
    val format = remember(fileRef.name) { ArchiveExtras.detectArchiveFormat(fileRef.name) }
    val isZipLike = format == "zip" || fileRef.name.lowercase().let { it.endsWith(".zip") || it.endsWith(".jar") || it.endsWith(".aar") || it.endsWith(".apk") }
    var items by remember(file) { mutableStateOf<List<ArchiveItem>>(emptyList()) }
    var truncated by remember(file) { mutableStateOf(false) }
    var editEntry by remember { mutableStateOf<ArchiveEntryPreview?>(null) }
    var streamTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showVaultDialog by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var verifyBanner by remember(file) { mutableStateOf<String?>(null) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(file) { mutableIntStateOf(0) }

    LaunchedEffect(file, reloadNonce) {
        if (isZipLike) {
            runCatching { withContext(Dispatchers.IO) { ArchiveEngine.previewZip(file) } }
                .onSuccess { items = it.items; truncated = it.truncated }
                .onFailure { error = it.message }
        }
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (isZipLike) (if (truncated) "ZIP 条目 · 前 ${items.size} 项" else "ZIP 条目 · ${items.size} 项")
                    else "压缩格式：${format?.uppercase() ?: "ARCHIVE"}",
                    style = SolTheme.typography.titleSmall, color = G.ink,
                )
                Text("密码本已存 ${savedPasswords.size} 个常用密码", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
            }
            CompactActionButton("密码本", onClick = { showVaultDialog = true })
            if (isZipLike) {
                CompactActionButton("校验CRC", onClick = {
                    scope.launch {
                        busy = true
                        runCatching { withContext(Dispatchers.IO) { ArchiveExtras.verifyZipIntegrity(file) } }
                            .onSuccess { res ->
                                verifyBanner = if (res.ok) "校验通过 · ${res.entriesChecked} 项 · ${res.elapsedMs} 毫秒"
                                else "损坏 ${res.failedEntries.size} 项 · ${res.failedEntries.take(5).joinToString()}"
                            }
                            .onFailure { error = "校验失败：${it.message}" }
                        busy = false
                    }
                })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryPillButton(if (busy) "解压中…" else "解压到同名目录", enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                scope.launch {
                    busy = true; error = null
                    runCatching {
                        val folderName = fileRef.name.substringBeforeLast('.').ifBlank { "extracted" }
                        if (isZipLike && savedPasswords.isEmpty()) {
                            val dstRef = app.fileManager.createDirectoryIn(fileRef.scope, fileRef.parentPath, folderName)
                            val count = app.fileManager.extractArchive(fileRef, dstRef.scope, dstRef.path)
                            "已解压 $count 个文件到 $folderName/"
                        } else {
                            val destDir = File(file.parentFile ?: app.filesDir, folderName).apply { mkdirs() }
                            val (code, out) = withContext(Dispatchers.IO) {
                                ArchiveExtras.tryExtractWithVault(file, destDir, app.passwordVault) { argv ->
                                    val hostRes = runCatching {
                                        val proc = ProcessBuilder(argv).directory(destDir).redirectErrorStream(true).start()
                                        val text = proc.inputStream.bufferedReader().readText()
                                        proc.waitFor() to text.trim()
                                    }.getOrNull()
                                    if (hostRes != null && hostRes.first == 0) {
                                        hostRes
                                    } else if (app.runtime.snapshot.value.ready) {
                                        runCatching {
                                            val ws = com.galiais.agent.engine.WorkspaceFiles(app.runtime, app.envSsh)
                                            val res = runBlocking { ws.exec(argv, cwd = app.settings.state.value.defaultCwd, timeoutMs = 120_000) }
                                            res.exitCode to (res.stdout + res.stderr).trim()
                                        }.getOrElse { hostRes ?: (1 to (it.message ?: "工具未安装")) }
                                    } else {
                                        hostRes ?: (1 to "宿主机未找到 ${argv.firstOrNull().orEmpty()}，请先启动 Linux 环境")
                                    }
                                }
                            }
                            check(code == 0) { out.ifBlank { "解压退出码 $code，请检查压缩包和密码" } }
                            val hitPw = app.passwordVault.lastMatchedPassword
                            "已解压到 $folderName/" + if (!hitPw.isNullOrBlank()) "，已匹配常用密码" else ""
                        }
                    }.onSuccess { msg ->
                        app.conversations.notify(msg); onExtracted()
                    }.onFailure { error = "解压失败：${it.message}" }
                    busy = false
                }
            })
        }
        verifyBanner?.let { Text(it, style = SolTextRole.CodeCaption.style(), color = if (it.startsWith("✓")) G.success else G.danger) }
        error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }

        if (!isZipLike) {
            CrispCard {
                Text("可用内置工具解压 ${format?.uppercase() ?: "此格式"} 文件，并尝试已保存的密码。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(items, key = { idx, e -> "${e.path}#$idx" }) { _, entry ->
                    val ext = entry.path.substringAfterLast('.', "").lowercase()
                    val isStreamable = !entry.isDirectory && ext in setOf("mp4", "mkv", "webm", "mov", "mp3", "m4a", "wav")
                    Surface(
                        onClick = {
                            if (entry.isDirectory) return@Surface
                            if (isStreamable) {
                                val url = app.mobileServers.mediaServer.registerZipEntry(file, entry.path, TextCodec.guessMimeType(entry.path))
                                streamTarget = entry.path.substringAfterLast('/') to url
                            } else {
                                scope.launch {
                                    runCatching {
                                        val bytes = withContext(Dispatchers.IO) { ArchiveEngine.readZipEntryBytes(file, entry.path, 512 * 1024) }
                                        val binary = TextCodec.looksBinary(bytes)
                                        val text = if (binary) "二进制文件 · ${formatFileSize(bytes.size.toLong())}"
                                            else TextCodec.decodeBytes(bytes).text
                                        ArchiveEntryPreview(entry.path, text, editable = !binary)
                                    }.onSuccess { editEntry = it }
                                        .onFailure { app.conversations.notify("读取条目失败：${it.message}") }
                                }
                            }
                        },
                        shape = D.shape(8.dp), color = G.surface, border = BorderStroke(D.hairline, G.border), modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SolIcon(if (entry.isDirectory) GaliaisIcons.Folder else GaliaisIcons.File, contentDescription = null, tint = if (entry.isDirectory) G.codex else G.inkMuted, modifier = Modifier.size(15.dp))
                            Text(entry.path, style = SolTextRole.CodeCaption.style(), color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isStreamable) TagPill("秒播", fg = G.accent, bg = G.accentContainer)
                            if (!entry.isDirectory) Text(formatFileSize(entry.size), style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }

    editEntry?.let { (entryPath, initialText, editable) ->
        var text by remember(entryPath) { mutableStateOf(initialText) }
        GaliaisAlertDialog(
            onDismissRequest = { editEntry = null },
            title = if (editable) "包内编辑 · ${entryPath.substringAfterLast('/')}" else entryPath.substringAfterLast('/'),
            text = {
                if (editable) {
                    GaliaisTextField(value = text, onValueChange = { text = it }, maxLines = 14, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                } else {
                    Text(initialText, style = SolTextRole.Code.style(), color = G.inkMuted)
                }
            },
            confirmButton = {
                if (editable) {
                    CompactActionButton("回写更新 ZIP", primary = true, onClick = {
                        val content = text
                        editEntry = null
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) { ArchiveExtras.updateZipEntry(file, entryPath, content.toByteArray(Charsets.UTF_8)) }
                            }.onSuccess { app.conversations.notify("已原子回写更新包内文件：$entryPath"); reloadNonce++ }
                                .onFailure { app.conversations.notify("回写失败：${it.message}") }
                        }
                    })
                } else {
                    CompactActionButton("关闭", primary = true, onClick = { editEntry = null })
                }
            },
            dismissButton = if (editable) ({ CompactActionButton("取消", ghost = true, onClick = { editEntry = null }) }) else null,
        )
    }

    if (showVaultDialog) {
        PasswordVaultDialog(app = app, onDismiss = { showVaultDialog = false })
    }
    streamTarget?.let { (name, url) ->
        LocalStreamMediaDialog(name = name, url = url, onDismiss = { streamTarget = null })
    }
}

@Composable
private fun PasswordVaultDialog(app: GaliaisApplication, onDismiss: () -> Unit) {
    val passwords by app.passwordVault.passwords.collectAsState()
    var input by remember { mutableStateOf("") }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "压缩包常用密码本 · ${passwords.size}",
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("解压加密包时自动按顺序尝试下列密码。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    GaliaisTextField(value = input, onValueChange = { input = it }, label = { Text("新增密码") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    CompactActionButton("添加", primary = true, enabled = input.isNotBlank(), onClick = { app.passwordVault.add(input); input = "" })
                }
                passwords.forEachIndexed { idx, pw ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${idx + 1}. $pw", style = SolTextRole.CodeCaption.style(), color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (idx > 0) CompactActionButton("↑", onClick = { app.passwordVault.move(idx, idx - 1) })
                        CompactActionButton("删", danger = true, onClick = { app.passwordVault.remove(pw) })
                    }
                }
            }
        },
        confirmButton = { CompactActionButton("完成", primary = true, onClick = onDismiss) },
    )
}

/** 升级版 APK / APKS / XAPK / APKM 分析与多后端预检安装面板（防自删原包 + 签名/降级预检 + Dhizuku 降级链）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApkBundleProViewer(app: GaliaisApplication, file: File) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apkInfo by remember(file) { mutableStateOf<ApkInspectInfo?>(null) }
    var bundleInfo by remember(file) { mutableStateOf<BundleInspection?>(null) }
    var precheck by remember(file) { mutableStateOf<ApkInstallPrecheck?>(null) }
    var dhizuku by remember(file) { mutableStateOf<DhizukuStatus?>(null) }
    var backend by remember(file) { mutableStateOf(ApkInstallBackend.AUTO) }
    var uninstallOnConflict by remember(file) { mutableStateOf(false) }
    var allowDowngrade by remember(file) { mutableStateOf(false) }
    var installing by remember(file) { mutableStateOf(false) }
    var installMsg by remember(file) { mutableStateOf<String?>(null) }

    LaunchedEffect(file) {
        withContext(Dispatchers.IO) {
            bundleInfo = runCatching { ApkPackageManager.inspectBundleArchive(file) }.getOrNull()
            precheck = runCatching { ApkPackageManager.precheckPackageFile(context, file) }.getOrNull()
            dhizuku = runCatching { DhizukuBridge.queryStatus(context) }.getOrNull()
            if (file.name.endsWith(".apk", ignoreCase = true)) {
                apkInfo = runCatching { ArchiveEngine.inspectApk(context, file) }.getOrNull()
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        precheck?.let { chk ->
            val (fg, bg) = when (chk.status) {
                ApkInstallCheckStatus.OK -> G.success to G.successTint
                ApkInstallCheckStatus.DOWNGRADE, ApkInstallCheckStatus.SIGNATURE_MISMATCH -> G.warning to G.warningTint
                else -> G.danger to G.dangerTint
            }
            CrispCard(background = bg.copy(alpha = 0.35f), borderColor = fg.copy(alpha = 0.5f)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TagPill(chk.status.name, fg = fg, bg = bg)
                        bundleInfo?.let { b ->
                            TagPill(b.format.uppercase(), fg = G.accent, bg = G.accentContainer)
                            if (chk.splitCount > 1) TagPill("${chk.splitCount} 分包", fg = G.accent, bg = G.accentContainer)
                            if (chk.obbCount > 0) TagPill("${chk.obbCount} OBB", fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                    }
                    Text(chk.label ?: apkInfo?.appLabel ?: file.name, style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink)
                    Text("${chk.packageName ?: apkInfo?.packageName ?: "未知包名"} · v${chk.candidateVersionName ?: "?"} · ${chk.candidateVersionCode ?: 0}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    if (chk.installedVersionCode != null) {
                        Text("本机已装：v${chk.installedVersionName ?: "?"} · ${chk.installedVersionCode}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    }
                    Text(chk.message, style = SolTheme.typography.bodySmall, color = fg, fontWeight = FontWeight.Medium)
                    chk.candidateSha256?.let {
                        SelectionContainer { Text("包签名 SHA-256：${it.take(32)}…", style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ApkInstallBackend.entries.forEach { b ->
                            SelectableChip(b.label, selected = backend == b, onClick = { backend = b })
                        }
                    }
                    dhizuku?.let { dz ->
                        Text("Dhizuku：${dz.summary}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (chk.status == ApkInstallCheckStatus.SIGNATURE_MISMATCH) {
                            SelectableChip("冲突先卸载再装", selected = uninstallOnConflict, onClick = { uninstallOnConflict = !uninstallOnConflict })
                        }
                        if (chk.status == ApkInstallCheckStatus.DOWNGRADE) {
                            SelectableChip("允许降级安装", selected = allowDowngrade, onClick = { allowDowngrade = !allowDowngrade })
                        }
                    }
                    PrimaryPillButton(
                        text = if (installing) "正在安装…" else "安装并保留安装包",
                        enabled = !installing,
                        onClick = {
                            scope.launch {
                                installing = true; installMsg = null
                                val res = ApkPackageManager.installPackageFile(
                                    app = app,
                                    file = file,
                                    preferredBackend = backend,
                                    uninstallFirstOnConflict = uninstallOnConflict,
                                    allowDowngrade = allowDowngrade,
                                )
                                installMsg = res.fold({ "✓ $it" }, { "✗ 安装失败：${it.message}" })
                                app.conversations.notify(installMsg!!)
                                installing = false
                            }
                        },
                    )
                    installMsg?.let { Text(it, style = SolTheme.typography.bodySmall, color = if (it.startsWith("✓")) G.success else G.danger) }
                }
            }
        }
        apkInfo?.let { apk ->
            if (apk.abis.isNotEmpty()) {
                CrispCard {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        apk.abis.forEach { TagPill(it, fg = G.accent, bg = G.accentContainer) }
                    }
                }
            }
            if (apk.permissions.isNotEmpty()) {
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("声明权限 · ${apk.permissions.size}", style = SolTheme.typography.titleSmall, color = G.ink)
                        apk.permissions.forEach { p -> Text(p, style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    }
                }
            }
        }
    }
}
