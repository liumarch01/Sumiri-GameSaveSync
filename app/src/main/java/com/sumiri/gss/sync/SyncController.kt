package com.sumiri.gss.sync

import android.content.Context
import com.google.gson.Gson
import com.sumiri.gss.data.local.LocalFileEngine
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.FileEntry
import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.SmbStorageClient
import com.sumiri.gss.data.remote.StorageClient
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.util.AndroidDataPathUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.takeWhile
import java.io.File

/**
 * 3-Way 引擎进度事件
 */
data class SyncProgress(
    val currentFile: String = "",
    val transferredCount: Int = 0,
    val totalCount: Int = 0,
    val statusText: String = "",
    val isCompleted: Boolean = false,
    val error: String? = null,
    /** 需要用户决策的冲突列表；非空时本次操作已被中止 */
    val conflicts: List<FileConflict> = emptyList(),
    /** 需要用户选择基准方向（base 丢失且两边都有文件） */
    val needsBaseRebuildChoice: Boolean = false,
    /** 远端被整体清空（无 manifest 且无文件），需要用户确认 */
    val remoteWipedOut: Boolean = false,
    /** 本地有未推送的变动，但用户点了同步 */
    val localHasUnpushedChanges: Boolean = false,
    /** 远端已删除文件但本地仍存在，用户点了推送（应改为点同步） */
    val remoteHasDeletedFiles: Boolean = false,
    /** 远端已删除、本地仍存在的具体文件列表（用于弹窗展示与后续处理） */
    val remoteDeletedFiles: List<FileEntry> = emptyList(),
    /** 远端删除是由另一台设备正常推送的，只需提示用户点【同步】 */
    val remoteDeletedNormally: Boolean = false,
    /** 远端存在来源未知的文件（manifest 中无记录），需要用户选择同步或删除 */
    val remoteAddedOutside: List<FileEntry> = emptyList(),
    /**
     * 远端磁盘文件的大小与远端 manifest 记录不一致（被绕过 App 改过）。
     * 出现时必须让用户知情并决定方向，不能当普通同步处理。
     */
    val remoteModifiedOutside: List<FileEntry> = emptyList(),
    /**
     * 本地与远端**都**相对 base 有过改动（并发修改）。
     *
     * 一旦出现，逐文件合并会产生「两台设备都没做过的混合档」，
     * 因此必须中止并让用户整体选择以哪一边为准（复用「选择基准版本」弹窗）。
     */
    val hasConcurrentChanges: Boolean = false
)

/** 「来源未知的远端文件」的处理方式 */
enum class RemoteAddedAction {
    /** 同步到本地：视为合法存档，下载到本地 */
    SYNC,

    /** 删除远端文件：视为多余/垃圾文件，从远端删除 */
    DELETE_REMOTE
}

/**
 * 远端真实状态构建结果
 */
data class RemoteManifestState(    /** 由远端真实文件推导出的清单（只包含远端实际存在的文件） */
    val manifest: Manifest,
    /** 远端是否存在 manifest.json（用于判断是否需要重建） */
    val hasStoredManifest: Boolean,
    /** 远端实际扫描到的文件数 */
    val realFileCount: Int,
    /** 读取 MD5 失败、已被排除的文件相对路径 */
    val md5FailedFiles: List<String> = emptyList(),
    /** 直接采信远端 json 记录（大小一致）而复用 MD5 的文件数 —— 这些都**没有下载** */
    val md5ReusedFromJson: Int = 0,
    /** 因为新增/大小变化/json 缺 MD5 而下载校验的文件数 */
    val md5Downloaded: Int = 0,
    /**
     * 相对路径 → 已在本地缓存好的远端文件。
     *
     * 下载校验时顺带落盘，后续 3-Way 判定「需要下载到本地」时直接复用，
     * 避免同一个文件下载两次。同步流程结束后应清理缓存目录。
     */
    val cachedFiles: Map<String, File> = emptyMap(),
    /**
     * 远端 manifest.json 中记录过、但远端磁盘上已不存在的文件路径。
     *
     * 这个列表非空，说明删除操作绕过了本 App（例如直接在电脑上删了文件），
     * 属于「外部删除」；若远端 manifest 已被正常重写（例如另一台设备推送了删除），
     * 则该文件不会出现在这里。
     */
    val remotelyDeletedOutsideApp: List<String> = emptyList(),
    /**
     * 远端磁盘上存在、但远端 manifest.json 里没有记录的文件路径。
     *
     * 说明这些文件是绕过本 App 添加的（例如直接在电脑上拷进去的），
     * 来源不受本 App 控制，同步/推送前应当让用户知情。
     */
    val remotelyAddedOutsideApp: List<String> = emptyList(),
    /**
     * 远端磁盘上的文件大小、与远端 manifest.json 记录的大小不一致的文件路径。
     *
     * 正常流程下 App 上传/同步完成后会重写清单，两者应当一致；
     * 一旦对不上，说明文件被绕过 App 直接改过（例如在电脑上手动编辑）。
     *
     * 这类改动无法与「另一台设备正常推送」区分开，因此**不能直接当普通同步处理**，
     * 必须让用户知情并确认方向。
     */
    val remotelyModifiedOutsideApp: List<String> = emptyList()
)

/**
 * 核心 3-Way 同步控制器 (Push / Pull)
 *
 * 通过 [StorageClient] 接口访问远端，实际使用 SMB 还是 WebDAV 由传入服务器配置的
 * [ProtocolType] 决定（见 [StorageClientFactory]）。
 */
class SyncController(
    /**
     * 可选的固定客户端。为 null 时按每次操作传入的 server.protocol 动态选择，
     * 这样同一份配置里同时存在 SMB 与 WebDAV 映射时也能正确处理。
     * 字段名沿用 smbClient 是历史原因。
     */
    private val smbClient: StorageClient? = null,
    private val gson: Gson = Gson()
) {

    /**
     * 最近一次「状态检测」已经构建好的远端状态，供紧接着的推送/同步复用。
     *
     * 智能同步的流程是：SyncInspector.inspect() 先扫描一次远端 → 判定方向 → runPush()/runPull()
     * 里 pushToSmb()/pullFromSmb() 又各自再扫描一次远端。若清单里缺少 MD5（例如远端手动放入的
     * 文件、或刚上传后的新文件），「扫描」还会把文件下载一遍来算 MD5，于是同一次智能同步里
     * 「下载校验」会重复出现两次甚至更多。
     *
     * 这里让检测阶段把结果暂存，下一次 buildRemoteManifest 直接取用；**用一次就清空**，
     * 避免之后的独立操作拿到过期状态。
     *
     * key = 协议|任务名|remotePath|localUri，避免不同任务/协议串用。
     */
    private var prefetchedRemoteState: PrefetchedRemoteState? = null

    private data class PrefetchedRemoteState(
        val key: String,
        val state: RemoteManifestState
    )

    private fun stateKey(task: SyncTask): String =
        stateKey(task.id, task.protocol, task.remotePath)

    private fun stateKey(taskId: String, protocol: ProtocolType?, remoteTaskFolder: String): String =
        "$taskId|$protocol|$remoteTaskFolder"

    /** 检测阶段把已构建好的远端状态交给控制器，供紧接着的推送/同步复用 */
    fun offerPrefetchedRemoteState(task: SyncTask, state: RemoteManifestState) {
        prefetchedRemoteState = PrefetchedRemoteState(stateKey(task), state)
    }

    /** 取用预取状态（一次性），key 不匹配时忽略 */
    private fun takePrefetchedRemoteState(
        taskId: String,
        protocol: ProtocolType?,
        remoteTaskFolder: String
    ): RemoteManifestState? {
        val cached = prefetchedRemoteState ?: return null
        prefetchedRemoteState = null
        return if (cached.key == stateKey(taskId, protocol, remoteTaskFolder)) cached.state else null
    }

    /** 丢弃预取状态（操作结束/失败时调用，避免残留） */
    fun clearPrefetchedRemoteState() {
        prefetchedRemoteState = null
    }

    /** 取得本次操作应使用的存储客户端 */
    private fun clientFor(server: RemoteServer): StorageClient =
        smbClient ?: StorageClientFactory.create(server)

    /**
     * 执行 3-Way 推送 (Push: 本地 ➔ Windows 共享文件夹)
     */
    fun pushToSmb(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        webdavConcurrentTransfer: Boolean = false,
        webdavClientFactory: (() -> StorageClient)? = null,
        webdavConcurrentLimit: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 需要带零宽字符的路径（见 AndroidDataPathUtil）。
        // 对 localDir 统一转一次，后续所有本地读写都用它；非受限目录原样返回，幂等。
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        // 本地目录不存在（例如被改名 / 移走 / 删除）时，绝不能当成「本地删光了所有文件」：
        // 那会被 3-Way 判定成大量 pushDeleteRemote，点一下同步就把远端全删了。
        // 这里直接报错中止，避免误删。
        if (!localDir.exists() || !localDir.isDirectory) {
            emit(SyncProgress(error = "本地目录不存在: ${localDir.absolutePath}"))
            return@flow
        }
        emit(SyncProgress(statusText = "正在扫描本地存档并计算 MD5..."))

        // 1. 读取 Base 快照
        val baseManifest = loadBaseManifest(context, task.id, task.protocol)

        // 2. 生成本地 Manifest
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)

        emit(SyncProgress(statusText = "正在扫描远端真实文件..."))
        // 3. 构建远端真实 Manifest（递归扫描 + manifest.json 的 MD5 缓存合并）
        //    与 pullFromSmb 保持一致：远端扫描失败（断网 / 服务器不可达）时返回错误进度，
        //    不能把异常抛给 UI 导致闪退。
        val remoteState = try {
            buildRemoteManifest(
                context = context,
                server = server,
                shareName = shareName,
                remoteTaskFolder = task.remotePath,
                taskId = task.id,
                protocol = task.protocol,
                onProgress = { msg -> emit(SyncProgress(statusText = msg)) }
            )
        } catch (e: Exception) {
            emit(SyncProgress(error = "无法读取远端数据: ${e.message}"))
            return@flow
        }
        val remoteManifest = remoteState.manifest

        // 4. 3-Way 增量 Diff 比对
        val diff3Way = DiffEngine.compare3Way(
            baseManifest,
            localManifest,
            remoteManifest,
            remotelyDeletedOutsideApp = remoteState.remotelyDeletedOutsideApp.toSet(),
            remoteManifestMissing = !remoteState.hasStoredManifest,
            remotelyAddedOutsideApp = remoteState.remotelyAddedOutsideApp.toSet(),
            remotelyModifiedOutsideApp = remoteState.remotelyModifiedOutsideApp.toSet()
        )

        // 4.1 base 丢失或远端被清空 → 需要用户确认，不自动执行
        if (diff3Way.needsBaseRebuildChoice) {
            emit(
                SyncProgress(
                    statusText = if (diff3Way.remoteWipedOut) {
                        "远端目录已被清空（没有任何文件与清单），请确认是否以本地为准重新上传"
                    } else {
                        "首次同步或基准已丢失：本地与远端都有存档，请选择以哪边为准"
                    },
                    needsBaseRebuildChoice = true,
                    remoteWipedOut = diff3Way.remoteWipedOut
                )
            )
            return@flow
        }

        // 4.15 本地与远端都有改动（并发修改）→ 不能逐文件合并，必须整体选边
        //
        // 例：设备1 删了 a 并推送、设备2 删了 b。
        // 若按逐文件合并（a 跟远端删、b 跟本地删），结果是 c——
        // 两台设备都没做过这个状态，属于「混合档」，会丢数据。
        //
        // 这里复用「选择基准版本」弹窗：以本地为准 / 以远端为准，整体覆盖。
        if (diff3Way.hasConcurrentChanges) {
            emit(
                SyncProgress(
                    statusText = "本地与远端都有改动，无法安全合并，请选择以哪边为准",
                    needsBaseRebuildChoice = true,
                    remoteWipedOut = false,
                    hasConcurrentChanges = true
                )
            )
            return@flow
        }

        // 4.2 存在冲突 → 中止推送，交由 UI 询问用户
        if (diff3Way.conflicts.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "检测到 ${diff3Way.conflicts.size} 个冲突文件，需要您决定保留哪一边",
                    conflicts = diff3Way.conflicts
                )
            )
            return@flow
        }

        // 4.3 远端已删除、本地仍在（且本地未改动）
        //
        // 分两种来源，处理方式不同：
        //   a) 外部删除（远端 manifest 还记着、磁盘上没了，如在电脑上误删）
        //      → 不能让用户被动丢失数据，必须弹窗让用户选择方向。
        //   b) 正规删除（另一台设备正常推送的删除，远端 manifest 已不含它）
        //      → 属于正常同步结果，提示用户点【同步】即可，不必弹窗。
        if (diff3Way.remoteDeletedButLocalExists.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteDeletedButLocalExists.size} 个文件不存在，请选择如何处理",
                    remoteHasDeletedFiles = true,
                    remoteDeletedFiles = diff3Way.remoteDeletedButLocalExists
                )
            )
            return@flow
        }
        if (diff3Way.remoteDeletedNormally.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端已删除 ${diff3Way.remoteDeletedNormally.size} 个文件，请点【同步】以同步删除到本地",
                    remoteDeletedNormally = true
                )
            )
            return@flow
        }

        // 4.4 远端存在「来源未知」的文件（远端磁盘上有、但 manifest 里没有记录）
        //
        // 这些文件不是通过本 App 添加的（比如直接在电脑上拷进去的），
        // 不能默认信任也不能默认丢弃，交给 UI 让用户选择：同步下载 / 删除远端。
        if (diff3Way.remoteAddedOutsideApp.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteAddedOutsideApp.size} 个来源未知的文件，请选择如何处理",
                    remoteAddedOutside = diff3Way.remoteAddedOutsideApp
                )
            )
            return@flow
        }

        // 4.5 远端文件被绕过 App 改过（磁盘大小与远端 manifest 记录不一致）
        //
        // 正常流程下 App 写完会重写 manifest，两者必然一致；
        // 对不上说明有人在电脑上直接改了文件。这类改动必须让用户确认。
        if (diff3Way.remoteModifiedOutsideApp.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteModifiedOutsideApp.size} 个文件被外部修改，请选择如何处理",
                    remoteModifiedOutside = diff3Way.remoteModifiedOutsideApp
                )
            )
            return@flow
        }

        val filesToUpload = diff3Way.pushUpload
        val filesToDeleteRemote = diff3Way.pushDeleteRemote

        if (filesToUpload.isEmpty() && filesToDeleteRemote.isEmpty()) {
            // 本地与远端内容完全一致。
            //
            // 若是远端 manifest.json 丢失导致的重建（MD5 校验后确认内容相同），
            // 这里直接把清单补回去，无需弹窗——内容一致说明没有任何冲突风险。
            if (!remoteState.hasStoredManifest) {
                emit(SyncProgress(statusText = "远端清单缺失，正在根据实际文件重建清单..."))
                // remoteManifest 本身就是由远端真实扫描得到的，其 lastModified 已是远端时间，
                // 直接写回即可，避免用本地时间写清单导致下次无法复用 MD5。
                val writeResult = clientFor(server).writeManifest(server, shareName, task.remotePath, remoteManifest)
                // remoteManifest 的 lastModified 已是远端时间，base 直接用它与远端清单保持一致
                saveBaseManifestAligned(
                    context, task.id, task.protocol, remoteManifest,
                    remoteManifest.files.associate { it.relativePath to it.lastModified }
                )
                if (writeResult.isSuccess) {
                    emit(SyncProgress(statusText = "内容一致，已自动重建远端清单", isCompleted = true))
                } else {
                    emit(SyncProgress(error = "重建远端清单失败: ${writeResult.exceptionOrNull()?.message}"))
                }
                return@flow
            }
            // 同步 Base
            // 内容已确认一致，base 一律取「远端时间」，保证下次比对时两端同源
            saveBaseManifestAligned(
                context, task.id, task.protocol, localManifest,
                remoteManifest.files.associate { it.relativePath to it.lastModified }
            )

            // 推送时没有「本地→远端」的改动，但这不代表两边已同步：
            // 远端可能反而有需要拉到本地的变动（pullDownload / pullDeleteLocal）。
            // 此时若只说「无需推送」，用户会误以为已经一致，从而不知道应该点【同步】。
            // 因此这里按远端实际情况给出不同提示：
            //   a) 远端确有需要拉取的变动 → 明确提示改点【同步】
            //   b) 两边确实一致           → 才说「无需推送」
            val pendingPull = diff3Way.pullDownload.size + diff3Way.pullDeleteLocal.size
            val statusText = if (pendingPull > 0) {
                "本地没有需要推送的改动，但远端有 ${pendingPull} 项更新，请点【同步】拉取"
            } else {
                "本地与远端存档一致，无需推送！"
            }
            emit(SyncProgress(statusText = statusText, isCompleted = true))
            return@flow
        }

        val total = filesToUpload.size + filesToDeleteRemote.size
        var deletedCount = 0

        // 5. 在远端删除本地已删的文件
        filesToDeleteRemote.forEach { fileEntry ->
            deletedCount++
            emit(
                SyncProgress(
                    currentFile = fileEntry.relativePath,
                    transferredCount = deletedCount,
                    totalCount = total,
                    statusText = "正在远端删除旧文件 ($deletedCount/$total): ${fileEntry.relativePath}"
                )
            )
            val remotePath = joinRemotePath(task.remotePath, fileEntry.relativePath)
            clientFor(server).deleteItem(server, shareName, remotePath, isDirectory = false)
        }

        // 6. 上传新增或修改的文件（WebDAV 按开关选择并发或逐个，SMB 始终逐个）
        webdavTransferBatchWithClient(
            files = filesToUpload,
            server = server,
            concurrent = webdavConcurrentTransfer,
            total = total,
            initialCompleted = deletedCount,
            progressText = { done, count, paths -> "正在推送 ($done/$count): $paths" },
            failureText = { path, err -> "推送文件 $path 失败: $err" },
            transfer = { fileEntry, client ->
                val localFile = File(localDir, fileEntry.relativePath)
                val remotePath = joinRemotePath(task.remotePath, fileEntry.relativePath)
                runCatching {
                    localFile.inputStream().use { input ->
                        val uploadResult = client.uploadFile(server, shareName, remotePath, input)
                        uploadResult.exceptionOrNull()?.message ?: if (uploadResult.isFailure) "上传失败" else null
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrElse { it.message ?: "上传失败" }
            },
            sharedClient = clientFor(server),
            createTransferWorker = webdavClientFactory,
            maxConcurrency = webdavConcurrentLimit
        ).takeWhile { progress ->
            // 失败事件已经由上面的 emit 送出；不更新清单和基准。
            progress.error == null
        }.collect { progress ->
            deletedCount = progress.transferredCount
            emit(progress)
        }

        // 7. 更新远端清单与本地 base 快照
        //
        // 这里只做「轻量扫描」：仅获取每个远端文件的真实时间戳，不下载文件内容。
        // 原因是刚推送完的本地文件内容就是我们刚上传的内容，MD5 一定是正确的，
        // 只需要把清单里的 lastModified 换成远端真实时间戳，
        // 这样下次扫描时「大小 + 时间戳」都匹配，才能复用 MD5、不必重新下载。
        emit(SyncProgress(statusText = "正在更新远端与本地快照 (manifest.json)..."))
        val updatedLocalManifest = LocalFileEngine.generateManifest(task.id, localDir)

        val remoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
        val remoteTimeMap = remoteItems.mapValues { it.value.lastModified }

        // 远端清单里的 lastModified 与 size 都对齐成远端扫描到的真实值：
        // 只对齐时间不够 —— size 若与远端磁盘不一致，下次扫描就会被判成「外部修改」。
        val manifestForRemote = alignManifestToRemote(updatedLocalManifest, remoteItems)

        val writeResult = clientFor(server).writeManifest(server, shareName, task.remotePath, manifestForRemote)

        if (writeResult.isSuccess) {
            // base 也必须存「远端时间」，否则下次比对时本地时间与远端时间天然不等，
            // 会反复误报「远端有变更」。详见 saveBaseManifestAligned 的注释。
            saveBaseManifestAligned(
                context, task.id, task.protocol, updatedLocalManifest, remoteTimeMap, remoteItems
            )
            emit(SyncProgress(statusText = "推送成功！共处理 $total 项变更喵~", isCompleted = true))
        } else {
            emit(SyncProgress(error = "远端清单更新失败: ${writeResult.exceptionOrNull()?.message}"))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 执行 3-Way 拉取 (Pull: Windows 共享文件夹 ➔ 本地)
     */
    fun pullFromSmb(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        webdavConcurrentTransfer: Boolean = false,
        webdavClientFactory: (() -> StorageClient)? = null,
        webdavConcurrentLimit: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        // 本地目录不存在（例如被改名 / 移走 / 删除）时不能当成本地删光了所有文件，
        // 否则 3-Way 会判成大量本地删除；直接报错中止，避免误操作。
        if (!localDir.exists() || !localDir.isDirectory) {
            emit(SyncProgress(error = "本地目录不存在: ${localDir.absolutePath}"))
            return@flow
        }
        emit(SyncProgress(statusText = "正在扫描远端真实文件..."))

        // 1. 构建远端真实 Manifest（递归扫描 + manifest.json 的 MD5 缓存合并）
        val remoteState = try {
            buildRemoteManifest(
                context = context,
                server = server,
                shareName = shareName,
                remoteTaskFolder = task.remotePath,
                taskId = task.id,
                protocol = task.protocol,
                onProgress = { msg -> emit(SyncProgress(statusText = msg)) }
            )
        } catch (e: Exception) {
            emit(SyncProgress(error = "无法读取远端数据: ${e.message}"))
            return@flow
        }
        val remoteManifest = remoteState.manifest

        // 注意：这里不能因为「远端为空」就直接返回错误。
        // 远端被清空属于需要用户确认的异常情况，必须在下面的 diff 阶段生成 remoteWipedOut，
        // 否则用户只会看到一个无法操作的报错，无法选择「以本地为准重新上传」。

        // 2. 读取 Base 快照
        val baseManifest = loadBaseManifest(context, task.id, task.protocol)

        // 3. 生成本地 Manifest
        emit(SyncProgress(statusText = "正在扫描本地文件..."))
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)

        // 4. 3-Way 增量 Diff 比对
        val diff3Way = DiffEngine.compare3Way(
            baseManifest,
            localManifest,
            remoteManifest,
            remotelyDeletedOutsideApp = remoteState.remotelyDeletedOutsideApp.toSet(),
            remoteManifestMissing = !remoteState.hasStoredManifest,
            remotelyAddedOutsideApp = remoteState.remotelyAddedOutsideApp.toSet(),
            remotelyModifiedOutsideApp = remoteState.remotelyModifiedOutsideApp.toSet()
        )

        // 4.1 base 丢失或远端被清空 → 需要用户确认
        if (diff3Way.needsBaseRebuildChoice) {
            emit(
                SyncProgress(
                    statusText = if (diff3Way.remoteWipedOut) {
                        "远端目录已被清空（没有任何文件与清单），请确认如何处理"
                    } else {
                        "首次同步或基准已丢失：本地与远端都有存档，请选择以哪边为准"
                    },
                    needsBaseRebuildChoice = true,
                    remoteWipedOut = diff3Way.remoteWipedOut
                )
            )
            return@flow
        }

        // 4.15 本地与远端都有改动（并发修改）→ 不能逐文件合并，必须整体选边
        //
        // 与推送流程的判定保持完全一致（AGENTS.md 要求两处口径同步），
        // 否则会出现「提示已同步，点另一个按钮却弹不同的窗」。
        if (diff3Way.hasConcurrentChanges) {
            emit(
                SyncProgress(
                    statusText = "本地与远端都有改动，无法安全合并，请选择以哪边为准",
                    needsBaseRebuildChoice = true,
                    remoteWipedOut = false,
                    hasConcurrentChanges = true
                )
            )
            return@flow
        }

        // 4.2 存在冲突 → 中止同步，交由 UI 询问用户
        if (diff3Way.conflicts.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "检测到 ${diff3Way.conflicts.size} 个冲突文件，需要您决定保留哪一边",
                    conflicts = diff3Way.conflicts
                )
            )
            return@flow
        }

        // 4.3 远端已删除、本地仍在（且本地未改动）→ 不能替用户决定方向，交给 UI 询问
        //
        // 远端少了文件有两种可能，无法从数据上区分：
        //   a) 用户主动删除了远端文件      → 应删除本地（同步删除）
        //   b) 在电脑上误删 / 移动了文件    → 应重新上传（以本地为准）
        // 推送与同步都必须经过这里，不能有任何一条路径直接静默删除本地文件。
        if (diff3Way.remoteDeletedButLocalExists.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteDeletedButLocalExists.size} 个文件不存在，请选择如何处理",
                    remoteHasDeletedFiles = true,
                    remoteDeletedFiles = diff3Way.remoteDeletedButLocalExists
                )
            )
            return@flow
        }

        // 4.4 远端存在「来源未知」的文件（远端磁盘上有、但 manifest 里没有记录）
        //
        // 推送和同步都必须拦截：这些文件不是通过本 App 添加的，来源不可信。
        // 同步时尤其危险 —— 若直接下载，等于把来历不明的文件带进本地存档目录；
        // 必须由用户明确选择「同步到本地」还是「删除远端文件」。
        if (diff3Way.remoteAddedOutsideApp.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteAddedOutsideApp.size} 个来源未知的文件，请选择如何处理",
                    remoteAddedOutside = diff3Way.remoteAddedOutsideApp
                )
            )
            return@flow
        }

        // 4.45 远端文件被绕过 App 改过（磁盘大小与远端 manifest 记录不一致）
        // 与推送流程的拦截保持同一口径（AGENTS.md 要求两处一致）。
        if (diff3Way.remoteModifiedOutsideApp.isNotEmpty()) {
            emit(
                SyncProgress(
                    statusText = "远端有 ${diff3Way.remoteModifiedOutsideApp.size} 个文件被外部修改，请选择如何处理",
                    remoteModifiedOutside = diff3Way.remoteModifiedOutsideApp
                )
            )
            return@flow
        }

        // 4.5 本地有未推送的变动（新增/修改/删除）→ 同步会覆盖掉它们，这里只提示，不执行
        //
        // 判定：本地相对 base 发生过变化的文件都算。由于 4.2 已排除冲突，
        // 此时 pushUpload / pushDeleteRemote 里只可能是「本地单方面变动」。
        val hasLocalUnpushed = diff3Way.pushUpload.isNotEmpty() || diff3Way.pushDeleteRemote.isNotEmpty()

        val filesToDownload = diff3Way.pullDownload
        val filesToDeleteLocal = diff3Way.pullDeleteLocal

        // 本地有删除、但远端没删：说明用户删了文件却点了同步，应提示去推送
        val hasLocalDeletePending = diff3Way.pushDeleteRemote.isNotEmpty()

        if (hasLocalUnpushed && (filesToDownload.isNotEmpty() || filesToDeleteLocal.isNotEmpty())) {
            // 既有本地未推送变动，又有需要拉取的远端变动 → 不能安全覆盖，提示用户
            emit(
                SyncProgress(
                    statusText = "本地有 ${diff3Way.pushUpload.size + diff3Way.pushDeleteRemote.size} 项变动尚未推送，请先点【推送】",
                    localHasUnpushedChanges = true
                )
            )
            return@flow
        }

        if (hasLocalDeletePending && filesToDownload.isEmpty() && filesToDeleteLocal.isEmpty()) {
            // 只删除了本地文件，远端没有需要拉取的变动 → 提示推送
            emit(
                SyncProgress(
                    statusText = "本地删除了 ${diff3Way.pushDeleteRemote.size} 个文件，请点【推送】以同步删除到远端",
                    localHasUnpushedChanges = true
                )
            )
            return@flow
        }

        if (filesToDownload.isEmpty() && filesToDeleteLocal.isEmpty()) {
            // remoteManifest 由远端真实扫描构建，已是远端时间；base 与之一致即可
            saveBaseManifestAligned(
                context, task.id, task.protocol, remoteManifest,
                remoteManifest.files.associate { it.relativePath to it.lastModified }
            )
            // 远端清单丢失但内容一致时，顺手补回清单，避免每次都重新下载校验 MD5
            if (!remoteState.hasStoredManifest) {
                runCatching {
                    clientFor(server).writeManifest(server, shareName, task.remotePath, remoteManifest)
                }
                emit(SyncProgress(statusText = "本地存档已是最新，已自动重建远端清单", isCompleted = true))
                return@flow
            }
            // 没有可拉取的变动，但本地可能有未推送的改动（新增/修改）。
            // 这种「点错了按钮」的情况必须明确提示改点【推送】，
            // 只说「无需拉取」会让用户误以为两边已经一致。
            val pendingPush = diff3Way.pushUpload.size
            val statusText = if (pendingPush > 0) {
                "远端没有需要拉取的更新，但本地有 $pendingPush 项改动尚未推送，请点【推送】上传"
            } else {
                "本地存档已是最新，无需拉取！"
            }
            emit(SyncProgress(statusText = statusText, isCompleted = true))
            return@flow
        }

        val total = filesToDownload.size + filesToDeleteLocal.size
        var deletedCount = 0

        // 5. 在本地删除远端已删的文件
        filesToDeleteLocal.forEach { fileEntry ->
            deletedCount++
            emit(
                SyncProgress(
                    currentFile = fileEntry.relativePath,
                    transferredCount = deletedCount,
                    totalCount = total,
                    statusText = "正在同步删除本地文件 ($deletedCount/$total): ${fileEntry.relativePath}"
                )
            )
            val targetFile = File(localDir, fileEntry.relativePath)
            if (targetFile.exists()) {
                targetFile.delete()
            }
        }

        // 6. 下载新增或修改的文件（WebDAV 按开关选择并发或逐个，SMB 始终逐个）
        webdavTransferBatchWithClient(
            files = filesToDownload,
            server = server,
            concurrent = webdavConcurrentTransfer,
            total = total,
            initialCompleted = deletedCount,
            progressText = { done, count, paths -> "正在同步 ($done/$count): $paths" },
            failureText = { path, err -> "同步文件 $path 失败: $err" },
            transfer = { fileEntry, client ->
                val localFile = File(localDir, fileEntry.relativePath)
                localFile.parentFile?.mkdirs()
                // 优先复用「校验 MD5 时已下载好」的缓存文件，避免同一个文件下载第二遍
                val cached = remoteState.cachedFiles[fileEntry.relativePath]
                if (cached != null && cached.exists()) {
                    runCatching { cached.copyTo(localFile, overwrite = true) }
                        .onFailure { if (it is CancellationException) throw it }
                        .exceptionOrNull()
                        ?.let { "写入 ${fileEntry.relativePath} 失败: ${it.message}" }
                } else {
                    val remotePath = joinRemotePath(task.remotePath, fileEntry.relativePath)
                    runCatching {
                        localFile.outputStream().use { output ->
                            val downloadResult = client.downloadFile(server, shareName, remotePath, output)
                            downloadResult.exceptionOrNull()?.message ?: if (downloadResult.isFailure) "下载失败" else null
                        }
                    }.onFailure { if (it is CancellationException) throw it }.getOrElse { it.message ?: "下载失败" }
                }
            },
            sharedClient = clientFor(server),
            createTransferWorker = webdavClientFactory,
            maxConcurrency = webdavConcurrentLimit
        ).takeWhile { progress ->
            // 保留失败进度，不清理缓存、更新基准或报告同步成功。
            progress.error == null
        }.collect { progress ->
            deletedCount = progress.transferredCount
            emit(progress)
        }

        // 7. 更新本地 Base 快照
        // 拉取完成后本地与远端内容一致，base 必须取远端时间，否则下次比对会误报变更
        val finalLocalManifest = LocalFileEngine.generateManifest(task.id, localDir)
        val pullRemoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
        saveBaseManifestAligned(
            context, task.id, task.protocol, finalLocalManifest,
            pullRemoteItems.mapValues { it.value.lastModified },
            pullRemoteItems
        )
        // 同步完成，缓存已无用，清理掉避免长期占用空间
        clearRemoteCache(context, task.id, task.protocol)
        emit(SyncProgress(statusText = "同步成功！共处理 $total 项变更喵~", isCompleted = true))
    }.flowOn(Dispatchers.IO)

    // ==================== 远端文件缺失处理 ====================

    /**
     * 处理「远端文件不存在、本地仍存在」的情况。
     *
     * @param applyDelete true = 以远端为准，删除本地对应文件（认为远端是主动删除）
     *                    false = 以本地为准，把文件重新上传到远端（认为远端是误删）
     */
    fun resolveRemoteDeleted(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        deletedFiles: List<FileEntry>,
        applyDelete: Boolean
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        var count = 0
        for (entry in deletedFiles) {
            count++
            val localFile = File(localDir, entry.relativePath)
            emit(
                SyncProgress(
                    transferredCount = count,
                    totalCount = deletedFiles.size,
                    statusText = if (applyDelete) {
                        "正在删除本地: ${entry.relativePath}"
                    } else {
                        "正在重新上传: ${entry.relativePath}"
                    }
                )
            )
            if (applyDelete) {
                if (localFile.exists()) localFile.delete()
            } else {
                if (localFile.exists()) {
                    val remotePath = joinRemotePath(task.remotePath, entry.relativePath)
                    localFile.inputStream().use { input ->
                        val r = clientFor(server).uploadFile(server, shareName, remotePath, input)
                        if (r.isFailure) {
                            emit(SyncProgress(error = "上传 ${entry.relativePath} 失败: ${r.exceptionOrNull()?.message}"))
                            return@flow
                        }
                    }
                }
            }
        }

        // 处理完成后刷新 base 与远端清单，避免下次仍判定为异常
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)
        val remoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
        val timeMap = remoteItems.mapValues { it.value.lastModified }
        val alignedRemoteManifest = alignManifestToRemote(localManifest, remoteItems)
        saveBaseManifestAligned(
            context, task.id, task.protocol, localManifest, timeMap, remoteItems
        )
        runCatching { clientFor(server).writeManifest(server, shareName, task.remotePath, alignedRemoteManifest) }

        emit(
            SyncProgress(
                statusText = if (applyDelete) {
                    "已按远端为准删除 ${deletedFiles.size} 个本地文件"
                } else {
                    "已将 ${deletedFiles.size} 个文件重新上传到远端"
                },
                isCompleted = true
            )
        )
    }.flowOn(Dispatchers.IO)

    // ==================== 来源未知文件处理 ====================

    /**
     * 处理「远端存在来源未知文件」（远端磁盘上有、但 manifest 里没有记录）。
     *
     * @param action SYNC = 同步到本地（下载这些文件，视为合法存档）
     *               DELETE_REMOTE = 删除远端的这些文件（视为垃圾/多余文件）
     */
    fun resolveRemoteAddedOutside(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        files: List<FileEntry>,
        action: RemoteAddedAction
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        var count = 0
        for (entry in files) {
            count++
            val remotePath = joinRemotePath(task.remotePath, entry.relativePath)
            when (action) {
                RemoteAddedAction.SYNC -> {
                    emit(
                        SyncProgress(
                            transferredCount = count,
                            totalCount = files.size,
                            statusText = "正在下载: ${entry.relativePath}"
                        )
                    )
                    val target = File(localDir, entry.relativePath)
                    target.parentFile?.mkdirs()
                    target.outputStream().use { output ->
                        val r = clientFor(server).downloadFile(server, shareName, remotePath, output)
                        if (r.isFailure) {
                            emit(SyncProgress(error = "下载 ${entry.relativePath} 失败: ${r.exceptionOrNull()?.message}"))
                            return@flow
                        }
                    }
                }
                RemoteAddedAction.DELETE_REMOTE -> {
                    emit(
                        SyncProgress(
                            transferredCount = count,
                            totalCount = files.size,
                            statusText = "正在删除远端: ${entry.relativePath}"
                        )
                    )
                    val r = clientFor(server).deleteItem(server, shareName, remotePath, isDirectory = false)
                    if (r.isFailure) {
                        emit(SyncProgress(error = "删除远端 ${entry.relativePath} 失败: ${r.exceptionOrNull()?.message}"))
                        return@flow
                    }
                }
            }
        }

        // 处理后刷新基准与远端清单，让这些文件的状态被正式记录
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)
        val remoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
        val streamTimeMap = remoteItems.mapValues { it.value.lastModified }
        val alignedStreamManifest = alignManifestToRemote(localManifest, remoteItems)
        saveBaseManifestAligned(
            context, task.id, task.protocol, localManifest, streamTimeMap, remoteItems
        )
        runCatching { clientFor(server).writeManifest(server, shareName, task.remotePath, alignedStreamManifest) }

        emit(
            SyncProgress(
                statusText = when (action) {
                    RemoteAddedAction.SYNC -> "已将 ${files.size} 个文件同步到本地"
                    RemoteAddedAction.DELETE_REMOTE -> "已删除远端 ${files.size} 个文件"
                },
                isCompleted = true
            )
        )
    }.flowOn(Dispatchers.IO)

    // ==================== 冲突解决 ====================

    /**
     * 解决单个文件冲突。
     *
     * @param keepLocal true = 以本地为准（上传覆盖远端，或删除远端）
     *                  false = 以远端为准（下载覆盖本地，或删除本地）
     */
    fun resolveConflict(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        conflict: FileConflict,
        keepLocal: Boolean
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        val relativePath = conflict.relativePath
        val localFile = File(localDir, relativePath)
        val remotePath = joinRemotePath(task.remotePath, relativePath)

        emit(
            SyncProgress(
                statusText = "正在解决冲突: $relativePath（${if (keepLocal) "保留本地" else "使用远端"}）"
            )
        )

        if (keepLocal) {
            if (conflict.local != null && localFile.exists()) {
                // 本地有文件 → 上传覆盖远端
                localFile.inputStream().use { input ->
                    val result = clientFor(server).uploadFile(server, shareName, remotePath, input)
                    if (result.isFailure) {
                        emit(SyncProgress(error = "上传 $relativePath 失败: ${result.exceptionOrNull()?.message}"))
                        return@flow
                    }
                }
            } else {
                // 本地已删除 → 删除远端
                val result = clientFor(server).deleteItem(server, shareName, remotePath, isDirectory = false)
                if (result.isFailure) {
                    emit(SyncProgress(error = "删除远端 $relativePath 失败: ${result.exceptionOrNull()?.message}"))
                    return@flow
                }
            }
        } else {
            if (conflict.remote != null) {
                // 远端有文件 → 下载覆盖本地
                localFile.parentFile?.mkdirs()
                localFile.outputStream().use { output ->
                    val result = clientFor(server).downloadFile(server, shareName, remotePath, output)
                    if (result.isFailure) {
                        emit(SyncProgress(error = "下载 $relativePath 失败: ${result.exceptionOrNull()?.message}"))
                        return@flow
                    }
                }
            } else {
                // 远端已删除 → 删除本地
                if (localFile.exists()) {
                    localFile.delete()
                }
            }
        }

        // 冲突解决后，用当前真实状态刷新 base，避免下次再被判定为冲突
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)
        val remoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
        val conflictTimeMap = remoteItems.mapValues { it.value.lastModified }
        val alignedConflictManifest = alignManifestToRemote(localManifest, remoteItems)
        saveBaseManifestAligned(
            context, task.id, task.protocol, localManifest, conflictTimeMap, remoteItems
        )
        // 同时更新远端清单
        runCatching {
            clientFor(server).writeManifest(server, shareName, task.remotePath, alignedConflictManifest)
        }

        emit(SyncProgress(statusText = "冲突已解决: $relativePath", isCompleted = true))
    }.flowOn(Dispatchers.IO)

    /**
     * base 丢失且两边都有文件时，按用户选择的方向强制重建基准。
     *
     * @param preferLocal true = 以本地为准（整体覆盖远端）；false = 以远端为准（整体覆盖本地）
     */
    fun forceRebuild(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        localDir: File,
        preferLocal: Boolean
    ): Flow<SyncProgress> = flow {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(localDir)
        // 以本地为准时，本地目录若不存在会被当成「本地删光了全部文件」→ 删除远端所有文件。
        // 这里直接报错中止，避免误删。
        if (preferLocal && (!localDir.exists() || !localDir.isDirectory)) {
            emit(SyncProgress(error = "本地目录不存在: ${localDir.absolutePath}"))
            return@flow
        }
        emit(SyncProgress(statusText = if (preferLocal) "正在以本地为准重建..." else "正在以远端为准重建..."))

        if (preferLocal) {
            // 以本地为准：上传本地文件、删除远端多余文件（两侧都按 MD5 比对，一致的文件跳过）
            val localManifest = LocalFileEngine.generateManifest(task.id, localDir)
            // 用 buildRemoteManifest（带 md5 缓存 + 必要时下载校验），才能逐文件比对 MD5
            val remoteStateForUpload = try {
                buildRemoteManifest(
                    context = context,
                    server = server,
                    shareName = shareName,
                    remoteTaskFolder = task.remotePath,
                    taskId = task.id,
                    protocol = task.protocol
                )
            } catch (e: Exception) {
                emit(SyncProgress(error = "无法读取远端数据: ${e.message}"))
                return@flow
            }
            val remoteManifestForUpload = remoteStateForUpload.manifest

            val localPaths = localManifest.files.map { it.relativePath }.toSet()
            val remotePathSet = remoteManifestForUpload.files.map { it.relativePath }.toSet()
            val localMap = localManifest.files.associateBy { it.relativePath }
            val remoteMap = remoteManifestForUpload.files.associateBy { it.relativePath }

            // 需要删除的远端多余文件（远端有、本地没有）
            val toDeleteRemote = remoteManifestForUpload.files.filter { it.relativePath !in localPaths }
            // 需要上传的本地文件：远端没有，或 MD5 不同
            val toUpload = localManifest.files.filter { entry ->
                val remoteEntry = remoteMap[entry.relativePath]
                remoteEntry == null || remoteEntry.md5 != entry.md5
            }
            val skippedSameCount = localManifest.files.size - toUpload.size

            // 进度总数：要删除的远端多余文件 + 要上传的本地文件
            val total = toDeleteRemote.size + toUpload.size
            var currentCount = 0

            // 1. 删除远端多余文件
            for (entry in toDeleteRemote) {
                currentCount++
                emit(
                    SyncProgress(
                        transferredCount = currentCount,
                        totalCount = total,
                        statusText = "删除远端多余文件 ($currentCount/$total): ${entry.relativePath}"
                    )
                )
                val remotePath = joinRemotePath(task.remotePath, entry.relativePath)
                clientFor(server).deleteItem(server, shareName, remotePath, isDirectory = false)
            }

            // 2. 上传本地文件（跳过 MD5 一致的）
            for (entry in toUpload) {
                currentCount++
                emit(
                    SyncProgress(
                        currentFile = entry.relativePath,
                        transferredCount = currentCount,
                        totalCount = total,
                        statusText = "上传 ($currentCount/$total): ${entry.relativePath}"
                    )
                )
                val file = File(localDir, entry.relativePath)
                if (!file.exists()) continue
                val remotePath = joinRemotePath(task.remotePath, entry.relativePath)
                file.inputStream().use { input ->
                    val r = clientFor(server).uploadFile(server, shareName, remotePath, input)
                    if (r.isFailure) {
                        emit(SyncProgress(error = "上传 ${entry.relativePath} 失败: ${r.exceptionOrNull()?.message}"))
                        return@flow
                    }
                }
            }
            if (skippedSameCount > 0) {
                emit(SyncProgress(statusText = "跳过 $skippedSameCount 个与远端一致的文件"))
            }

            // 3. 写清单与 base
            // 刚上传完成，远端时间戳可能已被服务器改写，重新扫描一次以保证 base 与远端同源
            val rebuildRemoteItems = scanRemoteItemMap(server, shareName, task.remotePath)
            val rebuildTimeMap = rebuildRemoteItems.mapValues { it.value.lastModified }
            val alignedRebuildManifest = alignManifestToRemote(localManifest, rebuildRemoteItems)
            clientFor(server).writeManifest(server, shareName, task.remotePath, alignedRebuildManifest)
            saveBaseManifestAligned(
                context, task.id, task.protocol, localManifest, rebuildTimeMap, rebuildRemoteItems
            )
            emit(SyncProgress(statusText = "已以本地为准重建完成", isCompleted = true))
        } else {
            // 以远端为准：删除本地所有文件，再下载远端全部文件。
            //
            // 这是「修复本地存档」用的路径：本地坏了才需要拿远端来修复。
            // 此时不做任何冲突/外部修改拦截 —— 远端有问题时这里选了也没意义，
            // 而「两边同时出问题」的概率极低，直接按远端内容覆盖本地即可。
            val remoteState = try {
                buildRemoteManifest(
                    context = context,
                    server = server,
                    shareName = shareName,
                    remoteTaskFolder = task.remotePath,
                    taskId = task.id,
                    protocol = task.protocol
                )
            } catch (e: Exception) {
                emit(SyncProgress(error = "无法读取远端数据: ${e.message}"))
                return@flow
            }
            val remoteManifest = remoteState.manifest

            // 1. 删除本地多余文件
            val localManifestBefore = LocalFileEngine.generateManifest(task.id, localDir)
            val localPathMap = localManifestBefore.files.associateBy { it.relativePath }
            val remotePaths = remoteManifest.files.map { it.relativePath }.toSet()

            // 2. 下载远端文件（跳过与本地内容一致的）
            //
            // 两边清单里都已经有 MD5（本地刚算过，远端来自 manifest.json 或被下载校验过），
            // 直接比对即可判断是否一致，一致就不必再下载一遍。
            // 先筛出确实需要下载的文件，再用「删除数 + 下载数」作为进度总数 ——
            // 跳过的文件不计入，否则会变成 (x/全部文件数)。
            val toDownload = remoteManifest.files.filter { entry ->
                val localEntry = localPathMap[entry.relativePath]
                localEntry == null || localEntry.md5 != entry.md5
            }
            val skippedCount = remoteManifest.files.size - toDownload.size

            // 进度总数：要删除的本地多余文件 + 实际要下载的文件
            val extraLocalCount = localManifestBefore.files.count { it.relativePath !in remotePaths }
            val total = extraLocalCount + toDownload.size
            var currentCount = 0

            for (entry in localManifestBefore.files) {
                if (entry.relativePath !in remotePaths) {
                    currentCount++
                    emit(
                        SyncProgress(
                            transferredCount = currentCount,
                            totalCount = total,
                            statusText = "删除本地多余文件 ($currentCount/$total): ${entry.relativePath}"
                        )
                    )
                    File(localDir, entry.relativePath).delete()
                }
            }

            for (entry in toDownload) {
                currentCount++
                emit(
                    SyncProgress(
                        currentFile = entry.relativePath,
                        transferredCount = currentCount,
                        totalCount = total,
                        statusText = "下载 ($currentCount/$total): ${entry.relativePath}"
                    )
                )
                val target = File(localDir, entry.relativePath)
                target.parentFile?.mkdirs()
                val remotePath = joinRemotePath(task.remotePath, entry.relativePath)
                target.outputStream().use { output ->
                    val r = clientFor(server).downloadFile(server, shareName, remotePath, output)
                    if (r.isFailure) {
                        emit(SyncProgress(error = "下载 ${entry.relativePath} 失败: ${r.exceptionOrNull()?.message}"))
                        return@flow
                    }
                }
            }
            if (skippedCount > 0) {
                emit(SyncProgress(statusText = "跳过 $skippedCount 个与本地一致的文件"))
            }

            // 3. 写清单与 base
            // 本地文件刚下载完成，本轮已拿到远端清单，base 直接用远端时间
            val finalManifest = LocalFileEngine.generateManifest(task.id, localDir)
            saveBaseManifestAligned(
                context, task.id, task.protocol, finalManifest,
                remoteManifest.files.associate { it.relativePath to it.lastModified }
            )
            // 远端清单通常不需要重写：这里只是把远端文件下载到本地，远端文件没有被修改。
            // 唯一的例外：远端文件此前被绕过 App 改过（磁盘大小与清单记录不一致），
            // 这时不重写清单，下次扫描仍会判成「外部修改」并一直弹窗。
            if (remoteState.remotelyModifiedOutsideApp.isNotEmpty()) {
                runCatching {
                    clientFor(server).writeManifest(server, shareName, task.remotePath, remoteManifest)
                }
            }
            emit(SyncProgress(statusText = "已以远端为准重建完成", isCompleted = true))
        }
    }.flowOn(Dispatchers.IO)

    // ==================== 远端真实状态合并 ====================

    /**
     * 构建「远端真实 Manifest」。
     *
     * 这是修复「感知不到远端变化」的核心：
     * 1. 递归扫描远端目录，得到**真实存在**的文件（名字、大小、时间戳）
     * 2. 读取远端 manifest.json（如果有），作为 MD5 缓存
     * 3. 逐个文件：
     *    - 真实文件存在 且 manifest 里有、且 size 一致 → 复用 manifest 里的 md5（省流量）
     *    - 其余情况（新增文件、大小变了、manifest 里没有）→ 下载该文件计算 MD5
     * 4. 只以真实文件为准：manifest 里有、但远端磁盘上已经没有的文件，**不会出现在结果中**
     *
     * 这样即使 manifest.json 丢失，或者有人在电脑上手动改了文件，也能得到正确的远端状态。
     *
     * @param onProgress 计算 MD5 时的进度回调（可为空）
     */
    suspend fun buildRemoteManifest(
        context: Context,
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String,
        taskId: String,
        protocol: ProtocolType? = null,
        onProgress: (suspend (String) -> Unit)? = null
    ): RemoteManifestState {
        // 0. 若状态检测阶段已构建过（智能同步的 inspect → push/pull），直接复用，
        //    避免同一次操作里重复扫描 + 重复下载校验 MD5。用一次即弃。
        val prefetched = takePrefetchedRemoteState(taskId, protocol, remoteTaskFolder)
        if (prefetched != null) return prefetched
        // 1. 扫描远端真实文件
        val scanResult = clientFor(server).scanRemoteTree(server, shareName, remoteTaskFolder)
        val realFiles = scanResult.getOrElse { error ->
            // 扫描失败必须显式失败，绝不能在远端不可读时假装「远端是空的」，
            // 否则会把所有本地文件误判为“新增”并重复上传。
            throw IllegalStateException("扫描远端目录失败: ${error.message}", error)
        }

        // 2. 读取 manifest.json 作为 MD5 缓存（读不到不影响正确性）
        val storedManifest = clientFor(server).readManifest(server, shareName, remoteTaskFolder).getOrNull()
        val storedMap = storedManifest?.files?.associateBy { it.relativePath } ?: emptyMap()
        // 兜底索引：文件名 + 大小 → 记录。仅用于相对路径对不上时避免整文件重下。
        // 用 "名称|大小" 做键，大小不同则不复用，因此不会把改过的文件误判为未变。
        val storedByNameSize = storedManifest?.files
            ?.associateBy { "${it.relativePath.substringAfterLast('/')}|${it.size}" }
            ?: emptyMap()

        // 3. 逐文件确定 MD5
        //
        // 判定策略（SMB 与 WebDAV 完全相同，都在这一处处理）：
        //
        //   ① json 里没有该文件            → 远端新增：下载到缓存并算 MD5
        //   ② json 有记录，但 size 不同     → 内容必然变了：下载到缓存并算 MD5
        //   ③ json 有记录，size 相同        → **直接信任 json 里的 MD5，不下载**
        //   ④ json 有记录，但 md5 为空/无效 → 下载到缓存并算 MD5
        //
        // 为什么完全不用时间戳：远端文件的 mtime 由服务器在接收上传时写入，
        // 与手机本地时间天然不同源，任何容差都不可靠。
        // 而「文件字节数完全相同、内容却不同」在游戏存档里属于极低概率事件，
        // 用户已确认接受这一取舍，换取「正常情况只需读 json、不下载任何文件」的速度。
        //
        // 为什么下载时要落缓存：既然为了确认内容已经下载过一次，
        // 就把文件留在缓存目录。后续 3-Way 判定「需要下载到本地」时直接复用，
        // 不必再下载第二遍（这正是原先「算完 MD5 又下载一次」的浪费）。
        val entries = mutableListOf<FileEntry>()
        val md5Failures = mutableListOf<String>()
        var reusedFromJson = 0
        var downloadedForMd5 = 0
        // 相对路径 → 已下载好的缓存文件（供后续同步复用）
        val cachedFiles = mutableMapOf<String, File>()
        // 远端磁盘文件与远端 manifest.json 记录大小不一致的路径（绕过 App 改过）
        val modifiedOutsideApp = mutableListOf<String>()
        for ((relativePath, item) in realFiles) {
            // 先按相对路径精确匹配；对不上时再按「文件名 + 大小」兜底匹配。
            // 兜底的原因：WebDAV 服务器返回的 href 与本地/清单里的相对路径
            // 可能存在细微差异（大小写、层级写法），若因路径细节失配就去下载，
            // 会表现为「明明没改却总在下载某几个文件」。
            // 因为兜底键里包含 size，大小不同仍然不会命中，所以不会漏掉真实变更。
            val stored = storedMap[relativePath]
                ?: storedByNameSize["${relativePath.substringAfterLast('/')}|${item.size}"]
            // 只在「按路径精确匹配到清单记录」时，才判断大小是否被改过。
            // 兜底匹配（文件名+大小）不会命中大小不同的条目，不能用来下这个结论。
            val exactStored = storedMap[relativePath]
            if (exactStored != null && exactStored.size != item.size) {
                modifiedOutsideApp.add(relativePath)
            }
            // ③ 唯一不下载的分支：json 有记录、MD5 有效、且大小完全一致
            val trustJson = stored != null &&
                stored.size == item.size &&
                stored.md5.isNotBlank()
            val md5 = if (trustJson) {
                reusedFromJson++
                stored!!.md5
            } else {
                // ① ② ④：必须下载一次（同时落缓存）
                if (onProgress != null) {
                    // 说明为什么这个文件没有被信任，便于定位「明明没改却在下载」的问题
                    val reason = when {
                        stored == null -> "远端清单无记录"
                        stored.size != item.size -> "大小不同 (清单=${stored.size}, 远端=${item.size})"
                        else -> "清单中 MD5 为空"
                    }
                    onProgress("正在下载校验远端文件: $relativePath ($reason)")
                }
                downloadedForMd5++
                val remotePath = joinRemotePath(remoteTaskFolder, relativePath)
                val cacheFile = if (remoteCacheEnabled) {
                    cacheFileOf(context, taskId, protocol, relativePath)
                } else {
                    null
                }
                val computed = downloadToCacheAndMd5(server, shareName, remotePath, cacheFile)
                if (computed == null) {
                    // 无法读取该远端文件时，跳过它（不用错误的 MD5 污染结果）
                    md5Failures.add(relativePath)
                    continue
                }
                if (cacheFile != null && cacheFile.exists()) {
                    cachedFiles[relativePath] = cacheFile
                }
                computed
            }
            entries.add(
                FileEntry(
                    relativePath = relativePath,
                    size = item.size,
                    lastModified = item.lastModified,
                    md5 = md5
                )
            )
        }

        return RemoteManifestState(
            manifest = Manifest(
                taskId = taskId,
                timestamp = System.currentTimeMillis(),
                files = entries
            ),
            hasStoredManifest = storedManifest != null,
            realFileCount = realFiles.size,
            md5FailedFiles = md5Failures,
            md5ReusedFromJson = reusedFromJson,
            md5Downloaded = downloadedForMd5,
            cachedFiles = cachedFiles,
            // 远端 manifest 里记录过、但磁盘上已经不存在的文件。
            // 这说明删除操作「没有经过本 App」，属于外部/人为删除（比如在电脑上删的），
            // 与「A 设备主动删除并推送」有本质区别 —— 后者推送时会同步重写远端 manifest，
            // 所以那些文件不会出现在这里。
            remotelyDeletedOutsideApp = storedManifest?.files
                ?.map { it.relativePath }
                ?.filter { it !in realFiles.keys }
                ?: emptyList(),
            // 远端磁盘上有、但 manifest 里没记录 —— 不是通过本 App 添加的
            remotelyAddedOutsideApp = if (storedManifest != null) {
                realFiles.keys.filter { it !in storedMap.keys }
            } else {
                emptyList() // manifest 本身不存在时不做此判断（全部视为未知来源）
            },
            // 远端磁盘上的文件大小与 manifest 记录的大小对不上 —— 被绕过 App 改过
            remotelyModifiedOutsideApp = modifiedOutsideApp
        )
    }

    companion object {
        /**
         * 是否启用「下载即缓存」。
         *
         * 开启后，为校验 MD5 而下载的远端文件会留在 app 缓存目录，
         * 后续真正同步时可复用、不必二次下载。关闭则退回「只算 MD5 不落盘」。
         */
        private const val remoteCacheEnabled = true
    }

    /**
     * 下载远端文件并计算 MD5（不落盘，直接流式计算）
     */
    private suspend fun computeRemoteFileMd5(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String
    ): String? = downloadToCacheAndMd5(server, shareName, remoteFilePath, cacheFile = null)

    /**
     * 下载远端文件到本地缓存，同时流式计算 MD5。
     *
     * 这是「校验即缓存」的核心：既然为了确认内容已经不得不下载一次，
     * 就把内容留在缓存目录里。这样后续 3-Way 比对判定「需要下载到本地」时，
     * 直接复用这份缓存即可，**不必再下载第二遍**。
     *
     * @param cacheFile 缓存落盘位置；为 null 时只算 MD5 不保留内容
     * @return 文件 MD5；下载失败返回 null
     */
    private suspend fun downloadToCacheAndMd5(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        cacheFile: File?
    ): String? {
        return try {
            val digest = java.security.MessageDigest.getInstance("MD5")
            if (cacheFile != null) {
                cacheFile.parentFile?.mkdirs()
            }
            val fileOut = cacheFile?.outputStream()
            val sink = object : java.io.OutputStream() {
                override fun write(b: Int) {
                    digest.update(b.toByte())
                    fileOut?.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    digest.update(b, off, len)
                    fileOut?.write(b, off, len)
                }
            }
            val result = try {
                clientFor(server).downloadFile(server, shareName, remoteFilePath, sink)
            } finally {
                runCatching { fileOut?.flush() }
                runCatching { fileOut?.close() }
            }
            if (result.isFailure) {
                // 下载失败时不要留下半个文件，否则会被误当成可复用的缓存
                cacheFile?.delete()
                return null
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            runCatching { cacheFile?.delete() }
            null
        }
    }

    // ==================== 远端内容缓存 ====================

    /**
     * 远端文件缓存目录。
     *
     * 结构：cacheDir/remote_cache/<协议>_<taskId>/<相对路径>
     * 按「协议 + 任务」隔离，避免同名 SMB / WebDAV 映射互相覆盖。
     */
    private fun cacheDirFor(context: Context, taskId: String, protocol: ProtocolType?): File =
        File(context.cacheDir, "remote_cache/${baseFileKey(taskId, protocol)}")

    /**
     * 取得某个远端文件在缓存中的落盘位置。
     * 相对路径可能带子目录，这里保留目录层级（mkdirs 在写入时处理）。
     */
    private fun cacheFileOf(
        context: Context,
        taskId: String,
        protocol: ProtocolType?,
        relativePath: String
    ): File {
        // 防止相对路径里的 ".." 逃出缓存目录
        val safe = relativePath.replace('\\', '/').split('/').filter { it.isNotBlank() && it != ".." && it != "." }
        var f = cacheDirFor(context, taskId, protocol)
        for (seg in safe) f = File(f, seg)
        return f
    }

    /** 清理某个任务的远端缓存（同步流程结束后调用） */
    fun clearRemoteCache(context: Context, taskId: String, protocol: ProtocolType?) {
        runCatching { cacheDirFor(context, taskId, protocol).deleteRecursively() }
    }

    /**
     * 拼接远端路径，处理任务目录为空的边界情况
     */
    internal fun joinRemotePath(base: String, child: String): String {
        val cleanBase = base.trim().trim('/')
        val cleanChild = child.trim().trimStart('/')
        return if (cleanBase.isEmpty()) cleanChild else "$cleanBase/$cleanChild"
    }

    // ==================== Base 快照管理 ====================

    /**
     * 生成 base 快照文件名。
     *
     * base 以「协议 + 任务名」为唯一键，而不是只用任务名：
     * 允许同时存在同名的 SMB 映射与 WebDAV 映射，两者互不干扰。
     *
     * 注意：升级前保存的 base 文件名没有协议前缀（manifest_base_<id>.json），
     * 读取时若新文件不存在、而旧文件存在，会回退到旧文件，避免升级后基准丢失。
     */
    private fun baseFileKey(taskId: String, protocol: ProtocolType?): String {
        val p = when (protocol) {
            ProtocolType.WEBDAV -> "webdav"
            else -> "smb"
        }
        return "${p}_$taskId"
    }

    /**
     * 保存 base 快照，并把时间戳对齐成「远端时间」。
     *
     * 为什么必须对齐：
     * - 远端清单里存的是**远端文件**的 lastModified（WebDAV = 服务器 getlastmodified，
     *   只有秒级精度；SMB = 共享端文件时间）
     * - 而本地生成的清单存的是**本地文件**的 lastModified
     *
     * 两者本身就不是同一个时钟，差值取决于网络存储如何设置文件时间，可能有几十秒甚至几分钟。
     * 如果 base 直接存本地时间，下次刷新时拿「远端时间」去和「base 里的本地时间」比较，
     * 就会永远判定「远端有变更」，即使用户什么都没改 —— 这正是
     * 「上传后退出重进，提示文件有变更」的根因。
     *
     * @param remoteTimeMap 相对路径 → 远端真实时间戳；缺失的条目不覆盖
     * @param remoteItems 相对路径 → 远端扫描结果（含 size）；非空时同时对齐 size
     */
    private fun saveBaseManifestAligned(
        context: Context,
        taskId: String,
        protocol: ProtocolType?,
        localManifest: Manifest,
        remoteTimeMap: Map<String, Long>,
        remoteItems: Map<String, RemoteFileItem>? = null
    ) {
        val aligned = if (remoteTimeMap.isEmpty() && remoteItems.isNullOrEmpty()) {
            localManifest
        } else {
            localManifest.copy(
                files = localManifest.files.map { entry ->
                    val time = remoteTimeMap[entry.relativePath]
                    val item = remoteItems?.get(entry.relativePath)
                    if (time == null && item == null) {
                        entry
                    } else {
                        entry.copy(
                            lastModified = time ?: item!!.lastModified,
                            size = item?.size ?: entry.size
                        )
                    }
                }
            )
        }
        saveBaseManifest(context, taskId, protocol, aligned)
    }

    /**
     * 轻量扫描远端，返回「相对路径 → RemoteFileItem（含 size / lastModified）」。
     *
     * 用于写远端 manifest 时**对齐字段**：
     *  - lastModified：远端真实时间
     *  - size：远端真实大小
     *
     * 只对齐时间是不够的：若 manifest 里写的是本地 size、与远端磁盘实际大小不一致，
     * 下次扫描会被误判为「被手动修改过」。
     */
    private suspend fun scanRemoteItemMap(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String
    ): Map<String, RemoteFileItem> = try {
        clientFor(server).scanRemoteTree(server, shareName, remoteTaskFolder).getOrThrow()
    } catch (_: Exception) {
        emptyMap()
    }

    /**
     * 用远端扫描结果对齐本地清单：lastModified 与 size 都取远端值（md5 仍用本地算出的值）。
     *
     * 这样写出的远端 manifest 与远端磁盘严格一致，不会被判成「外部修改」。
     */
    private fun alignManifestToRemote(
        localManifest: Manifest,
        remoteItems: Map<String, RemoteFileItem>
    ): Manifest = localManifest.copy(
        files = localManifest.files.map { entry ->
            remoteItems[entry.relativePath]?.let { item ->
                entry.copy(lastModified = item.lastModified, size = item.size)
            } ?: entry
        }
    )

    fun loadBaseManifest(context: Context, taskId: String, protocol: ProtocolType? = null): Manifest? {
        // 1. 优先读带协议的新文件
        val newFile = File(context.filesDir, "manifest_base_${baseFileKey(taskId, protocol)}.json")
        if (newFile.exists()) {
            return runCatching {
                gson.fromJson(newFile.readText(), Manifest::class.java)
            }.getOrNull()
        }
        // 2. 兼容旧版本：回退到不带协议的文件名
        val legacyFile = File(context.filesDir, "manifest_base_$taskId.json")
        if (legacyFile.exists()) {
            return runCatching {
                gson.fromJson(legacyFile.readText(), Manifest::class.java)
            }.getOrNull()
        }
        return null
    }

    private fun saveBaseManifest(context: Context, taskId: String, protocol: ProtocolType?, manifest: Manifest) {
        runCatching {
            val baseFile = File(context.filesDir, "manifest_base_${baseFileKey(taskId, protocol)}.json")
            baseFile.writeText(gson.toJson(manifest))
        }
    }

    /**
     * 映射任务改名后，把 base 快照文件一起改名。
     *
     * 否则新任务名对应不到旧 base，会被判定为「基准丢失」，
     * 从而弹出「以本地为准还是以远端为准」的询问。
     */
    fun renameBaseManifest(context: Context, oldTaskId: String, newTaskId: String, protocol: ProtocolType?) {
        runCatching {
            val oldFile = File(context.filesDir, "manifest_base_${baseFileKey(oldTaskId, protocol)}.json")
            val newFile = File(context.filesDir, "manifest_base_${baseFileKey(newTaskId, protocol)}.json")
            if (!oldFile.exists()) return@runCatching
            if (newFile.exists()) newFile.delete()
            oldFile.renameTo(newFile)
        }
    }
}
