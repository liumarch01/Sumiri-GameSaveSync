package com.sumiri.gss.sync

import com.sumiri.gss.data.model.FileEntry
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.remote.StorageClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按开关逐个或并发传输一次同步已经选定的 WebDAV 文件，并发上限由调用方传入。
 * 传输异常只记录、不再派发新任务；已启动的任务自然结束后，发出首条错误并交给外层收尾。
 * 这里不重传。外层取消会取消所有已启动的协程，并等待它们退出。
 *
 * 文件处理函数返回 null 表示成功，否则返回异常信息；并发工作者由工厂提供独立客户端。
 */
internal fun webdavTransferBatch(
    files: List<FileEntry>,
    server: RemoteServer,
    concurrent: Boolean,
    total: Int,
    initialCompleted: Int,
    progressText: (done: Int, total: Int, paths: String) -> String,
    failureText: (path: String, reason: String) -> String,
    transfer: suspend (FileEntry, StorageClient?) -> String?,
    createTransferWorker: (() -> StorageClient)? = null,
    maxConcurrency: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT
): Flow<SyncProgress> = channelFlow {
    if (files.isEmpty()) {
        send(SyncProgress(
            transferredCount = initialCompleted,
            totalCount = total,
            statusText = progressText(initialCompleted, total, "")
        ))
        return@channelFlow
    }
    val enabled = concurrent && server.protocol == ProtocolType.WEBDAV
    val workerCount = if (enabled) {
        maxConcurrency.coerceIn(PreferencesManager.WEBDAV_CONCURRENT_MIN, PreferencesManager.WEBDAV_CONCURRENT_MAX)
            .coerceAtMost(files.size)
    } else {
        1
    }
    val batch = BatchProgress(initialCompleted, files.size, total, progressText, if (enabled) workerCount else 1)
    val workerClients = mutableListOf<StorageClient>()
    try {
        val workers = List(workerCount) { worker ->
            // 每个位置从共享游标领取下一个文件；位置数不等于待传输文件数。
            launch(Dispatchers.IO) {
                val workerClient = if (enabled) createTransferWorker?.invoke()?.also {
                    synchronized(workerClients) { workerClients.add(it) }
                } else null
                while (true) {
                    val file = batch.claimNext(worker, files) ?: break
                    batch.status(includeAtRest = !enabled)?.let { send(it) }
                    val failure = try {
                        transfer(file, workerClient)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        e.message ?: "传输失败"
                    }
                    if (failure == null) {
                        batch.complete(file.relativePath, worker)
                    } else {
                        // 网络和文件异常只结束派发，不取消仍在传输的其他位置。
                        batch.fail(file.relativePath, worker, failure)
                        break
                    }
                }
                // 每个位置结束前补一次进度，避免最终一次完成通知覆盖掉其他位置的进度变化。
                batch.status(includeAtRest = !enabled)?.let { send(it) }
            }
        }
        // channelFlow 会等待子协程；取消也由父子协程传播，不再轮询或丢弃日志事件。
        batch.finalProgress(failureText)?.let { send(it) }
    } finally {
        synchronized(workerClients) {
            for (client in workerClients) {
                runCatching { client.closeTransferWorker() }
            }
            workerClients.clear()
        }
    }
}.flowOn(Dispatchers.IO)

internal fun webdavTransferBatchWithClient(
    files: List<FileEntry>,
    server: RemoteServer,
    concurrent: Boolean,
    total: Int,
    initialCompleted: Int,
    progressText: (done: Int, total: Int, paths: String) -> String,
    failureText: (path: String, reason: String) -> String,
    transfer: suspend (FileEntry, StorageClient) -> String?,
    sharedClient: StorageClient,
    createTransferWorker: (() -> StorageClient)? = null,
    maxConcurrency: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT
): Flow<SyncProgress> = webdavTransferBatch(
    files = files,
    server = server,
    concurrent = concurrent,
    total = total,
    initialCompleted = initialCompleted,
    progressText = progressText,
    failureText = failureText,
    transfer = { file, client ->
        transfer(file, client ?: sharedClient)
    },
    createTransferWorker = createTransferWorker,
    maxConcurrency = maxConcurrency
)

/** 所有传输位置共享游标与计数。在途文件的显示顺序与传输位置分开，旧任务离开不影响新任务在末尾。 */
private class BatchProgress(
    initialCompleted: Int,
    private val fileCount: Int,
    private val total: Int,
    private val progressText: (done: Int, total: Int, paths: String) -> String,
    workerCount: Int
) {
    private val lock = Mutex()
    private var completed = initialCompleted
    private var error: Pair<String, String>? = null
    private val active = MutableList(workerCount) { "" }
    private val displayOrder = mutableListOf<String>()
    private var nextIndex = 0

    /** 挂位由 worker 决定；日志只按新任务开始的先后顺序追加，不按位置或文件名排列。 */
    suspend fun claimNext(worker: Int, files: List<FileEntry>): FileEntry? = lock.withLock {
        if (error != null || nextIndex >= fileCount) return@withLock null
        val file = files[nextIndex++]
        active[worker] = file.relativePath
        displayOrder += file.relativePath
        file
    }

    suspend fun complete(path: String, worker: Int) {
        lock.withLock {
            if (active[worker] == path) {
                active[worker] = ""
                displayOrder.remove(path)
            }
            completed++
        }
    }

    suspend fun fail(path: String, worker: Int, reason: String) {
        lock.withLock {
            if (active[worker] == path) {
                active[worker] = ""
                displayOrder.remove(path)
            }
            if (error == null) error = path to reason
        }
    }

    /** 从一致的内存快照生成在途进度；由生产协程按批次发送。 */
    suspend fun status(includeAtRest: Boolean = false): SyncProgress? {
        val (done, paths, stateError) = lock.withLock {
            Triple(completed, displayOrder.joinToString("、"), error != null)
        }
        if (stateError || (paths.isEmpty() && !includeAtRest)) return null
        return SyncProgress(
            currentFile = paths,
            transferredCount = done,
            totalCount = total,
            statusText = progressText(done, total, paths)
        )
    }

    /** 成功时由外层收尾；失败时只发一次错误，不补发“完成”。 */
    suspend fun finalProgress(failureText: (String, String) -> String): SyncProgress? {
        val (done, failed) = lock.withLock { completed to error }
        if (failed != null) {
            return SyncProgress(
                currentFile = failed.first,
                transferredCount = done,
                totalCount = total,
                error = failureText(failed.first, failed.second)
            )
        }
        return null
    }
}
