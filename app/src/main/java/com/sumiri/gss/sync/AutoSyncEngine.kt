package com.sumiri.gss.sync

import android.content.Context
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.service.LocalizedContext
import com.sumiri.gss.util.AndroidDataPathUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 快捷同步的单任务结果。
 *
 * 只描述「发生了什么」，面向用户的文字全部来自现有字符串资源 / 原流程的 statusText。
 */
sealed class AutoSyncTaskResult {
    /** 同步正常结束：携带原流程最后一条 statusText（与应用内实时日志完全同源） */
    data class Finished(val taskName: String, val statusText: String) : AutoSyncTaskResult()

    /**
     * 需要用户决策：校验发现应用内会弹窗的情况（冲突 / 基准 / 远端删改 / 来源未知 /
     * 远端清单丢失需补回等）。快捷方式不替用户做任何决定，直接中止。
     *
     * @param statusText 说明性文字（来自校验结论或原流程 statusText）
     */
    data class NeedsUserAction(val taskName: String, val statusText: String) : AutoSyncTaskResult()

    /** 出错：远端不可读、上传下载失败等（message 为原流程的 error 文本） */
    data class Failed(val taskName: String, val message: String) : AutoSyncTaskResult()

    /** 未执行：服务器未配置 / 连接失败 / 远端扫描失败 */
    data class Skipped(val taskName: String, val reason: SkipReason) : AutoSyncTaskResult()
}

/** 未执行的原因 */
enum class SkipReason {
    /** 服务器地址为空（对应应用内的「请先在设置中配置」提示） */
    SERVER_NOT_CONFIGURED,

    /** 远端连通性测试失败 */
    CONNECTION_FAILED,

    /** 远端扫描失败（无法得出校验结论） */
    SCAN_FAILED,

    /** 本地目录不存在（被改名 / 移走 / 删除），不能当作「本地删光了所有文件」 */
    LOCAL_DIR_MISSING
}

/**
 * 快捷同步执行器。
 *
 * 设计原则：**校验复用应用内那套，本题只负责「该推送还是该同步」的执行**。
 *
 * 流程：
 *  1. 调用 [SyncInspector]（与应用内状态检测同一份逻辑）拿到结构化结论
 *  2. 结论里出现需要用户决策的情况 → 中止，通知提示去应用内
 *  3. 只有本地改动 → 执行【推送】
 *  4. 只有远端改动 → 执行【同步】
 *  5. 两边都有改动 → 应用内也只提示「按需选择【推送】或【同步】」，
 *     快捷方式无法替用户决定，中止
 *  6. 都没有 → 已是最新
 *
 * 校验阶段**不写远端**（[SyncInspector.inspect] 的 allowManifestRebuild = false），
 * 因此「远端清单丢失需补回」也按需要用户处理来中止。
 */
class AutoSyncEngine(
    private val prefs: PreferencesManager,
    private val controller: SyncController = SyncController()
) {

    /**
     * 执行一次快捷同步。
     *
     * @param onProgress 进度回调，参数为说明性文本（扫描阶段来自远端扫描进度）
     * @param onProgressDetail 完整进度回调（含 transferredCount / totalCount），用于通知里的进度条。
     *        total > 0 表示已知总量的传输阶段（显示确定进度条）；total == 0 表示仍在扫描/对比（显示不确定进度条）
     */
    suspend fun run(
        context: Context,
        task: SyncTask,
        onProgress: (String) -> Unit,
        onProgressDetail: ((SyncProgress) -> Unit)? = null
    ): AutoSyncTaskResult = withContext(Dispatchers.IO) {
        // 旧数据可能因 Gson 反序列化导致 protocol 为 null（见 AGENTS.md 第三节第 4 条）
        @Suppress("USELESS_ELVIS")
        val protocol = task.protocol ?: ProtocolType.SMB
        val (server, shareName) = prefs.loadServerFor(protocol)

        // 与 HomeScreen 状态检测口径一致：服务器地址为空直接跳过
        if (server.baseUrl.isBlank()) {
            return@withContext AutoSyncTaskResult.Skipped(task.id, SkipReason.SERVER_NOT_CONFIGURED)
        }

        // 连接预检：与应用内一致，先测连通性再动手
        val conn = runCatching {
            StorageClientFactory.create(server).testConnection(server, shareName)
        }.getOrNull()
        if (conn == null || conn.isFailure || !conn.getOrDefault(false)) {
            return@withContext AutoSyncTaskResult.Skipped(task.id, SkipReason.CONNECTION_FAILED)
        }

        // 与应用内一致：操作前确保本地目录存在
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri))
        // 本地目录不存在（被改名 / 移走等）时不能在这里 mkdirs：
        // 那会创建一个空目录，随后 3-Way 会判成「本地删光了所有文件」而建议删远端。
        // 直接当成无法执行，交给用户到应用内处理。
        if (!localDir.exists() || !localDir.isDirectory) {
            return@withContext AutoSyncTaskResult.Skipped(task.id, SkipReason.LOCAL_DIR_MISSING)
        }

        // ① 校验（与应用内「自动检测」复用同一份逻辑）
        //    allowManifestRebuild = false：检测阶段绝不写远端，
        //    发现「远端清单丢失」交由用户到应用内处理。
        val inspection = SyncInspector.inspect(
            context = context,
            task = task,
            server = server,
            shareName = shareName,
            controller = controller,
            allowManifestRebuild = false,
            onProgress = onProgress
        ) ?: return@withContext AutoSyncTaskResult.Skipped(task.id, SkipReason.SCAN_FAILED)

        // ② 需要用户决策的情况 → 中止
        if (inspection.needsUserDecision) {
            return@withContext AutoSyncTaskResult.NeedsUserAction(
                task.id,
                describeBlocked(context, inspection)
            )
        }

        // ③ 远端清单丢失：应用内刷新会静默补回（写远端），
        //    快捷方式在检测阶段不写任何远端数据，因此这种情况交给用户到应用内处理。
        if (inspection.remoteManifestLost) {
            return@withContext AutoSyncTaskResult.NeedsUserAction(
                task.id,
                describeBlocked(context, inspection)
            )
        }

        // ④ 按校验结论定向执行
        val localChanges = inspection.localChanges
        val remoteChanges = inspection.remoteChanges
        // 每次自动同步开始时读取一次，单项操作过程中不变。
        val webdavConcurrentTransfer = task.protocol == ProtocolType.WEBDAV && prefs.getWebdavConcurrentTransfer()
        val webdavConcurrentLimit = prefs.getWebdavConcurrentLimit()
        return@withContext when {
            // 两边都有改动：应用内也只是提示用户按需选择，快捷方式不替用户决定
            localChanges > 0 && remoteChanges > 0 ->
                AutoSyncTaskResult.NeedsUserAction(task.id, describeBlocked(context, inspection))

            // 只有本地改动 → 推送
            localChanges > 0 -> collectDirection(
                task = task,
                onProgress = onProgress,
                onProgressDetail = onProgressDetail,
                flow = {
                    controller.pushToSmb(
                        context, task, server, shareName, localDir,
                        webdavConcurrentTransfer = webdavConcurrentTransfer,
                        webdavConcurrentLimit = webdavConcurrentLimit,
                        webdavClientFactory = { StorageClientFactory.create(server).forTransferWorker() }
                    )
                }
            )

            // 只有远端改动 → 同步
            remoteChanges > 0 -> collectDirection(
                task = task,
                onProgress = onProgress,
                onProgressDetail = onProgressDetail,
                flow = {
                    controller.pullFromSmb(
                        context, task, server, shareName, localDir,
                        webdavConcurrentTransfer = webdavConcurrentTransfer,
                        webdavConcurrentLimit = webdavConcurrentLimit,
                        webdavClientFactory = { StorageClientFactory.create(server).forTransferWorker() }
                    )
                }
            )

            // 都没有：两端一致
            else -> AutoSyncTaskResult.Finished(
                task.id,
                LocalizedContext.wrap(context).getString(R.string.tip_fully_synced)
            )
        }
    }

    /**
     * 执行单个方向（推送或同步），把原流程的标记翻译成结论。
     *
     * 方向已经由校验结论确定，这里不再「换方向」——
     * 若原流程仍给出需要决策的标记，一律中止。
     */
    private suspend fun collectDirection(
        task: SyncTask,
        onProgress: (String) -> Unit,
        onProgressDetail: ((SyncProgress) -> Unit)?,
        flow: () -> Flow<SyncProgress>
    ): AutoSyncTaskResult {
        var lastText = ""
        var outcome: AutoSyncTaskResult? = null

        try {
            flow().collect { p ->
                if (outcome != null) return@collect // 已有结论，忽略后续事件
                // 把完整进度（含数量）交给调用方（通知里用来自绘进度条）
                onProgressDetail?.invoke(p)
                if (p.statusText.isNotBlank()) {
                    lastText = p.statusText
                    onProgress(p.statusText)
                }

                // ① 应用内会弹窗询问用户的情况 ⇒ 中止
                val needsDecision = p.needsBaseRebuildChoice ||
                    p.conflicts.isNotEmpty() ||
                    (p.remoteHasDeletedFiles && p.remoteDeletedFiles.isNotEmpty()) ||
                    p.remoteAddedOutside.isNotEmpty()
                if (needsDecision) {
                    outcome = AutoSyncTaskResult.NeedsUserAction(task.id, p.statusText)
                    return@collect
                }

                // ② 原流程要求改点另一个按钮 ⇒ 说明校验结论已过期（期间数据被改动），中止
                if (p.remoteDeletedNormally || p.localHasUnpushedChanges) {
                    outcome = AutoSyncTaskResult.NeedsUserAction(task.id, p.statusText)
                    return@collect
                }

                // ③ 失败
                p.error?.let { err ->
                    outcome = AutoSyncTaskResult.Failed(task.id, err)
                    return@collect
                }

                // ④ 结束
                if (p.isCompleted) {
                    outcome = AutoSyncTaskResult.Finished(task.id, p.statusText)
                    return@collect
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return AutoSyncTaskResult.Failed(task.id, e.message ?: "UNKNOWN")
        }

        // 流结束但没给出明确结论：用最后一条文案收尾
        return outcome ?: AutoSyncTaskResult.Finished(task.id, lastText)
    }

    /**
     * 把校验结论转成一条「为什么需要用户处理」的说明。
     *
     * 文案全部来自现有字符串资源（与应用内状态提示同源），不在代码里硬编码中文。
     */
    private fun describeBlocked(context: Context, inspection: TaskInspection): String {
        val localized = LocalizedContext.wrap(context)
        val res = localized.resources
        return when {
            inspection.conflicts > 0 ->
                res.getString(R.string.tip_conflict_detected, inspection.conflicts)
            inspection.needsBaseRebuildChoice ->
                res.getString(R.string.tip_rebuild_needed)
            inspection.remoteDeleted > 0 ->
                res.getString(R.string.tip_remote_deleted, inspection.remoteDeleted)
            inspection.remoteAddedOutside > 0 ->
                res.getString(R.string.tip_remote_added_outside, inspection.remoteAddedOutside)
            inspection.remoteManifestLost ->
                res.getString(R.string.tip_remote_manifest_lost)
            // 两边都有改动：应用内同样是这句提示
            else -> res.getString(R.string.tip_both_changed)
        }
    }
}
