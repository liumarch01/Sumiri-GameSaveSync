package com.sumiri.gss.sync

import android.content.Context
import com.sumiri.gss.data.local.LocalFileEngine
import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.util.AndroidDataPathUtil
import java.io.File

/**
 * 单个任务的校验结论（3-Way 比对结果的结构化版本）。
 *
 * 这是应用内「自动检测状态」与快捷磁贴**共用**的唯一判定来源：
 *  - [com.sumiri.gss.ui.HomeScreen] 用它拼提示文案（界面表现不变）
 *  - [AutoSyncEngine] 用它决定该【推送】还是【同步】
 *
 * 只描述数据，不含任何面向用户的文字。
 */
data class TaskInspection(
    /** 任务名（= SyncTask.id） */
    val taskName: String,

    /** 本地有未推送的变动数（新增 + 修改 + 删除） */
    val localChanges: Int,
    /** 远端有需要拉取的变动数（新增 + 修改 + 删除） */
    val remoteChanges: Int,

    /** 冲突文件数：应用内会弹窗，快捷方式必须中止 */
    val conflicts: Int,
    /** 是否需要用户选择基准（base 丢失 / 远端被清空） */
    val needsBaseRebuildChoice: Boolean,

    /** 远端已删除、本地仍存在（外部删除）：应用内会弹窗 */
    val remoteDeleted: Int,
    /** 远端存在来源未知的文件：应用内会弹窗 */
    val remoteAddedOutside: Int,
    /** 远端文件被绕过 App 改过（磁盘大小与 manifest 记录不一致）：应用内会弹窗 */
    val remoteModifiedOutside: Int = 0,
    /** 远端 manifest 丢失但内容一致，检测阶段可静默补回 */
    val remoteManifestRebuilt: Boolean,
    /** 远端 manifest 丢失（已重建或需重建） */
    val remoteManifestLost: Boolean,
    /**
     * 本地与远端都相对 base 有过改动（并发修改）。
     *
     * 为 true 时不能逐文件合并，必须整体选边（以本地为准 / 以远端为准），
     * 否则会产生两台设备都没做过的「混合档」。
     */
    val hasConcurrentChanges: Boolean = false,

    /**
     * 本地目录不存在（例如被改名 / 移走 / 删除）。
     *
     * 这种情况下绝不能把本地当成「删光了所有文件」——那会让用户一点同步就把远端全删了。
     * 需要用户去检查映射路径。
     */
    val localDirMissing: Boolean = false,

    /**
     * 检测阶段已经构建好的远端状态，供紧接着的推送/同步复用，避免重复扫描与重复下载校验 MD5。
     * 不会参与 equals/hashCode 的语义比较（仅作数据附带传递）。
     */
    val remoteState: RemoteManifestState? = null
) {
    /** 是否存在必须由用户到应用内决策的情况 */
    val needsUserDecision: Boolean
        get() = conflicts > 0 ||
            needsBaseRebuildChoice ||
            remoteDeleted > 0 ||
            remoteAddedOutside > 0 ||
            remoteModifiedOutside > 0 ||
            hasConcurrentChanges ||
            localDirMissing

    /** 本地需要推送 */
    val hasLocalChanges: Boolean get() = localChanges > 0

    /** 远端需要拉取 */
    val hasRemoteChanges: Boolean get() = remoteChanges > 0
}

/**
 * 3-Way 校验器。
 *
 * **纯检测**：只扫描、只比对、只读。
 *
 * 唯一的历史例外是「远端 manifest.json 丢失但内容一致时静默补回」——
 * 这一步会写远端。由 [allowManifestRebuild] 控制：
 *  - 应用内刷新传 true，保持原有行为（否则每次刷新都要重新下载校验 MD5）
 *  - 快捷同步传 false，检测阶段绝不写远端；发现这种情况交由用户到应用内处理
 *
 * @param onProgress 扫描远端期间需要下载校验 MD5 时的进度回调
 * @return 校验结论；远端扫描失败时返回 null（调用方应跳过该任务）
 */
object SyncInspector {

    suspend fun inspect(
        context: Context,
        task: SyncTask,
        server: RemoteServer,
        shareName: String,
        controller: SyncController,
        allowManifestRebuild: Boolean,
        onProgress: (String) -> Unit = {}
    ): TaskInspection? {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri))
        // 本地目录不存在（被改名 / 移走 / 删除）：绝不能当成「本地删光了所有文件」，
        // 否则 3-Way 会给出大量「本地删除」，用户一点同步就会把远端删光。
        // 直接返回「本地目录缺失」，交给用户去检查映射路径。
        if (!localDir.exists() || !localDir.isDirectory) {
            return TaskInspection(
                taskName = task.id,
                localChanges = 0,
                remoteChanges = 0,
                conflicts = 0,
                needsBaseRebuildChoice = false,
                remoteDeleted = 0,
                remoteAddedOutside = 0,
                remoteManifestRebuilt = false,
                remoteManifestLost = false,
                localDirMissing = true
            )
        }
        val baseManifest = controller.loadBaseManifest(context, task.id, task.protocol)
        val localManifest = LocalFileEngine.generateManifest(task.id, localDir)

        // 远端使用真实扫描结果（而非仅 manifest.json），才能感知外部改动
        val remoteState = try {
            controller.buildRemoteManifest(
                context = context,
                server = server,
                shareName = shareName,
                remoteTaskFolder = task.remotePath,
                taskId = task.id,
                protocol = task.protocol,
                // 扫描期间有缓存失效的文件需要下载校验 MD5 时，把进度反馈给调用方，
                // 避免长时间停留在同一句文案上让用户以为卡死
                onProgress = onProgress
            )
        } catch (_: Exception) {
            // 远端扫描失败时跳过该任务，避免用“空远端”得出错误提示
            return null
        }

        val remoteManifest: Manifest = remoteState.manifest
        val diff3Way = DiffEngine.compare3Way(
            baseManifest,
            localManifest,
            remoteManifest,
            remotelyDeletedOutsideApp = remoteState.remotelyDeletedOutsideApp.toSet(),
            remoteManifestMissing = !remoteState.hasStoredManifest,
            remotelyAddedOutsideApp = remoteState.remotelyAddedOutsideApp.toSet(),
            remotelyModifiedOutsideApp = remoteState.remotelyModifiedOutsideApp.toSet()
        )

        // 远端 manifest.json 缺失、且内容已校验一致（无冲突、双方都无待处理变动）
        // → 说明只是丢了清单文件，直接补回即可，不需要用户操作。
        val canAutoRebuildManifest = !remoteState.hasStoredManifest &&
            diff3Way.conflicts.isEmpty() &&
            !diff3Way.needsBaseRebuildChoice &&
            diff3Way.remoteAddedOutsideApp.isEmpty() &&
            diff3Way.remoteDeletedButLocalExists.isEmpty() &&
            diff3Way.pushUpload.isEmpty() &&
            diff3Way.pushDeleteRemote.isEmpty() &&
            remoteManifest.files.isNotEmpty()

        if (canAutoRebuildManifest && allowManifestRebuild) {
            val rebuilt = runCatching {
                StorageClientFactory.create(server)
                    .writeManifest(server, shareName, task.remotePath, remoteManifest)
            }
            if (rebuilt.isSuccess) {
                // 补回成功后视为已同步：清单已恢复，各项计数都不需要增加，
                // 也不设置 remoteManifestLost（避免误报「清单丢失」）
                return TaskInspection(
                    taskName = task.id,
                    localChanges = 0,
                    remoteChanges = 0,
                    conflicts = 0,
                    needsBaseRebuildChoice = false,
                    remoteDeleted = 0,
                    remoteAddedOutside = 0,
                    remoteManifestRebuilt = true,
                    remoteManifestLost = false,
                    remoteState = remoteState
                )
            }
        }

        // 冲突文件已被排除在 pushUpload / pullDownload 之外，必须单独统计，
        // 否则会出现“明明有冲突却提示已同步”的错误。
        return TaskInspection(
            taskName = task.id,
            localChanges = diff3Way.pushUpload.size + diff3Way.pushDeleteRemote.size,
            remoteChanges = diff3Way.pullDownload.size + diff3Way.pullDeleteLocal.size,
            conflicts = diff3Way.conflicts.size,
            needsBaseRebuildChoice = diff3Way.needsBaseRebuildChoice,
            remoteDeleted = diff3Way.remoteDeletedButLocalExists.size,
            remoteAddedOutside = diff3Way.remoteAddedOutsideApp.size,
            remoteModifiedOutside = diff3Way.remoteModifiedOutsideApp.size,
            remoteManifestRebuilt = false,
            remoteManifestLost = diff3Way.remoteManifestMissing,
            hasConcurrentChanges = diff3Way.hasConcurrentChanges,
            remoteState = remoteState
        )
    }
}
