package com.sumiri.gss.service

import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.ui.TASK_SYNC_ALL_ID

/**
 * 控制中心磁贴：点一下 = 自动判定该【推送】还是【同步】并执行。
 *
 * 状态约定（按你的要求）：
 *  - 未激活：空闲
 *  - 激活：正在同步，**颜色由系统决定**（可能是蓝色 / 绿色 / 黄色），这里只调 setState
 *  - 同步结束后自动回到未激活
 *
 * 锁屏：不做任何拦截，点击照常触发（与系统默认行为一致）。
 *
 * 状态来源统一为进程级单例 [SyncRunState]；本类不保存任何自己的运行标记。
 */
class SyncTileService : TileService() {

    companion object {
        private const val TAG = "GameSS.SyncTile"

        /** 处于「监听」状态的磁贴实例，用于服务结束后主动刷新外观 */
        private val listening = mutableSetOf<SyncTileService>()

        /** 刷新所有正在监听的磁贴外观（由前台服务在状态变化时调用） */
        fun refreshStates() {
            val snapshot = synchronized(listening) { listening.toList() }
            snapshot.forEach { service -> runCatching { service.applyTileState() } }
        }
    }

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun onTileAdded() {
        super.onTileAdded()
        applyTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        synchronized(listening) { listening.add(this) }
        // 面板重新展开时必须重新拉取真实状态，
        // 否则同步在面板关闭期间结束时，磁贴会停留在「激活」外观。
        applyTileState()
        // 服务可能刚提交、状态尚未落定，稍后再对齐一次
        applyTileStateSoon()
    }

    override fun onStopListening() {
        synchronized(listening) { listening.remove(this) }
        super.onStopListening()
    }

    override fun onDestroy() {
        synchronized(listening) { listening.remove(this) }
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        Log.d(TAG, "onClick: active=${SyncRunState.isActive()}")

        // 已经在跑：不重复启动，但要刷新一下外观给出反馈（不静默）
        if (SyncRunState.isActive()) {
            Log.d(TAG, "onClick ignored: already running")
            applyTileState()
            return
        }

        // 直接在本进程内执行同步，而不是再 `startForegroundService`。
        // 原因：部分 ROM（含荣耀）会拒绝从磁贴 / 后台启动前台服务，
        // 表现为「点击后什么也没发生」。磁贴被点击时应用已被用户交互唤醒，
        // 在自身进程里跑协程不存在后台启动限制。
        //
        // SyncController 内部是 flowOn(Dispatchers.IO)，不会占用主线程。
        val started = TileSyncRunner.start(applicationContext)
        Log.d(TAG, "onClick: runner start=$started")

        applyTileStateSoon()
    }

    /** 稍后再刷新：等服务方落定状态，避免读到中间态 */
    private fun applyTileStateSoon() {
        // 前台服务启动、读取配置、建立连接可能耗时，
        // 用两次延后对齐覆盖「启动中」与「已开始」两个阶段。
        handler.postDelayed({ runCatching { applyTileState() } }, 300L)
        handler.postDelayed({ runCatching { applyTileState() } }, 1200L)
    }

    /** 按当前运行状态刷新磁贴外观 */
    private fun applyTileState() {
        val tile = qsTile ?: return
        val running = SyncRunState.isActive()
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_cloud_sync)
        tile.label = getString(R.string.tile_label) // 同步存档
        tile.subtitle = when {
            running -> getString(R.string.tile_subtitle_running) // 正在同步…
            isSyncAllMode() -> getString(R.string.tile_subtitle_all_mode) // 请先在应用内选择单个任务
            else -> getString(R.string.tile_subtitle_idle) // 点击自动判定推送或同步
        }
        // subtitle 仅 Android 10+ 生效，低版本会被忽略，不影响功能
        runCatching { tile.updateTile() }
    }

    private fun isSyncAllMode(): Boolean = runCatching {
        PreferencesManager(applicationContext).getActiveTaskId() == TASK_SYNC_ALL_ID
    }.getOrDefault(false)
}
