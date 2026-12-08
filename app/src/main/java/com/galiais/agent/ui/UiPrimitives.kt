package com.galiais.agent.ui

import android.graphics.drawable.ColorDrawable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 同步全屏 Dialog 独立窗口底色并去除默认暗色遮罩与切窗动画，消除打开/关闭全屏预览器与编辑器时的闪白/闪黑。 */
@Composable
fun SyncFullscreenDialogWindow(canvasColor: Color = G.canvas) {
    val view = LocalView.current
    val argb = canvasColor.toArgb()
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(argb))
            w.setDimAmount(0f)
            w.setWindowAnimations(0)
        }
    }
}

/**
 * 全站统一顶栏原语（对齐 56dp 编辑风 / 64dp Material 3，消除 4 个一级 Tab 切换上下跳动）。
 */
@Composable
fun GaliaisTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    countLabel: String? = null,
    onBack: (() -> Unit)? = null,
    loading: Boolean = false,
    applyStatusBarPadding: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier.fillMaxWidth().let { if (applyStatusBarPadding) it.statusBarsPadding() else it }) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (D.material) 64.dp else 56.dp)
                .padding(start = if (onBack != null) 4.dp else 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!countLabel.isNullOrBlank()) {
                        Text(
                            text = countLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = G.inkMuted,
                            maxLines = 1,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
        HeaderProgressSlot(loading)
    }
}

/**
 * 轻量交互动作按钮（与主/次按钮同源设计语言，36dp 舒适触控高度 + 扁平色阶按压反馈，支持 ghost 轻量文字形态）。
 */
@Composable
fun CompactActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    tonal: Boolean = false,
    danger: Boolean = false,
    ghost: Boolean = false,
) {
    val g = G
    val d = D
    val isTonalStyle = d.buttonStyle == "tonal_soft"
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) 0.94f else 1f,
        animationSpec = GaliaisMotion.BouncyPressSpring,
        label = "compactScale",
    )
    val fg = when {
        !enabled -> g.inkSubtle
        danger -> g.danger
        primary -> if (isTonalStyle) g.onAccentContainer else g.onAccent
        tonal -> g.onAccentContainer
        ghost -> g.accent
        else -> g.ink
    }
    val baseBg = when {
        ghost -> Color.Transparent
        !enabled -> g.surfaceSubtle.copy(alpha = 0.52f)
        danger -> g.dangerTint
        primary -> if (isTonalStyle) g.accentContainer else g.accent
        tonal -> g.accentContainer
        g.dark -> g.surfaceSubtle
        else -> lerp(g.surface, g.surfaceSubtle, 0.78f)
    }
    val pressedBg = when {
        ghost && danger -> g.dangerTint.copy(alpha = 0.7f)
        ghost -> g.surfaceSubtle.copy(alpha = if (g.dark) 0.75f else 0.85f)
        else -> lerp(baseBg, if (g.dark) Color.White else g.ink, 0.08f)
    }
    val bg by animateColorAsState(
        targetValue = if (enabled && pressed) pressedBg else baseBg,
        animationSpec = tween(100),
        label = "compactBg",
    )
    val border = when {
        ghost || danger || primary || tonal -> null
        !enabled -> g.border.copy(alpha = 0.40f)
        else -> g.border.copy(alpha = if (g.dark) 0.65f else 0.62f)
    }
    val shape = d.chipShape
    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .defaultMinSize(minHeight = d.space(36.dp).coerceIn(34.dp, 38.dp))
            .alpha(if (enabled) 1f else 0.56f)
            .clip(shape)
            .background(bg)
            .let { if (border != null) it.border(d.hairline, border, shape) else it }
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (ghost) 10.dp else 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 分区标题行（自适应单行对齐 / 多动作自动流式换行）：
 * - 当标题与右侧动作按钮可共处一行（且标题至少保留 96dp 可读宽度）时，左侧标题与右侧按钮单行垂直居中两端对齐；
 * - 当右侧动作按钮较多（如 3~5 个按钮）或窄屏/大字号下无法共处一行时，标题独占首行完整展示，右侧按钮自动在标题下方按 FlowRow 流式换行排列，彻底杜绝标题被挤压成一列竖排汉字。
 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val rowScope = remember {
        object : RowScope {
            override fun Modifier.weight(weight: Float, fill: Boolean): Modifier = this
            override fun Modifier.align(alignment: Alignment.Vertical): Modifier = this
            override fun Modifier.alignBy(alignmentLineBlock: (androidx.compose.ui.layout.Measured) -> Int): Modifier = this
            override fun Modifier.alignBy(alignmentLine: androidx.compose.ui.layout.HorizontalAlignmentLine): Modifier = this
            override fun Modifier.alignByBaseline(): Modifier = this
        }
    }
    Layout(
        modifier = modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        content = {
            if (D.material) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = G.accent,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                )
            } else {
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    color = G.inkMuted,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
                )
            }
            rowScope.trailing()
        },
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val hGap = 6.dp.roundToPx()
        val vGap = 6.dp.roundToPx()
        val titleGap = 8.dp.roundToPx()
        val minTitleInlineW = 96.dp.roundToPx().coerceAtMost(maxW / 2)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)

        if (measurables.size <= 1) {
            val titleP = measurables.firstOrNull()?.measure(loose)
            val h = titleP?.height ?: 0
            return@Layout layout(maxW, h) {
                titleP?.placeRelative(0, 0)
            }
        }

        val trailingPlaceables = measurables.drop(1).map { it.measure(loose) }
        val trailingSingleRowW = trailingPlaceables.sumOf { it.width } + hGap * (trailingPlaceables.size - 1)
        val naturalTitleP = measurables[0].measure(loose)

        // 判断是否可以单行同排：所有按钮单行总宽不超限，且给标题留足自然宽度（或仅 1 个按钮且剩余宽度 >= 96dp）
        val availableForTitle = maxW - trailingSingleRowW - titleGap
        val canSingleRow = trailingSingleRowW < maxW && (
            availableForTitle >= naturalTitleP.width ||
                (trailingPlaceables.size == 1 && availableForTitle >= minTitleInlineW)
            )

        if (canSingleRow) {
            val titleP = if (naturalTitleP.width <= availableForTitle) {
                naturalTitleP
            } else {
                measurables[0].measure(loose.copy(maxWidth = availableForTitle.coerceAtLeast(0)))
            }
            val rowH = maxOf(titleP.height, trailingPlaceables.maxOfOrNull { it.height } ?: 0)
            layout(maxW, rowH) {
                titleP.placeRelative(0, (rowH - titleP.height) / 2)
                var x = (maxW - trailingSingleRowW).coerceAtLeast(titleP.width + titleGap)
                trailingPlaceables.forEach { p ->
                    p.placeRelative(x, (rowH - p.height) / 2)
                    x += p.width + hGap
                }
            }
        } else {
            // 多按钮或窄屏换行模式：首行完整显示标题，次行起按 FlowRow 自动流式排列动作按钮
            val titleP = naturalTitleP
            var curX = 0
            var curY = titleP.height + vGap
            var lineH = 0
            val positions = ArrayList<Pair<Int, Int>>(trailingPlaceables.size)
            trailingPlaceables.forEach { p ->
                if (curX > 0 && curX + p.width > maxW) {
                    curX = 0
                    curY += lineH + vGap
                    lineH = 0
                }
                positions.add(curX to curY)
                curX += p.width + hGap
                lineH = maxOf(lineH, p.height)
            }
            val totalH = curY + lineH
            layout(maxW, totalH) {
                titleP.placeRelative(0, 0)
                trailingPlaceables.forEachIndexed { idx, p ->
                    val (px, py) = positions[idx]
                    p.placeRelative(px, py)
                }
            }
        }
    }
}

/** 统一底部抽屉脚手架：固定 titleLarge 顶栏 + 单层可滚正文 + Hairline 吸底操作栏 + 单次 ime.union(navigationBars) 避让。 */
@Composable
fun GaliaisSheetScaffold(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    scrollable: Boolean = true,
    headerAction: @Composable (() -> Unit)? = null,
    footer: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                headerAction?.invoke()
                IconButton(onClick = onDismiss) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
                    .padding(horizontal = 16.dp)
                    .padding(bottom = if (footer == null) 20.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = content,
            )
            if (footer != null) {
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = footer,
                )
            }
        }
    }
}

/** 统一主题化对话框（自动应用 G.surface、D.dialogShape、内容区滚动保护及规范禁用态按钮色）。 */
@Composable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    danger: Boolean = false,
    dismissText: String? = "取消",
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        modifier = Modifier.border(
            width = if (D.cardStyle == "hardware_tactile") 1.15.dp else 0.9.dp,
            color = G.borderStrong.copy(alpha = if (G.dark) 0.78f else 0.62f),
            shape = D.dialogShape,
        ),
        onDismissRequest = onDismissRequest,
        containerColor = G.surfaceElevated,
        tonalElevation = 0.dp,
        shape = D.dialogShape,
        title = { Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = if (danger) G.danger else G.ink) },
        text = {
            CompositionLocalProvider(LocalFlatCardContext provides true) {
                Column(
                    modifier = Modifier.fillMaxWidth().let { if (scrollable) it.verticalScroll(rememberScrollState()) else it },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content,
                )
            }
        },
        confirmButton = {
            CompactActionButton(
                text = confirmText,
                primary = !danger,
                danger = danger,
                enabled = confirmEnabled,
                onClick = onConfirm,
            )
        },
        dismissButton = dismissText?.let { label ->
            {
                CompactActionButton(
                    text = label,
                    onClick = onDismissRequest,
                )
            }
        },
    )
}

/** 统一主题化对话框（兼容自定义 confirmButton / dismissButton / text 插槽，自动应用主题表面色、圆角与内容滚动保护）。 */
@Composable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    titleColor: Color? = null,
    scrollable: Boolean = true,
    text: @Composable () -> Unit,
) {
    AlertDialog(
        modifier = Modifier.border(
            width = if (D.cardStyle == "hardware_tactile") 1.15.dp else 0.9.dp,
            color = G.borderStrong.copy(alpha = if (G.dark) 0.78f else 0.62f),
            shape = D.dialogShape,
        ),
        onDismissRequest = onDismissRequest,
        containerColor = G.surfaceElevated,
        tonalElevation = 0.dp,
        shape = D.dialogShape,
        title = {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = titleColor ?: G.ink,
            )
        },
        text = {
            CompositionLocalProvider(LocalFlatCardContext provides true) {
                Column(
                    modifier = Modifier.fillMaxWidth().let { if (scrollable) it.verticalScroll(rememberScrollState()) else it },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    text()
                }
            }
        },
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

/** 统一二次确认弹窗（区分危险红色与中性强调色）。 */
@Composable
fun GaliaisConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    danger: Boolean = false,
    confirmEnabled: Boolean = true,
    dismissText: String? = "取消",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = confirmText,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
        danger = danger,
        dismissText = dismissText,
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = G.inkMuted)
    }
}

/** 统一空态占位卡片（默认居中大卡，compact=true 为图标锚定的紧凑行内轻卡）。 */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    if (compact) {
        CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(D.shape(10.dp))
                        .background(G.surfaceSubtle)
                        .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                    if (description.isNotBlank()) {
                        Text(description, style = MaterialTheme.typography.labelSmall, color = G.inkMuted)
                    }
                }
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    CompactActionButton(text = actionLabel, tonal = true, onClick = onAction)
                }
            }
        }
        return
    }
    CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 20.dp, vertical = 28.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(D.shape(12.dp))
                    .background(G.surfaceSubtle)
                    .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(22.dp))
            }
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, textAlign = TextAlign.Center)
            Text(description, style = MaterialTheme.typography.bodySmall, color = G.inkMuted, textAlign = TextAlign.Center)
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                PrimaryPillButton(actionLabel, onClick = onAction)
            }
        }
    }
}

/**
 * 通用懒挂载保活标签宿主（支持一级底栏与任意二级分段子页）：
 * - 每个 Tab 仅在首次访问时挂载，切换离开后保留组合槽位、LazyListState 与滚动位置，彻底消除 `Crossfade` 反复销毁/重建导致的卡顿；
 * - Layout 仅测量并放置当前活跃 Tab，隐藏页零绘制、零触控拦截、零无障碍穿透。
 */
@Composable
fun <T : Any> KeepAliveTabHost(
    activeTab: T,
    modifier: Modifier = Modifier,
    validTabs: Set<T>? = null,
    content: @Composable (T) -> Unit,
) {
    val visited = androidx.compose.runtime.remember { LinkedHashSet<T>() }
    visited.add(activeTab)
    if (validTabs != null) {
        visited.retainAll(validTabs)
    }
    val orderedTabs = visited.toList()
    val activeSlot = orderedTabs.indexOf(activeTab).coerceAtLeast(0)

    val parentPageActive = LocalPageAnimationsActive.current
    Layout(
        modifier = modifier,
        content = {
            orderedTabs.forEach { tabKey ->
                key(tabKey) {
                    CompositionLocalProvider(LocalPageAnimationsActive provides (parentPageActive && tabKey == activeTab)) {
                        Box(propagateMinConstraints = true) {
                            content(tabKey)
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val activeMeasurable = measurables.getOrNull(activeSlot)
        val placeable = activeMeasurable?.measure(constraints)
        val width = placeable?.width ?: constraints.minWidth
        val height = placeable?.height ?: constraints.minHeight
        layout(width, height) {
            placeable?.placeRelative(0, 0)
        }
    }
}

/** 索引重载版保活标签宿主（用于一级底栏等按索引管理的动态槽位）。 */
@Composable
fun KeepAliveTabHost(
    activeTab: Int,
    tabCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable (Int) -> Unit,
) {
    val safeCount = tabCount.coerceAtLeast(1)
    val safeActive = activeTab.coerceIn(0, safeCount - 1)
    val valid = androidx.compose.runtime.remember(safeCount) { (0 until safeCount).toSet() }
    KeepAliveTabHost(
        activeTab = safeActive,
        modifier = modifier,
        validTabs = valid,
        content = content,
    )
}

/** 全站共享线程安全时间格式化池：彻底消除列表滚动/高频重组中反复分配 SimpleDateFormat 带来的 GC 抖动。 */
object UiTimeFormat {
    private val dateIso = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    private val monthDayTime = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    private val monthDayTimeSec = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    private val timeSec = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    private val fullDateTime = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    fun formatDateIso(millis: Long): String = dateIso.get()!!.format(Date(millis))
    fun parseDateIso(day: String): Date? = runCatching { dateIso.get()!!.parse(day) }.getOrNull()
    fun formatMonthDayTime(millis: Long): String = monthDayTime.get()!!.format(Date(millis))
    fun formatMonthDayTimeSec(millis: Long): String = monthDayTimeSec.get()!!.format(Date(millis))
    fun formatTimeSec(millis: Long): String = timeSec.get()!!.format(Date(millis))
    fun formatFullDateTime(millis: Long): String = fullDateTime.get()!!.format(Date(millis))
}

/** 全站统一下拉选择字段（替代 4 种风格分裂的选择框）。 */
@Composable
fun PickerField(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "点击选择",
    enabled: Boolean = true,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label.isNotBlank()) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = G.inkMuted)
        }
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = D.fieldShape,
            color = if (enabled) G.surface else G.surfaceSubtle.copy(alpha = 0.62f),
            border = BorderStroke(D.borderWidth, G.borderStrong.copy(alpha = if (enabled) 0.65f else 0.40f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = value.ifBlank { placeholder },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (value.isNotBlank()) G.ink else G.inkSubtle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(GaliaisIcons.ChevronDown, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** 终端暗色语义令牌：避免浅色主题下默认深墨色 G.accent 在 #0B0E14 黑曜石终端底色上隐身（对比度仅 1.1:1）。 */
internal fun darkTerminalGaliaisColors(): GaliaisColors = galiaisColors(
    com.galiais.agent.engine.ThemeConfig(darkTone = "obsidian", accent = 0xFF7AA2F7L),
    dark = true,
)
