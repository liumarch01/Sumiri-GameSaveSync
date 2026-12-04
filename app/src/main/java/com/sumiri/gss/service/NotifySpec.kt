package com.sumiri.gss.service

/**
 * 一条待投递的通知描述。
 *
 * 由执行方（[TileSyncRunner] / [SyncForegroundService]）产出，
 * 再由 [SyncNotificationPoster] 统一投递，保证通知逻辑只在一处。
 */
data class NotifySpec(
    val channelId: String,
    val titleRes: Int,
    val body: String
)
