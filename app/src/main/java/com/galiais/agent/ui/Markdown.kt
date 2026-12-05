package com.galiais.agent.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.MessageSegment
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.splitMessageSegments
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image as MdImage
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

private val markdownParsers = ThreadLocal.withInitial {
    Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create())).build()
}
private val parser: Parser get() = markdownParsers.get()!!

/** Local Markdown links are routed by the chat screen to the file browser. */
val LocalFileLinkHandler = staticCompositionLocalOf<((path: String, lineSpec: String?) -> Unit)?> { null }

/** 识别 GFM 任务列表项前缀 `[ ] ` / `[x] ` / `[X] `，返回 `(checked, prefixLength)`。 */
internal fun extractTaskListMarker(item: ListItem): Pair<Boolean, Int>? {
    val para = item.firstChild as? Paragraph ?: return null
    val firstText = para.firstChild as? org.commonmark.node.Text ?: return null
    val lit = firstText.literal ?: return null
    return when {
        lit.startsWith("[ ] ") -> false to 4
        lit.startsWith("[x] ", ignoreCase = true) -> true to 4
        lit == "[ ]" -> false to 3
        lit.equals("[x]", ignoreCase = true) -> true to 3
        else -> null
    }
}

private fun Node.children(): List<Node> = generateSequence(firstChild) { it.next }.toList()

private val displayMathBlockRe = Regex("""\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\]""")
private val calloutHeaderRe = Regex("""^\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]\s*(.*)""", RegexOption.IGNORE_CASE)
private val parsedMarkdownDocCache = LinkedHashMap<String, Node>(128, 0.75f, true)
private var parsedMarkdownCacheChars = 0

internal fun peekParsedMarkdownCache(markdown: String): Node? {
    if (markdown.length > 64_000) return null
    return synchronized(parsedMarkdownDocCache) { parsedMarkdownDocCache[markdown] }
}

private fun parseMarkdownCached(markdown: String, streaming: Boolean): Node {
    if (streaming || markdown.length > 64_000) return parser.parse(markdown)
    val key = markdown
    synchronized(parsedMarkdownDocCache) {
        parsedMarkdownDocCache[key]?.let { return it }
    }
    val doc = parser.parse(markdown)
    synchronized(parsedMarkdownDocCache) {
        if (parsedMarkdownDocCache.put(key, doc) == null) parsedMarkdownCacheChars += key.length
        while (parsedMarkdownDocCache.size > 256 || parsedMarkdownCacheChars > 2 * 1024 * 1024) {
            val oldest = parsedMarkdownDocCache.entries.iterator()
            parsedMarkdownCacheChars -= oldest.next().key.length
            oldest.remove()
        }
    }
    return doc
}

@Composable
private fun OptionalSelectionContainer(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (enabled) SelectionContainer(modifier = modifier, content = content) else content()
}

/** Compose 原生 Markdown 渲染：支持块级增量冻结、流式未闭合语法修复、6 种流式输出动效、标题、列表、Callout 引用、语法高亮代码块、表格、Diff、可排序 CSV、行内/块级数学公式及离线交互可视化组件。 */
@Composable
fun Markdown(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    streamStyleOverride: String? = null,
) {
    var selectedImage by remember(sourceItemId) { mutableStateOf<MessageImage?>(null) }
    val openImage: (MessageImage) -> Unit = remember(sourceItemId) { { selectedImage = it } }
    CompositionLocalProvider(LocalMarkdownImagePreview provides openImage) {
        MarkdownContent(text, modifier, compact, sourceItemId, streaming, overrideTextColor, onOpenArtifact, streamStyleOverride)
    }
    selectedImage?.let { MessageImagePreview(it) { selectedImage = null } }
}

@Composable
private fun MarkdownContent(
    text: String,
    modifier: Modifier,
    compact: Boolean,
    sourceItemId: String,
    streaming: Boolean,
    overrideTextColor: Color?,
    onOpenArtifact: ((ChatArtifact) -> Unit)?,
    streamStyleOverride: String?,
) {
    val effectiveStreamStyle = streamStyleOverride ?: RPrefs.streamAnimationStyle
    if (streaming) {
        val stabilizedModifier = modifier.streamingHeightStabilizer(
            streaming = true,
            resetKey = sourceItemId,
        )
        val split = remember(text) { splitStreamingMarkdownBlocks(text) }
        val repairedTail = remember(split.liveTail) { repairStreamingMarkdownTail(split.liveTail) }
        if (split.frozenBlocks.isNotEmpty()) {
            Column(stabilizedModifier, verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
                split.frozenBlocks.forEachIndexed { blockIdx, blockText ->
                    key(blockIdx) {
                        MarkdownBody(
                            text = blockText,
                            compact = compact,
                            sourceItemId = "$sourceItemId:fb$blockIdx",
                            streaming = false,
                            overrideTextColor = overrideTextColor,
                            onOpenArtifact = onOpenArtifact,
                            streamStyle = effectiveStreamStyle,
                        )
                    }
                }
                if (repairedTail.isNotEmpty()) {
                    MarkdownBody(
                        text = repairedTail,
                        compact = compact,
                        sourceItemId = "$sourceItemId:tail",
                        streaming = true,
                        overrideTextColor = overrideTextColor,
                        onOpenArtifact = onOpenArtifact,
                        streamStyle = effectiveStreamStyle,
                        tailEffectKey = "$sourceItemId:tb${split.frozenBlocks.size}",
                    )
                }
            }
            return
        }
        MarkdownBody(
            text = repairedTail,
            modifier = stabilizedModifier,
            compact = compact,
            sourceItemId = sourceItemId,
            streaming = true,
            overrideTextColor = overrideTextColor,
            onOpenArtifact = onOpenArtifact,
            streamStyle = effectiveStreamStyle,
            tailEffectKey = "$sourceItemId:tb0",
        )
        return
    }
    MarkdownBody(
        text = text,
        modifier = modifier,
        compact = compact,
        sourceItemId = sourceItemId,
        streaming = false,
        overrideTextColor = overrideTextColor,
        onOpenArtifact = onOpenArtifact,
        streamStyle = effectiveStreamStyle,
    )
}

@Composable
private fun MarkdownBody(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = sourceItemId,
) {
    val prefs = RPrefs
    val syncSegments = remember(sourceItemId, text, streaming) {
        when {
            !text.contains("<antArtifact", ignoreCase = true) && !text.contains("<svg", ignoreCase = true) ->
                listOf(MessageSegment.Text(text))
            text.length <= 16_000 -> splitMessageSegments(sourceItemId, text, streaming)
            else -> null
        }
    }
    val segments = syncSegments ?: rememberRetainedBackgroundValue(
        listOf(MessageSegment.Text(text)),
        sourceItemId,
        text,
        streaming,
    ) { splitMessageSegments(sourceItemId, text, streaming) }.value
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
        segments.forEachIndexed { segIdx, seg ->
            val isLastSegment = segIdx == segments.lastIndex
            when (seg) {
                is MessageSegment.Artifact -> {
                    if (!compact && prefs.inlineVisualArtifacts && seg.artifact.kind == ArtifactKind.CSV && !seg.artifact.streaming) {
                        InlineCsvTableCard(
                            csvText = seg.artifact.content,
                            onOpenStudio = onOpenArtifact?.let { open -> { open(seg.artifact) } },
                        )
                    } else if (!compact && prefs.inlineVisualArtifacts && seg.artifact.kind != ArtifactKind.CODE && seg.artifact.kind != ArtifactKind.MARKDOWN) {
                        InlineVisualArtifactCard(artifact = seg.artifact, onOpenStudio = onOpenArtifact)
                    } else if (onOpenArtifact != null) {
                        InlineArtifactCard(artifact = seg.artifact, onOpen = onOpenArtifact)
                    } else {
                        CodeBlock(
                            code = seg.artifact.content,
                            language = seg.artifact.language,
                            streaming = streaming && isLastSegment,
                            streamStyle = streamStyle,
                        )
                    }
                }
                is MessageSegment.Text -> {
                    val syncDocument = remember(seg.markdown, streaming) {
                        when {
                            !streaming -> peekParsedMarkdownCache(seg.markdown)
                                ?: if (seg.markdown.length <= 6_000) parseMarkdownCached(seg.markdown, false) else null
                            seg.markdown.length <= 6_000 -> parseMarkdownCached(seg.markdown, true)
                            else -> null
                        }
                    }
                    val document = syncDocument ?: rememberRetainedBackgroundValue<Node?>(
                        null,
                        "$sourceItemId:$segIdx",
                        seg.markdown,
                        streaming,
                    ) { parseMarkdownCached(seg.markdown, streaming) }.value
                    val blocks = remember(document) { document?.children().orEmpty() }
                    if (document == null && seg.markdown.isNotBlank()) {
                        Text(
                            seg.markdown.take(2000),
                            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                            color = overrideTextColor ?: if (compact) G.inkMuted else G.ink,
                        )
                    } else if (blocks.size > 40) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
                            items(blocks.size, key = { it }, contentType = { blocks[it]::class.java.simpleName }) { blockIdx ->
                                val child = blocks[blockIdx]
                                val isActiveTail = streaming && isLastSegment && blockIdx == blocks.lastIndex
                                OptionalSelectionContainer(!streaming) {
                                    Block(
                                        node = child,
                                        compact = compact,
                                        sourceItemId = sourceItemId,
                                        streaming = streaming,
                                        overrideTextColor = overrideTextColor,
                                        onOpenArtifact = onOpenArtifact,
                                        isActiveStreamTail = isActiveTail,
                                        streamStyle = streamStyle,
                                        tailEffectKey = "$tailEffectKey:s$segIdx:b$blockIdx",
                                    )
                                }
                            }
                        }
                    } else {
                        OptionalSelectionContainer(!streaming) {
                            Column(verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 9.dp)) {
                                blocks.forEachIndexed { blockIdx, child ->
                                    val isActiveTail = streaming && isLastSegment && blockIdx == blocks.lastIndex
                                    Block(
                                        node = child,
                                        compact = compact,
                                        sourceItemId = sourceItemId,
                                        streaming = streaming,
                                        overrideTextColor = overrideTextColor,
                                        onOpenArtifact = onOpenArtifact,
                                        isActiveStreamTail = isActiveTail,
                                        streamStyle = streamStyle,
                                        tailEffectKey = "$tailEffectKey:s$segIdx:b$blockIdx",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun rawParagraphText(node: Node): String {
    val sb = StringBuilder()
    fun walk(n: Node) {
        when (n) {
            is org.commonmark.node.Text -> sb.append(n.literal)
            is Code -> sb.append('`').append(n.literal).append('`')
            is SoftLineBreak -> sb.append('\n')
            is HardLineBreak -> sb.append('\n')
            else -> n.children().forEach(::walk)
        }
    }
    walk(node)
    return sb.toString()
}

@Composable
private fun Block(
    node: Node,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    isActiveStreamTail: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = "",
) {
    val prefs = RPrefs
    val bodyStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    val textColor = overrideTextColor ?: if (compact) G.inkMuted else G.ink
    when (node) {
        is Paragraph -> {
            val images = remember(node) {
                node.children().filterIsInstance<MdImage>().filter { it.destination != STREAM_PENDING_IMAGE_URL }
            }
            val raw = remember(node) { rawParagraphText(node) }
            val hasDisplayMath = remember(raw, prefs.renderMathFormulas) { prefs.renderMathFormulas && (raw.contains("$$") || raw.contains("\\[")) }
            val mathMatches = if (hasDisplayMath) remember(raw) { displayMathBlockRe.findAll(raw).toList() } else emptyList()
            if (images.isNotEmpty() && !compact) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    images.forEach { img ->
                        val alt = rawParagraphText(img).ifBlank { img.title.orEmpty() }
                        InlineImageCard(destination = img.destination.orEmpty(), alt = alt)
                    }
                    val nonImgText = node.children().filterNot { it is MdImage && it.destination != STREAM_PENDING_IMAGE_URL }
                    if (nonImgText.isNotEmpty()) {
                        val content = inline(node, overrideTextColor, omitImages = true)
                        if (isActiveStreamTail) {
                            StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:imgp")
                        } else {
                            Text(content, style = bodyStyle, color = textColor)
                        }
                    }
                }
            } else if (mathMatches.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    var cursor = 0
                    mathMatches.forEachIndexed { idx, m ->
                        if (m.range.first > cursor) {
                            val before = raw.substring(cursor, m.range.first).trim()
                            if (before.isNotEmpty()) {
                                val subDoc = remember(before) { parser.parse(before) }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    subDoc.children().forEach { child ->
                                        if (child is Paragraph) Text(inline(child, overrideTextColor), style = bodyStyle, color = textColor)
                                    }
                                }
                            }
                        }
                        val tex = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
                        val prettyMath = remember(tex) { InlineMathFormatter.toPrettyUnicode(tex) }
                        val mathArt = remember(tex, sourceItemId, idx, streaming) {
                            ChatArtifact(
                                id = "$sourceItemId:math:$idx:${tex.hashCode()}",
                                identifier = "math-${tex.hashCode()}",
                                title = "数学公式",
                                kind = ArtifactKind.MATH,
                                language = "latex",
                                content = tex,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                            )
                        }
                        // 块级数学公式默认原生零 WebView 渲染（避免大会话内每条公式都创建 Chromium 实例导致掉帧），点「排版预览」可全屏渲染
                        Surface(
                            shape = D.shape(9.dp),
                            color = overrideTextColor?.copy(alpha = 0.14f) ?: G.surfaceSubtle,
                            border = BorderStroke(0.5.dp, overrideTextColor?.copy(alpha = 0.28f) ?: G.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    prettyMath,
                                    style = bodyStyle,
                                    color = textColor,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!compact && overrideTextColor == null && onOpenArtifact != null && !streaming) {
                                    DisableSelection {
                                        TagPill(
                                            text = "公式预览",
                                            fg = G.claude,
                                            bg = G.claudeTint,
                                            onClick = { onOpenArtifact(mathArt) },
                                        )
                                    }
                                }
                            }
                        }
                        cursor = m.range.last + 1
                    }
                    if (cursor < raw.length) {
                        val after = raw.substring(cursor).trim()
                        if (after.isNotEmpty()) {
                            val subDoc = remember(after) { parser.parse(after) }
                            val subChildren = remember(subDoc) { subDoc.children().filterIsInstance<Paragraph>() }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                subChildren.forEachIndexed { sIdx, child ->
                                    val content = inline(child, overrideTextColor)
                                    if (isActiveStreamTail && sIdx == subChildren.lastIndex) {
                                        StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:ma$sIdx")
                                    } else {
                                        Text(content, style = bodyStyle, color = textColor)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val content = inline(node, overrideTextColor)
                if (isActiveStreamTail) {
                    StreamingTailText(content, streamStyle, textColor, bodyStyle, streaming = true, effectKey = "$tailEffectKey:p")
                } else {
                    Text(content, style = bodyStyle, color = textColor)
                }
            }
        }
        is Heading -> {
            val headingStyle = if (compact) {
                when (node.level) {
                    1 -> MaterialTheme.typography.titleSmall
                    2 -> MaterialTheme.typography.bodyLarge
                    else -> MaterialTheme.typography.bodyMedium
                }
            } else {
                when (node.level) {
                    1 -> MaterialTheme.typography.titleLarge
                    2 -> MaterialTheme.typography.titleMedium
                    3 -> MaterialTheme.typography.titleSmall
                    else -> MaterialTheme.typography.bodyLarge
                }
            }
            val headingColor = overrideTextColor ?: if (node.level >= 4) G.inkMuted else G.ink
            val headingWeight = if (node.level <= 2) FontWeight.Bold else FontWeight.SemiBold
            val content = inline(node, overrideTextColor)
            val headingMod = Modifier.padding(top = if (node.level <= 2) 6.dp else 3.dp, bottom = 1.dp)
            if (isActiveStreamTail) {
                StreamingTailText(
                    annotated = content,
                    style = streamStyle,
                    baseColor = headingColor,
                    textStyle = headingStyle,
                    fontWeight = headingWeight,
                    streaming = true,
                    effectKey = "$tailEffectKey:h${node.level}",
                    modifier = headingMod,
                )
            } else {
                Text(
                    content,
                    style = headingStyle,
                    color = headingColor,
                    fontWeight = headingWeight,
                    modifier = headingMod,
                )
            }
        }
        is FencedCodeBlock -> {
            val code = node.literal.removeSuffix("\n")
            val lang = node.info?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
            val lowerLang = lang?.lowercase()
            if (!compact && (lowerLang == "diff" || lowerLang == "patch") && code.isNotBlank()) {
                DiffView(FileDiff(path = "代码变更", kind = "update", diff = code), inlineCompact = true)
            } else if (!compact && prefs.inlineVisualArtifacts && (lowerLang == "csv" || lowerLang == "tsv") && '\n' in code) {
                val csvArt = remember(code, sourceItemId) {
                    ChatArtifact(
                        id = "$sourceItemId:csv:${code.hashCode()}",
                        identifier = "csv-${code.hashCode()}",
                        title = "数据图表",
                        kind = ArtifactKind.CSV,
                        language = lowerLang,
                        content = code,
                        sourceItemId = sourceItemId,
                    )
                }
                InlineCsvTableCard(
                    csvText = code,
                    onOpenStudio = onOpenArtifact?.let { open -> { open(csvArt) } },
                )
            } else {
                val previewKind = remember(lowerLang, code) {
                    when (lowerLang) {
                        "html", "htm" -> if (code.length >= 30) ArtifactKind.HTML else null
                        "svg" -> ArtifactKind.SVG
                        "mermaid", "mmd" -> ArtifactKind.MERMAID
                        "chart", "echarts", "chartjs", "plot", "vega", "vega-lite" -> ArtifactKind.CHART
                        "math", "katex" -> ArtifactKind.MATH
                        "latex", "tex" -> ArtifactKind.LATEX
                        "jsx", "tsx" -> if (code.length >= 50) ArtifactKind.REACT else null
                        else -> null
                    }
                }
                if (!compact && prefs.inlineVisualArtifacts && overrideTextColor == null && previewKind != null) {
                    val visualArt = remember(previewKind, code, sourceItemId, streaming) {
                        ChatArtifact(
                            id = "$sourceItemId:vis:${previewKind.wire}:${code.hashCode()}",
                            identifier = "vis-${previewKind.wire}-${code.hashCode()}",
                            title = previewKind.label,
                            kind = previewKind,
                            language = lang ?: previewKind.extension,
                            content = code,
                            sourceItemId = sourceItemId,
                            streaming = streaming,
                        )
                    }
                    InlineVisualArtifactCard(artifact = visualArt, onOpenStudio = onOpenArtifact)
                } else {
                    val onPreview = if (previewKind != null && onOpenArtifact != null) {
                        {
                            onOpenArtifact(
                                ChatArtifact(
                                    id = "$sourceItemId:code:${code.hashCode()}",
                                    identifier = "code-${previewKind.wire}-${code.hashCode()}",
                                    title = "${previewKind.label} 预览",
                                    kind = previewKind,
                                    language = lang ?: previewKind.extension,
                                    content = code,
                                    sourceItemId = sourceItemId,
                                ),
                            )
                        }
                    } else null
                    CodeBlock(
                        code = code,
                        language = lang,
                        onPreview = onPreview,
                        previewLabel = if (previewKind == ArtifactKind.LATEX) "编译预览" else "预览",
                        streaming = isActiveStreamTail,
                        streamStyle = streamStyle,
                    )
                }
            }
        }
        is IndentedCodeBlock -> CodeBlock(node.literal.removeSuffix("\n"), null, streaming = isActiveStreamTail, streamStyle = streamStyle)
        is HtmlBlock -> CodeBlock(node.literal.removeSuffix("\n"), "html", streaming = isActiveStreamTail, streamStyle = streamStyle)
        is BulletList -> ListBlock(node, ordered = false, start = 1, compact = compact, sourceItemId = sourceItemId, streaming = streaming, overrideTextColor = overrideTextColor, onOpenArtifact = onOpenArtifact, isActiveStreamTail = isActiveStreamTail, streamStyle = streamStyle, tailEffectKey = tailEffectKey)
        is OrderedList -> ListBlock(node, ordered = true, start = node.markerStartNumber ?: 1, compact = compact, sourceItemId = sourceItemId, streaming = streaming, overrideTextColor = overrideTextColor, onOpenArtifact = onOpenArtifact, isActiveStreamTail = isActiveStreamTail, streamStyle = streamStyle, tailEffectKey = tailEffectKey)
        is BlockQuote -> {
            val firstParaText = remember(node) { (node.firstChild as? Paragraph)?.let(::rawParagraphText).orEmpty() }
            val callout = remember(firstParaText) { calloutHeaderRe.find(firstParaText.lineSequence().firstOrNull().orEmpty()) }
            if (callout != null && overrideTextColor == null) {
                val tag = callout.groupValues[1].uppercase()
                val accent = when (tag) {
                    "TIP" -> G.success
                    "IMPORTANT" -> G.claude
                    "WARNING" -> G.warning
                    "CAUTION" -> G.danger
                    else -> G.accent
                }
                val tint = when (tag) {
                    "TIP" -> G.successTint
                    "IMPORTANT" -> G.claudeTint
                    "WARNING" -> G.warningTint
                    "CAUTION" -> G.dangerTint
                    else -> G.accentContainer
                }
                val label = when (tag) {
                    "TIP" -> "提示"
                    "IMPORTANT" -> "重要"
                    "WARNING" -> "注意"
                    "CAUTION" -> "警告"
                    else -> "说明"
                }
                val icon = when (tag) {
                    "TIP" -> GaliaisIcons.Lightbulb
                    "IMPORTANT" -> GaliaisIcons.Sparkles
                    "WARNING" -> GaliaisIcons.AlertTriangle
                    "CAUTION" -> GaliaisIcons.ShieldCheck
                    else -> GaliaisIcons.Info
                }
                val rest = firstParaText.lineSequence().drop(1).joinToString("\n").trim()
                val extraLine = callout.groupValues[2].trim()
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(12.dp),
                    color = tint.copy(alpha = if (G.dark) 0.24f else 0.44f),
                    border = BorderStroke(0.75.dp, accent.copy(alpha = 0.28f)),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
                            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = accent)
                        }
                        val firstClean = listOf(extraLine, rest).filter { it.isNotBlank() }.joinToString("\n")
                        val restChildren = node.children().drop(1)
                        if (firstClean.isNotBlank()) {
                            val subDoc = remember(firstClean) { parser.parse(firstClean) }
                            val subKids = remember(subDoc) { subDoc.children() }
                            subKids.forEachIndexed { idx, child ->
                                Block(
                                    node = child,
                                    compact = compact,
                                    sourceItemId = sourceItemId,
                                    streaming = streaming,
                                    overrideTextColor = null,
                                    onOpenArtifact = onOpenArtifact,
                                    isActiveStreamTail = isActiveStreamTail && restChildren.isEmpty() && idx == subKids.lastIndex,
                                    streamStyle = streamStyle,
                                    tailEffectKey = "$tailEffectKey:co0:$idx",
                                )
                            }
                        }
                        restChildren.forEachIndexed { idx, child ->
                            Block(
                                node = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = null,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && idx == restChildren.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:co1:$idx",
                            )
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(11.dp),
                    color = overrideTextColor?.copy(alpha = 0.1f) ?: G.surfaceSubtle.copy(alpha = if (G.dark) 0.55f else 0.68f),
                    border = BorderStroke(0.75.dp, overrideTextColor?.copy(alpha = 0.24f) ?: G.border.copy(alpha = 0.72f)),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 13.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val quoteKids = node.children()
                        quoteKids.forEachIndexed { idx, child ->
                            Block(
                                node = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = overrideTextColor ?: G.inkMuted,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = isActiveStreamTail && idx == quoteKids.lastIndex,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:bq:$idx",
                            )
                        }
                    }
                }
            }
        }
        is ThematicBreak -> Hairline(Modifier.padding(vertical = 6.dp))
        is TableBlock -> TableView(node)
        else -> {
            val kids = node.children()
            kids.forEachIndexed { idx, child ->
                Block(
                    node = child,
                    compact = compact,
                    sourceItemId = sourceItemId,
                    streaming = streaming,
                    overrideTextColor = overrideTextColor,
                    onOpenArtifact = onOpenArtifact,
                    isActiveStreamTail = isActiveStreamTail && idx == kids.lastIndex,
                    streamStyle = streamStyle,
                    tailEffectKey = "$tailEffectKey:e:$idx",
                )
            }
        }
    }
}

@Composable
private fun ListBlock(
    node: Node,
    ordered: Boolean,
    start: Int,
    compact: Boolean = false,
    sourceItemId: String = "",
    streaming: Boolean = false,
    overrideTextColor: Color? = null,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    isActiveStreamTail: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    tailEffectKey: String = "",
) {
    val listItems = remember(node) { node.children().filterIsInstance<ListItem>() }
    val renderItem: @Composable (Int) -> Unit = { index ->
        val item = listItems[index]
            val isLastListItem = index == listItems.lastIndex
            val taskMarker = if (!ordered) extractTaskListMarker(item) else null
            Row(Modifier.fillMaxWidth()) {
                if (taskMarker != null) {
                    val checked = taskMarker.first
                    Box(
                        modifier = Modifier
                            .padding(top = 3.dp, end = 7.dp)
                            .size(15.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (checked) G.success else Color.Transparent)
                            .border(1.25.dp, if (checked) G.success else G.borderStrong, RoundedCornerShape(4.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (checked) {
                            Icon(GaliaisIcons.Check, contentDescription = "已完成", tint = Color.White, modifier = Modifier.size(10.dp))
                        }
                    }
                } else if (ordered) {
                    Text(
                        "${start + index}.",
                        modifier = Modifier.width(24.dp).padding(end = 4.dp),
                        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.End,
                        color = overrideTextColor?.copy(alpha = 0.72f) ?: G.inkSubtle,
                    )
                } else {
                    Box(
                        modifier = Modifier.width(16.dp).padding(top = if (compact) 8.dp else 9.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(overrideTextColor?.copy(alpha = 0.6f) ?: G.inkSubtle.copy(alpha = 0.72f)),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val itemChildren = item.children()
                    itemChildren.forEachIndexed { childIdx, child ->
                        val childIsTail = isActiveStreamTail && isLastListItem && childIdx == itemChildren.lastIndex
                        if (childIdx == 0 && taskMarker != null && child is Paragraph) {
                            val checked = taskMarker.first
                            val taskColor = if (checked) (overrideTextColor?.copy(alpha = 0.65f) ?: G.inkMuted) else (overrideTextColor ?: G.ink)
                            val taskStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
                            val taskText = inline(
                                node = child,
                                overrideTextColor = if (checked) (overrideTextColor?.copy(alpha = 0.65f) ?: G.inkMuted) else overrideTextColor,
                                stripLeadingChars = taskMarker.second,
                                strikethrough = checked,
                            )
                            if (childIsTail) {
                                StreamingTailText(taskText, streamStyle, taskColor, taskStyle, streaming = true, effectKey = "$tailEffectKey:li$index:t")
                            } else {
                                Text(text = taskText, style = taskStyle, color = taskColor)
                            }
                        } else {
                            Block(
                                node = child,
                                compact = compact,
                                sourceItemId = sourceItemId,
                                streaming = streaming,
                                overrideTextColor = overrideTextColor,
                                onOpenArtifact = onOpenArtifact,
                                isActiveStreamTail = childIsTail,
                                streamStyle = streamStyle,
                                tailEffectKey = "$tailEffectKey:li$index:c$childIdx",
                            )
                        }
                    }
                }
            }
    }
    if (listItems.size > 40) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)) {
            items(listItems.size, key = { it }, contentType = { "list-item" }) { renderItem(it) }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)) {
            listItems.indices.forEach { renderItem(it) }
        }
    }
}

internal data class ReasoningPreview(val title: String?, val body: String)

private val reasoningBoldTitle = Regex("^\\*\\*([^\\n]*?)\\*\\*")
private val reasoningHeading = Regex("^#{1,6}[ \\t]+[^\\r\\n]+(?:\\r?\\n|$)")
private val reasoningStandaloneBoldLine = Regex("^\\*\\*([^\\r\\n]+?)\\*\\*$")

/** 轻量微秒级推理摘要标题提取：逆向扫描 Markdown 标题/加粗行，避免流式期间每 48ms 做整段 CommonMark AST 解析。 */
internal fun reasoningPreview(text: String, streaming: Boolean): ReasoningPreview {
    val trimmed = text.trimStart()
    val bold = reasoningBoldTitle.find(trimmed)
    // 标题尚未传完时不显示半个 Markdown 标记。
    if (streaming && trimmed.startsWith("**") && bold == null) return ReasoningPreview(null, "")
    val leading = bold ?: reasoningHeading.find(trimmed)
    var title: String? = null
    var end = trimmed.length
    var scannedLines = 0
    while (end > 0 && scannedLines < 200) {
        val nl = trimmed.lastIndexOf('\n', end - 1)
        val line = trimmed.substring(nl + 1, end).trim()
        end = nl
        if (line.isEmpty()) continue
        scannedLines++
        val candidate = when {
            line.startsWith('#') -> {
                var hashes = 0
                while (hashes < line.length && hashes < 6 && line[hashes] == '#') hashes++
                if (hashes in 1..6 && hashes < line.length && (line[hashes] == ' ' || line[hashes] == '\t')) {
                    line.substring(hashes).trim().trimEnd('#').trim()
                } else null
            }
            line.startsWith("**") && line.endsWith("**") && line.length > 4 ->
                reasoningStandaloneBoldLine.matchEntire(line)?.groupValues?.getOrNull(1)?.trim()
            else -> null
        }
        if (!candidate.isNullOrBlank()) {
            title = candidate.replace("`", "").replace("**", "").trim().takeIf { it.isNotEmpty() }
            if (title != null) break
        }
    }
    if (title == null) {
        title = bold?.groupValues?.get(1)?.replace("`", "")?.trim()?.takeIf { it.isNotEmpty() }
    }
    return ReasoningPreview(title, if (leading == null) trimmed else trimmed.substring(leading.range.last + 1).trimStart())
}

@Composable
private fun TableView(table: TableBlock) {
    val rows = remember(table) { table.children().flatMap { section -> section.children() }.filterIsInstance<TableRow>() }
    if (rows.isEmpty()) return
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.85f, 1.5f)
    val colWidths = remember(rows, fontScale) {
        val maxLens = mutableListOf<Int>()
        for (row in rows.take(80)) {
            row.children().filterIsInstance<TableCell>().forEachIndexed { colIdx, cell ->
                val txt = rawParagraphText(cell).take(256)
                // 中文与宽字符按 2 宽估算，并随系统/应用 fontScale 等比缩放列宽
                val visualLen = txt.sumOf { ch -> if (ch.code > 0x7F) 2 else 1 }
                while (maxLens.size <= colIdx) maxLens += 0
                if (visualLen > maxLens[colIdx]) maxLens[colIdx] = visualLen
            }
        }
        maxLens.map { len -> ((len * 7.4f * fontScale) + 28f).coerceIn(82f * fontScale, 256f * fontScale).dp }
    }
    val totalTableWidth = remember(colWidths) { colWidths.fold(0.dp) { acc, w -> acc + w } }
    Surface(shape = D.shape(12.dp), color = G.surface, border = BorderStroke(0.75.dp, G.border)) {
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            val renderTableRow: @Composable (Int) -> Unit = { index ->
                val row = rows[index]
                val rowBg = when {
                    index == 0 -> G.surfaceSubtle
                    index % 2 == 0 -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.28f else 0.36f)
                    else -> G.surface
                }
                Row(Modifier.background(rowBg)) {
                    row.children().filterIsInstance<TableCell>().forEachIndexed { colIdx, cell ->
                        val cellWidth = colWidths.getOrElse(colIdx) { (128f * fontScale).dp }
                        val align = when (cell.alignment) {
                            TableCell.Alignment.CENTER -> TextAlign.Center
                            TableCell.Alignment.RIGHT -> TextAlign.End
                            else -> TextAlign.Start
                        }
                        Text(
                            inline(cell),
                            modifier = Modifier.width(cellWidth).padding(horizontal = 12.dp, vertical = 9.dp),
                            style = if (cell.isHeader) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
                            fontWeight = if (cell.isHeader) FontWeight.SemiBold else null,
                            textAlign = align,
                            color = G.ink,
                        )
                    }
                }
                if (index < rows.lastIndex) HorizontalDivider(modifier = Modifier.width(totalTableWidth), thickness = 0.5.dp, color = G.border.copy(alpha = 0.85f))
            }
            if (rows.size <= 25) {
                Column(Modifier.width(totalTableWidth)) {
                    rows.indices.forEach { renderTableRow(it) }
                }
            } else {
                LazyColumn(Modifier.width(totalTableWidth).heightIn(max = 420.dp)) {
                    items(rows.size, key = { it }, contentType = { if (it == 0) "header" else "row" }) { renderTableRow(it) }
                }
            }
        }
    }
}

/** 深色 IDE 风格语法高亮代码块，带语言标签、可视化预览与复制反馈。 */
@Composable
fun CodeBlock(
    code: String,
    language: String?,
    modifier: Modifier = Modifier,
    onPreview: (() -> Unit)? = null,
    previewLabel: String = "预览",
    streaming: Boolean = false,
    streamStyle: String = STREAM_ANIM_SMOOTH_FADE,
    copyText: String = code,
    truncationNotice: String? = null,
    onViewFull: (() -> Unit)? = null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val palette = D.code
    val syncHighlighted = remember(code, language, palette) {
        SyntaxHighlight.peekCached(code, language, palette)
            ?: if (code.length <= 6_000) SyntaxHighlight.highlight(code, language, palette) else null
    }
    val highlighted = syncHighlighted ?: rememberRetainedBackgroundValue(
        AnnotatedString(code, SpanStyle(color = palette.ink)),
        Unit,
        code,
        language,
        palette,
    ) { SyntaxHighlight.highlight(code, language, palette) }.value
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.codeShape,
        color = G.codeBg,
        border = BorderStroke(1.dp, if (streaming) G.accent.copy(alpha = 0.45f) else G.codeBorder),
    ) {
        Column {
            DisableSelection {
            Row(
                Modifier.fillMaxWidth().background(G.codeHeader).padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(GaliaisIcons.Code, contentDescription = null, tint = G.codeMuted, modifier = Modifier.size(13.dp))
                Text(
                    language?.lowercase() ?: "text",
                    fontFamily = Mono,
                    fontSize = 11.5.sp,
                    color = G.codeMuted,
                    modifier = Modifier.weight(1f),
                )
                if (streaming) {
                    Box(Modifier.size(width = 18.dp, height = 14.dp), contentAlignment = Alignment.Center) {
                        StreamingInlineCursor(style = streamStyle, inkColor = G.codeInk, accentColor = G.accent)
                    }
                }
                if (onPreview != null) {
                    Row(
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .background(G.accent.copy(alpha = 0.16f))
                            .clickable(onClick = onPreview)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(11.5.dp))
                        Text(previewLabel, fontSize = 11.sp, color = G.accent, fontWeight = FontWeight.SemiBold)
                    }
                }
                val copyTint = if (copied) (if (palette.dark) Color(0xFF7EE787) else Color(0xFF116329)) else G.codeMuted
                Row(
                    modifier = Modifier.clip(D.shape(6.dp)).clickable(role = Role.Button) {
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("code", copyText).toClipEntry())
                            copied = true
                        }
                    }.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(if (copied) GaliaisIcons.Check else GaliaisIcons.Copy, contentDescription = null, tint = copyTint, modifier = Modifier.size(12.dp))
                    Text(
                        if (copied) "已复制" else if (truncationNotice != null) "复制全文" else "复制",
                        fontSize = 11.5.sp,
                        color = copyTint,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            }
            CodeContent(highlighted)
            if (truncationNotice != null) {
                DisableSelection {
                val noticeColor = remember(palette) {
                    ColorEngine.ensureTextContrast(palette.muted, palette.header, preferDarker = !palette.dark)
                }
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth().background(G.codeHeader)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(truncationNotice, fontSize = 11.sp, color = noticeColor, modifier = Modifier.weight(1f))
                    if (onViewFull != null) {
                        Text(
                            "查看完整内容",
                            fontSize = 11.sp,
                            color = palette.ink,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(D.shape(6.dp))
                                .background(palette.border.copy(alpha = if (palette.dark) 0.55f else 0.45f))
                                .clickable(role = Role.Button, onClick = onViewFull)
                                .padding(horizontal = 9.dp, vertical = 3.5.dp),
                        )
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun inline(
    node: Node,
    overrideTextColor: Color? = null,
    stripLeadingChars: Int = 0,
    strikethrough: Boolean = false,
    omitImages: Boolean = false,
): AnnotatedString {
    val renderMath = RPrefs.renderMathFormulas
    val fileLinkHandler = LocalFileLinkHandler.current
    val imagePreview = LocalMarkdownImagePreview.current
    val codeBg = overrideTextColor?.copy(alpha = 0.16f) ?: if (G.dark) G.surfaceElevated else G.surfaceSubtle
    val codeFg = overrideTextColor ?: G.ink
    val mathBg = overrideTextColor?.copy(alpha = 0.16f) ?: if (G.dark) G.claudeTint.copy(alpha = 0.25f) else G.claudeTint.copy(alpha = 0.45f)
    val mathFg = overrideTextColor ?: G.ink
    val linkColor = overrideTextColor ?: if (D.material) G.accent else G.codex
    val uriHandler = LocalUriHandler.current
    return remember(node, codeBg, codeFg, mathBg, mathFg, linkColor, renderMath, fileLinkHandler, imagePreview, uriHandler, stripLeadingChars, strikethrough, omitImages) {
        buildAnnotatedString {
            var remainingStrip = stripLeadingChars
            fun appendBody(current: Node) {
                when (current) {
                    is org.commonmark.node.Text -> {
                        val rawLit = current.literal
                        val lit = if (remainingStrip > 0) {
                            val drop = minOf(remainingStrip, rawLit.length)
                            remainingStrip -= drop
                            rawLit.substring(drop)
                        } else rawLit
                        if (lit.isNotEmpty()) {
                            if (renderMath && (lit.contains('$') || lit.contains("\\("))) {
                                InlineMathFormatter.appendWithMath(this, lit, mathFg, mathBg)
                            } else {
                                append(lit)
                            }
                        }
                    }
                    is Code -> withStyle(SpanStyle(fontFamily = Mono, background = codeBg, color = codeFg, fontSize = 12.5.sp)) { append("\u00A0${current.literal}\u00A0") }
                    is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { current.children().forEach(::appendBody) }
                    is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { current.children().forEach(::appendBody) }
                    is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { current.children().forEach(::appendBody) }
                    is Link -> {
                        val url = current.destination
                        val fileTarget = parseFileLinkTarget(url)
                        when {
                            url == STREAM_PENDING_WEB_LINK_URL -> {
                                withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                                    current.children().forEach(::appendBody)
                                }
                            }
                            url == STREAM_PENDING_FILE_LINK_URL -> {
                                withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Medium)) {
                                    current.children().forEach(::appendBody)
                                }
                            }
                            url.startsWith("https://") || url.startsWith("http://") -> {
                                withLink(
                                    LinkAnnotation.Url(
                                        url = url,
                                        styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                                        linkInteractionListener = { runCatching { uriHandler.openUri(url) } },
                                    ),
                                ) {
                                    current.children().forEach(::appendBody)
                                }
                            }
                            fileTarget != null && fileLinkHandler != null -> {
                                withLink(
                                    LinkAnnotation.Clickable(
                                        tag = "file:$url",
                                        styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Medium)),
                                        linkInteractionListener = { fileLinkHandler(fileTarget.first, fileTarget.second) },
                                    ),
                                ) {
                                    current.children().forEach(::appendBody)
                                }
                            }
                            else -> withStyle(SpanStyle(color = linkColor)) { current.children().forEach(::appendBody) }
                        }
                    }
                    is SoftLineBreak -> append(" ")
                    is HardLineBreak -> append("\n")
                    is HtmlInline -> append(current.literal)
                    is MdImage -> {
                        val alt = rawParagraphText(current).ifBlank { current.title.orEmpty() }.ifBlank { "图片" }
                        if (current.destination == STREAM_PENDING_IMAGE_URL) {
                            withStyle(SpanStyle(color = linkColor)) { append("[$alt]") }
                        } else if (omitImages) {
                            return
                        } else if (imagePreview != null) withLink(LinkAnnotation.Clickable(
                            tag = "image:${current.destination}",
                            styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                            linkInteractionListener = { imagePreview(MessageImage(current.destination, name = alt)) },
                        )) { append("[$alt]") }
                        else withStyle(SpanStyle(color = linkColor)) { append("[$alt]") }
                    }
                    else -> current.children().forEach(::appendBody)
                }
            }
            if (strikethrough) {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    node.children().forEach(::appendBody)
                }
            } else {
                node.children().forEach(::appendBody)
            }
        }
    }
}
