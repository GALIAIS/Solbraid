package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisMenuRow
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.MenuDivider
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.launch

/** 封装编辑器 Pro 功能状态，减少外层 Composable lambda 捕获寄存器数。 */
@Stable
internal class EditorProUiState {
    var showInvisibleChars by mutableStateOf(true)
    var showIndentGuides by mutableStateOf(true)
    var showRegexExtract by mutableStateOf(false)
}

internal fun Modifier.editorIndentGuides(
    enabled: Boolean,
    wordWrap: Boolean,
    fontSize: TextUnit,
    tabSize: Int,
    guideColor: Color,
): Modifier = drawBehind {
    if (enabled && !wordWrap) {
        val startPad = 10.dp.toPx()
        val approxCharPx = fontSize.toPx() * 0.6f
        val stepPx = approxCharPx * tabSize.coerceIn(2, 8)
        if (stepPx > 4f) {
            for (lvl in 1..8) {
                val x = startPad + stepPx * lvl
                if (x >= size.width) break
                drawLine(
                    color = guideColor,
                    start = Offset(x, 12.dp.toPx()),
                    end = Offset(x, (size.height - 48.dp.toPx()).coerceAtLeast(12.dp.toPx())),
                    strokeWidth = 1f,
                )
            }
        }
    }
}

@Composable
internal fun EditorProTopStrips(
    fileRef: FileRef,
    largeFileMode: Boolean,
    field: TextFieldValue,
    proState: EditorProUiState,
    onSwitchFile: ((FileRef) -> Unit)?,
    onApplyEdit: (TextFieldValue) -> Unit,
    onNotify: (String) -> Unit,
) {
    if (onSwitchFile != null) {
        KeptEditorFilesBar(currentRef = fileRef, onSwitchFile = onSwitchFile)
    }
    if (!largeFileMode && proState.showInvisibleChars && field.text.length <= 200_000) {
        val invisibleCounts = remember(field.text) { detectInvisibleUnicodeCounts(field.text) }
        if (invisibleCounts.isNotEmpty()) {
            InvisibleUnicodeBanner(
                counts = invisibleCounts,
                onStripAll = {
                    val cleaned = stripInvisibleUnicodeChars(field.text)
                    onApplyEdit(TextFieldValue(cleaned, TextRange(field.selection.start.coerceAtMost(cleaned.length))))
                    onNotify("已清理不可见 Unicode 特殊字符")
                },
                onDismiss = { proState.showInvisibleChars = false },
            )
        }
    }
}

/** 顶部「保留在编辑器」多文件快速切换条。 */
@Composable
internal fun KeptEditorFilesBar(
    currentRef: FileRef,
    onSwitchFile: (FileRef) -> Unit,
) {
    val kept by KeptEditorFilesPool.files.collectAsState()
    if (kept.isEmpty()) return
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(kept, key = { "${it.scope.id}:${it.path}" }) { ref ->
            val active = ref == currentRef
            Surface(
                shape = CircleShape,
                color = if (active) G.accentContainer else G.surfaceSubtle,
                border = BorderStroke(D.hairline, if (active) G.accent.copy(alpha = 0.55f) else G.border),
            ) {
                Row(
                    modifier = Modifier.padding(start = 4.dp, end = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = ref.name,
                        style = SolTextRole.CodeCaption.style(),
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) G.accent else G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.selectable(selected = active, role = Role.Tab) { if (!active) onSwitchFile(ref) }
                            .padding(horizontal = 8.dp, vertical = 14.dp),
                    )
                    SolIconButton(
                        GaliaisIcons.Close, "移出保留 " + ref.name, onClick = { KeptEditorFilesPool.unpin(ref) }, size = SolSize.Xs,
                    )
                }
            }
        }
    }
}

/** 不可见 Unicode 特殊字符检出横幅（零宽空格/NBSP/方向控制符一键清理）。 */
@Composable
internal fun InvisibleUnicodeBanner(
    counts: Map<String, Int>,
    onStripAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (counts.isEmpty()) return
    val summary = remember(counts) {
        counts.entries.take(5).joinToString(" · ") { "${it.key}×${it.value}" }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
        shape = D.shape(9.dp),
        color = G.warningTint,
        border = BorderStroke(D.hairline, G.warning.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "不可见字符：$summary",
                style = SolTextRole.CodeCaption.style(),
                color = G.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TagPill("全部清理", fg = G.warning, bg = G.surface, border = G.warning.copy(alpha = 0.4f), onClick = onStripAll)
            SolIconButton(GaliaisIcons.Close, "关闭提示", onClick = onDismiss, size = SolSize.Xs)
        }
    }
}

/** 编辑器扩展菜单区块（行操作 / 括号跳转 / 正则提取 / 不可见字符 / 保留标签）。 */
@Composable
internal fun EditorProMenuItems(
    fileRef: FileRef,
    lang: String?,
    field: TextFieldValue,
    showInvisibleChars: Boolean,
    showIndentGuides: Boolean,
    onToggleInvisible: () -> Unit,
    onToggleIndentGuides: () -> Unit,
    onApplyEdit: (TextFieldValue) -> Unit,
    onOpenRegexExtract: () -> Unit,
    onNotify: (String) -> Unit,
    onCloseMenu: () -> Unit,
) {
    val isPinned = KeptEditorFilesPool.isPinned(fileRef)
    MenuDivider()
    GaliaisMenuRow(
        title = if (isPinned) "取消保留在编辑器" else "保留在编辑器中",
        icon = GaliaisIcons.BookOpen,
        tintOverride = if (isPinned) G.accent else Color.Unspecified,
        onClick = {
            onCloseMenu()
            if (isPinned) {
                KeptEditorFilesPool.unpin(fileRef)
                onNotify("已移出编辑器保留池")
            } else {
                KeptEditorFilesPool.pin(fileRef)
                onNotify("已保留 ${fileRef.name}，可在顶部快速切换")
            }
        },
    )
    GaliaisMenuRow(
        title = if (showInvisibleChars) "关闭不可见 Unicode 标记" else "高亮不可见 Unicode 字符",
        icon = GaliaisIcons.Sparkles,
        onClick = { onCloseMenu(); onToggleInvisible() },
    )
    GaliaisMenuRow(
        title = if (showIndentGuides) "隐藏缩进参考线" else "显示缩进参考线",
        icon = GaliaisIcons.ListCheck,
        onClick = { onCloseMenu(); onToggleIndentGuides() },
    )
    GaliaisMenuRow("复制当前行", icon = GaliaisIcons.Copy, onClick = {
        onCloseMenu()
        onApplyEdit(duplicateCurrentLine(field))
    })
    GaliaisMenuRow("删除当前行", icon = GaliaisIcons.Trash, onClick = {
        onCloseMenu()
        onApplyEdit(deleteCurrentLine(field))
    })
    GaliaisMenuRow("清空当前行", icon = GaliaisIcons.Close, onClick = {
        onCloseMenu()
        onApplyEdit(clearCurrentLine(field))
    })
    GaliaisMenuRow("选区/当前行转大写", icon = GaliaisIcons.FontSize, onClick = {
        onCloseMenu()
        onApplyEdit(transformSelectionCase(field, upper = true))
    })
    GaliaisMenuRow("选区/当前行转小写", icon = GaliaisIcons.FontSize, onClick = {
        onCloseMenu()
        onApplyEdit(transformSelectionCase(field, upper = false))
    })
    GaliaisMenuRow("跳转至匹配括号", icon = GaliaisIcons.Code, onClick = {
        onCloseMenu()
        val matchIdx = findMatchingBracketIndex(field.text, field.selection.start)
        if (matchIdx != null) {
            onApplyEdit(field.copy(selection = androidx.compose.ui.text.TextRange(matchIdx)))
        } else {
            onNotify("光标附近未找到可配对括号")
        }
    })
    if (lang == "json" || lang == "xml") {
        GaliaisMenuRow("压缩 ${lang.uppercase()} 代码", icon = GaliaisIcons.Code, onClick = {
            onCloseMenu()
            val minified = minifyJsonOrXml(field.text, lang)
            if (minified != null) {
                onApplyEdit(TextFieldValue(minified))
                onNotify("已完成代码压缩")
            } else {
                onNotify("语法无效，无法压缩")
            }
        })
    }
    GaliaisMenuRow("正则模板批量提取", icon = GaliaisIcons.Search, tintOverride = G.accent, onClick = {
        onCloseMenu()
        onOpenRegexExtract()
    })
}

/** 正则表达式结果批量提取弹窗（支持 $0/$1 模板拼接、复制或替换全文）。 */
@Composable
internal fun RegexExtractDialog(
    sourceText: String,
    initialPattern: String,
    onNotify: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var pattern by remember { mutableStateOf(initialPattern) }
    var template by remember { mutableStateOf("\$0\\n") }
    var caseSensitive by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf("") }
    var matchCount by remember { mutableStateOf(0) }
    var err by remember { mutableStateOf<String?>(null) }

    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "正则批量提取",
        scrollable = false,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("匹配正则") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = template,
                    onValueChange = { template = it },
                    label = { Text("提取模板 · \$0 表示完整匹配，\$1 表示第一组，支持 \\n 和 \\t") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableChip("区分大小写", selected = caseSensitive, onClick = { caseSensitive = !caseSensitive })
                    CompactActionButton(
                        text = "执行提取",
                        primary = true,
                        enabled = pattern.isNotEmpty(),
                        onClick = {
                            runCatching { extractRegexMatches(sourceText, pattern, template, caseSensitive) }
                                .onSuccess { (cnt, out) ->
                                    matchCount = cnt
                                    resultText = out
                                    err = null
                                }
                                .onFailure { err = "正则错误：${it.message}" }
                        },
                    )
                }
                err?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }
                if (matchCount > 0 || resultText.isNotEmpty()) {
                    Text("已提取 $matchCount 条结果：", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    Surface(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 220.dp),
                        shape = D.codeShape,
                        color = G.codeBg,
                        border = BorderStroke(D.hairline, G.codeBorder),
                    ) {
                        SelectionContainer {
                            Text(
                                text = resultText.take(30_000),
                                style = SolTextRole.CodeCaption.style(),
                                color = G.codeInk,
                                modifier = Modifier.verticalScroll(rememberScrollState()).padding(8.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (resultText.isNotEmpty()) {
                    CompactActionButton(text = "复制结果", primary = true, onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("regex_extract", resultText).toClipEntry())
                            onNotify("已复制 $matchCount 条提取结果")
                        }
                    })
                }
                CompactActionButton(text = "关闭", onClick = onDismiss)
            }
        },
    )
}
