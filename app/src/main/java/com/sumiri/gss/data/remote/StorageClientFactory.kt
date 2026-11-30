package com.sumiri.gss.data.remote

import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer

/**
 * 根据服务器协议类型创建对应的存储客户端。
 *
 * 这样界面层与同步层都不必再直接依赖 [SmbStorageClient]，
 * 新增协议时只需在这里补一个分支。
 */
object StorageClientFactory {

    private val smbClient by lazy { SmbStorageClient() }
    private val webdavClient by lazy { WebdavStorageClient() }

    /**
     * 取得与 [server] 协议匹配的客户端。
     *
     * 注意：SMB 与 WebDAV 客户端内部都无会话状态（每个操作独立建连接），
     * 因此可以安全复用同一个实例。
     */
    fun create(server: RemoteServer): StorageClient = when (server.protocol) {
        ProtocolType.WEBDAV -> webdavClient
        ProtocolType.SMB -> smbClient
    }
}
