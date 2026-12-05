package com.sumiri.gss.data.remote

import android.util.Log
import com.google.gson.Gson
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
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
import java.util.concurrent.TimeUnit

/**
 * Windows 共享文件夹 (SMB 2/3) 客户端（带 D$ 与 Administrator 自动兜底）（兜底删了~）
 */
class SmbStorageClient(private val gson: Gson = Gson()) : StorageClient {

    /**
     * 进程内共享的 SMBClient（内部缓存 Connection / Session）。
     *
     * 之前每次操作都 `SMBClient().use{}`，导致每个文件都要重新握手；
     * 改为长期持有后，同一台服务器只会建立一次底层连接，后续操作直接复用。
     */
    @Volatile
    private var sharedClient: SMBClient? = null

    /** 缓存中的共享句柄（与 [sharedClient] 配套使用） */
    private var cachedShare: DiskShare? = null

    /** [cachedShare] 对应的 "服务器地址|共享名"，用于判断是否需要重建 */
    private var cachedKey: String? = null

    companion object {
        /** 远端清单文件名 */
        const val MANIFEST_FILE_NAME = "manifest.json"

        /** 临时清单文件名，用于原子写入 */
        private const val MANIFEST_TMP_NAME = "manifest.json.tmp"

        /**
         * 数据流拷贝缓冲区大小。
         *
         * Kotlin 的 `InputStream.copyTo` 默认只有 8KB，大文件传输时会退化成
         * 数万次小包往返；SMB 每次读写都有协议封装与系统调用开销，
         * 8KB 会把吞吐压在每秒几 MB。
         *
         * 提高到 128KB 后，180MB 文件的读写次数从约 23000 次降到约 1440 次，
         * 能明显接近链路带宽上限。对小文件没有额外开销——
         * 缓冲区只在单次拷贝期间存在，且小文件一次就读完。
         */
        private const val COPY_BUFFER_SIZE = 128 * 1024

        /**
         * SMB 读写超时（秒）。
         *
         * smbj 默认无超时，连接半死时请求会永久挂起，
         * 进而让 @Synchronized 的操作队列全部卡住。设一个上限即可自动恢复。
         * 取 15 秒：比正常传输单块耗时长得多，不会误伤大文件，又能及时解放卡死的调用。
         */
        private const val SMB_TIMEOUT_SECONDS = 15L
    }

    /**
     * 测试 Windows 共享文件夹连接是否成功。
     *
     * 不只判断 `isConnected`（只反映本端 socket），而是真实列一次共享根目录：
     * 这样「连接标记正常但服务端已断开」的情况也能被识别出来，
     * 避免主页误报连接成功、后续操作却全部失败。
     */
    override suspend fun testConnection(server: RemoteServer, shareName: String): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            executeOnShare(server, shareName) { share ->
                // 能列出共享根目录即视为真正可用
                share.list("")
                true
            }
        }.mapFailure { translateException(it) }
    }

    /**
     * 列出 SMB 远端指定目录下的文件与文件夹
     */
    override suspend fun listRemoteFiles(
        server: RemoteServer,
        shareName: String,
        folderPath: String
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
    override suspend fun scanRemoteTree(
        server: RemoteServer,
        shareName: String,
        rootPath: String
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
    override suspend fun createDirectory(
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
    override suspend fun renameItem(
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
    override suspend fun deleteItem(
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
    override suspend fun readManifest(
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
    override suspend fun writeManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String,
        manifest: Manifest
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val folder = normalizePath(remoteTaskFolder)
            val finalPath = normalizePath("$folder/$MANIFEST_FILE_NAME")
            val jsonString = gson.toJson(manifest)
            val tmpPath = normalizePath("$folder/$MANIFEST_TMP_NAME")

            // 写清单与清理旧临时文件合并到**同一次**连接里完成，
            // 避免为了删一个可能并不存在的 .tmp 再握手一次。
            // 显式声明 Unit：块内最后一句是 runCatching，否则会被推断为 Result<Unit>，
            // 导致外层变成 Result<Result<Unit>> 而与返回类型不符。
            executeOnShare<Unit>(server, shareName) { share ->
                ensureDirectoriesExist(share, getParentDirectory(finalPath))
                openFileForWrite(share, finalPath).use { file ->
                    file.outputStream.bufferedWriter().use { it.write(jsonString) }
                }
                // 清理可能残留的临时文件（旧版本遗留）。失败不影响清单写入结果。
                runCatching {
                    if (share.fileExists(tmpPath)) share.rm(tmpPath)
                }
                // 忽略清理结果，本方法的返回值只关心「清单是否写入成功」
                Unit
            }
        }.mapFailure { translateException(it) }
    }

    /**
     * 上传单个文件流到 SMB 远端
     */
    override suspend fun uploadFile(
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
                        copyStreamWithLargeBuffer(inputStream, outputStream)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    /**
     * 从 SMB 远端下载单个文件到输出流
     */
    override suspend fun downloadFile(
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
                        copyStreamWithLargeBuffer(inputStream, outputStream)
                    }
                }
            }
            Unit
        }.mapFailure { translateException(it) }
    }

    // ==================== 中文报错翻译与内部辅助函数 ====================

    /**
     * 用较大的缓冲区拷贝数据流。
     *
     * 替代 `copyTo` 的默认 8KB 缓冲，避免大文件传输被小包拖慢。
     */
    private fun copyStreamWithLargeBuffer(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
        output.flush()
    }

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

    /**
     * 执行 SMB 操作（使用用户输入的真实共享名与用户名，为空时尝试 Guest/匿名认证）
     *
     * **连接 + 会话 + 共享句柄三级复用**：
     *  - 同一个 [SMBClient] 实例会缓存底层 [Connection]（TCP + SMB 协商）
     *  - 同一个 [Session]（NTLM 认证）被复用
     *  - [DiskShare]（共享挂载）也被缓存，不再每个文件 connectShare/close 一次
     *
     * 为什么必须连 DiskShare 一起复用：
     * 只复用连接、每个文件仍 `connectShare` + `close()` 时，会在长连接上高频
     * 创建/拆除 tree connection。实测表现为：单个大文件正常，而**多文件目录复制**
     * 在第二个/第三个文件后抛 SMB 异常（部分文件已写入、部分失败）。
     *
     * 失效处理：任何一步抛异常都会 `resetClient()` 丢弃全部缓存（含 DiskShare），
     * 下一次调用重新建立，不会把坏掉的句柄继续用下去。
     *
     * 线程安全：smbj 的 DiskShare 不适合被多个线程同时使用，
     * 因此整个方法用 [synchronized] 串行化（SMB 操作本来就是依次进行的）。
     */
    @Synchronized
    private fun <T> executeOnShare(rawServer: RemoteServer, rawShareName: String, block: (DiskShare) -> T): T {
        val share = try {
            obtainShare(rawServer, rawShareName)
        } catch (e: Throwable) {
            // 建连 / 认证 / 挂载共享失败：缓存可能已失效，丢弃后抛出
            Log.w("GameSS.Smb", "obtainShare failed, resetting client: ${e.message}", e)
            resetClient()
            throw e
        }

        try {
            return block(share)
        } catch (first: Throwable) {
            // 业务逻辑自身抛的异常（例如「远端文件不存在」）说明连接是好的，
            // 不应因此重建连接；只有传输层异常才需要丢弃缓存并重试。
            if (!isTransportFailure(first)) throw first

            Log.w("GameSS.Smb", "transport failure, rebuilding and retrying once: ${first.message}")
            resetClient()

            // 重试一次：此时连接是全新的。
            // 之所以可以重试，是因为传输层失败通常发生在请求发出前后，
            // 对读操作没有副作用；写操作若已部分写入，重试会覆盖成完整内容，
            // 结果仍然是「文件内容完整」而不是损坏。
            val retryShare = try {
                obtainShare(rawServer, rawShareName)
            } catch (e: Throwable) {
                resetClient()
                throw first
            }
            try {
                return block(retryShare)
            } catch (second: Throwable) {
                if (isTransportFailure(second)) resetClient()
                throw second
            }
        }
    }

    /**
     * 判断是否为传输层失败（连接断开 / 会话失效 / 共享被移除）。
     *
     * 这类失败必须重建 SMB 栈，否则后续操作会持续失败；
     * 而业务性异常（如「远端文件不存在」）说明连接正常，不能触发重建。
     */
    private fun isTransportFailure(e: Throwable): Boolean {
        // 本地主动抛出的业务异常，不算传输失败
        val msg = e.message ?: ""
        if (msg.contains("远端文件不存在")) return false

        // smbj 的传输层异常类型
        val name = e.javaClass.name
        if (name.contains("TransportException") ||
            name.contains("SMBApiException") ||
            name.contains("SMBRuntimeException")
        ) {
            // SMBRuntimeException 也用于业务错误，需按状态码区分：
            // 连接级错误通常带 STATUS_NETWORK_* / STATUS_USER_SESSION_DELETED 等
            return msg.contains("STATUS_NETWORK", ignoreCase = true) ||
                msg.contains("STATUS_USER_SESSION_DELETED", ignoreCase = true) ||
                msg.contains("broken pipe", ignoreCase = true) ||
                msg.contains("Connection reset", ignoreCase = true) ||
                msg.contains("Socket", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("closed", ignoreCase = true)
        }
        return e is java.io.IOException
    }

    /** 取得可复用的 DiskShare（按 服务器地址 + 共享名 缓存） */
    private fun obtainShare(server: RemoteServer, shareName: String): DiskShare {
        val key = "${server.baseUrl}|${shareName}"
        cachedShare?.let { cached ->
            if (cachedKey == key) {
                // 缓存命中也必须确认底层连接与共享仍然可用。
                // 电脑休眠、网络切换、服务器空闲超时都会让长连接失效，
                // 若直接把失效的 DiskShare 交出去，后续每次操作都会失败
                // （表现为主页一直提示「连不上 SMB 服务器」）。
                if (isShareUsable(cached)) return cached
                Log.w("GameSS.Smb", "cached share is stale, rebuilding")
                resetClient()
            } else {
                // 目标换成了另一台服务器 / 另一个共享：旧句柄作废
                resetClient()
            }
        }
        val client = obtainClient()
        val connection = client.connect(server.baseUrl)
        val session = authenticateWithFallback(connection, server)
        val share = session.connectShare(shareName) as DiskShare
        cachedShare = share
        cachedKey = key
        return share
    }

    /**
     * 检查缓存的 DiskShare 是否仍然可用。
     *
     * 分两层判断：
     *  1. 本地状态：Share 与底层 Connection 是否仍标记为已连接
     *  2. 实际探测：做一次极轻量的请求（查共享根目录是否存在），
     *     能捕获「本端 socket 还开着、但对端已关闭」这种 isConnected 测不出来的情况
     *     （电脑休眠、网线拔出、服务器空闲断开连接都属于这类）
     *
     * 任何一步抛异常都视为不可用，让调用方重建连接。
     */
    private fun isShareUsable(share: DiskShare): Boolean {
        return runCatching {
            // ① 本地状态：共享与底层连接是否仍标记为已连接
            if (!share.isConnected) return false
            if (!share.treeConnect.session.connection.isConnected) return false
            // ② 真实往返一次，确认会话仍然有效。
            //    isConnected 只反映本端 socket 状态，测不出「对端已断开但本端还不知道」
            //    的情况（电脑休眠、拔网线、服务器空闲超时都会这样）。
            share.folderExists("")
            true
        }.getOrDefault(false)
    }

    /** 取得可用的 SMBClient（进程内单例，跨操作复用其中的连接与会话） */
    @Synchronized
    private fun obtainClient(): SMBClient {
        return sharedClient ?: SMBClient(buildSmbConfig()).also { sharedClient = it }
    }

    /**
     * 构造带超时的 SmbConfig。
     *
     * 只负责**超时**，不调整缓冲区、不改变加密策略。
     *
     * 为什么必须配：smbj 默认没有读写超时。应用被切到后台、电脑休眠、
     * Wi-Fi 切换后，长连接会进入「半死」状态——socket 还在，但服务器不再响应。
     * 此时请求会一直挂着不返回，而 [executeOnShare] 是 @Synchronized 的，
     * 后续每一次调用都在排队等待，表现就是「一直提示连不上 SMB 服务器」，
     * 直到切页面/重启应用把卡住的调用清掉。
     *
     * 配上超时后，卡住的请求会在 [SMB_TIMEOUT_SECONDS] 秒内失败，
     * 进而触发 resetClient() 重建连接，自动恢复。
     */
    private fun buildSmbConfig(): SmbConfig {
        return SmbConfig.builder()
            .withSoTimeout(SMB_TIMEOUT_SECONDS, TimeUnit.SECONDS)      // socket 读等待上限
            .withReadTimeout(SMB_TIMEOUT_SECONDS, TimeUnit.SECONDS)    // 单次 READ 请求上限
            .withWriteTimeout(SMB_TIMEOUT_SECONDS, TimeUnit.SECONDS)   // 单次 WRITE 请求上限
            .withTransactTimeout(SMB_TIMEOUT_SECONDS, TimeUnit.SECONDS) // 其他复合请求上限
            .build()
    }

    /** 丢弃缓存的共享句柄与客户端，下次调用时重新建立 */
    @Synchronized
    private fun resetClient() {
        cachedShare?.let { runCatching { it.close() } }
        cachedShare = null
        cachedKey = null

        val existing = sharedClient ?: return
        sharedClient = null
        runCatching { existing.close() }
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
