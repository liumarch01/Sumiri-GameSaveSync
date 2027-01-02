package com.sumiri.gss.ui

import android.widget.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert//Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsBackupRestore
import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.FileEntry
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.sync.ConflictType
import com.sumiri.gss.sync.FileConflict
import com.sumiri.gss.sync.RemoteAddedAction
import com.sumiri.gss.sync.SyncController
import com.sumiri.gss.sync.SyncInspector
import com.sumiri.gss.service.AutoCheckState
import com.sumiri.gss.service.HomeSyncState
import com.sumiri.gss.service.SyncNotificationPoster
import com.sumiri.gss.ui.theme.LocalIsDarkTheme
import com.sumiri.gss.ui.theme.smbBadgeColor
import com.sumiri.gss.util.AndroidDataPathUtil
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.compose.animation.core.spring
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ManageSearch
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TASK_SYNC_ALL_ID = "SYNC_ALL"

/** 自动检测结果状态（定义在 service 包的 HomeSyncState 里，跨页面保留） */

/**
 * 任务管理弹窗里「选中项」的文字颜色。
 *
 * 选中项的底色是 secondary（偏亮），文字需要足够对比：
 *  - 深色模式：用浅色文字（onSurface，浅灰）
 *  - 浅色模式：用黑色
 */
@Composable
private fun selectedTextColor(): Color =
    if (LocalIsDarkTheme.current) MaterialTheme.colorScheme.onSurface
    else Color.Black

/**
 * 协议标签（SMB / WebDAV）。
 *
 * 统一在这里定义，主页、任务列表、文件管理页共用，保证配色与排版一致。
 */
@Composable
fun ProtocolBadge(protocol: ProtocolType?, modifier: Modifier = Modifier) {
    val isWebdav = protocol == ProtocolType.WEBDAV
    Surface(
        color = if (isWebdav) {
            MaterialTheme.colorScheme.tertiary
        } else {
            // SMB 用独立定义的配色（见 ui/theme/Color.kt 的 SmbColorDark / SmbColorLight）
            smbBadgeColor()
        },
        shape = MaterialTheme.shapes.extraSmall,
        modifier = modifier
    ) {
        Text(
            text = if (isWebdav) "WebDAV" else "SMB",
            style = MaterialTheme.typography.labelSmall,
            // 两种标签底色都偏亮（深色模式用浅色、浅色模式用深/中色），
            // 文字统一用黑色保证可读。
            color = Color.Black,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    taskList: List<SyncTask>,
    activeTaskId: String,
    onActiveTaskSelected: (String) -> Unit,
    onTaskDeleted: (SyncTask) -> Unit,
    onTaskRenamed: (SyncTask, String) -> Unit,
    modifier: Modifier = Modifier,
    /** true = 显示独立的【推送】【同步】按钮；false = 显示一个「智能同步」按钮 */
    useExplicitActionButtons: Boolean = true,
    webdavConcurrentTransfer: Boolean = false,
    webdavConcurrentLimit: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT
) {
    val context = LocalContext.current // 仅用于传给 SyncController / SMB 客户端，不在此读取字符串资源
    val scrollState = rememberScrollState()

    // 主页是否在前台显示：用于决定「同步进行中」时显示页面内进度还是通知。
    //
    // 两个条件任一不满足就视为不在前台：
    //  1) HomeScreen 不在组合中（切到文件管理 / 设置页）
    //  2) Activity 不在 resumed 状态（退到桌面 / 锁屏，此时 HomeScreen 仍在组合里）
    val lifecycleOwner = context as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        HomeSyncState.homeInComposition = true
        val observer = if (lifecycleOwner != null) {
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        HomeSyncState.appForeground = true
                        if (HomeSyncState.homeInComposition) {
                            // 回到主页：主页自己有进度显示，通知里的「进行中」可以撤掉
                            SyncNotificationPoster.cancelProgress(context)
                        }
                        HomeSyncState.refreshHomeVisible()
                    }
                    Lifecycle.Event.ON_PAUSE -> {
                        HomeSyncState.appForeground = false
                        HomeSyncState.refreshHomeVisible()
                    }
                    else -> Unit
                }
            }
        } else null
        if (observer != null && lifecycleOwner != null) {
            lifecycleOwner.lifecycle.addObserver(observer)
        }
        // 进入组合时同步按当前生命周期状态设置一次（可能此时已经是 RESUMED）
        HomeSyncState.appForeground =
            lifecycleOwner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) ?: true
        HomeSyncState.refreshHomeVisible()
        // 回到主页：主页自己有进度显示，通知里的「进行中」可以撤掉
        if (HomeSyncState.homeVisible) SyncNotificationPoster.cancelProgress(context)
        onDispose {
            HomeSyncState.homeInComposition = false
            if (observer != null && lifecycleOwner != null) {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
            HomeSyncState.refreshHomeVisible()
        }
    }

    // 1 秒自动取消 / 覆盖的 Toast 引用（与 FileManagerScreen 的 showFastToast 一致）
    var activeToast by remember { mutableStateOf<Toast?>(null) }

    fun showFastToast(msg: String) {
        // Toast 只能在主线程创建 / 显示：统一 post 到主线程执行，不依赖调用方所在线程。
        // （HomeSyncState.scope 现在用 Main.immediate，但保留这层保护）
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        mainHandler.post {
            activeToast?.cancel()
            val toast = Toast.makeText(context, msg, Toast.LENGTH_SHORT)
            activeToast = toast
            toast.show()
            HomeSyncState.scope.launch {
                @Suppress("DEPRECATION") // 用 Long 毫秒版本的 delay 是为了避免额外引入 kotlin.time 依赖
                delay(2000L)
                mainHandler.post {
                    if (activeToast == toast) {
                        toast.cancel()
                        activeToast = null
                    }
                }
            }
        }
    }

    // 用于按任务协议取得服务器配置
    val prefsManager = remember { PreferencesManager(context) }

    /**
     * 按任务自身的协议解析出服务器配置。
     *
     * 每个映射独立记录协议，因此 SMB 映射与 WebDAV 映射可以并存：
     * 这里不再使用外面传进来的单一 server，而是查该任务所属协议的那套配置。
     * 返回 (服务器, 共享名)。
     */
    fun serverForTask(task: SyncTask): Pair<RemoteServer, String> {
        // 旧数据可能因 Gson 反序列化导致 protocol 为 null，这里兜底为 SMB
        @Suppress("USELESS_ELVIS")
        val protocol = task.protocol ?: ProtocolType.SMB
        return prefsManager.loadServerFor(protocol)
    }

    // 运行中的同步状态放在进程级单例里：离开主页（切 Tab / 退到后台）时不会丢失，
    // 协程也不会因 HomeScreen 离开组合而被取消。
    var isOperating by HomeSyncState::isOperating
    // 当前正在执行的操作描述（用于弹窗内的进度提示，避免用户误以为卡死）
    var operatingText by HomeSyncState::operatingText
    // 当前操作的进度：已完成数量 / 总数量（0/0 表示总量未知，进度条走不确定动画）
    var operatingDone by HomeSyncState::operatingDone
    var operatingTotal by HomeSyncState::operatingTotal
    // stringResource 必须在 remember 的 lambda 之外调用（lambda 不是 @Composable 上下文）
    val initialLogText = stringResource(R.string.log_ready) // 准备就绪。可在【文件管理&映射】中添加更多游戏存档映射。
    // 日志同样是进程级状态：离开主页再回来还能看到之前的输出。
    // 尚未写入过（空串）时显示初始提示。
    var logText by HomeSyncState::logText
    val displayedLogText = logText.ifEmpty { initialLogText }
    var showTaskManageDialog by remember { mutableStateOf(false) }

    // 长按绑定的 Task 菜单项目
    var taskForMenu by remember { mutableStateOf<SyncTask?>(null) }
    var showRepairLocalDialog by remember { mutableStateOf(false) }
    var showRepairLocalConfirm by remember { mutableStateOf(false) }
    var showRenameTaskDialog by remember { mutableStateOf(false) }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    // 自动检测与手动刷新 trigger
    var refreshTrigger by remember { mutableIntStateOf(0) }
    // 检测结论同样放在进程级单例里：从其它页面返回时直接沿用，不必重新扫描
    var autoCheckTip by HomeSyncState::autoCheckTip
    // 检测状态：用于选择状态图标（不再依赖提示文案内容判断）
    var autoCheckState by HomeSyncState::autoCheckState
    var isSmbAvailable by HomeSyncState::isSmbAvailable
    var isCheckingDiff by HomeSyncState::isCheckingDiff

    // 冲突处理弹窗状态
    var pendingConflicts by remember { mutableStateOf<List<FileConflict>>(emptyList()) }
    var conflictTask by remember { mutableStateOf<SyncTask?>(null) }
    // 需要选择基准方向（base 丢失）
    var rebuildChoiceTask by remember { mutableStateOf<SyncTask?>(null) }
    // 触发基准选择的场景是否为「远端被整体清空」
    var rebuildIsWipedOut by remember { mutableStateOf(false) }
    // 触发基准选择的场景是否为「本地与远端都有改动（并发修改）」
    var rebuildIsConcurrent by remember { mutableStateOf(false) }
    // 「两边都有改动」选择整体覆盖后的二次确认：true = 以本地为准，false = 以远端为准
    var pendingConcurrentConfirm by remember { mutableStateOf<Boolean?>(null) }
    // 远端文件缺失：需要用户决定是删除本地还是重新上传
    var remoteDeletedTask by remember { mutableStateOf<SyncTask?>(null) }
    var remoteDeletedList by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    // 远端存在来源未知的文件：需要用户决定是同步到本地还是删除远端
    var remoteAddedTask by remember { mutableStateOf<SyncTask?>(null) }
    var remoteAddedList by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    // 远端文件被绕过 App 改过（大小与 manifest 记录不一致）：需要用户决定方向
    var remoteModifiedTask by remember { mutableStateOf<SyncTask?>(null) }
    var remoteModifiedList by remember { mutableStateOf<List<FileEntry>>(emptyList()) }

    // 弹窗回调（onDismissRequest / onClick 不是 @Composable 上下文）需要的字符串，
    // 必须在组合阶段提前解析好，不能在 lambda 里调用 stringResource。
    val msgConflictCancel = stringResource(R.string.conflict_cancel) // 稍后处理
    val msgCommonCancel = stringResource(R.string.common_cancel)     // 取消
    // 决策类弹窗执行操作时的进度提示文案（必须在组合阶段预解析，不能写进协程/lambda）
    val msgOpKeepRemote = stringResource(R.string.op_keep_remote) // 正在应用远端版本…
    val msgOpKeepLocal = stringResource(R.string.op_keep_local)   // 正在应用本地版本…
    val msgOpApplyDelete = stringResource(R.string.op_apply_delete) // 正在删除本地文件…
    val msgOpRestore = stringResource(R.string.op_restore)        // 正在重新上传到远端…
    val msgOpSyncToLocal = stringResource(R.string.op_sync_to_local) // 正在下载到本地…
    val msgOpDeleteRemote = stringResource(R.string.op_delete_remote) // 正在删除远端文件…
    val msgOpRebuildLocal = stringResource(R.string.op_rebuild_local) // 正在以本地为准重建…
    val msgOpRebuildRemote = stringResource(R.string.op_rebuild_remote) // 正在以远端为准重建…
    val msgRepairToastSuccess = stringResource(R.string.home_repair_local_toast_success) // 修复成功
    val msgRepairToastFailed = stringResource(R.string.home_repair_local_toast_failed) // 修复失败

    // 存储客户端按服务器协议动态选择（SMB / WebDAV）
    // 注意：不要在这里传入固定的 SmbStorageClient，否则 WebDAV 配置不会生效。
    val syncController = remember { SyncController() }

    val isSyncAllMode = activeTaskId == TASK_SYNC_ALL_ID
    val currentTask = remember(taskList, activeTaskId) {
        // 用「协议:任务名」匹配，避免同名 SMB / WebDAV 映射互相串台
        taskList.find { taskUniqueKey(it) == activeTaskId } ?: taskList.firstOrNull()
    }

    // 在 Composable 作用域内提前解析字符串资源。
    // 协程（LaunchedEffect）内不允许调用 stringResource（@Composable），
    // 也不应在协程内通过 LocalContext 取资源值（会触发 lint: Querying resource values using LocalContext.current）。
    val msgNoRules = stringResource(R.string.tip_no_rules)                       // 当前无任何规则，请先在‘文件管理’中添加映射
    val msgNoIp = stringResource(R.string.tip_no_ip)                             // 请先在【设置】中配置 Windows 电脑 IP 地址
    val msgTestingConn = stringResource(R.string.tip_testing_conn)               // 正在测试远端存储连通性...
    val msgScanningRemote = stringResource(R.string.tip_scanning_remote)         // 正在扫描远端文件...
    val msgConnFailedFmt = stringResource(R.string.tip_conn_failed)              // 无法连接至远端存储服务: %1$s
    val msgUnknownReason = stringResource(R.string.connection_failed_unknown)    // 无法连接
    val msgBothChanged = stringResource(R.string.tip_both_changed)               // 检测到本地与远端均有变动，请按需选择【推送】或【同步】
    val msgRemoteChangedFmt = stringResource(R.string.tip_remote_changed)        // 检测到远端有更新的存档变更 (%1$d 项)，建议执行【同步】
    val msgLocalChangedFmt = stringResource(R.string.tip_local_changed)          // 检测到本地有未推送的最新存档 (%1$d 项)，建议执行【推送】
    val msgFullySynced = stringResource(R.string.tip_fully_synced)               // 本地与远端存档完全同步，已是最新版本
    val msgPushProgressFmt = stringResource(R.string.home_push_progress)         // 正在推送 (%1$d/%2$d): Task %3$s...
    val msgPushFailedFmt = stringResource(R.string.home_push_failed)             // 任务 %1$s 推送失败: %2$s
    val msgPullProgressFmt = stringResource(R.string.home_pull_progress)         // 正在拉取 (%1$d/%2$d): Task %3$s...
    val msgPullFailedFmt = stringResource(R.string.home_pull_failed)             // 任务 %1$s 同步失败: %2$s
    val msgConflictFmt = stringResource(R.string.tip_conflict_detected)          // 检测到 %1$d 个冲突文件，点击【推送】或【同步】处理
    val msgRebuildNeeded = stringResource(R.string.tip_rebuild_needed)           // 缺少同步基准，需先选择以哪边为准
    val msgRemoteDeletedFmt = stringResource(R.string.tip_remote_deleted)        // 远端已删除 %1$d 个文件，建议执行【同步】
    val msgLocalDirMissing = stringResource(R.string.tip_local_dir_missing)      // 本地目录不存在，请检查映射的本地路径是否被改名或删除
    val msgRemoteAddedOutsideFmt = stringResource(R.string.tip_remote_added_outside) // 远端有 %1$d 个非同步添加的文件，建议执行【同步】
    val msgRemoteModifiedOutsideFmt = stringResource(R.string.tip_remote_modified_outside) // 远端有 %1$d 个文件被外部修改，请同步后确认
    val msgRemoteManifestLost = stringResource(R.string.tip_remote_manifest_lost)    // 远端清单丢失，已通过实际文件重建
    val msgRemoteManifestRebuilt = stringResource(R.string.tip_remote_manifest_rebuilt) // 已自动补回远端清单，存档内容一致

    // 后台连通性预检与 3-Way 变动检测
    LaunchedEffect(currentTask, taskList, isSyncAllMode, refreshTrigger, isOperating) {
        if (taskList.isEmpty()) {
            autoCheckTip = msgNoRules
            autoCheckState = AutoCheckState.INFO
            isSmbAvailable = false
            return@LaunchedEffect
        }

        // 正在同步时锁定检测器，不重新扫描：
        // 同步进行中远端/本地状态正在变化，此时扫描结论没有意义，还会影响按钮状态。
        // 同步结束后 isOperating 变化会重新触发本 effect，再按需检测。
        if (isOperating) {
            return@LaunchedEffect
        }

        isCheckingDiff = true
        autoCheckTip = msgTestingConn
        autoCheckState = AutoCheckState.INFO

        // 按任务逐个检查所属协议的连接（SMB 与 WebDAV 配置各自独立）
        val tasksToCheck0 = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
        val checkedServers = mutableSetOf<String>()
        for (t in tasksToCheck0) {
            val (srv, sh) = serverForTask(t)
            val key = "${t.protocol}|${srv.baseUrl}|$sh"
            if (!checkedServers.add(key)) continue

            if (srv.baseUrl.isBlank()) {
                autoCheckTip = msgNoIp
                autoCheckState = AutoCheckState.INFO
                isSmbAvailable = false
                isCheckingDiff = false
                return@LaunchedEffect
            }
            val testRes = StorageClientFactory.create(srv).testConnection(srv, sh)
            if (testRes.isFailure || !testRes.getOrDefault(false)) {
                val errReason = testRes.exceptionOrNull()?.message ?: msgUnknownReason
                autoCheckTip = msgConnFailedFmt.format(errReason)
                autoCheckState = AutoCheckState.ERROR
                isSmbAvailable = false
                isCheckingDiff = false
                return@LaunchedEffect
            }
        }

        isSmbAvailable = true
        // 连通性其实早已确认：上面的 testConnection 只发一次深度为 0 的探测请求。
        // 真正耗时的是接下来的远端扫描（WebDAV 下可能要逐个下载文件校验 MD5），
        // 因此这里必须立刻把文案切走，否则用户会一直停留在“测试连通性”上，
        // 误以为连接卡住了。
        if (currentTask != null || isSyncAllMode) {
            autoCheckTip = msgScanningRemote
            val tasksToCheck = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
            var totalRemoteChanges = 0
            var totalLocalChanges = 0
            var totalConflicts = 0
            var totalRemoteDeleted = 0
            var totalRemoteAddedOutside = 0
            var totalRemoteModifiedOutside = 0
            var needsRebuild = false
            var remoteManifestLost = false
            var remoteManifestRebuilt = false
            var localDirMissing = false

            for (taskItem in tasksToCheck) {
                // 按该任务自己的协议解析服务器（SMB / WebDAV 各自独立）
                val (taskServer, taskShare) = serverForTask(taskItem)
                // 扫描 + 3-Way 比对统一由 SyncInspector 完成（快捷磁贴也调用同一份逻辑，
                // 保证「界面提示」与「磁贴该推送还是该同步」口径一致）。
                // 应用内刷新允许静默补回丢失的远端清单，保持原有行为。
                val inspection = SyncInspector.inspect(
                    context = context,
                    task = taskItem,
                    server = taskServer,
                    shareName = taskShare,
                    controller = syncController,
                    allowManifestRebuild = true,
                    onProgress = { text -> autoCheckTip = text }
                )
                // 远端扫描失败时跳过该任务，避免用“空远端”得出错误提示
                if (inspection == null) continue

                // 刷新时静默补回了远端清单（内容本来就一致）
                if (inspection.remoteManifestRebuilt) {
                    remoteManifestRebuilt = true
                    continue
                }

                // 冲突文件已被排除在 pushUpload / pullDownload 之外，
                // 必须单独统计，否则会出现“明明有冲突却提示已同步”的错误。
                totalConflicts += inspection.conflicts
                totalRemoteDeleted += inspection.remoteDeleted
                totalRemoteAddedOutside += inspection.remoteAddedOutside
                totalRemoteModifiedOutside += inspection.remoteModifiedOutside
                if (inspection.needsBaseRebuildChoice) needsRebuild = true
                // 远端 manifest 丢失（但远端仍有文件）→ 需要告知用户基准已重建
                if (inspection.remoteManifestLost) remoteManifestLost = true
                // 本地目录不存在（被改名 / 移走等）：不能当成「本地删光了所有文件」
                if (inspection.localDirMissing) localDirMissing = true

                totalRemoteChanges += inspection.remoteChanges
                totalLocalChanges += inspection.localChanges
            }

            val hasRemoteChanges = totalRemoteChanges > 0
            val hasLocalChanges = totalLocalChanges > 0

            autoCheckTip = when {
                // 本地目录不存在（被改名 / 移走等）：最高优先级，提示用户检查映射路径
                localDirMissing -> msgLocalDirMissing
                // 冲突优先级最高：必须先解决，否则推送/同步都会中止
                totalConflicts > 0 -> msgConflictFmt.format(totalConflicts)
                needsRebuild -> msgRebuildNeeded
                // 远端删了文件但本地还在：应点同步
                totalRemoteDeleted > 0 && !hasLocalChanges -> msgRemoteDeletedFmt.format(totalRemoteDeleted)
                // 远端有绕过 App 加入的文件：提醒用户注意来源
                totalRemoteAddedOutside > 0 && !hasLocalChanges -> msgRemoteAddedOutsideFmt.format(totalRemoteAddedOutside)
                // 远端文件被外部修改（大小与清单记录不一致）：提醒用户注意
                totalRemoteModifiedOutside > 0 && !hasLocalChanges -> msgRemoteModifiedOutsideFmt.format(totalRemoteModifiedOutside)
                // 远端 manifest 丢失但内容一致：告知基准已重建
                remoteManifestLost && !hasRemoteChanges && !hasLocalChanges -> msgRemoteManifestLost
                hasRemoteChanges && hasLocalChanges -> msgBothChanged
                hasRemoteChanges -> msgRemoteChangedFmt.format(totalRemoteChanges)
                hasLocalChanges -> msgLocalChangedFmt.format(totalLocalChanges)
                // 刷新时自动补回了远端清单（内容本来就一致）
                remoteManifestRebuilt -> msgRemoteManifestRebuilt
                else -> msgFullySynced
            }
            autoCheckState = when {
                localDirMissing -> AutoCheckState.ERROR
                totalConflicts > 0 || needsRebuild -> AutoCheckState.ERROR
                hasRemoteChanges || hasLocalChanges || totalRemoteDeleted > 0 ||
                    totalRemoteAddedOutside > 0 || totalRemoteModifiedOutside > 0 ||
                    remoteManifestLost -> AutoCheckState.INFO
                else -> AutoCheckState.SYNCED
            }
        }
        isCheckingDiff = false
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 当前任务卡片
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showTaskManageDialog = true },
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp, bottom = 16.dp, start = 16.dp, end = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    // 第一行：「当前任务」说明 + 协议标签。
                    // 协议从「任务名称」后面移到这里，是为了让卡片首行就表明这个映射走哪套存储，
                    // 不必等读到任务名称那一行才知道。
                    // 全选模式下各任务协议可能不同，此时不显示标签，避免产生歧义。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.home_current_task_label), // 同步任务管理
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        //Spacer(modifier = Modifier.width(2.dp))
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.weight(1f, fill = true))
                        if (!isSyncAllMode && currentTask != null) {
                            //Spacer(modifier = Modifier.width(8.dp))
                            ProtocolBadge(protocol = currentTask.protocol)
                        }
                    }
                    HorizontalDivider(
                        modifier = if (LocalIsDarkTheme.current) {
                            Modifier.alpha(0.8f).padding(vertical = 5.dp)//深色
                        } else {
                            Modifier.alpha(0.3f).padding(vertical = 5.dp)//浅色
                        }
                    )
                    //Spacer(modifier = Modifier.height(4.dp))
                    if (taskList.isEmpty()) {
                        Text(stringResource(R.string.home_no_rules_title), style = MaterialTheme.typography.titleLarge) // 当前无任何映射规则
                        Text(stringResource(R.string.home_no_rules_hint), style = MaterialTheme.typography.bodySmall) // 请先在【文件管理&映射】中添加规则
                    } else if (isSyncAllMode) {
                        Text(
                            text = stringResource(R.string.home_all_tasks_title, taskList.size), // 所有任务 (%1$d 个)
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.W500,
                        )
                    } else if (currentTask != null) {
                        Text(
                            text = stringResource(R.string.home_task_name_prefix) + currentTask.id, // 任务名称: 
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.W500,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.home_task_local_prefix) + AndroidDataPathUtil.stripZeroWidth(currentTask.localUri), // 本地目录: 
                            style = MaterialTheme.typography.bodySmall
                        )
                        val (taskServer, taskShare) = serverForTask(currentTask)
                        Spacer(modifier = Modifier.height(1.dp))
                        Text(
                            text = stringResource(R.string.home_task_remote_prefix) + // 远端目录: 
                                if (currentTask.protocol == ProtocolType.WEBDAV) {
                                    "${taskServer.baseUrl.trimEnd('/')}/${currentTask.remotePath}"
                                } else {
                                    "${taskServer.baseUrl}/${taskShare}/${currentTask.remotePath}"
                                },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                //Icon(
                    //imageVector = Icons.Default.MoreVert,//Menu
                    //contentDescription = stringResource(R.string.home_switch_task), // 切换任务
                    //tint = MaterialTheme.colorScheme.primary,
                    //modifier = Modifier.padding(start = 1.dp, end = 6.dp)
                //)
            }
        }

        // 自动检测与刷新卡片
        autoCheckTip?.let { tipText ->
            val isError = taskList.isEmpty() || !isSmbAvailable
            Surface(
                // 正常态与「同步任务管理器」卡片同色（surface），保持一致
                color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surface,
                // shape 与 ElevatedCard 一致（CardDefaults.shape = shapes.medium），否则阴影轮廓不一样
                shape = MaterialTheme.shapes.medium,
                // 只设 shadowElevation：ElevatedCard 内部只传 shadowElevation，不传 tonalElevation,设了 tonalElevation 会给表面叠一层色调，浅色模式下能看出和 ElevatedCard 不一样
                //shadowElevation = 1.dp,//旧阴影
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isCheckingDiff) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = when (autoCheckState) {
                                AutoCheckState.ERROR -> Icons.Default.ErrorOutline
                                AutoCheckState.SYNCED -> Icons.Default.CheckCircle
                                else -> Icons.Default.Info
                            },
                            contentDescription = null,
                            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = tipText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { refreshTrigger++ },
                        enabled = !isCheckingDiff && taskList.isNotEmpty(),
                        modifier = Modifier.padding(end = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.home_refresh_status), // 重新检测状态
                        )
                    }
                }
            }
        }

        // ==================== 操作入口 ====================
        //
        // 推送 / 同步的执行逻辑抽成两个共用 lambda：
        //  - 开关打开时：两个独立按钮各调一个
        //  - 开关关闭时：「智能同步」按钮先校验、再按结论调用其中之一
        //
        // 这样无论界面显示几种按钮，底层流程只有一份，不会出现两套行为。

        /** 执行推送方向，并把需要决策的情况记录到弹窗状态 */
        val runPush: () -> Unit = {
        HomeSyncState.scope.launch {
                try { HomeSyncState.beginOperation()
                val tasksToSync = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
                for ((index, taskItem) in tasksToSync.withIndex()) {
                    // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
                    val targetLocalDir = AndroidDataPathUtil.toAccessibleFile(File(taskItem.localUri))
                    // 不在这里 mkdirs：本地目录不存在（被改名等）时，应由 SyncController 报错中止，
                    // 绝不能创建空目录后被判成「本地删光了所有文件」
                    // 按该任务自己的协议解析服务器
                    val (taskServer, taskShare) = serverForTask(taskItem)
                    logText = msgPushProgressFmt.format(index + 1, tasksToSync.size, taskItem.id) // 正在推送 (%1$d/%2$d): Task %3$s...
                    syncController.pushToSmb(
                        context, taskItem, taskServer, taskShare, targetLocalDir,
                        webdavConcurrentTransfer = webdavConcurrentTransfer,
                        webdavConcurrentLimit = webdavConcurrentLimit,
                        webdavClientFactory = { StorageClientFactory.create(taskServer).forTransferWorker() }
                    ).collect { progress ->
                        // 冲突 / 需要选择基准：记下现场，等循环结束后弹窗
                        if (progress.conflicts.isNotEmpty()) {
                            pendingConflicts = progress.conflicts
                            conflictTask = taskItem
                        }
                        if (progress.needsBaseRebuildChoice) {
                            rebuildChoiceTask = taskItem
                            rebuildIsWipedOut = progress.remoteWipedOut
                            rebuildIsConcurrent = progress.hasConcurrentChanges
                        }
                        // 远端文件缺失：弹窗让用户决定是删除本地还是重新上传
                        if (progress.remoteHasDeletedFiles && progress.remoteDeletedFiles.isNotEmpty()) {
                            remoteDeletedTask = taskItem
                            remoteDeletedList = progress.remoteDeletedFiles
                        }
                        // 远端存在来源未知的文件：弹窗让用户选择同步或删除
                        if (progress.remoteAddedOutside.isNotEmpty()) {
                            remoteAddedTask = taskItem
                            remoteAddedList = progress.remoteAddedOutside
                        }
                        // 远端文件被绕过 App 改过（大小与清单记录不一致）：弹窗让用户确认
                        if (progress.remoteModifiedOutside.isNotEmpty()) {
                            remoteModifiedTask = taskItem
                            remoteModifiedList = progress.remoteModifiedOutside
                        }
                        logText = progress.error?.let {
                            msgPushFailedFmt.format(taskItem.id, it) // 任务 %1$s 推送失败: %2$s
                        } ?: progress.statusText
                        HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                    }
                    // 出现需要用户决策的情况时，停止后续任务
                    if (pendingConflicts.isNotEmpty() || rebuildChoiceTask != null || remoteDeletedTask != null || remoteAddedTask != null || remoteModifiedTask != null) break
                }
                syncController.clearPrefetchedRemoteState()
                refreshTrigger++
                HomeSyncState.endOperation()
                } catch (e: Exception) {
                syncController.clearPrefetchedRemoteState()
                HomeSyncState.endOperation(failed = true)
                    operatingText = ""
                    logText = e.message ?: e.javaClass.simpleName
                }
            }
        }

        /** 执行同步（拉取）方向，并把需要决策的情况记录到弹窗状态 */
        val runPull: () -> Unit = {
        HomeSyncState.scope.launch {
                try { HomeSyncState.beginOperation()
                val tasksToSync = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
                for ((index, taskItem) in tasksToSync.withIndex()) {
                    // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
                    val targetLocalDir = AndroidDataPathUtil.toAccessibleFile(File(taskItem.localUri))
                    // 不在这里 mkdirs：本地目录不存在（被改名等）时，应由 SyncController 报错中止，
                    // 绝不能创建空目录后被判成「本地删光了所有文件」
                    // 按该任务自己的协议解析服务器
                    val (taskServer, taskShare) = serverForTask(taskItem)
                    logText = msgPullProgressFmt.format(index + 1, tasksToSync.size, taskItem.id) // 正在拉取 (%1$d/%2$d): Task %3$s...
                    syncController.pullFromSmb(
                        context, taskItem, taskServer, taskShare, targetLocalDir,
                        webdavConcurrentTransfer = webdavConcurrentTransfer,
                        webdavConcurrentLimit = webdavConcurrentLimit,
                        webdavClientFactory = { StorageClientFactory.create(taskServer).forTransferWorker() }
                    ).collect { progress ->
                        if (progress.conflicts.isNotEmpty()) {
                            pendingConflicts = progress.conflicts
                            conflictTask = taskItem
                        }
                        if (progress.needsBaseRebuildChoice) {
                            rebuildChoiceTask = taskItem
                            rebuildIsWipedOut = progress.remoteWipedOut
                            rebuildIsConcurrent = progress.hasConcurrentChanges
                        }
                        if (progress.remoteHasDeletedFiles && progress.remoteDeletedFiles.isNotEmpty()) {
                            remoteDeletedTask = taskItem
                            remoteDeletedList = progress.remoteDeletedFiles
                        }
                        // 远端存在来源未知的文件：弹窗让用户选择同步或删除
                        if (progress.remoteAddedOutside.isNotEmpty()) {
                            remoteAddedTask = taskItem
                            remoteAddedList = progress.remoteAddedOutside
                        }
                        // 远端文件被绕过 App 改过（大小与清单记录不一致）：弹窗让用户确认
                        if (progress.remoteModifiedOutside.isNotEmpty()) {
                            remoteModifiedTask = taskItem
                            remoteModifiedList = progress.remoteModifiedOutside
                        }
                        logText = progress.error?.let {
                            msgPullFailedFmt.format(taskItem.id, it) // 任务 %1$s 同步失败: %2$s
                        } ?: progress.statusText
                        HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                    }
                    if (pendingConflicts.isNotEmpty() || rebuildChoiceTask != null || remoteDeletedTask != null || remoteAddedTask != null || remoteModifiedTask != null) break
                }
                syncController.clearPrefetchedRemoteState()
                refreshTrigger++
                HomeSyncState.endOperation()
                } catch (e: Exception) {
                syncController.clearPrefetchedRemoteState()
                HomeSyncState.endOperation(failed = true)
                    operatingText = ""
                    logText = e.message ?: e.javaClass.simpleName
                }
            }
        }

        /**
         * 智能同步：先校验（与磁贴同一份 SyncInspector），再决定走推送还是同步。
         *
         * 需要用户决策时不再直接开弹窗，而是把该方向交给 runPush / runPull ——
         * 原流程本身会发出对应标记并弹出原有的弹窗，用户选完即完成该操作，
         * 不需要再切回独立按钮。
         */
        val runSmartSync: () -> Unit = {
        HomeSyncState.scope.launch {
                try {
                val taskItem = currentTask
                if (taskItem == null) {
                    logText = msgNoRules
                    return@launch
                }
            HomeSyncState.beginOperation()
                val (taskServer, taskShare) = serverForTask(taskItem)
                logText = msgScanningRemote
                val inspection = SyncInspector.inspect(
                    context = context,
                    task = taskItem,
                    server = taskServer,
                    shareName = taskShare,
                    controller = syncController,
                    // 与应用内刷新一致：允许静默补回丢失的远端清单
                    allowManifestRebuild = true,
                    onProgress = { text -> logText = text }
                )
                HomeSyncState.endOperation()

                if (inspection == null) {
                    // 远端扫描失败，无法判断方向
                    logText = msgConnFailedFmt.format(msgUnknownReason) // 无法连接至远端存储服务: %1$s
                    return@launch
                }

                // 把检测阶段已构建好的远端状态交给控制器，供紧接着的推送/同步复用，
                // 避免同一次智能同步里重复扫描 + 重复下载校验 MD5。
                inspection.remoteState?.let { state ->
                    syncController.offerPrefetchedRemoteState(taskItem, state)
                }

                // ① 需要用户决策：交给原流程触发原有的弹窗（用户选完即完成）
                if (inspection.needsUserDecision) {
                    // 冲突、远端删除、来源未知都由推送方向的拦截逻辑给出；
                    // 基准丢失/远端被清空两个方向都会给出，用推送方向足够。
                    runPush()
                    return@launch
                }

                // ② 按校验结论定向执行
                when {
                    // 两边都有改动：不另做决策，直接交给原有的推送流程。
                    //
                    // 原流程本身就有完整的防护：发现远端有更新时会给出提示而不会盲目覆盖，
                    // 遇到冲突/基准等真正需要用户拍板的情况会弹出对应弹窗。
                    // 这样智能同步与点【推送】的行为完全一致，不会出现两套判断。
                    inspection.hasLocalChanges && inspection.hasRemoteChanges -> runPush()

                    inspection.hasLocalChanges -> runPush()
                    inspection.hasRemoteChanges -> runPull()

                    // ③ 两端一致
                    else -> logText = msgFullySynced
                }
                } catch (e: Exception) {
                HomeSyncState.endOperation(failed = true)
                    operatingText = ""
                    logText = e.message ?: e.javaClass.simpleName
                }
            }
        }

        // 图标 + 文字作为整体在最外层做水平位移：
        // Button 默认居中，但图标本身右侧留白较多，居中后视觉重心偏右，
        // 统一往左挪 4dp 让整体看起来居中。
        val actionRowOffset = Modifier.offset(x = (-4).dp)

        // ==================== 操作按钮 ====================
        //
        // 开关打开：两个独立按钮（原来的界面）
        // 开关关闭：一个「智能同步」大按钮，点了自动判定该推送还是该同步
        if (useExplicitActionButtons) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = runPush,
                    enabled = !isOperating && isSmbAvailable && taskList.isNotEmpty(),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = actionRowOffset
                    ) {
                        Icon(
                            Icons.Default.CloudUpload,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.btn_push)) // 推送
                    }
                }

                Button(
                    onClick = runPull,
                    enabled = !isOperating && isSmbAvailable && taskList.isNotEmpty(),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = actionRowOffset
                    ) {
                        Icon(
                            Icons.Default.CloudDownload,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.btn_sync)) // 同步
                    }
                }
            }
        } else {
            Button(
                onClick = runSmartSync,
                enabled = !isOperating && isSmbAvailable && taskList.isNotEmpty(),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = actionRowOffset
                ) {
                    Icon(
                        painter = painterResource(R.drawable.sync),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.btn_smart_sync)) // 智能同步
                }
            }
        }

        Column() {
            Text(
                stringResource(R.string.home_sync_log_title),// 同步实时日志
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 8.dp)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp),
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.medium,
                // 只设 shadowElevation：ElevatedCard 内部只传 shadowElevation，不传 tonalElevation,设了 tonalElevation 会给表面叠一层色调，浅色模式下能看出和 ElevatedCard 不一样
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
                //shadowElevation = 1.dp,//旧阴影，现在改为描边
            ) {
                Box(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = displayedLogText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }

    // 任务管理与选择弹窗
    if (showTaskManageDialog) {
        Dialog(onDismissRequest = { showTaskManageDialog = false }) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 16.dp)) {
                        Text(//标题
                            text = stringResource(R.string.home_task_manage_title), // 映射任务管理
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.weight(1f)
                        )
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                IconButton(// 筛选按钮
                                    onClick = { showTaskManageDialog = false },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        Icons.Default.FilterAlt,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(// 添加规则
                                    onClick = { showTaskManageDialog = false },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Add,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(// 搜索按钮
                                    onClick = { showTaskManageDialog = false },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Search,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (taskList.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.home_task_manage_empty), // 当前无任何规则，请先在‘文件管理’中添加映射
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        // 任务多时列表会超出屏幕：用独立的滚动状态让弹窗内容可以上下滑动。
                        // 高度限制在最大值以内：少于最大值时自动收缩，超过则内部滚动。
                        val taskManageScrollState = rememberScrollState()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 420.dp)
                                .verticalScroll(taskManageScrollState),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // 全选所有任务
                            // 未选中时与任务卡片同用 surfaceContainerLowest，
                            // 比对话框底色略深（深色模式下略亮），列表项能清晰区分开
                            Surface(
                                color = if (isSyncAllMode) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLowest
                                },
                                shape = MaterialTheme.shapes.small,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // 同步进行中锁定切换
                                    .clickable(enabled = !isOperating) {
                                        onActiveTaskSelected(TASK_SYNC_ALL_ID)
                                        showTaskManageDialog = false
                                    }
                            ) {
                                Text(
                                    text = stringResource(R.string.home_task_select_all, taskList.size), // 全选所有任务 (%1$d 个)
                                    modifier = Modifier.padding(12.dp),
                                    fontWeight = FontWeight.W500,
                                    style = MaterialTheme.typography.bodyMedium,
                                    // 选中态底色是 secondary（偏亮），文字用对比色才看得清
                                    color = if (isSyncAllMode) selectedTextColor() else Color.Unspecified
                                )
                            }

                            HorizontalDivider(
                                modifier = if (LocalIsDarkTheme.current) {
                                    Modifier.alpha(0.6f).padding(vertical = 2.dp)//深色
                                } else {
                                    Modifier.alpha(0.4f).padding(vertical = 2.dp)//浅色
                                }
                            )

                            taskList.forEach { task ->
                                val isSelected = !isSyncAllMode && taskUniqueKey(task) == currentTask?.let { taskUniqueKey(it) }
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    Surface(
                                        // 未选中：surfaceContainerLowest，
                                        // 比对话框底色略深（深色模式下略亮），让每张任务卡片有清晰边界。
                                        // 选中：secondary（次色）高亮。
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.secondary
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerLowest
                                        },
                                        shape = MaterialTheme.shapes.small,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            // 同步进行中锁定切换 / 长按菜单
                                            .combinedClickable(
                                                enabled = !isOperating,
                                                onClick = {
                                                    onActiveTaskSelected(taskUniqueKey(task))
                                                    showTaskManageDialog = false
                                                },
                                                onLongClick = {
                                                    taskForMenu = task
                                                }
                                            )
                                    ) {
                                        Column(modifier = Modifier.padding(12.dp)) {
                                            // 任务名 + 协议标签：同名任务可能分别属于 SMB 与 WebDAV，
                                            // 必须让用户一眼看出这条是哪个协议，避免选错。
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = stringResource(R.string.home_task_rule_name_prefix) + task.id, // 规则名称: 
                                                    style = MaterialTheme.typography.titleSmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    // 选中态底色是 secondary（偏亮），文字用对比色才看得清
                                                    color = if (isSelected) selectedTextColor() else Color.Unspecified,
                                                    fontWeight = FontWeight.W500,
                                                    modifier = Modifier.weight(1f, fill = true)//靠右
                                                )
                                                //Spacer(modifier = Modifier.width(0.dp)) //关了能多显示个字
                                                ProtocolBadge(protocol = task.protocol)
                                            }

                                            HorizontalDivider(
                                                color = if (isSelected) {
                                                    if (LocalIsDarkTheme.current) {
                                                        Color(0xFF636572) // 深色选中
                                                    } else {
                                                        Color(0xFF91919F) // 浅色选中
                                                    }
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant
                                                },
                                                modifier = Modifier
                                                    .padding(vertical = 2.dp)
                                                    .alpha(
                                                        if (LocalIsDarkTheme.current) 1f//深色
                                                        else 0.5f//浅色
                                                    )
                                            )

                                            Text(
                                                text = stringResource(R.string.home_task_local_prefix_short) + AndroidDataPathUtil.stripZeroWidth(task.localUri), // 本地: 
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (isSelected) selectedTextColor() else Color.Unspecified
                                            )
                                            Text(
                                                text = stringResource(R.string.home_task_remote_prefix_short) + task.remotePath, // 远端: 
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (isSelected) selectedTextColor() else Color.Unspecified
                                            )
                                        }
                                    }

                                    // 靠右紧贴任务卡片右侧的长按浮动菜单
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .padding(end = 4.dp)
                                    ) {
                                        DropdownMenu(
                                            expanded = (taskForMenu?.let { taskUniqueKey(it) } == taskUniqueKey(task)),
                                            onDismissRequest = { taskForMenu = null }
                                        ) {
                                            // 修复本地存档：用远端存档整体覆盖本地（本地坏了时用）
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.home_task_menu_repair)) }, // 修复本地存档
                                                leadingIcon = { Icon(Icons.Default.SettingsBackupRestore, contentDescription = null) },
                                                onClick = {
                                                    showRepairLocalDialog = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.home_task_menu_rename)) }, // 修改映射名称
                                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                                onClick = {
                                                    showRenameTaskDialog = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = stringResource(R.string.home_task_menu_delete), // 删除映射规则
                                                        color = MaterialTheme.colorScheme.error
                                                    )
                                                },
                                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                                onClick = {
                                                    showDeleteConfirmDialog = true
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 底部按钮：完全贴合底部内边距，弹窗高度自动收缩
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { showTaskManageDialog = false }) {
                            Text(stringResource(R.string.common_close)) // 关闭
                        }
                    }
                }
            }
        }
    }

    // 重命名 Task ID 弹窗
    if (showRenameTaskDialog && taskForMenu != null) {
        val targetTask = taskForMenu!!
        var newTaskIdInput by remember { mutableStateOf(targetTask.id) }

        AlertDialog(
            onDismissRequest = {
                showRenameTaskDialog = false
                taskForMenu = null
            },
            title = { Text(stringResource(R.string.home_rename_task_title)) }, // 修改任务名称
            text = {
                OutlinedTextField(
                    value = newTaskIdInput,
                    onValueChange = { newTaskIdInput = it },
                    label = { Text(stringResource(R.string.home_rename_task_label)) }, // 新的任务名称
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newTaskIdInput.isNotBlank()) {
                            val newName = newTaskIdInput.trim()
                            onTaskRenamed(targetTask, newName)
                            showRenameTaskDialog = false
                            taskForMenu = null
                        }
                    }
                ) {
                    Text(stringResource(R.string.home_rename_task_confirm)) // 确定保存
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRenameTaskDialog = false
                    taskForMenu = null
                }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // 删除映射确认弹窗
    if (showDeleteConfirmDialog && taskForMenu != null) {
        val targetTask = taskForMenu!!
        AlertDialog(
            onDismissRequest = {
                showDeleteConfirmDialog = false
                taskForMenu = null
            },
            title = { Text(stringResource(R.string.home_delete_task_title)) }, // 确认删除映射
            text = { Text(stringResource(R.string.home_delete_task_message, targetTask.id)) }, // 确定要删除映射任务 'xxx' 吗？此操作无法撤销。
            confirmButton = {
                TextButton(
                    onClick = {
                        onTaskDeleted(targetTask)
                        showDeleteConfirmDialog = false
                        taskForMenu = null
                    }
                ) {
                    Text(stringResource(R.string.home_delete_task_confirm), color = MaterialTheme.colorScheme.error) // 确定删除
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showDeleteConfirmDialog = false
                    taskForMenu = null
                }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // ==================== 冲突处理弹窗 ====================
    if (pendingConflicts.isNotEmpty() && conflictTask != null) {
        val task = conflictTask!!
        val conflict = pendingConflicts.first()

        AlertDialog(
            onDismissRequest = {
                // 操作进行中禁止通过点击外部 / 返回键关闭，否则会打断正在写入的同步任务
                if (!isOperating) {
                    pendingConflicts = emptyList()
                    conflictTask = null
                    logText = msgConflictCancel
                }
            },
            title = { Text(stringResource(R.string.conflict_dialog_title)) }, // 存档冲突
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.conflict_dialog_message), // 以下文件本地与远端都有不同的改动，请选择要保留的版本：
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    // 当前冲突文件
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(conflict.relativePath, style = MaterialTheme.typography.titleSmall)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = when (conflict.type) {
                                    ConflictType.BOTH_MODIFIED -> stringResource(R.string.conflict_type_both_modified)
                                    ConflictType.LOCAL_DELETED_REMOTE_MODIFIED -> stringResource(R.string.conflict_type_local_deleted)
                                    ConflictType.REMOTE_DELETED_LOCAL_MODIFIED -> stringResource(R.string.conflict_type_remote_deleted)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "本地: " + (conflict.local?.let { formatSize(it.size) + " / " + formatTime(it.lastModified) } ?: "已删除"),
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                text = "远端: " + (conflict.remote?.let { formatSize(it.size) + " / " + formatTime(it.lastModified) } ?: "已删除"),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                    if (pendingConflicts.size > 1) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "还有 ${pendingConflicts.size - 1} 个冲突待处理",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                // 顺序：使用远端 → 保留本地（取消按钮单独在 dismissButton，位于左侧）
                Row {
                    TextButton(
                        onClick = {
                        HomeSyncState.scope.launch {
                                try {
HomeSyncState.beginOperation()
                                operatingText = msgOpKeepRemote
                                val (taskServer, taskShare) = serverForTask(task)
                                var resolveFailed = false
                                syncController.resolveConflict(
                                    context = context,
                                    task = task,
                                    server = taskServer,
                                    shareName = taskShare,
                                    localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                    conflict = conflict,
                                    keepLocal = false
                                ).collect { progress ->
                                    if (progress.error != null) resolveFailed = true
                                    logText = progress.error
                                        ?: progress.statusText
                                    progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                    HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                                }
                                if (!resolveFailed) {
                                    val remain = pendingConflicts.drop(1)
                                    pendingConflicts = remain
                                    if (remain.isEmpty()) {
                                        conflictTask = null
                                        refreshTrigger++
                                    }
                                }
                                HomeSyncState.endOperation(failed = resolveFailed)
                                operatingText = ""
                                } catch (e: Exception) {
                                HomeSyncState.endOperation(failed = true)
                                    operatingText = ""
                                    logText = e.message ?: e.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.conflict_keep_remote)) // 使用远端
                    }
                    TextButton(
                        onClick = {
                        HomeSyncState.scope.launch {
                                try {
HomeSyncState.beginOperation()
                                operatingText = msgOpKeepLocal
                                val (taskServer, taskShare) = serverForTask(task)
                                var resolveFailed = false
                                syncController.resolveConflict(
                                    context = context,
                                    task = task,
                                    server = taskServer,
                                    shareName = taskShare,
                                    localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                    conflict = conflict,
                                    keepLocal = true
                                ).collect { progress ->
                                    if (progress.error != null) resolveFailed = true
                                    logText = progress.error
                                        ?: progress.statusText
                                    progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                    HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                                }
                                if (!resolveFailed) {
                                    val remain = pendingConflicts.drop(1)
                                    pendingConflicts = remain
                                    if (remain.isEmpty()) {
                                        conflictTask = null
                                        refreshTrigger++
                                    }
                                }
                                HomeSyncState.endOperation(failed = resolveFailed)
                                operatingText = ""
                                } catch (e: Exception) {
                                HomeSyncState.endOperation(failed = true)
                                    operatingText = ""
                                    logText = e.message ?: e.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.conflict_keep_local)) // 保留本地
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingConflicts = emptyList()
                        conflictTask = null
                        logText = msgConflictCancel // 稍后处理
                    },
                    enabled = !isOperating
                ) {
                    Text(stringResource(R.string.conflict_cancel))
                }
            }
        )
    }

    // ==================== 远端文件缺失弹窗 ====================
    if (remoteDeletedTask != null && remoteDeletedList.isNotEmpty()) {
        val task = remoteDeletedTask!!
        AlertDialog(
            onDismissRequest = {
                // 操作进行中不允许关闭，避免打断正在执行的同步任务
                if (!isOperating) {
                    remoteDeletedTask = null
                    remoteDeletedList = emptyList()
                    logText = msgCommonCancel
                }
            },
            title = { Text(stringResource(R.string.remote_deleted_dialog_title)) }, // 远端文件不存在
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.remote_deleted_dialog_message), // 以下文件在远端已不存在…
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            remoteDeletedList.take(8).forEach { entry ->
                                Text(
                                    text = entry.relativePath,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (remoteDeletedList.size > 8) {
                                Text(
                                    text = "... 共 ${remoteDeletedList.size} 个文件",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                    HomeSyncState.scope.launch {
                            try {
HomeSyncState.beginOperation()
                            operatingText = msgOpApplyDelete
                            val (taskServer, taskShare) = serverForTask(task)
                            var resolveFailed = false
                            syncController.resolveRemoteDeleted(
                                context = context,
                                task = task,
                                server = taskServer,
                                shareName = taskShare,
                                localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                deletedFiles = remoteDeletedList,
                                applyDelete = true
                            ).collect { progress ->
                                if (progress.error != null) resolveFailed = true
                                logText = progress.error ?: progress.statusText
                                progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                            }
                            if (!resolveFailed) {
                                remoteDeletedTask = null
                                remoteDeletedList = emptyList()
                                refreshTrigger++
                            }
                            HomeSyncState.endOperation(failed = resolveFailed)
                            operatingText = ""
                            } catch (e: Exception) {
                            HomeSyncState.endOperation(failed = true)
                                operatingText = ""
                                logText = e.message ?: e.javaClass.simpleName
                            }
                        }
                    },
                    enabled = !isOperating
                ) {
                    Text(stringResource(R.string.remote_deleted_apply_delete)) // 同步删除（以远端为准）
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                        HomeSyncState.scope.launch {
                                try {
HomeSyncState.beginOperation()
                                operatingText = msgOpRestore
                                val (taskServer, taskShare) = serverForTask(task)
                                var resolveFailed = false
                                syncController.resolveRemoteDeleted(
                                    context = context,
                                    task = task,
                                    server = taskServer,
                                    shareName = taskShare,
                                    localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                    deletedFiles = remoteDeletedList,
                                    applyDelete = false
                                ).collect { progress ->
                                    if (progress.error != null) resolveFailed = true
                                    logText = progress.error ?: progress.statusText
                                    progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                    HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                                }
                                if (!resolveFailed) {
                                    remoteDeletedTask = null
                                    remoteDeletedList = emptyList()
                                    refreshTrigger++
                                }
                                HomeSyncState.endOperation(failed = resolveFailed)
                                operatingText = ""
                                } catch (e: Exception) {
                                HomeSyncState.endOperation(failed = true)
                                    operatingText = ""
                                    logText = e.message ?: e.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.remote_deleted_restore)) // 重新上传（以本地为准）
                    }
                    TextButton(onClick = {
                        remoteDeletedTask = null
                        remoteDeletedList = emptyList()
                        logText = msgCommonCancel
                    }, enabled = !isOperating) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            }
        )
    }

    // ==================== 来源未知的远端文件弹窗 ====================
    if (remoteAddedTask != null && remoteAddedList.isNotEmpty()) {
        val task = remoteAddedTask!!
        AlertDialog(
            onDismissRequest = {
                // 操作进行中不允许关闭，避免打断正在执行的同步任务
                if (!isOperating) {
                    remoteAddedTask = null
                    remoteAddedList = emptyList()
                    logText = msgCommonCancel
                }
            },
            title = { Text(stringResource(R.string.remote_added_dialog_title)) }, // 远端存在未知来源文件
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.remote_added_dialog_message), // 以下文件在远端存在，但不是通过本应用添加的…
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            remoteAddedList.take(8).forEach { entry ->
                                Text(
                                    text = "${entry.relativePath}  (${formatSize(entry.size)})",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (remoteAddedList.size > 8) {
                                Text(
                                    text = "... 共 ${remoteAddedList.size} 个文件",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                Row {
                    // 顺序：同步到本地 → 删除远端文件 → 取消
                    TextButton(
                        onClick = {
                        HomeSyncState.scope.launch {
                                try {
HomeSyncState.beginOperation()
                                operatingText = msgOpSyncToLocal
                                val (taskServer, taskShare) = serverForTask(task)
                                var resolveFailed = false
                                syncController.resolveRemoteAddedOutside(
                                    context = context,
                                    task = task,
                                    server = taskServer,
                                    shareName = taskShare,
                                    localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                    files = remoteAddedList,
                                    action = RemoteAddedAction.SYNC
                                ).collect { progress ->
                                    if (progress.error != null) resolveFailed = true
                                    logText = progress.error ?: progress.statusText
                                    progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                    HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                                }
                                // 失败时保留弹窗，避免下载/写入失败却看起来像已完成而没有提示
                                if (!resolveFailed) {
                                    remoteAddedTask = null
                                    remoteAddedList = emptyList()
                                    refreshTrigger++
                                }
                                HomeSyncState.endOperation(failed = resolveFailed)
                                operatingText = ""
                                } catch (e: Exception) {
                                HomeSyncState.endOperation(failed = true)
                                    operatingText = ""
                                    logText = e.message ?: e.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.remote_added_sync)) // 同步到本地
                    }
                    TextButton(
                        onClick = {
                        HomeSyncState.scope.launch {
                                try {
HomeSyncState.beginOperation()
                                operatingText = msgOpDeleteRemote
                                val (taskServer, taskShare) = serverForTask(task)
                                var resolveFailed = false
                                syncController.resolveRemoteAddedOutside(
                                    context = context,
                                    task = task,
                                    server = taskServer,
                                    shareName = taskShare,
                                    localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri)),
                                    files = remoteAddedList,
                                    action = RemoteAddedAction.DELETE_REMOTE
                                ).collect { progress ->
                                    if (progress.error != null) resolveFailed = true
                                    logText = progress.error ?: progress.statusText
                                    progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                                    HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                                }
                                if (!resolveFailed) {
                                    remoteAddedTask = null
                                    remoteAddedList = emptyList()
                                    refreshTrigger++
                                }
                                HomeSyncState.endOperation(failed = resolveFailed)
                                operatingText = ""
                                } catch (e: Exception) {
                                HomeSyncState.endOperation(failed = true)
                                    operatingText = ""
                                    logText = e.message ?: e.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isOperating
                    ) {
                        Text(
                            text = stringResource(R.string.remote_added_delete), // 删除远端文件
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    remoteAddedTask = null
                    remoteAddedList = emptyList()
                    logText = msgCommonCancel
                }, enabled = !isOperating) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    // ==================== 远端文件被外部修改弹窗 ====================
    //
    // 触发条件：远端磁盘文件的大小与远端 manifest 记录的不一致。
    // 正常同步不会产生这种不一致（App 写完会重写清单），
    // 所以這是「有人绕过 App 改了远端文件」的直接证据。
    //
    // 两个选项都直接复用「以哪边为准的整侧覆盖」（forceRebuild），
    // 与「选择基准版本」弹窗动作一致，避免再写一套合并逻辑。
    val runForceRebuild: (SyncTask, Boolean, (() -> Unit)?) -> Unit = { task, preferLocal, onFinished ->
    HomeSyncState.scope.launch {
            try {
HomeSyncState.beginOperation()
            operatingText = if (preferLocal) msgOpRebuildLocal else msgOpRebuildRemote
            val localDir = AndroidDataPathUtil.toAccessibleFile(File(task.localUri))
            // 以远端为准（恢复场景）允许自动创建本地目录；
            // 以本地为准时必须要求目录已存在，否则会被当作「本地删光了全部文件」而删光远端。
            if (!preferLocal) localDir.mkdirs()
            val (taskServer, taskShare) = serverForTask(task)
            var rebuildFailed = false
            var rebuildCompleted = false
            syncController.forceRebuild(
                context = context,
                task = task,
                server = taskServer,
                shareName = taskShare,
                localDir = localDir,
                preferLocal = preferLocal
            ).collect { progress ->
                logText = progress.error ?: progress.statusText
                progress.statusText.takeIf { it.isNotBlank() }?.let { operatingText = it }
                HomeSyncState.updateProgress(progress.transferredCount, progress.totalCount)
                if (progress.error != null) rebuildFailed = true
                if (progress.isCompleted) rebuildCompleted = true
            }
            rebuildChoiceTask = null
            rebuildIsWipedOut = false
            rebuildIsConcurrent = false
            pendingConcurrentConfirm = null
            refreshTrigger++
            HomeSyncState.endOperation()
            operatingText = ""
            onFinished?.invoke()
            // 结果提示气泡：失败（含未完成）→ 修复失败，成功 → 修复成功
            if (rebuildFailed || !rebuildCompleted) {
                // 失败时关掉“映射任务管理”弹窗，让用户能直接看到主页的【实时同步日志】里的错误信息
                showTaskManageDialog = false
                showFastToast(msgRepairToastFailed)
            } else {
                showFastToast(msgRepairToastSuccess)
            }
            } catch (e: Exception) {
            HomeSyncState.endOperation(failed = true)
                operatingText = ""
                logText = e.message ?: e.javaClass.simpleName
                // 出异常时也要收尾：否则修复弹窗 / 基准选择弹窗会一直开着
                rebuildChoiceTask = null
                rebuildIsWipedOut = false
                rebuildIsConcurrent = false
                pendingConcurrentConfirm = null
                refreshTrigger++
                onFinished?.invoke()
                // 失败时关掉“映射任务管理”弹窗，让用户能直接看到主页的【实时同步日志】里的错误信息
                showTaskManageDialog = false
                showFastToast(msgRepairToastFailed)
            }
        }
    }

    // ==================== 修复本地存档弹窗 ====================
    //
    // 用远端存档整体覆盖本地（等价于 forceRebuild(preferLocal = false)）。
    // 用途：本地存档损坏、但远端是好的，此时「同步」会被判定为「本地有存档需要推送」而不覆盖本地，
    // 只能靠这个入口手动用远端修复。
    if (showRepairLocalDialog && taskForMenu != null) {
        val targetTask = taskForMenu!!
        AlertDialog(
            onDismissRequest = {
                if (!isOperating) {
                    showRepairLocalDialog = false
                    taskForMenu = null
                }
            },
            title = { Text(stringResource(R.string.home_repair_local_title)) }, // 修复本地存档
            text = { Text(stringResource(R.string.home_repair_local_message, targetTask.id)) }, // 将使用远端存档整体覆盖本地存档【xxx】，本地改动会丢失...
            confirmButton = {
                TextButton(
                    onClick = {
                        // 不关闭本弹窗：二次确认弹窗叠在上面显示，避免两个弹窗一关一开造成闪烁
                        showRepairLocalConfirm = true
                    },
                    enabled = !isOperating
                ) {
                    Text(stringResource(R.string.home_repair_local_confirm), color = MaterialTheme.colorScheme.error) // 确定修复
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRepairLocalDialog = false
                    taskForMenu = null
                }, enabled = !isOperating) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // 修复本地存档：二次确认
    if (showRepairLocalConfirm && taskForMenu != null) {
        AlertDialog(
            onDismissRequest = {
                // 取消后回到第一个「修复本地存档」弹窗（与「并发修改」的二次确认一致）
                if (!isOperating) {
                    showRepairLocalConfirm = false
                }
            },
            title = { Text(stringResource(R.string.home_repair_local_confirm_title)) }, // 确认修复本地存档？
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.home_repair_local_confirm_message)) // 本地存档将被远端完全覆盖…
                    // 操作进行中在弹窗内显示进度（不允许关闭，和「基准选择」弹窗一致）
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val task = taskForMenu
                        if (task != null && !isOperating) {
                            // 点确定后弹窗保持打开，等重建完成（onFinished）再关闭
                            runForceRebuild(task, false) {
                                showRepairLocalConfirm = false
                                showRepairLocalDialog = false
                                taskForMenu = null
                            }
                        }
                    },
                    enabled = !isOperating
                ) {
                    Text(
                        text = stringResource(R.string.home_repair_local_confirm_ok), // 确定修复
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    // 取消后回到第一个「修复本地存档」弹窗
                    showRepairLocalConfirm = false
                }, enabled = !isOperating) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    if (remoteModifiedTask != null && remoteModifiedList.isNotEmpty()) {
        val task = remoteModifiedTask!!
        AlertDialog(
            onDismissRequest = {
                if (!isOperating) {
                    remoteModifiedTask = null
                    remoteModifiedList = emptyList()
                    logText = msgCommonCancel
                }
            },
            title = { Text(stringResource(R.string.remote_modified_dialog_title)) }, // 远端文件被外部修改
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.remote_modified_dialog_message), // 以下文件在远端的大小与同步清单记录不一致…
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            remoteModifiedList.take(8).forEach { entry ->
                                Text(
                                    text = entry.relativePath,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (remoteModifiedList.size > 8) {
                                Text(
                                    text = "... 共 ${remoteModifiedList.size} 个文件",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                Row {
                    // 使用远端版本：以远端为准，整体覆盖本地
                    TextButton(
                        onClick = {
                            remoteModifiedTask = null
                            remoteModifiedList = emptyList()
                            runForceRebuild(task, false, null)
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.remote_modified_use_remote)) // 使用远端版本
                    }
                    // 使用本地版本：以本地为准，整体覆盖远端
                    TextButton(
                        onClick = {
                            remoteModifiedTask = null
                            remoteModifiedList = emptyList()
                            runForceRebuild(task, true, null)
                        },
                        enabled = !isOperating
                    ) {
                        Text(stringResource(R.string.remote_modified_use_local)) // 使用本地版本
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    remoteModifiedTask = null
                    remoteModifiedList = emptyList()
                    logText = msgCommonCancel
                }, enabled = !isOperating) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // ==================== 基准选择弹窗（base 丢失 / 远端被清空 / 并发修改） ====================
    //
    // 复用上面的 runForceRebuild，不再重复一份 forceRebuild 调用。
    val doRebuild: (Boolean) -> Unit = { preferLocal ->
        rebuildChoiceTask?.let { task -> runForceRebuild(task, preferLocal, null) }
    }

    if (rebuildChoiceTask != null) {
        AlertDialog(
            onDismissRequest = {
                // 操作进行中不允许关闭，避免打断正在执行的同步任务
                if (!isOperating) {
                    rebuildChoiceTask = null
                    logText = msgCommonCancel
                }
            },
            title = {
                Text(
                    when {
                        rebuildIsWipedOut -> stringResource(R.string.rebuild_wiped_title) // 远端存档已被清空
                        rebuildIsConcurrent -> stringResource(R.string.concurrent_dialog_title) // 本地与远端都有改动
                        else -> stringResource(R.string.rebuild_dialog_title) // 选择基准版本
                    }
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        when {
                            rebuildIsWipedOut -> stringResource(R.string.rebuild_wiped_message) // 远端目录中已没有任何文件与清单…
                            rebuildIsConcurrent -> stringResource(R.string.concurrent_dialog_message) // 两边都相对上次同步做过修改…
                            else -> stringResource(R.string.rebuild_dialog_message) // 本地与远端都有存档，但缺少同步基准…
                        }
                    )
                    OperatingProgress(visible = isOperating, text = operatingText, done = operatingDone, total = operatingTotal)
                }
            },
            confirmButton = {
                Row {
                    // 远端被清空时，远端没有任何文件，「以远端为准」等价于清空本地，因此不提供该选项
                    if (!rebuildIsWipedOut) {
                        TextButton(
                            onClick = {
                                // 并发修改场景：整体覆盖风险高，先弹二次确认
                                if (rebuildIsConcurrent) {
                                    pendingConcurrentConfirm = false
                                    return@TextButton
                                }
                                doRebuild(false)
                            },
                            enabled = !isOperating
                        ) {
                            Text(stringResource(R.string.rebuild_use_remote)) // 以远端为准（覆盖本地）
                        }
                    }
                    TextButton(
                        onClick = {
                            // 并发修改场景：整体覆盖风险高，先弹二次确认
                            if (rebuildIsConcurrent) {
                                pendingConcurrentConfirm = true
                                return@TextButton
                            }
                            // doRebuild 是函数类型，只能用位置参数
                            doRebuild(true)
                        },
                        enabled = !isOperating
                    ) {
                        Text(
                            if (rebuildIsWipedOut) {
                                stringResource(R.string.rebuild_wiped_push) // 以本地为准，重新上传到远端
                            } else {
                                stringResource(R.string.rebuild_use_local) // 以本地为准（覆盖远端）
                            }
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    rebuildChoiceTask = null
                    rebuildIsWipedOut = false
                    rebuildIsConcurrent = false
                    logText = msgCommonCancel
                }, enabled = !isOperating) {
                    Text(
                        if (rebuildIsWipedOut) {
                            stringResource(R.string.rebuild_wiped_cancel) // 暂不处理
                        } else {
                            stringResource(R.string.common_cancel)
                        }
                    )
                }
            }
        )
    }

    // ==================== 整体覆盖二次确认 ====================
    //
    // 只在「本地与远端都有改动」（并发修改）时弹出：
    // 这种覆盖会把一边的改动整体丢弃且不可撤销，必须再确认一次。
    // 「远端被清空」等其它基准选择场景不走这里。
    pendingConcurrentConfirm?.let { preferLocal ->
        AlertDialog(
            onDismissRequest = {
                if (!isOperating) pendingConcurrentConfirm = null
            },
            title = { Text(stringResource(R.string.concurrent_confirm_title)) }, // 确认覆盖？
            text = {
                Text(
                    if (preferLocal) {
                        stringResource(R.string.concurrent_confirm_use_local) // 将以【本地】为准，远端存档会被本地内容整体覆盖…
                    } else {
                        stringResource(R.string.concurrent_confirm_use_remote) // 将以【远端】为准，本地存档会被远端内容整体覆盖…
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConcurrentConfirm = null
                        doRebuild(preferLocal)
                    },
                    enabled = !isOperating
                ) {
                    Text(
                        text = stringResource(R.string.concurrent_confirm_ok), // 确定覆盖
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingConcurrentConfirm = null },
                    enabled = !isOperating
                ) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }
}

/** 格式化文件大小，用于冲突弹窗展示 */
private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    return if (kb < 1024) {
        String.format(Locale.US, "%.1f KB", kb)
    } else {
        String.format(Locale.US, "%.2f MB", kb / 1024.0)
    }
}

/** 格式化时间，用于冲突弹窗展示 */
private fun formatTime(millis: Long): String {
    if (millis <= 0) return "-"
    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    return fmt.format(Date(millis))
}

/**
 * 弹窗内的「正在执行」进度提示。
 *
 * 用户点了「保留本地 / 使用远端 / 覆盖」这类按钮后，实际操作可能要持续数秒到数十秒
 * （下载或上传整个存档目录）。此前弹窗会立即关闭、按钮恢复，界面上没有任何进行中的迹象，
 * 用户无法判断是在正常工作还是已经卡死。
 *
 * [done] / [total] 已知时（total > 0）显示真实进度；未知时退回不确定动画。
 * 文字里的「(x/y)」由各操作的 statusText 自带，这里不再重复拼。
 */
@Composable
private fun OperatingProgress(
    visible: Boolean,
    text: String,
    done: Int = 0,
    total: Int = 0
) {
    if (!visible) return
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        if (total > 0) {
            LinearProgressIndicator(
                progress = { (done.coerceIn(0, total)).toFloat() / total.toFloat() },
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
