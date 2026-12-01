package com.galiais.agent.ui

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun ProviderModelEffortsCard(app: GaliaisApplication, agentId: String) {
    val settings by app.settings.state.collectAsState()
    val kind = AgentCatalog.find(agentId)?.engineKind ?: return
    val provider = settings.provider(settings.defaultProviderIdFor(kind)) ?: return
    if (provider.isRoutingGroup) return
    val model = settings.defaultModelFor(kind) ?: provider.models.firstOrNull() ?: return
    val runtime by app.runtime.snapshot.collectAsState()
    var selected by remember(provider, model) { mutableStateOf(provider.reasoningEffortsFor(model)) }
    var edited by remember(provider, model) { mutableStateOf(false) }
    LaunchedEffect(provider, model, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        val reported = try { app.conversations.adapter(kind).models(null).selectedModel(model) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (!edited && reported != null) selected = reported.reasoningEfforts()
    }
    CrispCard {
        Text("服务商模型能力 · ${provider.name}", style = MaterialTheme.typography.titleSmall, color = G.ink)
        Text(model, style = MaterialTheme.typography.bodyMedium, color = G.ink)
        Text("自动使用模型报告的推理档位；无法获取时使用协议建议。这里保存的设置会覆盖自动结果，三个 Agent 共用。全部取消可隐藏推理选项。",
            style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            REASONING_EFFORT_VALUES.filterNot { it == "none" || it == "minimal" }.forEach { value ->
                SelectableChip(effortLabel(value), selected = value in selected, onClick = {
                    edited = true
                    selected = if (value in selected) selected - value else selected + value
                })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryPillButton("保存模型能力", onClick = {
                runCatching { app.settings.saveProvider(provider.copy(modelEfforts = provider.modelEfforts + (model to selected))) }
                    .onSuccess { app.conversations.notify("已保存 ${provider.name} / $model 的推理档位") }
                    .onFailure { app.conversations.notify("保存失败：${it.message}") }
            })
            SecondaryPillButton("恢复自动识别", onClick = {
                runCatching { app.settings.saveProvider(provider.copy(modelEfforts = provider.modelEfforts - model)) }
                    .onFailure { app.conversations.notify("保存失败：${it.message}") }
            })
        }
    }
}

@Composable
fun AgentConfigurationEntry(app: GaliaisApplication, agentId: String) {
    var open by remember { mutableStateOf(false) }
    CrispCard(onClick = { open = true }) {
        Text("配置文件与高级设置", style = MaterialTheme.typography.titleSmall, color = G.ink)
        Text("全局与项目配置 · 可视化／源码编辑 · 校验与恢复", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
    }
    if (open) Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
        AgentConfigurationEditor(app, agentId) { open = false }
    }
}

@Composable
private fun AgentConfigurationEditor(app: GaliaisApplication, agentId: String, onClose: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    var scope by remember { mutableStateOf("global") }
    var cwd by remember { mutableStateOf("/home/agent/workspace") }
    var cwdDraft by remember { mutableStateOf(cwd) }
    var files by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var directories by remember { mutableStateOf("") }
    var file by remember { mutableStateOf("") }
    var fileDraft by remember { mutableStateOf("") }
    var document by remember { mutableStateOf<JSONObject?>(null) }
    var draft by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf("") }
    var fields by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var visual by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var fieldEditor by remember { mutableStateOf<JSONObject?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var restorePrompt by remember { mutableStateOf(false) }
    var loadedLocation by remember { mutableStateOf("") }
    val dirty = draft != original
    fun change(action: () -> Unit) { if (busy) return; if (dirty) pending = action else action() }
    fun params() = jsonOf("agentId" to agentId, "scope" to scope, "cwd" to cwd, "file" to file,
        "content" to draft, "revision" to revision)
    fun accept(result: JSONObject) {
        document = result
        draft = result.optString("content")
        original = draft
        revision = result.optString("revision")
        fields = result.arr("fields").objects()
        val relative = result.optString("relative", file)
        val entry = jsonOf("file" to relative, "exists" to result.optBoolean("exists"), "format" to result.optString("format"))
        files = if (files.any { it.optString("file") == relative }) files.map { if (it.optString("file") == relative) entry else it } else files + entry
        error = result.optString("validationError", "")
        message = ""
    }
    fun run(action: suspend () -> Unit) {
        coroutineScope.launch {
            busy = true; error = ""; message = ""
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "操作失败" }
            finally { busy = false }
        }
    }
    fun openFile(name: String) = change {
        run {
            val result = app.runtime.hubRequest("agentConfig/read", params().put("file", name))
            file = name; fileDraft = name; accept(result)
        }
    }
    val close = { change(onClose) }
    BackHandler { close() }
    LaunchedEffect(scope, cwd, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        busy = true; error = ""
        try {
            val result = app.runtime.hubRequest("agentConfig/list", params())
            files = result.arr("files").objects()
            directories = result.arr("directories").strings().joinToString("、")
            if (loadedLocation != "$scope:$cwd") {
                document = null; file = ""; fileDraft = ""; draft = ""; original = ""; fields = emptyList()
                loadedLocation = "$scope:$cwd"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取失败" }
        finally { busy = false }
    }
    Surface(Modifier.fillMaxSize(), color = G.canvas) {
        SubPageScaffold(title = "${AgentCatalog.find(agentId)?.name ?: agentId} 配置", onBack = close, loading = busy) {
            Text("这里直接编辑 Agent 的原生配置。会话中明确选择的服务商、模型和权限优先于文件默认值。保存后新启动的 Agent 进程读取配置；已有会话可能仍沿用原设置。",
                style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
            if (!runtime.ready) {
                PrimaryPillButton("启动运行环境", enabled = runtime.bound && !runtime.busy, onClick = app.runtime::start)
            } else {
                AgentOptionChips("配置范围", listOf("global" to "全局", "project" to "项目"), scope) { next ->
                    if (next != null && next != scope) change { scope = next }
                }
                if (scope == "project") {
                    OutlinedTextField(cwdDraft, { cwdDraft = it }, label = { Text("项目绝对路径") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    SecondaryPillButton("读取项目配置", enabled = !busy && cwdDraft.isNotBlank(), onClick = { change { cwd = cwdDraft.trim() } })
                }
                SectionLabel("配置文件")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(files) { entry ->
                        val name = entry.optString("file")
                        SecondaryPillButton((if (name == file) "✓ " else "") + name + if (entry.optBoolean("exists")) "" else "（新建）",
                            enabled = !busy, onClick = { openFile(name) })
                    }
                }
                OutlinedTextField(fileDraft, { fileDraft = it }, label = { Text("配置文件相对路径") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                Text("可新建规则、命令或子代理文件：$directories", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                SecondaryPillButton("打开／新建", enabled = !busy && fileDraft.isNotBlank(), onClick = { openFile(fileDraft.trim()) })
            }
            if (error.isNotEmpty()) Text(error, color = G.danger, style = MaterialTheme.typography.bodySmall)
            if (message.isNotEmpty()) Text(message, color = G.success, style = MaterialTheme.typography.bodySmall)
            document?.let { doc ->
                SectionLabel(file + if (dirty) " · 未保存" else "")
                if (doc.optString("format") != "text") {
                    AgentOptionChips("编辑方式", listOf("source" to "源码", "visual" to "可视化"), if (visual) "visual" else "source") { mode ->
                        if (mode == "visual") run {
                            val result = app.runtime.hubRequest("agentConfig/validate", params())
                            fields = result.arr("fields").objects(); visual = true
                        } else visual = false
                    }
                }
                if (visual && doc.optString("format") != "text") {
                    Text("修改字段后会重新排版。TOML 注释请在源码模式保留；所有修改均可先查看源码再保存。", style = MaterialTheme.typography.bodySmall, color = G.inkMuted)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(fields) { field ->
                        CrispCard(onClick = { if (!busy) fieldEditor = field }) {
                            Text(field.optString("pointer"), style = MaterialTheme.typography.labelMedium, color = G.ink)
                            val sensitive = Regex("(?i)key|token|secret|password").containsMatchIn(field.optString("pointer"))
                            Text(if (sensitive) "••••••（点击编辑）" else field.optString("value").take(180),
                                style = MaterialTheme.typography.bodySmall, color = G.inkMuted, maxLines = 3)
                        }
                    }
                    }
                    SecondaryPillButton("添加配置字段", enabled = !busy, onClick = { fieldEditor = jsonOf("pointer" to "/", "kind" to "string", "value" to "") })
                } else {
                    OutlinedTextField(draft, { draft = it }, label = { Text("${doc.optString("format").uppercase()} 内容") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 500.dp), textStyle = LocalTextStyle.current.copy(fontFamily = Mono), enabled = !busy)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton("保存", enabled = !busy && (dirty || !doc.optBoolean("exists")), onClick = {
                        run { accept(app.runtime.hubRequest("agentConfig/write", params())); message = "已保存；旧版本已备份。新启动的 Agent 进程生效。" }
                    })
                    SecondaryPillButton("校验", enabled = !busy, onClick = {
                        run { app.runtime.hubRequest("agentConfig/validate", params()); message = "格式校验通过；具体选项是否受支持由当前 Agent 版本检查。" }
                    })
                    SecondaryPillButton("重新读取", enabled = !busy, onClick = { openFile(file) })
                    SecondaryPillButton("恢复上次保存前", enabled = !busy && doc.optBoolean("hasBackup"), onClick = { restorePrompt = true })
                    SecondaryPillButton("重新加载 Agent", enabled = !busy && !dirty, onClick = {
                        if (agentId == "antigravity") run {
                            app.runtime.hubRequest("agentConfig/reload", jsonOf("agentId" to agentId))
                            message = "已释放旧进程，下次发送消息读取新配置"
                        } else app.conversations.cliUpdates.reloadEngine(agentId)
                    })
                }
            }
        }
    }
    if (pending != null) AlertDialog(onDismissRequest = { pending = null }, title = { Text("放弃未保存的修改？") },
        text = { Text("当前草稿尚未写入配置文件。") },
        confirmButton = { TextButton(onClick = { val action = pending; pending = null; action?.invoke() }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { pending = null }) { Text("继续编辑") } })
    if (restorePrompt) AlertDialog(onDismissRequest = { restorePrompt = false }, title = { Text("恢复上一个版本？") },
        text = { Text("将替换当前配置和未保存草稿，当前磁盘版本会备份。") },
        confirmButton = { TextButton(onClick = { restorePrompt = false; run { accept(app.runtime.hubRequest("agentConfig/restore", params())); message = "已恢复上一个版本" } }) { Text("恢复") } },
        dismissButton = { TextButton(onClick = { restorePrompt = false }) { Text("取消") } })
    fieldEditor?.let { field ->
        ConfigFieldDialog(field, busy, error, onDismiss = { fieldEditor = null }) { pointer, kind, value, remove ->
            run {
                val result = app.runtime.hubRequest("agentConfig/editField", params().put("pointer", pointer).put("kind", kind).put("value", value).put("remove", remove))
                draft = result.optString("content"); fields = result.arr("fields").objects(); fieldEditor = null
            }
        }
    }
}

@Composable
private fun ConfigFieldDialog(field: JSONObject, busy: Boolean, error: String, onDismiss: () -> Unit, onApply: (String, String, String, Boolean) -> Unit) {
    var pointer by remember(field) { mutableStateOf(field.optString("pointer")) }
    var kind by remember(field) { mutableStateOf(field.optString("kind")) }
    var value by remember(field) { mutableStateOf(field.optString("value")) }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("编辑配置字段") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (error.isNotEmpty()) Text(error, color = G.danger, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(pointer, { pointer = it }, label = { Text("字段路径，如 /permissions/allow") }, enabled = !busy)
            AgentOptionChips("类型", listOf("string" to "文本", "boolean" to "开关", "literal" to "数值／数组／对象"), kind) { if (it != null) { kind = it; if (it == "boolean") value = "false" } }
            if (kind == "boolean") Switch(checked = value == "true", onCheckedChange = { value = it.toString() }, enabled = !busy)
            else OutlinedTextField(value, { value = it }, label = { Text(if (kind == "string") "值" else "原格式的值，如 1000 或 [\"read\"]") }, enabled = !busy, modifier = Modifier.heightIn(max = 300.dp))
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = { onApply(pointer, kind, value, false) }) { Text("应用到草稿") } },
        dismissButton = { Row { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }; TextButton(enabled = !busy, onClick = { onApply(pointer, kind, value, true) }) { Text("删除字段") } } })
}
