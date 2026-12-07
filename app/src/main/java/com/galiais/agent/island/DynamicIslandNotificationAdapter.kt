package com.galiais.agent.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import com.galiais.agent.MainActivity
import com.galiais.agent.R
import com.galiais.agent.VmRuntimeActionReceiver
import com.galiais.agent.VmRuntimeService
import org.json.JSONObject

/**
 * 系统原生灵动岛 / 实时更新通知构建器：
 * - Android 16+ (API 36+)：完整支持 Live Updates（`android.requestPromotedOngoing`、`setShortCriticalText`、`Notification.ProgressStyle`），
 *   原生覆盖 Pixel、三星 One UI Now Bar、ColorOS 16+ 流体云、HyperOS 3+ 超级岛、OriginOS 6+ 原子岛；
 * - 小米 HyperOS 2/3：附加标准 `miui.focus.param`（`param_v2` + `param_island`）与 `miui.focus.pics`；
 * - 魅族 Flyme：附加 `is_live` 与 `notification.live` 胶囊参数；
 * - 其他旧版本系统：自动优雅降级为带实时计时、进度与一键审批按钮的标准高优通知。
 */
internal object DynamicIslandNotificationAdapter {

    const val CHANNEL_ISLAND_LIVE = "solbraid-island-live"
    const val CHANNEL_ISLAND_ALERT = "solbraid-island-alert"
    const val NOTIFICATION_ID_ISLAND = 42
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    const val EXTRA_OPEN_CONV_ENGINE = "com.galiais.agent.EXTRA_OPEN_CONV_ENGINE"
    const val EXTRA_OPEN_CONV_ID = "com.galiais.agent.EXTRA_OPEN_CONV_ID"
    const val ACTION_INTERRUPT_CONV = "com.galiais.agent.INTERRUPT_CONV"
    const val ACTION_DISMISS_ISLAND = "com.galiais.agent.DISMISS_ISLAND"

    private const val COLOR_ACCENT_BLUE = 0xFF2563EB.toInt()
    private const val COLOR_ACCENT_AMBER = 0xFFD97706.toInt()
    private const val COLOR_ACCENT_GREEN = 0xFF10B981.toInt()
    private const val COLOR_ACCENT_RED = 0xFFDC2626.toInt()
    private const val COLOR_TRACK_MUTED = 0xFF64748B.toInt()

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        // Android 16 Live Updates 禁止 IMPORTANCE_MIN；使用 IMPORTANCE_DEFAULT + 静音实现无打扰胶囊常驻
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ISLAND_LIVE, "Agent 灵动岛实况", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Agent 思考、工具执行、进度与实时耗时状态胶囊"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ISLAND_ALERT, "Agent 审批与提问提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Agent 请求操作审批或等待你回答时立即置顶弹窗提醒"
                setShowBadge(true)
            },
        )
    }

    fun accentColorFor(phase: IslandPhase): Int = when (phase) {
        IslandPhase.APPROVAL, IslandPhase.QUESTION -> COLOR_ACCENT_AMBER
        IslandPhase.COMPLETED -> COLOR_ACCENT_GREEN
        IslandPhase.FAILED -> COLOR_ACCENT_RED
        else -> COLOR_ACCENT_BLUE
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_ISLAND) }
    }

    fun post(
        context: Context,
        state: DynamicIslandState,
        capabilities: DynamicIslandCapabilities,
        alertNow: Boolean,
    ) {
        if (!state.isActive) {
            cancel(context)
            return
        }
        ensureChannels(context)
        val notification = buildNotification(context, state, capabilities, alertNow)
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID_ISLAND, notification)
        }
    }

    fun buildOpenConversationIntent(context: Context, state: DynamicIslandState): Intent =
        Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            state.conversationKey?.let { key ->
                putExtra(EXTRA_OPEN_CONV_ENGINE, key.engine.id)
                putExtra(EXTRA_OPEN_CONV_ID, key.id)
            }
        }

    internal fun buildNotification(
        context: Context,
        state: DynamicIslandState,
        capabilities: DynamicIslandCapabilities,
        alertNow: Boolean,
    ): Notification {
        val channelId = if (state.isUrgent) CHANNEL_ISLAND_ALERT else CHANNEL_ISLAND_LIVE
        val iconRes = if (state.phase == IslandPhase.APPROVAL || state.phase == IslandPhase.QUESTION) {
            R.drawable.ic_notif_approval
        } else {
            R.drawable.ic_notif_runtime
        }
        val accentColor = accentColorFor(state.phase)
        val openPi = PendingIntent.getActivity(
            context,
            420,
            buildOpenConversationIntent(context, state),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = state.title.ifBlank { "Solbraid · ${state.chipText.ifBlank { "运行中" }}" }
        val subtitle = state.subtitle.ifBlank { state.conversationTitle.ifBlank { "点击查看会话" } }

        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openPi)
            .setOngoing(state.isOngoing)
            .setAutoCancel(!state.isOngoing)
            .setOnlyAlertOnce(!alertNow)
            .setCategory(if (state.isUrgent) Notification.CATEGORY_STATUS else Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        if (state.startedAtMs > 0L && state.isOngoing) {
            builder.setShowWhen(true)
            builder.setWhen(state.startedAtMs)
            builder.setUsesChronometer(true)
        } else {
            builder.setShowWhen(true)
            builder.setWhen(state.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
        }

        if (!state.isOngoing) {
            builder.setTimeoutAfter(if (state.phase == IslandPhase.FAILED) 6500L else 5500L)
        }

        // Android 16+ (API 36+) 原生 Live Updates 严格规范：
        // 必须带 android.requestPromotedOngoing=true，非 CustomView、非 Colorized、非 GroupSummary
        val promotedExtras = Bundle().apply {
            if (state.isOngoing) putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }
        builder.addExtras(promotedExtras)

        if (Build.VERSION.SDK_INT >= 36) {
            val chip = state.chipText.trim().take(7)
            if (chip.isNotEmpty()) builder.setShortCriticalText(chip)
            if (state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)) {
                val style = Notification.ProgressStyle()
                val pct = state.progressPercent
                if (pct != null) {
                    val done = pct.coerceIn(1, 99)
                    style.addProgressSegment(Notification.ProgressStyle.Segment(done).setColor(accentColor))
                    style.addProgressSegment(Notification.ProgressStyle.Segment(100 - done).setColor(COLOR_TRACK_MUTED))
                    style.setProgress(done)
                    style.setStyledByProgress(true)
                } else {
                    style.setProgressIndeterminate(true)
                }
                builder.setStyle(style)
            } else {
                builder.setStyle(Notification.BigTextStyle().bigText(subtitle))
            }
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(subtitle))
            if (state.phase in setOf(IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING)) {
                val pct = state.progressPercent
                if (pct != null) builder.setProgress(100, pct.coerceIn(0, 100), false)
                else builder.setProgress(0, 0, true)
            }
        }

        // 交互动作按钮
        attachActions(context, builder, state, openPi)

        // 厂商原生实况通知 / 超级岛扩展协议（按 ROM 精确注入，不污染无关系统）
        when (capabilities.rom) {
            IslandRomFlavor.XIAOMI_HYPEROS -> {
                val hyperExtras = Bundle().apply {
                    putString("miui.focus.param", buildHyperIslandParamJson(state))
                    putString("miui.focus.ticker", "Solbraid · ${state.chipText}")
                    putBundle(
                        "miui.focus.pics",
                        Bundle().apply {
                            putParcelable("miui.focus.pic_app", Icon.createWithResource(context, iconRes))
                        },
                    )
                }
                builder.addExtras(hyperExtras)
            }
            IslandRomFlavor.MEIZU_FLYME -> {
                val flymeLive = Bundle().apply {
                    putBoolean("is_live", true)
                    putInt("live_operation", 0)
                    putInt("live_type", 1)
                    putInt("capsule_status", 1)
                    putInt("capsule_type", 1)
                    putString("capsule_content", state.chipText.ifBlank { "运行中" })
                    putInt("capsule_bg_color", accentColor)
                    putInt("capsule_content_color", Color.WHITE)
                    putParcelable("capsule_icon", Icon.createWithResource(context, iconRes))
                }
                builder.addExtras(
                    Bundle().apply {
                        putBoolean("is_live", true)
                        putBundle("notification.live", flymeLive)
                    },
                )
            }
            else -> Unit
        }

        return builder.build()
    }

    private fun attachActions(
        context: Context,
        builder: Notification.Builder,
        state: DynamicIslandState,
        openPi: PendingIntent,
    ) {
        when (state.phase) {
            IslandPhase.APPROVAL -> {
                val action = state.approvalAction
                if (action != null && !state.isPreview) {
                    if (action.allowOnceSupported) {
                        val approvePi = PendingIntent.getBroadcast(
                            context,
                            421,
                            Intent(context, VmRuntimeActionReceiver::class.java)
                                .setAction(VmRuntimeService.APPROVE_REQ)
                                .putExtra(VmRuntimeService.EXTRA_ENGINE, action.engineId)
                                .putExtra(VmRuntimeService.EXTRA_REQ_ID, action.requestId),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        )
                        builder.addAction(Notification.Action.Builder(null, "允许本次", approvePi).build())
                    }
                    val denyPi = PendingIntent.getBroadcast(
                        context,
                        422,
                        Intent(context, VmRuntimeActionReceiver::class.java)
                            .setAction(VmRuntimeService.DENY_REQ)
                            .putExtra(VmRuntimeService.EXTRA_ENGINE, action.engineId)
                            .putExtra(VmRuntimeService.EXTRA_REQ_ID, action.requestId),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(Notification.Action.Builder(null, "拒绝", denyPi).build())
                } else {
                    builder.addAction(Notification.Action.Builder(null, "查看详情", openPi).build())
                }
            }
            IslandPhase.QUESTION -> {
                builder.addAction(Notification.Action.Builder(null, "立即回答", openPi).build())
            }
            IslandPhase.THINKING, IslandPhase.TOOL_RUNNING, IslandPhase.RESPONDING -> {
                builder.addAction(Notification.Action.Builder(null, "查看会话", openPi).build())
                val key = state.conversationKey
                if (key != null && !state.isPreview) {
                    val stopPi = PendingIntent.getBroadcast(
                        context,
                        423,
                        Intent(context, VmRuntimeActionReceiver::class.java)
                            .setAction(ACTION_INTERRUPT_CONV)
                            .putExtra(EXTRA_OPEN_CONV_ENGINE, key.engine.id)
                            .putExtra(EXTRA_OPEN_CONV_ID, key.id),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(Notification.Action.Builder(null, "中止任务", stopPi).build())
                }
            }
            else -> Unit
        }
    }

    /** 构建符合小米澎湃 OS 2/3 超级岛（HyperIsland）规范且严格小于 3072 字节的 `miui.focus.param` JSON。 */
    internal fun buildHyperIslandParamJson(state: DynamicIslandState): String {
        val accentHex = when (state.phase) {
            IslandPhase.APPROVAL, IslandPhase.QUESTION -> "#D97706"
            IslandPhase.COMPLETED -> "#10B981"
            IslandPhase.FAILED -> "#DC2626"
            else -> "#2563EB"
        }
        val title = DynamicIslandStateProjector.compactLine(state.title.ifBlank { "Solbraid" }, 32)
        val content = DynamicIslandStateProjector.compactLine(state.subtitle.ifBlank { state.chipText }, 64)
        val chip = state.chipText.ifBlank { "执行中" }.take(7)

        val picRef = JSONObject().put("type", 1).put("pic", "miui.focus.pic_app")
        val bigIslandArea = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picRef)
                    .put("textInfo", JSONObject().put("title", chip).put("frontTitle", state.engineLabel.ifBlank { "Solbraid" })),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", state.stepSummary ?: chip)
                    .put("content", DynamicIslandStateProjector.compactLine(state.conversationTitle.ifBlank { content }, 24)),
            )
        val smallIslandArea = JSONObject()
            .put("picInfo", picRef)
            .put("combinePicInfo", JSONObject().put("picInfo", picRef))
        val paramIsland = JSONObject()
            .put("islandProperty", 1)
            .put("bigIslandArea", bigIslandArea)
            .put("smallIslandArea", smallIslandArea)

        val baseInfo = JSONObject()
            .put("type", 2)
            .put("title", title)
            .put("content", content)
            .put("subTitle", state.stepSummary ?: state.engineLabel.ifBlank { "Solbraid" })
            .put("colorTitle", "#111318")
            .put("colorTitleDark", "#F3F4F8")
            .put("colorContent", "#5D6475")
            .put("colorContentDark", "#A1A7B8")

        val paramV2 = JSONObject()
            .put("protocol", 1)
            .put("business", "solbraid_agent")
            .put("ticker", "Solbraid · $chip")
            .put("tickerPic", "miui.focus.pic_app")
            .put("aodTitle", chip)
            .put("aodPic", "miui.focus.pic_app")
            .put("enableFloat", true)
            .put("updatable", true)
            .put("islandFirstFloat", state.isUrgent)
            .put("filterWhenNoPermission", false)
            .put("timeout", if (state.isOngoing) 600 else 6)
            .put("baseInfo", baseInfo)
            .put("param_island", paramIsland)

        state.progressPercent?.let { pct ->
            paramV2.put(
                "progressInfo",
                JSONObject()
                    .put("progress", pct.coerceIn(0, 100))
                    .put("colorProgress", accentHex),
            )
        }
        return JSONObject().put("param_v2", paramV2).toString()
    }
}
