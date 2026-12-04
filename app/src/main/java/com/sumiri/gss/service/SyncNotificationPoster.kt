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

    /** 投递一条结果 / 提示通知（覆盖进行中通知的同一个 ID，避免堆叠） */
    fun post(context: Context, spec: NotifySpec) {
        if (!hasPermission(context)) {
            // 没授权就发不出去，用户会误以为「点了没反应」。至少留下日志便于定位。
            Log.w(TAG, "no POST_NOTIFICATIONS permission, notification dropped: ${spec.titleRes}")
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(
                SyncNotifications.NOTIFICATION_ID_SYNC,
                SyncNotifications.buildResult(context, spec.titleRes, spec.body, spec.channelId)
            )
        }.onFailure { Log.w(TAG, "notify failed", it) }
    }
}
