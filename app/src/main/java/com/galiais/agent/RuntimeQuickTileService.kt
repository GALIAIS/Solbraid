package com.galiais.agent

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.galiais.agent.engine.RuntimeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 系统控制中心快捷磁贴：
 * - 声明 ACTIVE_TILE 并结合监听周期实时订阅运行状态；
 * - 运行中点击停止运行环境与 Agent（开启待命常驻时切入待命态）；
 * - 待命中 / 已停止点击立即拉起运行环境与 Agent。
 */
class RuntimeQuickTileService : TileService() {

    private var listenScope: CoroutineScope? = null
    private var collectJob: Job? = null

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, RuntimeQuickTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val app = applicationContext as? GaliaisApplication
        if (app == null) {
            syncTileState(null)
            return
        }
        syncTileState(app.runtime.snapshot.value)
        collectJob?.cancel()
        val scope = listenScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { listenScope = it }
        collectJob = scope.launch {
            app.runtime.snapshot.collectLatest { snap ->
                syncTileState(snap)
            }
        }
    }

    override fun onStopListening() {
        collectJob?.cancel()
        collectJob = null
        listenScope?.cancel()
        listenScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? GaliaisApplication ?: return
        val snap = app.runtime.snapshot.value
        when {
            snap.busy -> Unit
            snap.ready -> app.runtime.stop()
            else -> app.runtime.start()
        }
        syncTileState(app.runtime.snapshot.value)
    }

    private fun syncTileState(snap: RuntimeSnapshot?) {
        val tile = qsTile ?: return
        val state = snap?.state ?: "stopped"
        tile.icon = Icon.createWithResource(this, statusIcon())
        tile.label = getString(R.string.runtime_tile_label)
        when {
            snap?.ready == true -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "运行中"
                }
            }
            snap?.busy == true -> {
                tile.state = Tile.STATE_UNAVAILABLE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = if (state == "stopping") "停止中" else "启动中"
                }
            }
            state == "standby" -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "待命中"
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "已停止"
                }
            }
        }
        tile.updateTile()
    }
}
