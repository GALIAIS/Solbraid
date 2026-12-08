package com.galiais.agent.engine.terminal

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 终端自适应排版模式：
 * - `AUTO_FIT`：竖屏自动微调精确浮点字号以完整容纳标准 80 列（彻底消除 MOTD/表格断词折行），横屏/平板自动恢复偏好字号并扩展列数；
 * - `WIDE_PAN`：保持舒适大字号，同时维持宽逻辑列宽（默认 ≥100 列），支持流畅水平平移浏览 `docker ps`/`df -h`/`ls -la`；
 * - `MANUAL`：按用户手调字号（0.5sp 精度）直接映射视口列数并触发原生软折行重排（Reflow）。
 */
enum class TerminalLayoutMode(
    val id: String,
    val label: String,
    val shortLabel: String,
) {
    AUTO_FIT("auto_fit", "自适应 80 列", "自适应"),
    WIDE_PAN("wide_pan", "宽屏横滑", "横滑"),
    MANUAL("manual", "自由字号", "自由");

    fun next(): TerminalLayoutMode = when (this) {
        AUTO_FIT -> WIDE_PAN
        WIDE_PAN -> MANUAL
        MANUAL -> AUTO_FIT
    }

    companion object {
        fun fromId(id: String?): TerminalLayoutMode = entries.firstOrNull { it.id == id } ?: AUTO_FIT
    }
}

/** 单次视口排版解析后的精确几何指标（纯数值结构，供 Canvas 绘制与 PTY Resize 共用）。 */
data class TerminalLayoutMetrics(
    val mode: TerminalLayoutMode,
    val effectiveFontSizeSp: Float,
    val effectiveTextSizePx: Float,
    val cellWidthPx: Float,
    val lineHeightPx: Float,
    val viewportCols: Int,
    val cols: Int,
    val rows: Int,
    val contentWidthPx: Float,
    val maxPanXPx: Float,
    val isHorizontallyScrollable: Boolean,
)

object TerminalLayoutCalculator {
    const val MIN_FONT_SIZE_SP = 7.5f
    const val MAX_FONT_SIZE_SP = 24.0f
    const val DEFAULT_FONT_SIZE_SP = 11.0f
    const val AUTO_FIT_TARGET_COLS = 80
    const val WIDE_PAN_TARGET_COLS = 100
    /** `CascadiaMonoNF-Regular.ttf` 实测字宽比 (`1200 / 2048 = 0.5859375`)。 */
    const val CASCADIA_ADVANCE_RATIO = 0.5859375f
    /** 行高比例 (`(1900 - (-480)) / 2048 * 1.15f`)，平衡中文/Emoji 行距与垂直密度。 */
    const val DEFAULT_LINE_HEIGHT_RATIO = 1.34f
    /** 窄屏/分屏自动缩放的最低可读逻辑字号（dp 基准，避免极窄分屏缩成蚁字）。 */
    private const val AUTO_FIT_MIN_FONT_DP = 7.2f

    /**
     * 计算当前视口下的最优字号、列数、行数及横滑范围。
     * @param viewportWidthPx 画布总像素宽度
     * @param viewportHeightPx 画布总像素高度
     * @param density Android 屏幕逻辑密度 (`dp -> px`)
     * @param fontScale Android 系统字体缩放 (`sp -> dp`)
     * @param preferredFontSizeSp 用户偏好的字号（sp）
     * @param mode 当前自适应模式
     * @param padHorizontalPx 左右内边距之和（像素）
     * @param padVerticalPx 上下内边距之和（像素）
     * @param advanceRatio 单字符宽度 / fontSizePx 实测比值
     * @param lineHeightRatio 行高 / fontSizePx 实测比值
     */
    fun compute(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        density: Float,
        fontScale: Float,
        preferredFontSizeSp: Float,
        mode: TerminalLayoutMode,
        padHorizontalPx: Float = 12f * density,
        padVerticalPx: Float = 6f * density,
        advanceRatio: Float = CASCADIA_ADVANCE_RATIO,
        lineHeightRatio: Float = DEFAULT_LINE_HEIGHT_RATIO,
        autoFitTargetCols: Int = AUTO_FIT_TARGET_COLS,
        wideTargetCols: Int = WIDE_PAN_TARGET_COLS,
    ): TerminalLayoutMetrics {
        val safeDensity = density.coerceAtLeast(0.5f)
        val safeFontScale = fontScale.coerceIn(0.75f, 2.0f)
        val spToPx = safeDensity * safeFontScale
        val safeAdv = advanceRatio.coerceIn(0.40f, 0.90f)
        val safeLh = lineHeightRatio.coerceIn(1.05f, 2.0f)

        val prefSp = preferredFontSizeSp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
        val prefPx = prefSp * spToPx
        val usableW = max(viewportWidthPx - padHorizontalPx, 60f * safeDensity)
        val usableH = max(viewportHeightPx - padVerticalPx, 48f * safeDensity)

        val effectivePx = when (mode) {
            TerminalLayoutMode.AUTO_FIT -> {
                val prefCellW = prefPx * safeAdv
                val colsAtPref = floor((usableW / prefCellW).toDouble()).toInt()
                if (colsAtPref >= autoFitTargetCols) {
                    prefPx
                } else {
                    // 精确命中目标列宽（留出极微亚像素余量防止 floor 掉到 79 列）
                    val targetCellW = (usableW - 0.5f) / autoFitTargetCols.toFloat()
                    val fitPx = targetCellW / safeAdv
                    val floorPx = AUTO_FIT_MIN_FONT_DP * safeDensity
                    min(prefPx, max(fitPx, floorPx))
                }
            }
            TerminalLayoutMode.WIDE_PAN, TerminalLayoutMode.MANUAL -> prefPx
        }

        val cellW = max(effectivePx * safeAdv, 4f)
        val lineH = max(effectivePx * safeLh, 10f)
        val viewportCols = floor((usableW / cellW).toDouble()).toInt().coerceIn(10, 500)
        val cols = when (mode) {
            TerminalLayoutMode.WIDE_PAN -> max(viewportCols, wideTargetCols).coerceIn(10, 500)
            TerminalLayoutMode.AUTO_FIT, TerminalLayoutMode.MANUAL -> viewportCols
        }
        val rows = floor((usableH / lineH).toDouble()).toInt().coerceIn(2, 300)
        val contentW = cols * cellW
        val maxPanX = max(0f, contentW - usableW)

        return TerminalLayoutMetrics(
            mode = mode,
            effectiveFontSizeSp = effectivePx / spToPx,
            effectiveTextSizePx = effectivePx,
            cellWidthPx = cellW,
            lineHeightPx = lineH,
            viewportCols = viewportCols,
            cols = cols,
            rows = rows,
            contentWidthPx = contentW,
            maxPanXPx = maxPanX,
            isHorizontallyScrollable = maxPanX > cellW * 0.5f,
        )
    }

    /** 估算任意尺寸容器下的初始 PTY 行列数（供首次建连即发送精准 PTY 尺寸，减少首屏折行错位）。 */
    fun estimateInitialDimensions(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        density: Float,
        fontScale: Float,
        preferredFontSizeSp: Float,
        mode: TerminalLayoutMode,
    ): Pair<Int, Int> {
        if (viewportWidthPx <= 0f || viewportHeightPx <= 0f) return 80 to 24
        val m = compute(
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            density = density,
            fontScale = fontScale,
            preferredFontSizeSp = preferredFontSizeSp,
            mode = mode,
        )
        return m.cols to m.rows
    }
}
