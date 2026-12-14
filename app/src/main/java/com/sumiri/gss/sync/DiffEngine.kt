package com.sumiri.gss.sync

import com.sumiri.gss.data.model.FileEntry
import com.sumiri.gss.data.model.Manifest

/**
 * 单个文件的冲突信息
 */
data class FileConflict(
    val relativePath: String,
    /** 本地文件（本地已删除时为 null） */
    val local: FileEntry?,
    /** 远端文件（远端已删除时为 null） */
    val remote: FileEntry?,
    /** 冲突类型 */
    val type: ConflictType
)

enum class ConflictType {
    /** 两边都修改了同一个文件 */
    BOTH_MODIFIED,

    /** 本地删除，但远端修改过 */
    LOCAL_DELETED_REMOTE_MODIFIED,

    /** 远端删除，但本地修改过 */
    REMOTE_DELETED_LOCAL_MODIFIED
}

/**
 * 3-Way (Base, Local, Remote) 三方增量 Diff 对比结果
 */
data class Diff3WayResult(
    val pushUpload: List<FileEntry>,        // 本地新增或被修改，推送时需上传到远端
    val pushDeleteRemote: List<FileEntry>,  // 本地已删除，推送时需在远端删除
    val pullDownload: List<FileEntry>,      // 远端新增或被修改，拉取时需下载到本地
    val pullDeleteLocal: List<FileEntry>,   // 远端已删除，拉取时需在本地删除
    /** 存在冲突的文件：不能自动处理，需要用户选择 */
    val conflicts: List<FileConflict> = emptyList(),
    /** 是否不存在 base 快照且两边都有文件（首次同步/重建基准，需要用户选择方向） */
    val needsBaseRebuildChoice: Boolean = false,
    /**
     * 远端是否被整体清空：远端既无 manifest.json、也没有任何文件，但本地有文件。
     * 此时必须让用户确认，避免误把本地存档清空或盲目重传。
     */
    val remoteWipedOut: Boolean = false,
    /**
     * 远端已删除、本地仍存在且未改动的文件（**外部删除**，如直接在电脑上删的）。
     * 需要弹窗让用户选择：同步删除本地 / 重新上传。
     */
    val remoteDeletedButLocalExists: List<FileEntry> = emptyList(),
    /**
     * 远端已删除、本地仍存在且未改动，且这是**另一台设备正常推送的删除**。
     * 只需提示用户点【同步】即可，不必弹窗。
     */
    val remoteDeletedNormally: List<FileEntry> = emptyList(),
    /**
     * 远端磁盘上有、但远端 manifest.json 里没有记录的文件（绕过 App 加入的）。
     * 来源不受本 App 控制，需要告知用户。
     */
    val remoteAddedOutsideApp: List<FileEntry> = emptyList(),
    /**
     * 远端 manifest.json 丢失（但远端仍有文件）。
     * 此时远端状态已通过真实扫描 + 重新计算 MD5 重建，
     * 需要告知用户「基准已重建」，避免用户以为一切正常。
     */
    val remoteManifestMissing: Boolean = false,
    /**
     * 远端磁盘文件与远端 manifest 记录**大小不一致**的文件（被绕过 App 改过）。
     *
     * 正常流程下 App 写完会重写清单，两者必然一致；
     * 对不上说明有人直接在电脑上改了文件。这类改动必须让用户知情并决定方向。
     */
    val remoteModifiedOutsideApp: List<FileEntry> = emptyList(),
    /**
     * 本地与远端都相对 base 发生过改动（并发修改）。
     *
     * 只要为 true，就**不能**把两边改动逐文件合并：
     * 例如设备1 删了 a、设备2 删了 b，合并结果 c 是两台设备都没做过的状态，
     * 属于「混合档」。正确做法是让用户整体选择以哪一边为准。
     *
     * 判定只看「有没有改动」，不看改的是不是同一个文件：
     *  - 本地新增/修改/删除任意一项
     *  - 远端新增/修改/删除任意一项
     * 两者同时成立即为并发修改。
     */
    val hasConcurrentChanges: Boolean = false
) {
    /** 推送是否可安全执行（有冲突则不应直接执行） */
    val canPushSafely: Boolean get() = conflicts.isEmpty() && !needsBaseRebuildChoice

    /** 同步是否可安全执行（有冲突则不应直接执行） */
    val canPullSafely: Boolean get() = conflicts.isEmpty() && !needsBaseRebuildChoice
}

object DiffEngine {

    /**
     * 核心 3-Way 三方增量 Diff 算法 (Git 级基准对比)
     * @param base 上一次同步成功时的标准快照
     * @param local 本地当前文件状态
     * @param remote 远端当前文件状态
     * @param remotelyDeletedOutsideApp 远端 manifest 记录过、但磁盘上已不存在的文件路径。
     *        这些是「绕过 App 的外部删除」，需要用户确认；而不在此列表中的远端删除，
     *        说明是另一台设备正常推送的删除，可以直接同步。
     * @param remoteManifestMissing 远端 manifest.json 是否不存在。
     *        与远端为空、本地有文件组合时，说明远端可能被整体清空，需要用户确认。
     * @param remotelyAddedOutsideApp 远端磁盘上有、但 manifest 里没有记录的文件路径（绕过 App 添加的）。
     * @param remotelyModifiedOutsideApp 远端磁盘上的文件大小与 manifest 记录的大小不一致的路径
     *        （被绕过 App 改过）。出现时不能当普通同步处理，必须让用户确认。
     */
    fun compare3Way(
        base: Manifest?,
        local: Manifest?,
        remote: Manifest?,
        remotelyDeletedOutsideApp: Set<String> = emptySet(),
        remoteManifestMissing: Boolean = false,
        remotelyAddedOutsideApp: Set<String> = emptySet(),
        remotelyModifiedOutsideApp: Set<String> = emptySet()
    ): Diff3WayResult {
        val baseMap = base?.files?.associateBy { it.relativePath } ?: emptyMap()
        val localMap = local?.files?.associateBy { it.relativePath } ?: emptyMap()
        val remoteMap = remote?.files?.associateBy { it.relativePath } ?: emptyMap()

        val pushUpload = mutableListOf<FileEntry>()
        val pushDeleteRemote = mutableListOf<FileEntry>()
        val pullDownload = mutableListOf<FileEntry>()
        val pullDeleteLocal = mutableListOf<FileEntry>()
        val conflicts = mutableListOf<FileConflict>()

        // 远端已删除、但本地仍存在且未改动的文件。
        // 推送时不能重新上传（否则会把远端删除"撤销掉"），正确的做法是提示用户点【同步】。
        // 这里只记录「外部删除」（绕过 App 的删除），需要弹窗让用户决定方向。
        val remoteOnlyDeletedFiles = mutableListOf<FileEntry>()
        // 另一台设备正常推送造成的远端删除：只需提示用户点【同步】，不需要弹窗
        val remoteDeletedNormally = mutableListOf<FileEntry>()
        // 远端磁盘上有、但 manifest 里没有记录的文件（绕过 App 添加的）
        val remoteAddedOutsideList = mutableListOf<FileEntry>()
        // 远端磁盘大小与 manifest 记录对不上的文件（绕过 App 改过的）
        val remoteModifiedOutsideList = mutableListOf<FileEntry>()

        // 远端被整体清空的判定：
        // 远端既没有 manifest.json，也没有任何真实文件，但本地有文件
        // → 很可能是有人在远端把目录清空了（或共享路径配错），必须询问用户，
        //   绝不能当作「远端是空的」把本地文件全部重新上传或把本地清空。
        val remoteWipedOut = remoteManifestMissing &&
            remoteMap.isEmpty() &&
            localMap.isNotEmpty()

        // base 缺失且两边都有文件：无法判断谁更新，交给用户选择基准
        val needsBaseRebuildChoice = base == null &&
            localMap.isNotEmpty() &&
            remoteMap.isNotEmpty()

        // 如果 base 缺失，直接用“全量对比”策略：两边都有同名文件且内容不同即视为冲突，
        // 不再做单向的“上传/下载”推断，避免盲目覆盖。
        if (needsBaseRebuildChoice || remoteWipedOut) {
            return Diff3WayResult(
                pushUpload = emptyList(),
                pushDeleteRemote = emptyList(),
                pullDownload = emptyList(),
                pullDeleteLocal = emptyList(),
                conflicts = emptyList(),
                needsBaseRebuildChoice = true,
                remoteWipedOut = remoteWipedOut
            )
        }

        // ==================== 1. 分析本地变动 (Push 视角: Local vs Base) ====================
        for ((relativePath, localFile) in localMap) {
            val baseFile = baseMap[relativePath]
            val remoteFile = remoteMap[relativePath]

            if (remoteFile == null) {
                // 远端没有这个文件，需要区分三种情况：
                when {
                    // a) base 里也没有 → 本地新加的文件 → 正常上传
                    baseFile == null -> pushUpload.add(localFile)

                    // b) base 里有，且本地相对 base 改过 → 冲突：远端删了，本地改了
                    localFile.md5 != baseFile.md5 -> {
                        conflicts.add(
                            FileConflict(relativePath, localFile, null, ConflictType.REMOTE_DELETED_LOCAL_MODIFIED)
                        )
                    }

                    // c) base 里有，且本地未改动 → 这是「远端单方面删除」。
                    //    如果是绕过 App 的外部删除（manifest 里还记着它），弹窗让用户选；
                    //    如果是另一台设备正常推送的删除，则提示用户点【同步】。
                    else -> {
                        if (relativePath in remotelyDeletedOutsideApp) {
                            remoteOnlyDeletedFiles.add(localFile)
                        } else {
                            // 正规删除：提示用户同步即可
                            remoteDeletedNormally.add(localFile)
                        }
                    }
                }
                continue
            }

            if (baseFile == null) {
                // 情况 1: 本地新增（远端也有同名文件则比较内容）
                if (localFile.md5 != remoteFile.md5) {
                    pushUpload.add(localFile)
                }
            } else {
                val localChanged = localFile.md5 != baseFile.md5
                val remoteChanged = remoteFile.md5 != baseFile.md5

                when {
                    // 两边都改了同一文件 → 冲突
                    localChanged && remoteChanged -> {
                        if (localFile.md5 != remoteFile.md5) {
                            conflicts.add(
                                FileConflict(relativePath, localFile, remoteFile, ConflictType.BOTH_MODIFIED)
                            )
                        }
                        // 内容相同则视为已同步，什么都不做
                    }
                    // 仅本地修改 → 上传
                    localChanged -> pushUpload.add(localFile)
                    // 仅远端修改 → 推送时不处理（应由同步下载）
                    else -> Unit
                }
            }
        }

        // 分析本地删除项: Base 中存在，但 Local 中被删除了
        for ((relativePath, baseFile) in baseMap) {
            if (!localMap.containsKey(relativePath)) {
                val remoteFile = remoteMap[relativePath]
                if (remoteFile != null) {
                    // 本地删了，但远端也改过 → 冲突
                    if (remoteFile.md5 != baseFile.md5) {
                        conflicts.add(
                            FileConflict(relativePath, null, remoteFile, ConflictType.LOCAL_DELETED_REMOTE_MODIFIED)
                        )
                    } else {
                        pushDeleteRemote.add(baseFile)
                    }
                }
            }
        }

        // ==================== 2. 分析远端变动 (Pull 视角: Remote vs Base) ====================
        for ((relativePath, remoteFile) in remoteMap) {
            val baseFile = baseMap[relativePath]
            val localFile = localMap[relativePath]

            // 外部修改：远端磁盘大小和远端 manifest 记录不一致。
            // 与本地状态无关，任何人绕过 App 改了远端文件都会命中。
            if (relativePath in remotelyModifiedOutsideApp) {
                remoteModifiedOutsideList.add(remoteFile)
            }

            if (localFile == null) {
                // 本地没有该文件，需要区分两种情况：
                // a) base 里也没有 → 这是远端单方面新增的文件，本地从未有过 → 必须下载
                // b) base 里有     → 是「本地把它删掉了」→ 属于删除意图，应当由 pushDeleteRemote 处理，
                //                    这里绝不能加入下载队列，否则会出现“删了又同步回来”。
                if (baseFile == null) {
                    pullDownload.add(remoteFile)
                    // 标记来源：远端磁盘上有、但 manifest 里没记录 → 不是本 App 上传的
                    if (relativePath in remotelyAddedOutsideApp) {
                        remoteAddedOutsideList.add(remoteFile)
                    }
                }
                continue
            }

            if (baseFile == null) {
                // 情况 1: 远端新增
                if (remoteFile.md5 != localFile.md5) {
                    pullDownload.add(remoteFile)
                }
            } else {
                val localChanged = localFile.md5 != baseFile.md5
                val remoteChanged = remoteFile.md5 != baseFile.md5

                when {
                    // 两边都改 → 已在推送侧记录为冲突，这里不重复加入下载
                    localChanged && remoteChanged -> Unit
                    // 仅远端修改 → 下载
                    remoteChanged -> pullDownload.add(remoteFile)
                    // 仅本地修改 → 同步时不处理（应由推送上传）
                    else -> Unit
                }
            }
        }

        // 分析远端删除项: Base 中存在，但 Remote 中被删除了
        for ((relativePath, baseFile) in baseMap) {
            if (!remoteMap.containsKey(relativePath)) {
                val localFile = localMap[relativePath]
                if (localFile != null) {
                    // 远端删了，但本地也改过 → 冲突（已在推送侧记录）
                    if (localFile.md5 != baseFile.md5) {
                        // 冲突已在上面记录，这里不加入删除队列
                        Unit
                    } else if (relativePath in remotelyDeletedOutsideApp) {
                        // 远端 manifest 里还记着它，但磁盘上没了 → 绕过 App 的外部删除，
                        // 可能是电脑上误删，需要用户确认，不能直接删本地。
                        //
                        // 必须把它加入 remoteOnlyDeletedFiles（与推送侧第 167 行保持一致），
                        // 否则同步路径会静默跳过：既不删本地、也不弹窗，
                        // 表现为「点同步什么都不发生」。
                        remoteOnlyDeletedFiles.add(localFile)
                    } else {
                        // 远端 manifest 已不包含它 → 这是另一台设备正常的「同步删除」
                        pullDeleteLocal.add(baseFile)
                    }
                }
            }
        }

        // ==================== 3. 并发修改判定 ====================
        //
        // 只要本地和远端都相对 base 有过改动，就不允许逐文件合并——
        // 那会造出一个两台设备都没做过的「混合档」。
        //
        // 本地改动 = 上传 + 删除远端 + 冲突 + 远端还留着的本地删除（remoteDeletedNormally 反过来）
        // 远端改动 = 下载 + 删除本地 + 冲突 + 远端单方面删除（remoteDeletedNormally / remoteOnlyDeletedFiles）
        //
        // 这里直接统计“有没有任何一边改过”，比逐文件判断更严格也更安全。
        val localChangedAny = pushUpload.isNotEmpty() ||
            pushDeleteRemote.isNotEmpty() ||
            conflicts.isNotEmpty() ||
            remoteDeletedNormally.isNotEmpty() ||
            remoteOnlyDeletedFiles.isNotEmpty()

        val remoteChangedAny = pullDownload.isNotEmpty() ||
            pullDeleteLocal.isNotEmpty() ||
            conflicts.isNotEmpty() ||
            remoteDeletedNormally.isNotEmpty() ||
            remoteOnlyDeletedFiles.isNotEmpty() ||
            remoteAddedOutsideList.isNotEmpty()

        val hasConcurrentChanges = localChangedAny && remoteChangedAny

        return Diff3WayResult(
            pushUpload = pushUpload.distinctBy { it.relativePath },
            pushDeleteRemote = pushDeleteRemote.distinctBy { it.relativePath },
            pullDownload = pullDownload.distinctBy { it.relativePath },
            pullDeleteLocal = pullDeleteLocal.distinctBy { it.relativePath },
            conflicts = conflicts.distinctBy { it.relativePath },
            needsBaseRebuildChoice = false,
            remoteDeletedButLocalExists = remoteOnlyDeletedFiles.distinctBy { it.relativePath },
            remoteDeletedNormally = remoteDeletedNormally.distinctBy { it.relativePath },
            remoteAddedOutsideApp = remoteAddedOutsideList.distinctBy { it.relativePath },
            remoteManifestMissing = remoteManifestMissing,
            remoteModifiedOutsideApp = remoteModifiedOutsideList.distinctBy { it.relativePath },
            hasConcurrentChanges = hasConcurrentChanges
        )
    }
}
