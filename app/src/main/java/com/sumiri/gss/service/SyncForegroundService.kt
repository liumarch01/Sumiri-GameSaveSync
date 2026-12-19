package com.sumiri.gss.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.sync.AutoSyncEngine
import com.sumiri.gss.sync.AutoSyncTaskResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 快捷同步的前台服务（备用入口）。
 *
 * 常规路径是磁贴直接调用 [TileSyncRunner]；本服务保留用于
 * 其它需要「显式前台身份」的场景（例如将来由桌面快捷方式 / 广播触发）。
 *
 * **不包含任何同步逻辑**：判定与执行都在 [AutoSyncEngine] 里完成，
 * 后者只读取应用内原流程给出的标记。
 */
class SyncForegroundService : Service() {

    companion object {
        private const val TAG = "GameSS.SyncService"

        /**
         * 启动一次快捷同步。
         *
         * @return true = 已成功提交给系统；false = 系统拒绝启动（例如后台限制）。
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, SyncForegroundService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Log.d(TAG, "startForegroundService submitted")
                true
            } catch (e: Exception) {
                // 部分 ROM 会拒绝从磁贴 / 后台启动前台服务，不抛给调用方。
                Log.w(TAG, "cannot start foreground service", e)
                false
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { PreferencesManager(applicationContext) }
    private val engine by lazy { AutoSyncEngine(prefs = prefs) }
    private var job: Job? = null

    /** 本实例是否持有 [SyncRunState] 的占用 */
    @Volatile
    private var ownsLock: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand startId=$startId jobActive=${job?.isActive}")

        if (job?.isActive == true) {
            Log.d(TAG, "busy: a job is already active")
            SyncNotificationPoster.post(
                this,
                NotifySpec(
                    SyncNotifications.CHANNEL_ATTEND,
                    R.string.notif_title_noop,
                    str(R.string.notif_body_busy)
                )
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // 必须尽快进入前台，否则系统会判为异常
        startAsForegroundSafely()

        // 进程级互斥：抢不到说明真的有一轮在跑
        if (!SyncRunState.tryAcquire()) {
            Log.d(TAG, "busy: SyncRunState already acquired")
            SyncNotificationPoster.post(
                this,
                NotifySpec(
                    SyncNotifications.CHANNEL_ATTEND,
                    R.string.notif_title_noop,
                    str(R.string.notif_body_busy)
                )
            )
            SyncTileService.refreshStates()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ownsLock = true
        SyncTileService.refreshStates()

        job = serviceScope.launch {
            var spec: NotifySpec? = null
            try {
                spec = runOnce()
            } catch (e: Exception) {
                Log.w(TAG, "runOnce failed", e)
                spec = NotifySpec(
                    SyncNotifications.CHANNEL_ATTEND,
                    R.string.notif_title_failed,
                    e.message ?: str(R.string.connection_failed_unknown)
                )
            } finally {
                // 无论成功 / 提前 return / 抛异常，都必须释放
                if (ownsLock) {
                    ownsLock = false
                    SyncRunState.release()
                }
                SyncTileService.refreshStates()
                spec?.let { SyncNotificationPoster.post(this@SyncForegroundService, it) }
                Log.d(TAG, "job finished, stopping service")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (ownsLock) {
            ownsLock = false
            SyncRunState.release()
        }
        job?.cancel()
        super.onDestroy()
    }

    // ==================== 执行 ====================

    /** 执行一轮同步并返回要显示的通知 */
    private suspend fun runOnce(): NotifySpec {
        val tasks = prefs.loadTaskList("")
        if (tasks.isEmpty()) {
            return NotifySpec(
                SyncNotifications.CHANNEL_ATTEND,
                R.string.notif_title_noop,
                str(R.string.notif_body_no_mapping)
            )
        }

        val targets: List<SyncTask> = if (SyncNotifications.isSyncAllMode(prefs)) {
            tasks
        } else {
            listOfNotNull(SyncNotifications.resolveCurrentTask(prefs))
        }

        if (targets.isEmpty()) {
            return NotifySpec(
                SyncNotifications.CHANNEL_ATTEND,
                R.string.notif_title_noop,
                str(R.string.notif_body_no_target)
            )
        }

        var lastResult: AutoSyncTaskResult? = null
        for (task in targets) {
            val result = engine.run(
                context = applicationContext,
                task = task,
                onProgress = { },
                onProgressDetail = { p ->
                    SyncNotificationPoster.showProgress(
                        this@SyncForegroundService,
                        done = p.transferredCount,
                        total = p.totalCount
                    )
                }
            )
            lastResult = result
            if (result !is AutoSyncTaskResult.Finished) break
        }

        val result = lastResult ?: return NotifySpec(
            SyncNotifications.CHANNEL_ATTEND,
            R.string.notif_title_noop,
            str(R.string.notif_body_no_target)
        )

        val unknown = str(R.string.connection_failed_unknown)
        val (titleRes, body) = SyncNotifications.describe(this, result, unknown)
        val channelId = if (result is AutoSyncTaskResult.Finished) {
            SyncNotifications.CHANNEL_RESULT
        } else {
            SyncNotifications.CHANNEL_ATTEND
        }
        return NotifySpec(channelId, titleRes, body)
    }

    // ==================== 前台通知 ====================

    private fun startAsForegroundSafely() {
        val notification = SyncNotifications.buildProgress(this, subtitle = null)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    SyncNotifications.NOTIFICATION_ID_PROGRESS,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(SyncNotifications.NOTIFICATION_ID_PROGRESS, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
        }
    }

    /** 通知文本按「应用内选择的语言」取，避免与界面语言不一致 */
    private fun str(resId: Int): String = LocalizedContext.wrap(this).getString(resId)
}
