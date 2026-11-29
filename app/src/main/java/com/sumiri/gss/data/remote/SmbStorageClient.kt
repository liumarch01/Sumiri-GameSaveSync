package com.sumiri.gss.data.remote

import com.google.gson.Gson
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

/**
 * Windows 共享文件夹 (SMB 2/3) 客户端（带 D$ 与 Administrator 自动兜底）（兜底删了~）
 */
class SmbStorageClient(private val gson: Gson = Gson()) {

    companion object {
        /** 远端清单文件名 */
        const val MANIFEST_FILE_NAME = "manifest.json"

        /** 临时清单文件名，用于原子写入 */
        private const val MANIFEST_TMP_NAME = "manifest.json.tmp"
    }

    /**
     * 测试 Windows 共享文件夹连接是否成功
     */
    suspend fun testConnection(server: RemoteServer, shareName: String): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            executeOnShare(server, shareName) { share ->
                share.isConnected
            }
        }.mapFailure { translateException(it) }
    }

    /**
     * 列出 SMB 远端指定目录下的文件与文件夹
     */
    suspend fun listRemoteFiles(
        server: RemoteServer,
        shareName: String,
        folderPath: String = ""
    ): Result<List<RemoteFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = normalizePath(folderPath)
            executeOnShare(server, shareName) { share ->
                val list = share.list(cleanPath)
                list.filter { it.fileName != "." && it.fileName != ".." }.map { info ->
                    val isDir = (info.fileAttributes and 0x10L) != 0L // FILE_ATTRIBUTE_DIRECTORY
                    val childPath = if (cleanPath.isEmpty()) info.fileName else "$cleanPath/${info.fileName}"
                    RemoteFileItem(
                        name = info.fileName,
                        path = childPath,
                        isDirectory = isDir,
                        size = info.endOfFile,
                        lastModified = info.changeTime.toEpochMillis()
                    )
                }
            }
        }.mapFailure { translateException(it) }
    }

    /**
     * 递归扫描远端目录，返回所有文件的真实状态（相对 rootPath 的路径）。
     *
     * 与 [readManifest] 的区别：这里读取的是**远端存储上的真实文件**，而不是 App 自己写的清单。
     * 因此可以感知到「在其他设备/电脑上手动增删改」的变化。
     *
     * 注意：本方法不计算 MD5（那是同步层的事），只返回大小与时间戳。
     *
     * @param rootPath 要扫描的根目录（相对共享名），空串表示共享根目录
     * @return 相对路径 -> RemoteFileItem 的映射；路径统一使用 '/' 分隔
     */
    suspend fun scanRemoteTree(
        server: RemoteServer,
        shareName: String,
        rootPath: String = ""
    ): Result<Map<String, RemoteFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanRoot = normalizePath(rootPath)
            val result = LinkedHashMap<String, RemoteFileItem>()
            executeOnShare(server, shareName) { share ->
                scanDirectoryRecursive(share, cleanRoot, "", result)
            }
            result
        }.mapFailure { translateException(it) }
    }

    /**
     * 递归扫描单个目录。currentRelative 是相对扫描根的路径（"" 表示根）。
     */
    private fun scanDirectoryRecursive(
        share: DiskShare,
        absoluteDirPath: String,
        currentRelative: String,
        result: MutableMap<String, RemoteFileItem>
    ) {
        // 目录不存在时直接返回（例如远端还是空目录）
        if (absoluteDirPath.isNotEmpty() && !share.folderExists(absoluteDirPath)) {
            return
        }

        val entries = try {
            share.list(absoluteDirPath)
        } catch (_: Exception) {
            // 单个子目录不可读时不影响整体扫描
            return
        }

        for (info in entries) {
            if (info.fileName == "." || info.fileName == "..") continue
            val isDir = (info.fileAttributes and 0x10L) != 0L
            val childRelative = if (currentRelative.isEmpty()) info.fileName else "$currentRelative/${info.fileName}"
            val childAbsolute = if (absoluteDirPath.isEmpty()) info.fileName else "$absoluteDirPath/${info.fileName}"

            if (isDir) {
                scanDirectoryRecursive(share, childAbsolute, childRelative, result)
            } else {
                // 清单文件及其临时文件都不参与文件同步
                val fileName = info.fileName
                if (fileName == MANIFEST_FILE_NAME || fileName == MANIFEST_TMP_NAME) continue
                result[childRelative] = RemoteFileItem(
                    name = fileName,
                    path = childAbsolute,
                    isDirectory = false,
                    size = info.endOfFile,
                    lastModified = info.changeTime.toEpochMillis()
                )
            }
        }
    }

    /**
     * 在 SMB 远端创建新文件夹
     */
    suspend fun createDirectory(
        server: RemoteServer,
        shareName: String,
        folderPath: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = normalizePath(folderPath)
            executeOnShare(server, shareName) { share ->
                ensureDirectoriesExist(share, cleanPath)
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    /**
     * 重命名 SMB 远端文件或文件夹
     */
    suspend fun renameItem(
        server: RemoteServer,
        shareName: String,
        oldPath: String,
        newName: String,
        isDirectory: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanOld = normalizePath(oldPath)
            val parent = getParentDirectory(cleanOld)
            val cleanNew = if (parent.isBlank()) newName else "$parent/$newName"

            executeOnShare(server, shareName) { share ->
                if (isDirectory) {
                    share.openDirectory(
                        cleanOld,
                        setOf(AccessMask.DELETE, AccessMask.GENERIC_WRITE, AccessMask.FILE_READ_ATTRIBUTES),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { dir ->
                        dir.rename(cleanNew, true)
                    }
                } else {
                    share.openFile(
                        cleanOld,
                        setOf(AccessMask.DELETE, AccessMask.GENERIC_WRITE, AccessMask.FILE_READ_ATTRIBUTES),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { file ->
                        file.rename(cleanNew, true)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    /**
     * 删除 SMB 远端文件或文件夹
     */
    suspend fun deleteItem(
        server: RemoteServer,
        shareName: String,
        itemPath: String,
        isDirectory: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = normalizePath(itemPath)
            executeOnShare(server, shareName) { share ->
                if (isDirectory) {
                    if (share.folderExists(cleanPath)) {
                        share.rmdir(cleanPath, true)
                    }
                } else {
                    if (share.fileExists(cleanPath)) {
                        share.rm(cleanPath)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    /**
     * 从 SMB 远端读取 Manifest 清单文件
     */
    suspend fun readManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String
    ): Result<Manifest?> = withContext(Dispatchers.IO) {
        runCatching {
            val manifestPath = normalizePath("$remoteTaskFolder/$MANIFEST_FILE_NAME")
            val content = readFileToString(server, shareName, manifestPath) ?: return@runCatching null
            gson.fromJson(content, Manifest::class.java)
        }.mapFailure { translateException(it) }
    }

    /**
     * 将 Manifest 清单文件上传到 SMB 远端。
     *
     * 采用「直接覆盖写」而不是 tmp+rename：
     * SMB 的 rename 需要 FILE_RENAME 权限，且部分服务器（如 Windows 共享）对
     * 已打开/刚写入的文件做 rename 会返回 ACCESS_DENIED，导致“实际已成功却报错”。
     * 为保证稳定性，这里直接覆盖写入正式文件。
     */
    suspend fun writeManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String,
        manifest: Manifest
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val folder = normalizePath(remoteTaskFolder)
            val finalPath = normalizePath("$folder/$MANIFEST_FILE_NAME")
            val jsonString = gson.toJson(manifest)

            writeStringToFile(server, shareName, finalPath, jsonString)

            // 清理可能残留的临时文件（旧版本遗留）
            cleanupManifestTmp(server, shareName, folder)
        }.mapFailure { translateException(it) }
    }

    /**
     * 删除可能残留的 manifest.json.tmp。失败不视为错误。
     */
    private fun cleanupManifestTmp(server: RemoteServer, shareName: String, folder: String) {
        runCatching {
            val tmpPath = normalizePath("$folder/$MANIFEST_TMP_NAME")
            executeOnShare(server, shareName) { share ->
                if (share.fileExists(tmpPath)) {
                    share.rm(tmpPath)
                }
            }
        }
    }

    /**
     * 上传单个文件流到 SMB 远端
     */
    suspend fun uploadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        inputStream: InputStream
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = normalizePath(remoteFilePath)
            executeOnShare(server, shareName) { share ->
                ensureDirectoriesExist(share, getParentDirectory(cleanPath))
                val file = openFileForWrite(share, cleanPath)
                file.use { smbFile ->
                    smbFile.outputStream.use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    /**
     * 从 SMB 远端下载单个文件到输出流
     */
    suspend fun downloadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        outputStream: OutputStream
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = normalizePath(remoteFilePath)
            executeOnShare(server, shareName) { share ->
                if (!share.fileExists(cleanPath)) {
                    error("远端文件不存在: $cleanPath")
                }
                val file = openFileForRead(share, cleanPath)
                file.use { smbFile ->
                    smbFile.inputStream.use { inputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    // ==================== 中文报错翻译与内部辅助函数 ====================

    private fun translateException(e: Throwable): Exception {
        val msg = e.message ?: ""
        val friendlyMsg = when {
            msg.contains("STATUS_BAD_NETWORK_NAME") || msg.contains("0xc00000cc") ->
                "找不到指定的共享名。若您共享了整盘 (如 D 盘)，设置里的共享名请填 D$ 或 D"

            msg.contains("STATUS_LOGON_FAILURE") || msg.contains("0xc000006d") ->
                "登录失败，请检查用户名或密码。如果电脑未设密码，请将密码框留空"

            msg.contains("STATUS_ACCOUNT_LOCKED_OUT") || msg.contains("0xc0000234") ->
                "账号因频繁失败被设备临时锁定保护，请稍后重试"

            msg.contains("STATUS_ACCESS_DENIED") || msg.contains("0xc0000022") ->
                "访问被拒绝！请在设备的共享属性里确认是否开启了“读取/写入”权限。"

            msg.contains("ConnectException") || msg.contains("Timeout") || msg.contains("HostUnreachable") ->
                "网络连接超时/失败，请检查手机与设备是否在同一个网络，以及 IP 地址是否正确。"

            else -> "SMB 连接异常: $msg"
        }
        return Exception(friendlyMsg, e)
    }

    private inline fun <T> Result<T>.mapFailure(transform: (Throwable) -> Throwable): Result<T> {
        val exception = exceptionOrNull() ?: return this
        return Result.failure(transform(exception))
    }

    private fun readFileToString(server: RemoteServer, rawShareName: String, remoteFilePath: String): String? {
        return executeOnShare(server, rawShareName) { share ->
            if (!share.fileExists(remoteFilePath)) {
                return@executeOnShare null
            }
            openFileForRead(share, remoteFilePath).use { file ->
                file.inputStream.bufferedReader().use { it.readText() }
            }
        }
    }

    private fun writeStringToFile(server: RemoteServer, rawShareName: String, remoteFilePath: String, content: String) {
        executeOnShare(server, rawShareName) { share ->
            ensureDirectoriesExist(share, getParentDirectory(remoteFilePath))
            openFileForWrite(share, remoteFilePath).use { file ->
                file.outputStream.bufferedWriter().use { it.write(content) }
            }
        }
    }

    /**
     * 执行 SMB 操作（使用用户输入的真实共享名与用户名，为空时尝试 Guest/匿名认证）
     */
    private fun <T> executeOnShare(rawServer: RemoteServer, rawShareName: String, block: (DiskShare) -> T): T {
        SMBClient().use { client ->
            val connection = client.connect(rawServer.baseUrl)
            val session = authenticateWithFallback(connection, rawServer)
            (session.connectShare(rawShareName) as DiskShare).use { share ->
                return block(share)
            }
        }
    }

    private fun authenticateWithFallback(connection: Connection, server: RemoteServer): Session {
        val username = server.username.trim()
        val password = server.password

        if (username.isEmpty() || username.equals("guest", ignoreCase = true)) {
            return runCatching { connection.authenticate(AuthenticationContext.anonymous()) }
                .getOrElse { connection.authenticate(AuthenticationContext.guest()) }
        }

        return try {
            connection.authenticate(AuthenticationContext(username, password.toCharArray(), ""))
        } catch (e: Exception) {
            if (password.isEmpty()) {
                runCatching { connection.authenticate(AuthenticationContext.guest()) }
                    .getOrElse {
                        runCatching { connection.authenticate(AuthenticationContext.anonymous()) }
                            .getOrElse { throw e }
                    }
            } else {
                throw e
            }
        }
    }

    private fun openFileForRead(share: DiskShare, path: String): File {
        return share.openFile(
            path,
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        )
    }

    private fun openFileForWrite(share: DiskShare, path: String): File {
        return share.openFile(
            path,
            setOf(AccessMask.GENERIC_WRITE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null
        )
    }

    private fun ensureDirectoriesExist(share: DiskShare, folderPath: String) {
        if (folderPath.isBlank() || folderPath == ".") return
        val parts = folderPath.replace('/', '\\').split('\\').filter { it.isNotBlank() }
        var current = ""
        for (part in parts) {
            current = if (current.isEmpty()) part else "$current\\$part"
            if (!share.folderExists(current)) {
                share.mkdir(current)
            }
        }
    }

    private fun getParentDirectory(path: String): String {
        val lastSlash = path.lastIndexOf('/')
        return if (lastSlash > 0) path.substring(0, lastSlash) else ""
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trim('/')
    }
}
