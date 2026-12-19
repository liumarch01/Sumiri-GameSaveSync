package com.sumiri.gss.service

import android.content.Context
import android.util.Log
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.sync.AutoSyncEngine
import com.sumiri.gss.sync.AutoSyncTaskResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 快捷同步的执行器（进程内）。
 *
 * **为什么不走前台服务**：
 * 部分 ROM（含荣耀 MagicOS）会拒绝从控制中心磁贴 / 后台上下文调用
 * `startForegroundService`，表现为「点了磁贴什么也没发生」。
 * 磁贴被点击时应用已被用户交互唤醒，在自己的进程里直接跑协程不存在这个限制，
 * 因此这里用进程级 [CoroutineScope] 承载同步，通知照常发送。
 *
 * 进度 / 结果通知依然会出现在通知栏；
 * 不常驻前台通知，是因为本进程在同步期间会被通知占用保持在活跃状态。
 */
object TileSyncRunner {

    private const val TAG = "GameSS.TileSync"

    /** 进程级作用域：不随某个组件销毁而取消，保证同步跑完 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 启动一次同步。
     *
     * @return false 表示已有同步在跑，本次忽略
     */
    fun start(context: Context): Boolean {
        if (!SyncRunState.tryAcquire()) {
            Log.d(TAG, "already running, ignore")
            return false
        }
        SyncTileService.refreshStates()

        val app = context.applicationContext
        scope.launch {
            var result: NotifySpec? = null
            // 先挂上「同步中」通知。此前走前台服务时由 startForeground 顺带显示，
            // 改成进程内执行后这里必须自己发，否则同步期间通知栏什么都没有。
            SyncNotificationPoster.showProgress(app)
            try {
                result = runOnce(app)
            } catch (e: Exception) {
                Log.w(TAG, "sync failed", e)
                // 任何异常都要变成一条通知，绝不能让用户点了没反应
                val fallback = e.message ?: LocalizedContext.wrap(app)
                    .getString(R.string.connection_failed_unknown)
                result = NotifySpec(
                    SyncNotifications.CHANNEL_ATTEND,
                    R.string.notif_title_failed,
                    fallback
                )
            } finally {
                SyncRunState.release()
                SyncTileService.refreshStates()
                // post() 内部会先取消「同步中」那条，再发结果通知
                result?.let { SyncNotificationPoster.post(app, it) }
                Log.d(TAG, "finished")
            }
        }
        return true
    }

    private suspend fun runOnce(context: Context): NotifySpec {
        val prefs = PreferencesManager(context)
        val tasks = prefs.loadTaskList("")
        if (tasks.isEmpty()) {
            return NotifySpec(
                SyncNotifications.CHANNEL_ATTEND,
                R.string.notif_title_noop,
                context.getString(R.string.notif_body_no_mapping)
            )
        }

        val targets: List<SyncTask> = if (SyncNotifications.isSyncAllMode(prefs)) {
            // 全选模式：逐个自动处理
            tasks
        } else {
            listOfNotNull(SyncNotifications.resolveCurrentTask(prefs))
        }

        if (targets.isEmpty()) {
            return NotifySpec(
                SyncNotifications.CHANNEL_ATTEND,
                R.string.notif_title_noop,
                context.getString(R.string.notif_body_no_target)
            )
        }

        val engine = AutoSyncEngine(prefs = prefs)
        var lastResult: AutoSyncTaskResult? = null
        for (task in targets) {
            val result = engine.run(
                context = context,
                task = task,
                // 进度文案固定显示在通知标题里，这里只需要更新进度条
                onProgress = { },
                onProgressDetail = { p ->
                    // total > 0：传输阶段，确定进度；total == 0：扫描/对比阶段，不确定进度
                    SyncNotificationPoster.showProgress(
                        context,
                        done = p.transferredCount,
                        total = p.totalCount
                    )
                }
            )
            lastResult = result
            // 遇到需要用户处理 / 失败 / 未执行就结束本轮
            if (result !is AutoSyncTaskResult.Finished) break
        }

        val result = lastResult ?: return NotifySpec(
            SyncNotifications.CHANNEL_ATTEND,
            R.string.notif_title_noop,
            context.getString(R.string.notif_body_no_target)
        )

        val unknown = context.getString(R.string.connection_failed_unknown) // 无法连接
        val (titleRes, body) = SyncNotifications.describe(context, result, unknown)
        val channelId = if (result is AutoSyncTaskResult.Finished) {
            SyncNotifications.CHANNEL_RESULT
        } else {
            SyncNotifications.CHANNEL_ATTEND
        }
        return NotifySpec(channelId, titleRes, body)
    }
}
