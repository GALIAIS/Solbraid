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
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.abs

/**
 * 应用自绘全局悬浮灵动岛（降级 / 通用模式）：
 * - 基于 `TYPE_APPLICATION_OVERLAY` 与 Android 11+ `createWindowContext`，适配居中挖孔与刘海屏安全区；
 * - 支持收起态胶囊（呼吸状态点 + 精简状态 + 实时计时）与点击平滑展开交互卡片（实时步骤进度 + 一键允许/拒绝/中止/跳转会话）；
 * - 支持点击外部自动收起、上滑胶囊临时隐藏、以及 12 秒无操作自动折叠。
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

    // 收起态胶囊视图
    private var pillRow: LinearLayout? = null
    private var pillDot: View? = null
    private var pillChip: TextView? = null
    private var pillMeta: TextView? = null

    // 展开态卡片视图
    private var expandedBox: LinearLayout? = null
    private var expDot: View? = null
    private var expEngine: TextView? = null
    private var expTimer: TextView? = null
    private var expCollapseBtn: TextView? = null
    private var expTitle: TextView? = null
    private var expSubtitle: TextView? = null
    private var expProgress: ProgressBar? = null
    private var expActionsRow: LinearLayout? = null
    private var expPrimaryBtn: TextView? = null
    private var expSecondaryBtn: TextView? = null
    private var expTertiaryBtn: TextView? = null

    private var currentState: DynamicIslandState = DynamicIslandState()
    private var currentOffsetYDp: Int = 6
    private var appliedOffsetYDp: Int = -1
    private var expanded: Boolean = false
    private var lastUrgentSignature: String? = null
    private var pendingRebindOnScreenOn: Boolean = false
    private var screenOnReceiverRegistered: Boolean = false

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            mainHandler.post {
                if (!currentState.isActive) return@post
                if (pendingRebindOnScreenOn || rootFrame != null) {
                    pendingRebindOnScreenOn = false
                    applyVisibleStateNow(currentState, currentOffsetYDp)
                }
            }
        }
    }

    private fun ensureScreenOnReceiverRegistered() {
        if (screenOnReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(screenOnReceiver, filter)
            }
            screenOnReceiverRegistered = true
        }
    }

    private fun unregisterScreenOnReceiver() {
        if (!screenOnReceiverRegistered) return
        screenOnReceiverRegistered = false
        runCatching { app.unregisterReceiver(screenOnReceiver) }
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
            ensureScreenOnReceiverRegistered()
            if (!isDisplayInteractive()) {
                // 息屏期仅记录最新状态并停止计时器，避免后台流式更新无意义地重绑 View/重建背景；亮屏后统一绑定一次。
                pendingRebindOnScreenOn = true
                mainHandler.removeCallbacks(timerTickRunnable)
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
            updateWindowOffsetY()
        }
        // 新审批或提问到达时自动微展一次，方便一键处理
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
        unregisterScreenOnReceiver()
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

    private fun ensureMounted(): Boolean {
        if (rootFrame != null) return true
        val ctx = overlayWindowContext()
        val wm = ctx.getSystemService(WindowManager::class.java) ?: app.getSystemService(WindowManager::class.java) ?: return false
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
            elevation = dp(ctx, 12f).toFloat()
            clipToPadding = false
        }

        // 收起态胶囊
        var downY = 0f
        var moved = false
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 13f), dp(ctx, 7f), dp(ctx, 14f), dp(ctx, 7f))
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downY = ev.rawY; moved = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawY - downY) > dp(ctx, 8f)) moved = true
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved && downY - ev.rawY > dp(ctx, 22f)) {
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
        val pDot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 8f), dp(ctx, 8f)).apply { marginEnd = dp(ctx, 8f) }
        }
        val pChip = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val pMeta = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B8C0D4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 8f)
            }
        }
        pill.addView(pDot)
        pill.addView(pChip)
        pill.addView(pMeta)

        // 展开态交互卡片
        val screenW = ctx.resources.displayMetrics.widthPixels
        val expandedWidth = minOf(dp(ctx, 336f), (screenW - dp(ctx, 24f)).coerceAtLeast(dp(ctx, 260f)))
        val exp = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 15f), dp(ctx, 12f), dp(ctx, 15f), dp(ctx, 13f))
            layoutParams = LinearLayout.LayoutParams(expandedWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eDot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 8f), dp(ctx, 8f)).apply { marginEnd = dp(ctx, 7f) }
        }
        val eEngine = TextView(ctx).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val eTimer = TextView(ctx).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(ctx, 6f), 0, dp(ctx, 8f), 0)
        }
        val eCollapse = TextView(ctx).apply {
            text = "收起"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(ctx, 8f), dp(ctx, 3f), dp(ctx, 8f), dp(ctx, 3f))
            setOnClickListener { setExpanded(false) }
        }
        header.addView(eDot)
        header.addView(eEngine)
        header.addView(eTimer)
        header.addView(eCollapse)

        val eTitle = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 6f), 0, dp(ctx, 2f))
        }
        val eSub = TextView(ctx).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val eProg = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 5f)).apply {
                topMargin = dp(ctx, 8f)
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

        exp.addView(header)
        exp.addView(eTitle)
        exp.addView(eSub)
        exp.addView(eProg)
        exp.addView(eActions)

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
            y = dp(ctx, currentOffsetYDp.toFloat())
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
            pillDot = pDot
            pillChip = pChip
            pillMeta = pMeta
            expandedBox = exp
            expDot = eDot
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
            true
        }.getOrDefault(false)
    }

    private fun makeActionPill(ctx: Context, primary: Boolean): TextView = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(typeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 12f), dp(ctx, 6f), dp(ctx, 12f), dp(ctx, 6f))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(ctx, 6f)
        }
    }

    private fun setExpanded(next: Boolean) {
        if (expanded == next) return
        expanded = next
        mainHandler.removeCallbacks(autoCollapseRunnable)
        rootFrame?.let { root ->
            runCatching {
                TransitionManager.beginDelayedTransition(
                    root,
                    AutoTransition().apply {
                        duration = 210L
                        interpolator = AccelerateDecelerateInterpolator()
                    },
                )
            }
        }
        bindViews()
        if (expanded && currentState.phase != IslandPhase.APPROVAL) {
            mainHandler.postDelayed(autoCollapseRunnable, 12_000L)
        }
    }

    private fun updateWindowOffsetY() {
        val root = rootFrame ?: return
        val lp = layoutParams ?: return
        lp.y = dp(root.context, currentOffsetYDp.toFloat())
        runCatching { windowManager?.updateViewLayout(root, lp) }
    }

    private fun bindViews() {
        val card = cardLayout ?: return
        val ctx = card.context
        val state = currentState
        val accent = DynamicIslandNotificationAdapter.accentColorFor(state.phase)

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#F40E1117"))
            cornerRadius = dp(ctx, if (expanded) 22f else 999f).toFloat()
            val borderAlpha = if (state.isUrgent) 0xCC else 0x55
            val borderColor = (borderAlpha shl 24) or (accent and 0x00FFFFFF)
            setStroke(dp(ctx, 1f), borderColor)
        }
        card.background = bg

        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
        }
        pillDot?.background = dotDrawable
        expDot?.background = dotDrawable.constantState?.newDrawable()?.mutate() ?: dotDrawable

        pillRow?.visibility = if (expanded) View.GONE else View.VISIBLE
        expandedBox?.visibility = if (expanded) View.VISIBLE else View.GONE

        pillChip?.text = state.chipText.ifBlank { "运行中" }
        expEngine?.text = buildString {
            append(state.engineLabel.ifBlank { "Solbraid" })
            if (state.isPreview) append(" · 预览")
            else if (state.activeTaskCount > 1) append(" · ${state.activeTaskCount} 任务")
        }
        expTitle?.text = state.title.ifBlank { state.conversationTitle.ifBlank { "Solbraid" } }
        expSubtitle?.text = state.subtitle.ifBlank { state.chipText }
        updateClockText()

        val prog = expProgress
        if (prog != null) {
            val showProg = state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)
            prog.visibility = if (showProg) View.VISIBLE else View.GONE
            if (showProg) {
                val pct = state.progressPercent
                prog.isIndeterminate = pct == null
                if (pct != null) prog.progress = pct.coerceIn(0, 100)
                prog.progressTintList = android.content.res.ColorStateList.valueOf(accent)
                prog.indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
            }
        }

        bindActionButtons(ctx, state, accent)
    }

    private fun bindActionButtons(ctx: Context, state: DynamicIslandState, accent: Int) {
        val pBtn = expPrimaryBtn ?: return
        val sBtn = expSecondaryBtn ?: return
        val tBtn = expTertiaryBtn ?: return

        fun styleBtn(btn: TextView, label: String?, fillColor: Int, onClick: (() -> Unit)?) {
            if (label == null || onClick == null) {
                btn.visibility = View.GONE
                btn.setOnClickListener(null)
            } else {
                btn.visibility = View.VISIBLE
                btn.text = label
                btn.background = GradientDrawable().apply {
                    setColor(fillColor)
                    cornerRadius = dp(ctx, 14f).toFloat()
                }
                btn.setOnClickListener { onClick() }
            }
        }

        val neutralFill = Color.parseColor("#2A303E")
        val dangerFill = Color.parseColor("#5C2026")
        when (state.phase) {
            IslandPhase.APPROVAL -> {
                val act = state.approvalAction
                if (act != null && !state.isPreview) {
                    styleBtn(
                        pBtn,
                        if (act.allowOnceSupported) "允许本次" else "打开审批",
                        accent,
                    ) {
                        if (act.allowOnceSupported) onApprove(act) else onOpenConversation(state)
                        setExpanded(false)
                    }
                    styleBtn(sBtn, "拒绝", dangerFill) {
                        onDeny(act)
                        setExpanded(false)
                    }
                    styleBtn(tBtn, "查看", neutralFill) {
                        onOpenConversation(state)
                        setExpanded(false)
                    }
                } else {
                    styleBtn(pBtn, "打开会话", accent) { onOpenConversation(state); setExpanded(false) }
                    styleBtn(sBtn, "关闭预览", neutralFill) { onDismiss() }
                    styleBtn(tBtn, null, neutralFill, null)
                }
            }
            IslandPhase.QUESTION -> {
                styleBtn(pBtn, "立即回答", accent) { onOpenConversation(state); setExpanded(false) }
                styleBtn(sBtn, "收起", neutralFill) { setExpanded(false) }
                styleBtn(tBtn, null, neutralFill, null)
            }
            IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING -> {
                styleBtn(pBtn, "打开会话", accent) { onOpenConversation(state); setExpanded(false) }
                if (!state.isPreview && state.conversationKey != null) {
                    styleBtn(sBtn, "中止任务", dangerFill) { onInterrupt(state); setExpanded(false) }
                } else {
                    styleBtn(sBtn, "关闭预览", neutralFill) { onDismiss() }
                }
                styleBtn(tBtn, null, neutralFill, null)
            }
            IslandPhase.COMPLETED, IslandPhase.FAILED -> {
                styleBtn(pBtn, "查看结果", accent) { onOpenConversation(state); setExpanded(false) }
                styleBtn(sBtn, "关闭", neutralFill) { onDismiss() }
                styleBtn(tBtn, null, neutralFill, null)
            }
            IslandPhase.IDLE -> {
                styleBtn(pBtn, null, neutralFill, null)
                styleBtn(sBtn, null, neutralFill, null)
                styleBtn(tBtn, null, neutralFill, null)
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
            String.format("%02d:%02d", sec / 60L, sec % 60L)
        } else {
            ""
        }
        val pillSub = when {
            state.stepSummary != null -> state.stepSummary
            timerStr.isNotEmpty() -> timerStr
            else -> ""
        }
        pillMeta?.text = pillSub
        pillMeta?.visibility = if (pillSub.isNotEmpty()) View.VISIBLE else View.GONE
        expTimer?.text = listOfNotNull(state.stepSummary, timerStr.takeIf { it.isNotEmpty() }).joinToString(" · ")
    }
}
