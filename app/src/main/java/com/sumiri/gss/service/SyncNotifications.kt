package com.sumiri.gss.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.sumiri.gss.MainActivity
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.sync.AutoSyncTaskResult
import com.sumiri.gss.sync.SkipReason
import com.sumiri.gss.ui.TASK_SYNC_ALL_ID

/**
 * 快捷同步的通知与「服务侧状态读取」工具。
 *
 * 关于横幅：是否以横幅形式弹出由**通知通道的重要性**决定，而不是 `setPriority`。
 * 因此「进行中」用低重要性通道（安静、不弹横幅），
 * 「结果」「需要处理」用默认重要性通道（会以横幅提示）。
 * 通道创建后重要性无法再修改，这里必须在首次创建时就定对。
 */
object SyncNotifications {

    // ==================== 通道 ====================

    /** 进行中的常驻通知（低重要性：不出横幅、不响铃） */
    const val CHANNEL_PROGRESS = "gss_sync_progress_v2"

    /** 同步结果（高重要性：保证弹出横幅） */
    const val CHANNEL_RESULT = "gss_sync_result_v2"

    /** 需要用户到应用内处理（高重要性：保证弹出横幅） */
    const val CHANNEL_ATTEND = "gss_sync_attend_v2"

    /** 进行中通知的固定 ID */
    const val NOTIFICATION_ID_PROGRESS = 1001

    /**
     * 结果 / 需要处理通知的 ID。
     *
     * **必须与进行中通知分开**：若用同一个 ID 覆盖已有通知，
     * 系统只会更新内容、不会再弹一次横幅，表现为「有声音没横幅」。
     */
    const val NOTIFICATION_ID_RESULT = 1002

    /** 在 [android.app.Application.onCreate] 中调用一次即可 */
    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val localized = LocalizedContext.wrap(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        fun channel(id: String, nameRes: Int, descRes: Int, importance: Int) {
            // 通道一旦创建，重要性就无法再由代码修改。
            // 若旧版本用不同重要性建过同名通道，这里先删掉重建，保证本次设置生效。
            val existing = manager.getNotificationChannel(id)
            if (existing != null && existing.importance != importance) {
                manager.deleteNotificationChannel(id)
            }
            val c = NotificationChannel(id, localized.getString(nameRes), importance)
            c.description = localized.getString(descRes)
            // 用户明确要求「不要小红点」，所有通道一律关闭桌面图标角标
            c.setShowBadge(false)
            manager.createNotificationChannel(c)
        }

        channel(
            CHANNEL_PROGRESS,
            R.string.notif_channel_progress, // 同步进度
            R.string.notif_channel_desc_progress, // 快捷同步进行中的常驻通知
            NotificationManager.IMPORTANCE_LOW
        )
        // 结果通知与「需要处理」通知都用 HIGH：部分 ROM 会把 DEFAULT 降级成
        // 仅出现在通知栏、不弹横幅，只有 HIGH 才能稳定弹出横幅。
        channel(
            CHANNEL_RESULT,
            R.string.notif_channel_result, // 同步结果
            R.string.notif_channel_desc_result, // 快捷同步结束后的结果通知
            NotificationManager.IMPORTANCE_HIGH
        )
        channel(
            CHANNEL_ATTEND,
            R.string.notif_channel_attend, // 需要到应用内处理
            R.string.notif_channel_desc_attend, // 快捷同步遇到需要您决定的情况，提醒您到应用内处理
            NotificationManager.IMPORTANCE_HIGH
        )
    }

    // ==================== 通知内容 ====================

    private fun smallIconRes(): Int = R.drawable.ic_tile_cloud_sync

    /** 点击通知 → 打开 GameSS */
    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 进行中通知。
     *
     * 文案保持固定的「正在同步…」，不显示 (当前/总数) 文字；
     * 进度通过进度条体现：
     *  - [total] > 0：[done]/[total] 已知，显示**确定进度条**
     *  - [total] == 0：仍在扫描 / 对比阶段，显示**不确定进度条**
     *
     * @param subtitle 可选副标题（例如「同步任务名：xxx」），为空时不显示
     * @param done 已完成的传输数量（total > 0 时有效）
     * @param total 需要传输的总数量；0 表示总量未知
     */
    fun buildProgress(
        context: Context,
        subtitle: String?,
        done: Int = 0,
        total: Int = 0
    ): Notification {
        val localized = LocalizedContext.wrap(context)
        return baseBuilder(context, localized, CHANNEL_PROGRESS)
            .setContentTitle(localized.getString(R.string.notif_title_running)) // 正在同步存档…
            .apply {
                subtitle?.takeIf { it.isNotBlank() }?.let { setContentText(it) }
                if (total > 0) {
                    setProgress(total, done.coerceIn(0, total), false)
                } else {
                    // 不确定进度：indeterminate
                    setProgress(0, 0, true)
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /**
     * 结束通知。
     *
     * 正文直接使用原流程的 statusText / error，与应用内实时日志完全同源。
     *
     * 使用独立的通知 ID（[NOTIFICATION_ID_RESULT]），不覆盖进行中通知，
     * 否则系统只会更新既有通知而不再弹横幅。
     *
     * @param channelId 按结果性质选通道：需要用户处理走 [CHANNEL_ATTEND]，
     *                  正常结束走 [CHANNEL_RESULT]（两者都是 HIGH，都会出横幅）
     */
    fun buildResult(
        context: Context,
        titleRes: Int,
        body: String,
        channelId: String = CHANNEL_RESULT
    ): Notification {
        val localized = LocalizedContext.wrap(context)
        return baseBuilder(context, localized, channelId)
            .setContentTitle(localized.getString(titleRes))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOngoing(false)
            .setAutoCancel(true)
            // 确保每次都有提示音与横幅（不因同 ID 更新而被系统降级）
            .setOnlyAlertOnce(false)
            .build()
    }

    private fun baseBuilder(
        context: Context,
        localized: Context,
        channelId: String
    ): Notification.Builder {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            // API 26 以下没有通道，用优先级模拟：结果类弹横幅，进行中不响铃
            Notification.Builder(context).apply {
                if (channelId == CHANNEL_PROGRESS) {
                    setPriority(Notification.PRIORITY_LOW)
                } else {
                    setPriority(Notification.PRIORITY_HIGH)
                    setDefaults(Notification.DEFAULT_ALL)
                }
            }
        }
        return builder
            .setSmallIcon(smallIconRes())
            .setContentIntent(contentIntent(context))
            // 不让系统把「已完成」折叠成「n 个后台任务」，保证一条通知占一条
            .setGroupSummary(false)
            .setShowWhen(true)
    }

    // ==================== 原流程文案组装 ====================

    /**
     * 把 [AutoSyncTaskResult] 转成通知标题资源 + 正文。
     *
     * 正文尽量复用已有文案：
     *  - Finished / NeedsUserAction → 原流程 statusText（与应用内日志一致）
     *  - Skipped → 复用第 [4] 组的状态提示（tip_no_ip / tip_conn_failed）
     */
    fun describe(
        context: Context,
        result: AutoSyncTaskResult,
        unknownReason: String
    ): Pair<Int, String> {
        val localized = LocalizedContext.wrap(context)
        val res = localized.resources
        return when (result) {
            is AutoSyncTaskResult.Finished -> {
                // 标题按原流程文案判断：原流程没有可拉取变动时给的是「…无需拉取/无需推送」
                val alreadySynced = result.statusText.contains(localized.getString(R.string.notif_keyword_noop))
                val titleRes = if (alreadySynced) R.string.notif_title_noop else R.string.notif_title_finished
                titleRes to result.statusText
            }

            is AutoSyncTaskResult.NeedsUserAction ->
                R.string.notif_title_attend to
                    res.getString(R.string.notif_body_attend, result.statusText) // %1$s，请打开 GameSS 处理

            is AutoSyncTaskResult.Failed ->
                R.string.notif_title_failed to result.message // 同步失败

            is AutoSyncTaskResult.Skipped -> when (result.reason) {
                SkipReason.SERVER_NOT_CONFIGURED ->
                    R.string.notif_title_attend to
                        res.getString(
                            R.string.notif_body_attend,
                            res.getString(R.string.tip_no_ip) // 请先在【设置】中配置远端存储 IP 地址
                        )
                SkipReason.CONNECTION_FAILED ->
                    R.string.notif_title_attend to
                        res.getString(
                            R.string.notif_body_attend,
                            res.getString(R.string.tip_conn_failed, unknownReason) // 无法连接至远端存储服务: %1$s
                        )
                SkipReason.SCAN_FAILED ->
                    // 校验阶段扫描远端失败，无法得出该推送还是该同步的结论
                    R.string.notif_title_failed to res.getString(R.string.notif_body_scan_failed)
                SkipReason.LOCAL_DIR_MISSING ->
                    // 本地目录不存在（被改名 / 移走 / 删除），不执行同步，提示用户检查映射路径
                    R.string.notif_title_attend to
                        res.getString(R.string.notif_body_attend, res.getString(R.string.notif_body_local_dir_missing))
            }
        }
    }

    // ==================== 服务侧读取应用状态 ====================

    /**
     * 取得「当前选中的任务」。
     *
     * 规则与 [MainScreen] 完全一致：
     *  - 优先按「协议:任务名」精确匹配当前激活项
     *  - 匹配不到时回退到列表第一项
     */
    fun resolveCurrentTask(prefs: PreferencesManager): SyncTask? {
        val tasks = prefs.loadTaskList("")
        if (tasks.isEmpty()) return null
        val activeId = prefs.getActiveTaskId()
        return tasks.find { serverSideTaskKey(it) == activeId } ?: tasks.firstOrNull()
    }

    /** 与 [com.sumiri.gss.ui.taskUniqueKey] 保持同一格式："协议:任务名" */
    private fun serverSideTaskKey(task: SyncTask): String {
        @Suppress("USELESS_ELVIS")
        val proto = (task.protocol ?: ProtocolType.SMB).name
        return "$proto:${task.id}"
    }

    /**
     * 当前是否处于「全选所有任务」模式。
     *
     * 在全选模式下，[resolveCurrentTask] 会回退到列表第一项，
     * 看起来像「第一个任务」，必须单独识别出来，否则会错误地只同步一个任务。
     */
    fun isSyncAllMode(prefs: PreferencesManager): Boolean =
        prefs.getActiveTaskId() == TASK_SYNC_ALL_ID
}
