package com.sumiri.gss.service

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * 通知投递器。
 *
 * 把「构建通知」与「发送通知」集中到一处，
 * 执行方（进程内协程 / 前台服务）只需产出 [NotifySpec]。
 */
object SyncNotificationPoster {

    private const val TAG = "GameSS.Notify"

    /** 是否拥有通知权限（Android 13+ 需要运行时授权） */
    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * 显示「同步中」通知。
     *
     * 走「同步进度」通道（低重要性：不出横幅、不响铃），
     * 表示同步正在进行，直到 [post] 把它替换成结果通知。
     *
     * @param done 已完成的传输数量
     * @param total 需要传输的总数量；0 表示总量未知（显示不确定进度条）
     */
    fun showProgress(context: Context, done: Int = 0, total: Int = 0) {
        if (!hasPermission(context)) {
            Log.w(TAG, "no POST_NOTIFICATIONS permission, progress notification dropped")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(
                SyncNotifications.NOTIFICATION_ID_PROGRESS,
                SyncNotifications.buildProgress(context, subtitle = null, done = done, total = total)
            )
        }.onFailure { Log.w(TAG, "showProgress failed", it) }
    }

    /**
     * 取消「进行中」通知。
     *
     * 回到主页时调用：主页有自己的进度条，不再需要通知。
     * 不影响结果通知（结果通知用独立 ID）。
     */
    fun cancelProgress(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(SyncNotifications.NOTIFICATION_ID_PROGRESS) }
    }

    /**
     * 投递结果 / 提示通知。
     *
     * 先取消进行中的常驻通知，再用**独立的 ID** 发送结果通知。
     * 若沿用同一个 ID，系统只会更新既有通知、不会再弹横幅——
     * 这正是「有声音但没有横幅」的原因。
     */
    fun post(context: Context, spec: NotifySpec) {
        if (!hasPermission(context)) {
            // 没授权就发不出去，用户会误以为「点了没反应」。至少留下日志便于定位。
            Log.w(TAG, "no POST_NOTIFICATIONS permission, notification dropped: ${spec.titleRes}")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.cancel(SyncNotifications.NOTIFICATION_ID_PROGRESS)
            manager.notify(
                SyncNotifications.NOTIFICATION_ID_RESULT,
                SyncNotifications.buildResult(context, spec.titleRes, spec.body, spec.channelId)
            )
        }.onFailure { Log.w(TAG, "notify failed", it) }
    }
}
