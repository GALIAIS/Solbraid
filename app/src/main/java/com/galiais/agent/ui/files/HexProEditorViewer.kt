package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.ExtendedHashes
import com.galiais.agent.engine.fs.FolderCompareEngine
import com.galiais.agent.engine.fs.HexDataInspection
import com.galiais.agent.engine.fs.HexEditorEngine
import com.galiais.agent.engine.fs.HexSearchHit
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.SecondaryPillButton
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 升级版十六进制编辑器（扩展校验和/CRC32/哈希验证 · Hex 字节搜索 · 偏移跳转 · 数据类型解析 · 带备份补丁编辑）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HexProEditorViewer(app: GaliaisApplication, file: File, writable: Boolean) {
    val scope = rememberCoroutineScope()
    var pageOffset by remember(file) { mutableLongStateOf(0L) }
    var reloadNonce by remember(file) { mutableIntStateOf(0) }
    var hexData by remember(file) { mutableStateOf(ByteArray(0)) }
    var totalBytes by remember(file) { mutableLongStateOf(file.length()) }
    var magicDesc by remember(file) { mutableStateOf("") }
    var hashes by remember(file) { mutableStateOf<ExtendedHashes?>(null) }
    var hashing by remember { mutableStateOf(false) }
    var expectedHash by remember(file) { mutableStateOf("") }
    var searchHexInput by remember(file) { mutableStateOf("") }
    var searchHits by remember(file) { mutableStateOf<List<HexSearchHit>>(emptyList()) }
    var jumpOffsetInput by remember(file) { mutableStateOf("") }
    var inspectTarget by remember { mutableStateOf<Pair<Long, HexDataInspection>?>(null) }

    LaunchedEffect(file, pageOffset, reloadNonce) {
        val (chunk, total) = withContext(Dispatchers.IO) { TextCodec.readHexPage(file, pageOffset, 2048) }
        hexData = chunk; totalBytes = total
        if (pageOffset == 0L) magicDesc = TextCodec.detectMagicDescription(chunk)
    }

    val hexRows = remember(hexData, pageOffset) {
        val out = ArrayList<Pair<Long, String>>((hexData.size + 15) / 16)
        var off = 0
        while (off < hexData.size) {
            val sb = StringBuilder()
            sb.append("%08X  ".format(pageOffset + off))
            for (i in 0 until 16) {
                if (off + i < hexData.size) sb.append("%02X ".format(hexData[off + i].toInt() and 0xFF))
                else sb.append("   ")
                if (i == 7) sb.append(' ')
            }
            sb.append(" |")
            for (i in 0 until 16) {
                if (off + i < hexData.size) {
                    val b = hexData[off + i].toInt() and 0xFF
                    sb.append(if (b in 32..126) b.toChar() else '.')
                }
            }
            sb.append('|')
            out += (pageOffset + off) to sb.toString()
            off += 16
        }
        out
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CrispCard(padding = PaddingValues(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(magicDesc.ifBlank { "二进制文件" }, style = SolTheme.typography.titleSmall, color = G.ink)
                    Text("${formatFileSize(totalBytes)} · $totalBytes B", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
                SecondaryPillButton(if (hashing) "计算中…" else "校验和+CRC32", enabled = !hashing, onClick = {
                    scope.launch {
                        hashing = true
                        hashes = runCatching { withContext(Dispatchers.IO) { FolderCompareEngine.computeExtendedHashes(file) } }.getOrNull()
                        hashing = false
                    }
                })
            }
            hashes?.let { h ->
                Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("CRC32:  ${h.crc32}   MD5: ${h.md5}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            Text("SHA1:   ${h.sha1}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            Text("SHA256: ${h.sha256}", style = SolTextRole.CodeCaption.style(), color = G.ink)
                        }
                    }
                    GaliaisTextField(
                        value = expectedHash,
                        onValueChange = { expectedHash = it },
                        label = { Text("粘贴校验值自动比对") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (expectedHash.isNotBlank()) {
                        val (matched, desc) = FolderCompareEngine.verifyHashMatch(h, expectedHash)
                        Text(if (matched) "✓ 校验通过 · $desc" else "✗ 不匹配 · $desc", style = SolTextRole.CodeCaption.style(), color = if (matched) G.success else G.danger)
                    }
                }
            }
        }

        // Hex 字节搜索与偏移跳转
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(
                value = searchHexInput,
                onValueChange = { searchHexInput = it },
                label = { Text("查找十六进制，如 7F 45 4C 46") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.weight(1f),
            )
            CompactActionButton("搜索", primary = true, enabled = searchHexInput.isNotBlank(), onClick = {
                scope.launch {
                    runCatching {
                        val pat = HexEditorEngine.parseHexString(searchHexInput)
                        withContext(Dispatchers.IO) { HexEditorEngine.searchHexPattern(file, pat, maxHits = 80) }
                    }.onSuccess { hits ->
                        searchHits = hits
                        if (hits.isEmpty()) app.conversations.notify("未找到匹配的字节序列")
                        else {
                            pageOffset = (hits.first().offset / 16L) * 16L
                            app.conversations.notify("找到 ${hits.size} 处匹配")
                        }
                    }.onFailure { app.conversations.notify("无效 Hex：${it.message}") }
                }
            })
            GaliaisTextField(
                value = jumpOffsetInput,
                onValueChange = { jumpOffsetInput = it },
                label = { Text("跳偏移") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.weight(0.55f),
            )
            CompactActionButton("跳", onClick = {
                val raw = jumpOffsetInput.trim()
                val parsed = if (raw.startsWith("0x", true)) raw.drop(2).toLongOrNull(16) else raw.toLongOrNull(16) ?: raw.toLongOrNull()
                if (parsed != null && parsed in 0L until totalBytes.coerceAtLeast(1L)) {
                    pageOffset = (parsed / 16L) * 16L
                } else {
                    app.conversations.notify("无效偏移地址")
                }
            })
        }

        if (searchHits.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                searchHits.take(10).forEach { hit ->
                    TagPill("0x%X".format(hit.offset), fg = G.accent, bg = G.accentContainer, onClick = {
                        pageOffset = (hit.offset / 16L) * 16L
                    })
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("偏移 0x%X / 0x%X · ".format(pageOffset, totalBytes) + if (writable) "解析 / 补丁" else "只读 · 可另存为", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, modifier = Modifier.weight(1f))
            TagPill("上一页", fg = G.ink, bg = G.surfaceSubtle, onClick = if (pageOffset > 0L) ({ pageOffset = (pageOffset - 2048L).coerceAtLeast(0L) }) else null)
            TagPill("下一页", fg = G.ink, bg = G.surfaceSubtle, onClick = if (pageOffset + 2048L < totalBytes) ({ pageOffset += 2048L }) else null)
        }

        Surface(Modifier.weight(1f).fillMaxWidth(), shape = D.codeShape, color = G.codeBg, border = BorderStroke(D.borderWidth, G.codeBorder)) {
            LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(10.dp)) {
                items(hexRows.size, key = { it }) { idx ->
                    val (rowOff, line) = hexRows[idx]
                    Text(
                        text = line,
                        style = SolTextRole.CodeCaption.style(),
                        lineHeight = 17.sp,
                        color = G.codeInk,
                        modifier = Modifier.clickable {
                            val rel = (rowOff - pageOffset).toInt()
                            if (rel in hexData.indices) {
                                inspectTarget = rowOff to HexEditorEngine.inspectBytesAt(hexData, rel)
                            }
                        },
                    )
                }
            }
        }
    }

    inspectTarget?.let { (off, info) ->
        var patchInput by remember(off) { mutableStateOf("") }
        GaliaisAlertDialog(
            onDismissRequest = { inspectTarget = null },
            title = "字节解析与补丁 · 0x%08X".format(off),
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Int8: ${info.int8} · UInt8: ${info.uint8} · 0x%02X".format(info.uint8), style = SolTextRole.CodeCaption.style(), color = G.ink)
                    info.int16Le?.let { Text("Int16 LE: $it · BE: ${info.int16Be}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    info.int32Le?.let { Text("Int32 LE: $it · BE: ${info.int32Be}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    info.int64Le?.let { Text("Int64 LE: $it", style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    info.float32Le?.let { Text("Float32: $it · Float64: ${info.float64Le}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted) }
                    Text("UTF-8: ${info.utf8Preview.take(24)}", style = SolTextRole.CodeCaption.style(), color = G.accent)
                    GaliaisTextField(
                        value = patchInput,
                        onValueChange = { patchInput = it },
                        label = { Text("写入十六进制字节并生成 .bak 备份") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                if (writable) CompactActionButton("写入补丁", primary = true, enabled = patchInput.isNotBlank(), onClick = {
                    val raw = patchInput
                    inspectTarget = null
                    scope.launch {
                        runCatching {
                            val bytes = HexEditorEngine.parseHexString(raw)
                            withContext(Dispatchers.IO) { HexEditorEngine.patchBytes(file, off, bytes, createBackup = true) }
                            bytes.size
                        }.onSuccess { n ->
                            app.conversations.notify("已在 0x%X 写入 $n 字节，原文件已备份为 .bak".format(off))
                            reloadNonce++
                        }.onFailure { app.conversations.notify("补丁写入失败：${it.message}") }
                    }
                })
            },
            dismissButton = { CompactActionButton("关闭", ghost = true, onClick = { inspectTarget = null }) },
        )
    }
}
