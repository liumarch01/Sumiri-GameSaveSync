package com.sumiri.gss.data.remote

import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import java.io.InputStream
import java.io.OutputStream

/**
 * 远端存储统一接口。
 *
 * SMB 与 WebDAV 各自实现一套，同步层只面向本接口编程，
 * 从而不必关心底层协议差异。
 *
 * 关于 [shareName]：SMB 需要「共享名」（如 D$ / GameSave），
 * WebDAV 没有这个概念，实现方应忽略该参数。
 */
interface StorageClient {

    /** 测试连接是否可用 */
    suspend fun testConnection(server: RemoteServer, shareName: String): Result<Boolean>

    /** 列出指定目录下的直接子项 */
    suspend fun listRemoteFiles(
        server: RemoteServer,
        shareName: String,
        folderPath: String = ""
    ): Result<List<RemoteFileItem>>

    /** 递归扫描目录，返回「相对 rootPath 的路径 -> 文件信息」 */
    suspend fun scanRemoteTree(
        server: RemoteServer,
        shareName: String,
        rootPath: String = ""
    ): Result<Map<String, RemoteFileItem>>

    /** 创建目录（含所有父级） */
    suspend fun createDirectory(
        server: RemoteServer,
        shareName: String,
        folderPath: String
    ): Result<Unit>

    /** 重命名/移动 */
    suspend fun renameItem(
        server: RemoteServer,
        shareName: String,
        oldPath: String,
        newName: String,
        isDirectory: Boolean
    ): Result<Unit>

    /** 删除文件或目录 */
    suspend fun deleteItem(
        server: RemoteServer,
        shareName: String,
        itemPath: String,
        isDirectory: Boolean
    ): Result<Unit>

    /** 读取远端清单文件（不存在时返回 null） */
    suspend fun readManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String
    ): Result<Manifest?>

    /** 写入远端清单文件 */
    suspend fun writeManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String,
        manifest: Manifest
    ): Result<Unit>

    /** 上传文件流 */
    suspend fun uploadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        inputStream: InputStream
    ): Result<Unit>

    /** 下载文件到输出流 */
    suspend fun downloadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        outputStream: OutputStream
    ): Result<Unit>

    /** 为一个独立传输工作者创建隔离客户端；该工作者内串行调用，不与其他工作者共用连接。 */
    fun forTransferWorker(): StorageClient = this

    /** 整个并发批次结束、各工作者都退出后，释放为传输创建的资源；默认无需释放。 */
    fun closeTransferWorker() = Unit
}
