package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.launch

/** 移动端开发者悬浮调试工具套件（Activity 实时监测 · 控件布局检查器 · 屏幕取色器）。 */
@Composable
internal fun DebugFloatingToolsCard(app: GaliaisApplication) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val state by app.devFloatingTools.state.collectAsState()
    val hasOverlay = Settings.canDrawOverlays(context)

    fun copy(label: String, text: String) {
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText(label, text).toClipEntry())
            app.conversations.notify("已复制$label")
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("悬浮开发者工具箱", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                    if (state.activityMonitorRunning || state.layoutInspectorRunning || state.colorPickerRunning) {
                        CompactActionButton("全部关闭", danger = true, onClick = { app.devFloatingTools.stopAll() })
                    }
                }
                if (!hasOverlay) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint, border = BorderStroke(D.hairline, G.warning.copy(alpha = 0.45f))) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("悬浮工具需要「显示在其他应用上层」权限", style = SolTheme.typography.labelSmall, color = G.ink, modifier = Modifier.weight(1f))
                            CompactActionButton("去授权", primary = true, onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            })
                        }
                    }
                }
                SettingsToggleRow(
                    title = "当前 Activity 实时记录器",
                    subtitle = "显示前台应用包名和 Activity，可点击复制",
                    checked = state.activityMonitorRunning,
                    onCheckedChange = { app.devFloatingTools.toggleActivityMonitor() },
                )
                SettingsToggleRow(
                    title = "可视化控件布局检查器",
                    subtitle = "读取界面层级，点选控件查看类名、ID 和边界",
                    checked = state.layoutInspectorRunning,
                    onCheckedChange = { app.devFloatingTools.toggleLayoutInspector() },
                )
                SettingsToggleRow(
                    title = "屏幕像素放大镜取色器",
                    subtitle = "拖拽放大镜逐像素取色，输出 HEX 与 RGB 数值",
                    checked = state.colorPickerRunning,
                    onCheckedChange = { app.devFloatingTools.toggleColorPicker() },
                )
                state.statusMessage?.let { msg ->
                    Text(msg, style = SolTheme.typography.labelSmall, color = G.accent)
                }
            }
        }

        state.lastPickedColor?.let { c ->
            CrispCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(D.shape(8.dp))
                            .background(Color(c.argb)),
                    )
                    Column(Modifier.weight(1f)) {
                        Text("最近取色 · ${c.hex}", fontFamily = Mono, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text("${c.rgb} · 坐标 ${c.x}, ${c.y}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    }
                    CompactActionButton("复制 HEX", tonal = true, onClick = { copy("色值", c.hex) })
                }
            }
        }

        state.lastInspectedWidget?.let { w ->
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("最近检查控件", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton("复制详情", onClick = {
                            copy("控件信息", "${w.className}\nid=${w.resourceId}\ntext=${w.text}\nbounds=${w.bounds}\npkg=${w.packageName}")
                        })
                    }
                    Text(w.className, style = SolTextRole.CodeCaption.style(), color = G.accent)
                    if (w.resourceId.isNotBlank()) Text("ID: ${w.resourceId}", style = SolTextRole.CodeCaption.style(), color = G.ink)
                    if (w.text.isNotBlank()) Text("Text: ${w.text}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("Bounds: ${w.bounds} · clickable=${w.clickable}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                }
            }
        }

        if (state.activityHistory.isNotEmpty()) {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("Activity 历史记录 · ${state.activityHistory.size}", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink)
                    state.activityHistory.take(15).forEach { entry ->
                        val full = "${entry.packageName}/${entry.activityName}"
                        Surface(
                            onClick = { copy("Activity", full) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(7.dp),
                            color = G.surfaceSubtle,
                        ) {
                            Text(full, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                        }
                    }
                }
            }
        }
    }
}
