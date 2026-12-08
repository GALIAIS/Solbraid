package com.galiais.agent.island

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * 重构版极简纤薄悬浮灵动岛（Obsidian 曜石黑 + 挖孔自适应双翼 + 玻璃微光交互卡片）：
 * - 收起态固定 24–29dp 纤薄高度，居中挖孔机型自动贴合并左右双翼对称包裹摄像头（左翼微光轨道指示器 + 右翼精简态与等宽计时）；
 * - 点击经弹性过渡展开为精致 316dp 曜石黑圆角卡片（微光徽标、层级排版、3dp 极细进度条、磨砂玻璃操作胶囊与底部手势条）；
 * - 支持息屏自动暂停所有动画与计时器、点击外部/上滑快速收起或隐藏、以及 10 秒无操作自动折叠。
 */
internal class DynamicIslandOverlayController(
    private val app: Application,
    private val onOpenConversation: (DynamicIslandState) -> Unit,
    private val onApprove: (IslandApprovalAction) -> Unit,
    private val onDeny: (IslandApprovalAction) -> Unit,
    private val onInterrupt: (DynamicIslandState) -> Unit,
    private val onDismiss: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var rootFrame: FrameLayout? = null
    private var cardLayout: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var metrics: IslandLayoutMetrics = IslandLayoutMetrics(
        collapsedHeightDp = DynamicIslandDesign.SLIM_BASE_HEIGHT_DP,
        topOffsetDp = 6f,
        splitAroundCutout = false,
        cutoutGapDp = 0f,
        expandedWidthDp = 312f,
    )

    // 收起态纤薄胶囊视图
    private var pillRow: LinearLayout? = null
    private var pillGlyph: IslandGlyphView? = null
    private var pillCutoutGap: View? = null
    private var pillChip: TextView? = null
    private var pillMeta: TextView? = null

    // 展开态曜石黑交互卡片视图
    private var expandedBox: LinearLayout? = null
    private var expEmblemBox: FrameLayout? = null
    private var expGlyph: IslandGlyphView? = null
    private var expEngine: TextView? = null
    private var expTimer: TextView? = null
    private var expCollapseBtn: TextView? = null
    private var expTitle: TextView? = null
    private var expSubtitle: TextView? = null
    private var expProgress: IslandProgressTrackView? = null
    private var expActionsRow: LinearLayout? = null
    private var expPrimaryBtn: TextView? = null
    private var expSecondaryBtn: TextView? = null
    private var expTertiaryBtn: TextView? = null

    private var currentState: DynamicIslandState = DynamicIslandState()
    private var currentOffsetYDp: Int = 0
    private var appliedOffsetYDp: Int = -1
    private var expanded: Boolean = false
    private var lastUrgentSignature: String? = null
    private var pendingRebindOnScreenOn: Boolean = false
    private var screenReceiverRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> mainHandler.post {
                    mainHandler.removeCallbacks(timerTickRunnable)
                    pillGlyph?.setAnimating(false)
                    expGlyph?.setAnimating(false)
                    expProgress?.setAnimating(false)
                }
                Intent.ACTION_SCREEN_ON -> mainHandler.post {
                    if (!currentState.isActive) return@post
                    if (pendingRebindOnScreenOn || rootFrame != null) {
                        pendingRebindOnScreenOn = false
                        applyVisibleStateNow(currentState, currentOffsetYDp)
                    }
                }
            }
        }
    }

    private fun ensureScreenReceiverRegistered() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { app.unregisterReceiver(screenStateReceiver) }
    }

    private fun isDisplayInteractive(): Boolean =
        runCatching { app.getSystemService(PowerManager::class.java)?.isInteractive != false }.getOrDefault(true)

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            if (rootFrame == null || !currentState.isActive || !isDisplayInteractive()) return
            updateClockText()
            if (currentState.isOngoing && currentState.startedAtMs > 0L) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val autoCollapseRunnable = Runnable {
        if (expanded && currentState.phase != IslandPhase.APPROVAL) {
            setExpanded(false)
        }
    }

    fun update(state: DynamicIslandState, offsetYDp: Int) {
        mainHandler.post {
            if (!state.isActive || !runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)) {
                hideNow()
                return@post
            }
            currentState = state
            currentOffsetYDp = offsetYDp.coerceIn(0, 96)
            ensureScreenReceiverRegistered()
            if (!isDisplayInteractive()) {
                pendingRebindOnScreenOn = true
                mainHandler.removeCallbacks(timerTickRunnable)
                pillGlyph?.setAnimating(false)
                expGlyph?.setAnimating(false)
                expProgress?.setAnimating(false)
                return@post
            }
            pendingRebindOnScreenOn = false
            applyVisibleStateNow(state, currentOffsetYDp)
        }
    }

    private fun applyVisibleStateNow(state: DynamicIslandState, offsetYDp: Int) {
        if (!state.isActive || !runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)) {
            hideNow()
            return
        }
        currentState = state
        currentOffsetYDp = offsetYDp.coerceIn(0, 96)
        val mounted = ensureMounted()
        if (!mounted) return
        if (appliedOffsetYDp != currentOffsetYDp) {
            appliedOffsetYDp = currentOffsetYDp
            refreshMetricsAndOffset()
        }
        val urgentSig = if (state.phase == IslandPhase.APPROVAL || state.phase == IslandPhase.QUESTION) {
            "${state.phase}:${state.approvalAction?.requestId ?: state.title}:${state.pendingRequestCount}"
        } else null
        if (urgentSig != null && urgentSig != lastUrgentSignature) {
            lastUrgentSignature = urgentSig
            setExpanded(true)
        } else if (urgentSig == null && lastUrgentSignature != null) {
            lastUrgentSignature = null
            setExpanded(false)
        }
        bindViews()
        restartTimerTick()
    }

    fun hide() {
        mainHandler.post { hideNow() }
    }

    private fun hideNow() {
        mainHandler.removeCallbacks(timerTickRunnable)
        mainHandler.removeCallbacks(autoCollapseRunnable)
        unregisterScreenReceiver()
        pillGlyph?.setAnimating(false)
        expGlyph?.setAnimating(false)
        expProgress?.setAnimating(false)
        pendingRebindOnScreenOn = false
        appliedOffsetYDp = -1
        expanded = false
        lastUrgentSignature = null
        val view = rootFrame ?: return
        val wm = windowManager ?: app.getSystemService(WindowManager::class.java)
        rootFrame = null
        cardLayout = null
        layoutParams = null
        windowManager = null
        runCatching { wm?.removeViewImmediate(view) }
    }

    private fun overlayWindowContext(): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = app.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return runCatching {
                    app.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                }.getOrDefault(app)
            }
        }
        return app
    }

    private fun dp(ctx: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics).toInt()

    private fun dpF(ctx: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics)

    private fun measureDeviceMetrics(ctx: Context, wm: WindowManager): IslandLayoutMetrics {
        val dm = ctx.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val screenWPx = dm.widthPixels
        val screenWDp = screenWPx / density

        var cutoutWDp = 0f
        var cutoutHDp = 0f
        var cutoutTopDp = 0f
        var cutoutCentered = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val topRect = wm.currentWindowMetrics.windowInsets.displayCutout?.boundingRectTop
                if (topRect != null && !topRect.isEmpty) {
                    cutoutWDp = topRect.width() / density
                    cutoutHDp = topRect.height() / density
                    cutoutTopDp = topRect.top / density
                    cutoutCentered = DynamicIslandDesign.isCutoutHorizontallyCentered(
                        cutoutLeftPx = topRect.left,
                        cutoutRightPx = topRect.right,
                        screenWidthPx = screenWPx,
                        tolerancePx = dpF(ctx, 14f),
                    )
                }
            }
        }
        return DynamicIslandDesign.computeLayoutMetrics(
            screenWidthDp = screenWDp,
            cutoutWidthDp = cutoutWDp,
            cutoutHeightDp = cutoutHDp,
            cutoutTopDp = cutoutTopDp,
            cutoutCentered = cutoutCentered,
            userOffsetYDp = currentOffsetYDp,
        )
    }

    private fun ensureMounted(): Boolean {
        if (rootFrame != null) return true
        val ctx = overlayWindowContext()
        val wm = ctx.getSystemService(WindowManager::class.java) ?: app.getSystemService(WindowManager::class.java) ?: return false
        metrics = measureDeviceMetrics(ctx, wm)

        val root = object : FrameLayout(ctx) {
            override fun onTouchEvent(event: MotionEvent?): Boolean {
                if (event?.action == MotionEvent.ACTION_OUTSIDE && expanded) {
                    setExpanded(false)
                    return true
                }
                return super.onTouchEvent(event)
            }
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpF(ctx, 14f)
            clipToPadding = false
            clipChildren = true
        }

        // ── 1. 收起态纤薄胶囊（24..29dp，居中挖孔自动左右等宽双翼对称，确保挖孔严格居中零遮挡） ──
        var downY = 0f
        var moved = false
        val pillHeightPx = dp(ctx, metrics.collapsedHeightDp)
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pillHeightPx)
            if (!metrics.splitAroundCutout) {
                setPadding(dp(ctx, 9f), 0, dp(ctx, 10f), 0)
            }
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downY = ev.rawY; moved = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawY - downY) > dp(ctx, 7f)) moved = true
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved && downY - ev.rawY > dp(ctx, 20f)) {
                            onDismiss()
                        } else if (!moved) {
                            setExpanded(true)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        val glyphSizePx = dp(ctx, 14f)
        val pGlyph = IslandGlyphView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(glyphSizePx, glyphSizePx)
        }
        val pGap = View(ctx).apply {
            visibility = if (metrics.splitAroundCutout) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(ctx, metrics.cutoutGapDp), 1)
        }
        val pChip = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val pMeta = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            maxLines = 1
        }
        if (metrics.splitAroundCutout) {
            // 左右翼等宽 54dp，确保中段 pGap 数学上绝对居中覆盖前置摄像头挖孔
            val wingWidthPx = dp(ctx, 54f)
            val leftWing = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 7f), 0, dp(ctx, 2f), 0)
                layoutParams = LinearLayout.LayoutParams(wingWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            pMeta.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(ctx, 4f) }
            leftWing.addView(pGlyph)
            leftWing.addView(pMeta)

            val rightWing = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 2f), 0, dp(ctx, 8f), 0)
                layoutParams = LinearLayout.LayoutParams(wingWidthPx, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            pChip.gravity = Gravity.END
            rightWing.addView(pChip)

            pill.addView(leftWing)
            pill.addView(pGap)
            pill.addView(rightWing)
        } else {
            pChip.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 5.5f)
            }
            pMeta.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 5f)
            }
            pill.addView(pGlyph)
            pill.addView(pChip)
            pill.addView(pMeta)
        }

        // ── 2. 展开态曜石黑微光交互卡片 ──
        val expandedWidthPx = dp(ctx, metrics.expandedWidthDp)
        var expDownY = 0f
        var expSwipedUp = false
        val exp = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 14f), dp(ctx, 12f), dp(ctx, 14f), dp(ctx, 9f))
            layoutParams = LinearLayout.LayoutParams(expandedWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { expDownY = ev.rawY; expSwipedUp = false; false }
                    MotionEvent.ACTION_MOVE -> {
                        if (expDownY - ev.rawY > dp(ctx, 26f)) expSwipedUp = true
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        if (expSwipedUp) {
                            setExpanded(false)
                            true
                        } else false
                    }
                    else -> false
                }
            }
        }

        // 顶部身份行：微光徽标容器 + 引擎状态/标题双行 + 圆形收起钮
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val emblemBox = FrameLayout(ctx).apply {
            val s = dp(ctx, 30f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = dp(ctx, 10f) }
        }
        val eGlyph = IslandGlyphView(ctx).apply {
            val g = dp(ctx, 17f)
            layoutParams = FrameLayout.LayoutParams(g, g, Gravity.CENTER)
        }
        emblemBox.addView(eGlyph)

        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eEngine = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.paletteFor(IslandPhase.THINKING).softAccentText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val eTimer = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setPadding(dp(ctx, 6f), 0, dp(ctx, 6f), 0)
        }
        metaRow.addView(eEngine)
        metaRow.addView(eTimer)

        val eTitle = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 2f), dp(ctx, 4f), 0)
        }
        titleCol.addView(metaRow)
        titleCol.addView(eTitle)

        val eCollapse = TextView(ctx).apply {
            text = "×"
            setTextColor(DynamicIslandDesign.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            val btnSize = dp(ctx, 26f)
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(DynamicIslandDesign.CLOSE_BG_COLOR)
            }
            contentDescription = "收起灵动岛"
            setOnClickListener { setExpanded(false) }
        }
        header.addView(emblemBox)
        header.addView(titleCol)
        header.addView(eCollapse)

        val eSub = TextView(ctx).apply {
            setTextColor(DynamicIslandDesign.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setLineSpacing(dpF(ctx, 2f), 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 7f)
            }
        }
        val eProg = IslandProgressTrackView(ctx).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 3f)).apply {
                topMargin = dp(ctx, 9f)
            }
        }
        val eActions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 10f)
            }
        }
        val primary = makeActionPill(ctx, primary = true)
        val secondary = makeActionPill(ctx, primary = false)
        val tertiary = makeActionPill(ctx, primary = false)
        eActions.addView(primary)
        eActions.addView(secondary)
        eActions.addView(tertiary)

        val grabHandle = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 26f), dp(ctx, 2.5f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(ctx, 8f)
            }
            background = GradientDrawable().apply {
                setColor(DynamicIslandDesign.HANDLE_COLOR)
                cornerRadius = dpF(ctx, 99f)
            }
        }

        exp.addView(header)
        exp.addView(eSub)
        exp.addView(eProg)
        exp.addView(eActions)
        exp.addView(grabHandle)

        card.addView(pill)
        card.addView(exp)
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(ctx, metrics.topOffsetDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return runCatching {
            wm.addView(root, lp)
            windowManager = wm
            rootFrame = root
            cardLayout = card
            layoutParams = lp
            pillRow = pill
            pillGlyph = pGlyph
            pillCutoutGap = pGap
            pillChip = pChip
            pillMeta = pMeta
            expandedBox = exp
            expEmblemBox = emblemBox
            expGlyph = eGlyph
            expEngine = eEngine
            expTimer = eTimer
            expCollapseBtn = eCollapse
            expTitle = eTitle
            expSubtitle = eSub
            expProgress = eProg
            expActionsRow = eActions
            expPrimaryBtn = primary
            expSecondaryBtn = secondary
            expTertiaryBtn = tertiary
            appliedOffsetYDp = currentOffsetYDp
            true
        }.getOrDefault(false)
    }

    private fun makeActionPill(ctx: Context, primary: Boolean): TextView = TextView(ctx).apply {
        setTextColor(DynamicIslandDesign.TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.create("sans-serif-medium", if (primary) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        val h = dp(ctx, 31f)
        setPadding(dp(ctx, 10f), 0, dp(ctx, 10f), 0)
        layoutParams = LinearLayout.LayoutParams(0, h, 1f)
    }

    private fun setExpanded(next: Boolean) {
        if (expanded == next) return
        expanded = next
        mainHandler.removeCallbacks(autoCollapseRunnable)
        rootFrame?.let { root ->
            runCatching {
                val morph = TransitionSet().apply {
                    ordering = TransitionSet.ORDERING_TOGETHER
                    addTransition(ChangeBounds())
                    addTransition(Fade(Fade.IN))
                    duration = 230L
                    interpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
                }
                TransitionManager.beginDelayedTransition(root, morph)
            }
        }
        bindViews()
        if (expanded && currentState.phase != IslandPhase.APPROVAL) {
            mainHandler.postDelayed(autoCollapseRunnable, 10_000L)
        }
    }

    private fun refreshMetricsAndOffset() {
        val root = rootFrame ?: return
        val wm = windowManager ?: return
        val lp = layoutParams ?: return
        metrics = measureDeviceMetrics(root.context, wm)
        lp.y = dp(root.context, metrics.topOffsetDp)
        runCatching { wm.updateViewLayout(root, lp) }
    }

    private fun bindViews() {
        val card = cardLayout ?: return
        val ctx = card.context
        val state = currentState
        val palette = DynamicIslandDesign.paletteFor(state.phase)
        val interactive = isDisplayInteractive()

        // 曜石黑基底 + 0.5dp 极细微光玻璃边
        card.background = GradientDrawable().apply {
            setColor(if (expanded) DynamicIslandDesign.SURFACE_EXPANDED else DynamicIslandDesign.SURFACE_COLLAPSED)
            cornerRadius = dpF(ctx, if (expanded) 26f else 999f)
            val strokePx = dp(ctx, 0.6f).coerceAtLeast(1)
            setStroke(strokePx, palette.rimStrokeColor)
        }

        pillRow?.visibility = if (expanded) View.GONE else View.VISIBLE
        expandedBox?.visibility = if (expanded) View.VISIBLE else View.GONE

        // 仅在对应视图可见且亮屏时开启动画，彻底零后台渲染开销
        pillGlyph?.bind(state.phase, palette.accentColor, state.progressPercent, animate = !expanded && interactive)
        expGlyph?.bind(state.phase, palette.accentColor, state.progressPercent, animate = expanded && interactive)
        expEmblemBox?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.emblemFillColor)
            setStroke(dp(ctx, 0.6f).coerceAtLeast(1), palette.emblemStrokeColor)
        }

        pillChip?.text = state.chipText.ifBlank { "执行中" }
        expEngine?.setTextColor(palette.softAccentText)
        expEngine?.text = buildString {
            append(state.engineLabel.ifBlank { "Solbraid" })
            val phaseTag = state.chipText.takeIf { it.isNotBlank() }
            if (phaseTag != null) append(" · ").append(phaseTag)
            if (state.isPreview) append(" · 预览")
            else if (state.activeTaskCount > 1) append(" · ${state.activeTaskCount} 任务")
        }
        expTitle?.text = state.conversationTitle.ifBlank { state.title.ifBlank { "Solbraid" } }
        expSubtitle?.text = state.subtitle.ifBlank { state.title.ifBlank { state.chipText } }
        updateClockText()

        val prog = expProgress
        if (prog != null) {
            val showProg = expanded && state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)
            prog.visibility = if (showProg) View.VISIBLE else View.GONE
            prog.bind(palette.accentColor, state.progressPercent, animate = showProg && interactive)
        }

        bindActionButtons(ctx, state, palette)
    }

    private fun bindActionButtons(ctx: Context, state: DynamicIslandState, palette: IslandVisualPalette) {
        val pBtn = expPrimaryBtn ?: return
        val sBtn = expSecondaryBtn ?: return
        val tBtn = expTertiaryBtn ?: return

        fun styleBtn(
            btn: TextView,
            label: String?,
            fillColor: Int,
            strokeColor: Int,
            textColor: Int,
            marginEndDp: Float,
            onClick: (() -> Unit)?,
        ) {
            if (label == null || onClick == null) {
                btn.visibility = View.GONE
                btn.setOnClickListener(null)
            } else {
                btn.visibility = View.VISIBLE
                btn.text = label
                btn.setTextColor(textColor)
                (btn.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(ctx, marginEndDp)
                btn.background = GradientDrawable().apply {
                    setColor(fillColor)
                    cornerRadius = dpF(ctx, 999f)
                    if (strokeColor != Color.TRANSPARENT) {
                        setStroke(dp(ctx, 0.6f).coerceAtLeast(1), strokeColor)
                    }
                }
                btn.setOnClickListener { onClick() }
            }
        }

        when (state.phase) {
            IslandPhase.APPROVAL -> {
                val act = state.approvalAction
                if (act != null && !state.isPreview) {
                    styleBtn(
                        pBtn,
                        if (act.allowOnceSupported) "允许本次" else "打开审批",
                        palette.accentColor,
                        Color.TRANSPARENT,
                        palette.primaryBtnText,
                        7f,
                    ) {
                        if (act.allowOnceSupported) onApprove(act) else onOpenConversation(state)
                        setExpanded(false)
                    }
                    styleBtn(
                        sBtn,
                        "拒绝",
                        DynamicIslandDesign.DANGER_BTN_FILL,
                        DynamicIslandDesign.DANGER_BTN_STROKE,
                        DynamicIslandDesign.DANGER_BTN_TEXT,
                        7f,
                    ) {
                        onDeny(act)
                        setExpanded(false)
                    }
                    styleBtn(
                        tBtn,
                        "详情",
                        DynamicIslandDesign.GLASS_BTN_FILL,
                        DynamicIslandDesign.GLASS_BTN_STROKE,
                        DynamicIslandDesign.TEXT_PRIMARY,
                        0f,
                    ) {
                        onOpenConversation(state)
                        setExpanded(false)
                    }
                } else {
                    styleBtn(pBtn, "打开会话", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                        onOpenConversation(state); setExpanded(false)
                    }
                    styleBtn(sBtn, "结束预览", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                        onDismiss()
                    }
                    styleBtn(tBtn, null, 0, 0, 0, 0f, null)
                }
            }
            IslandPhase.QUESTION -> {
                styleBtn(pBtn, "立即回答", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                styleBtn(sBtn, "稍后", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                    setExpanded(false)
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING -> {
                styleBtn(pBtn, "查看会话", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                if (!state.isPreview && state.conversationKey != null) {
                    styleBtn(
                        sBtn,
                        "中止任务",
                        DynamicIslandDesign.DANGER_BTN_FILL,
                        DynamicIslandDesign.DANGER_BTN_STROKE,
                        DynamicIslandDesign.DANGER_BTN_TEXT,
                        0f,
                    ) {
                        onInterrupt(state); setExpanded(false)
                    }
                } else {
                    styleBtn(sBtn, "结束预览", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                        onDismiss()
                    }
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.COMPLETED, IslandPhase.FAILED -> {
                styleBtn(pBtn, "查看结果", palette.accentColor, Color.TRANSPARENT, palette.primaryBtnText, 7f) {
                    onOpenConversation(state); setExpanded(false)
                }
                styleBtn(sBtn, "关闭", DynamicIslandDesign.GLASS_BTN_FILL, DynamicIslandDesign.GLASS_BTN_STROKE, DynamicIslandDesign.TEXT_PRIMARY, 0f) {
                    onDismiss()
                }
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
            IslandPhase.IDLE -> {
                styleBtn(pBtn, null, 0, 0, 0, 0f, null)
                styleBtn(sBtn, null, 0, 0, 0, 0f, null)
                styleBtn(tBtn, null, 0, 0, 0, 0f, null)
            }
        }
    }

    private fun restartTimerTick() {
        mainHandler.removeCallbacks(timerTickRunnable)
        if (currentState.isOngoing && currentState.startedAtMs > 0L && isDisplayInteractive()) {
            mainHandler.postDelayed(timerTickRunnable, 1000L)
        }
    }

    private fun updateClockText() {
        val state = currentState
        val timerStr = if (state.isOngoing && state.startedAtMs > 0L) {
            val sec = ((System.currentTimeMillis() - state.startedAtMs).coerceAtLeast(0L)) / 1000L
            DynamicIslandDesign.formatCompactClock(sec)
        } else {
            ""
        }
        // 左翼等宽空间展示紧凑等宽计时或进度（如 0:18 / 3/5），右翼展示精简状态词，视觉左右完全均衡
        val pillSub = when {
            state.stepSummary != null -> state.stepSummary.replace(" 步", "").replace(" ", "")
            timerStr.isNotEmpty() -> timerStr
            else -> ""
        }
        pillMeta?.text = pillSub
        pillMeta?.visibility = if (pillSub.isNotEmpty()) View.VISIBLE else View.GONE
        expTimer?.text = listOfNotNull(state.stepSummary, timerStr.takeIf { it.isNotEmpty() }).joinToString(" · ")
    }
}
