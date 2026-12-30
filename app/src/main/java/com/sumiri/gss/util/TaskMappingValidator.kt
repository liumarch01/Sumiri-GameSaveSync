package com.sumiri.gss.util

import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.SyncTask

/** 一项已保存映射的身份及其使用的服务器地址、共享名，用于路径冲突检查，不复制密码。 */
data class TaskMappingReference(
    val protocol: ProtocolType,
    val id: String,
    val localUri: String,
    val remotePath: String,
    val serverId: String,
    val serverAddress: String,
    val shareName: String
)

enum class MappingConflict { DUPLICATE_NAME, DUPLICATE_MAPPING }

/**
 * 防止新建或改名时覆盖已保存的任务或其基准。
 * 名称按协议与任务名识别；绑定路径按协议、服务器地址、本地目录、共享及远端目录识别。
 * 名称区分大小写；目录忽略多余的斜杠，SMB 的共享名不区分大小写。
 */
object TaskMappingValidator {

    private fun protocolOf(task: TaskMappingReference): ProtocolType {
        @Suppress("USELESS_ELVIS")
        return task.protocol ?: ProtocolType.SMB
    }

    fun sameName(a: TaskMappingReference, b: TaskMappingReference): Boolean =
        protocolOf(a) == protocolOf(b) && a.id == b.id

    private fun sameBinding(
        existing: TaskMappingReference,
        candidate: TaskMappingReference,
        address: String,
        shareName: String
    ): Boolean {
        val protocol = protocolOf(candidate)
        if (protocolOf(existing) != protocol || !endpoint(existing.serverAddress, protocol)
            .equals(endpoint(address, protocol), ignoreCase = protocol == ProtocolType.SMB)) return false
        if (protocol == ProtocolType.SMB && !existing.shareName.equals(shareName, ignoreCase = true)) return false
        return localPath(existing.localUri) == localPath(candidate.localUri) &&
            remotePath(existing.remotePath) == remotePath(candidate.remotePath, ignoreCase = protocol == ProtocolType.SMB)
    }

    fun checkNew(
        existing: List<TaskMappingReference>,
        candidate: TaskMappingReference,
        serverMatches: Boolean = true
    ): MappingConflict? {
        if (candidate.id.isBlank()) return null
        if (existing.any { sameName(it, candidate) }) return MappingConflict.DUPLICATE_NAME
        return if (serverMatches && existing.any { sameBinding(it, candidate, candidate.serverAddress, candidate.shareName) }) {
            MappingConflict.DUPLICATE_MAPPING
        } else null
    }

    fun checkRename(
        existing: List<TaskMappingReference>,
        original: TaskMappingReference,
        newName: String,
        serverAddress: String,
        shareName: String
    ): MappingConflict? {
        val candidate = original.copy(id = newName)
        val others = existing.filterNot { sameName(it, original) }
        if (newName.isNotBlank() && others.any { sameName(it, candidate) }) return MappingConflict.DUPLICATE_NAME
        return if (others.any { sameBinding(it, candidate, serverAddress, shareName) }) {
            MappingConflict.DUPLICATE_MAPPING
        } else null
    }

    private fun localPath(value: String): String =
        AndroidDataPathUtil.stripZeroWidth(value.trim())
            .replace('\\', '/')
            .replace(Regex("/+"), "/")
            .trimEnd('/')

    private fun remotePath(value: String, ignoreCase: Boolean = false): String {
        val segments = value.trim().replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." }
        if (segments.any { it == ".." }) return value.trim()
        val drive = if (segments.firstOrNull()?.matches(Regex("[A-Za-z]:")) == true) segments.take(1) else emptyList()
        val parts = if (drive.isEmpty()) segments else segments.drop(1)
        return (drive + parts).joinToString("/").let { if (ignoreCase) it.lowercase() else it }
    }

    private fun endpoint(address: String, protocol: ProtocolType): String {
        val value = address.trim().trimEnd('/')
        return if (protocol == ProtocolType.WEBDAV && value.startsWith("http://", ignoreCase = true) &&
            value.substringAfter("://").substringAfter(':', "").toIntOrNull() == 80) {
            "https://" + value.substringAfter("://")
        } else value
    }
}
