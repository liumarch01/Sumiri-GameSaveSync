package com.sumiri.gss.data.model

/**
 * 虚拟同步任务（Task 槽位）
 */
data class SyncTask(
    val id: String,          // 唯一标识/任务名（两台设备一致，如 "celeste-save"）
    val displayName: String, // 用户自定义显示名称
    val localUri: String,    // 本地文件夹 SAF Uri 或绝对路径
    val serverId: String? = null, // 绑定服务器 ID；旧数据可能缺失，读取时按协议补齐
    val remotePath: String,  // 远端存储上的相对/绝对目录路径
    /**
     * 该映射使用的存储协议。
     *
     * 每个映射独立记录协议，允许同时存在 SMB 映射与 WebDAV 映射，
     * 而不是全局只用一个「当前协议」。
     * 默认 SMB 以兼容升级前保存的旧数据（旧数据没有这个字段）。
     */
    val protocol: ProtocolType = ProtocolType.SMB
)
