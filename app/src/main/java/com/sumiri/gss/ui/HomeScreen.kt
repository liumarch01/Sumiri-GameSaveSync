package com.sumiri.gss.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sumiri.gss.R
import com.sumiri.gss.data.local.LocalFileEngine
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.SmbStorageClient
import com.sumiri.gss.sync.DiffEngine
import com.sumiri.gss.sync.SyncController
import kotlinx.coroutines.launch
import java.io.File

const val TASK_SYNC_ALL_ID = "SYNC_ALL"

/** 自动检测结果状态，用于决定提示卡片上的图标 */
private enum class AutoCheckState { NONE, ERROR, SYNCED, INFO }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    server: RemoteServer,
    shareName: String,
    taskList: List<SyncTask>,
    activeTaskId: String,
    onActiveTaskSelected: (String) -> Unit,
    onTaskDeleted: (SyncTask) -> Unit,
    onTaskRenamed: (SyncTask, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current // 仅用于传给 SyncController / SMB 客户端，不在此读取字符串资源
    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var isOperating by remember { mutableStateOf(false) }
    // stringResource 必须在 remember 的 lambda 之外调用（lambda 不是 @Composable 上下文）
    val initialLogText = stringResource(R.string.log_ready) // 准备就绪。可在【文件管理&映射】中添加更多游戏存档映射。
    var logText by remember { mutableStateOf(initialLogText) }
    var showTaskManageDialog by remember { mutableStateOf(false) }

    // 长按绑定的 Task 菜单项目
    var taskForMenu by remember { mutableStateOf<SyncTask?>(null) }
    var showRenameTaskDialog by remember { mutableStateOf(false) }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    // 自动检测与手动刷新 trigger
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var autoCheckTip by remember { mutableStateOf<String?>(null) }
    // 检测状态：用于选择状态图标（不再依赖提示文案内容判断）
    var autoCheckState by remember { mutableStateOf(AutoCheckState.NONE) }
    var isSmbAvailable by remember { mutableStateOf(false) }
    var isCheckingDiff by remember { mutableStateOf(false) }

    val smbClient = remember { SmbStorageClient() }
    val syncController = remember { SyncController(smbClient) }

    val isSyncAllMode = activeTaskId == TASK_SYNC_ALL_ID
    val currentTask = remember(taskList, activeTaskId) {
        taskList.find { it.id == activeTaskId } ?: taskList.firstOrNull()
    }

    // 在 Composable 作用域内提前解析字符串资源。
    // 协程（LaunchedEffect）内不允许调用 stringResource（@Composable），
    // 也不应在协程内通过 LocalContext 取资源值（会触发 lint: Querying resource values using LocalContext.current）。
    val msgNoRules = stringResource(R.string.tip_no_rules)                       // 当前无任何规则，请先在‘文件管理’中添加映射
    val msgNoIp = stringResource(R.string.tip_no_ip)                             // 请先在【设置】中配置 Windows 电脑 IP 地址
    val msgTestingConn = stringResource(R.string.tip_testing_conn)               // 正在测试远端存储连通性...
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

    // 后台连通性预检与 3-Way 变动检测
    LaunchedEffect(currentTask, taskList, server, shareName, isSyncAllMode, refreshTrigger) {
        if (taskList.isEmpty()) {
            autoCheckTip = msgNoRules
            autoCheckState = AutoCheckState.INFO
            isSmbAvailable = false
            return@LaunchedEffect
        }

        if (server.baseUrl.isBlank()) {
            autoCheckTip = msgNoIp
            autoCheckState = AutoCheckState.INFO
            isSmbAvailable = false
            return@LaunchedEffect
        }

        isCheckingDiff = true
        autoCheckTip = msgTestingConn
        autoCheckState = AutoCheckState.INFO

        val testRes = smbClient.testConnection(server, shareName)
        if (testRes.isFailure || !testRes.getOrDefault(false)) {
            val errReason = testRes.exceptionOrNull()?.message ?: msgUnknownReason
            autoCheckTip = msgConnFailedFmt.format(errReason)
            autoCheckState = AutoCheckState.ERROR
            isSmbAvailable = false
            isCheckingDiff = false
            return@LaunchedEffect
        }

        isSmbAvailable = true

        if (currentTask != null || isSyncAllMode) {
            val tasksToCheck = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
            var totalRemoteChanges = 0
            var totalLocalChanges = 0

            for (taskItem in tasksToCheck) {
                val localDir = File(taskItem.localUri)
                val baseManifest = syncController.loadBaseManifest(context, taskItem.id)
                val localManifest = LocalFileEngine.generateManifest(taskItem.id, localDir)
                val remoteManifest = smbClient.readManifest(server, shareName, taskItem.remotePath).getOrNull()
                val diff3Way = DiffEngine.compare3Way(baseManifest, localManifest, remoteManifest)

                totalRemoteChanges += diff3Way.pullDownload.size + diff3Way.pullDeleteLocal.size
                totalLocalChanges += diff3Way.pushUpload.size + diff3Way.pushDeleteRemote.size
            }

            val hasRemoteChanges = totalRemoteChanges > 0
            val hasLocalChanges = totalLocalChanges > 0

            autoCheckTip = when {
                hasRemoteChanges && hasLocalChanges -> msgBothChanged
                hasRemoteChanges -> msgRemoteChangedFmt.format(totalRemoteChanges)
                hasLocalChanges -> msgLocalChangedFmt.format(totalLocalChanges)
                else -> msgFullySynced
            }
            autoCheckState = when {
                hasRemoteChanges || hasLocalChanges -> AutoCheckState.INFO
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
        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showTaskManageDialog = true },
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_current_task_label), // 当前任务 (点击管理/切换)
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (taskList.isEmpty()) {
                        Text(stringResource(R.string.home_no_rules_title), style = MaterialTheme.typography.titleLarge) // 当前无任何映射规则
                        Text(stringResource(R.string.home_no_rules_hint), style = MaterialTheme.typography.bodySmall) // 请先在【文件管理&映射】中添加规则
                    } else if (isSyncAllMode) {
                        Text(
                            text = stringResource(R.string.home_all_tasks_title, taskList.size), // 所有任务 (%1$d 个)
                            style = MaterialTheme.typography.titleLarge
                        )
                    } else if (currentTask != null) {
                        Text(
                            text = stringResource(R.string.home_task_name_prefix) + currentTask.id, // 任务名称: 
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.home_task_local_prefix) + currentTask.localUri, // 本地目录: 
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(R.string.home_task_remote_prefix) + // 远端目录: 
                                "${server.baseUrl}/$shareName/${currentTask.remotePath}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Icon(
                    Icons.AutoMirrored.Filled.List,
                    contentDescription = stringResource(R.string.home_switch_task), // 切换任务
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }

        // 自动检测与刷新卡片
        autoCheckTip?.let { tipText ->
            val isError = taskList.isEmpty() || (!isSmbAvailable && server.baseUrl.isNotBlank())
            Surface(
                color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
                        enabled = !isCheckingDiff && taskList.isNotEmpty()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.home_refresh_status) // 重新检测状态
                        )
                    }
                }
            }
        }

        // 推送与同步按钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(
                onClick = {
                    coroutineScope.launch {
                        isOperating = true
                        val tasksToSync = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
                        for ((index, taskItem) in tasksToSync.withIndex()) {
                            val targetLocalDir = File(taskItem.localUri)
                            targetLocalDir.mkdirs()
                            logText = msgPushProgressFmt.format(index + 1, tasksToSync.size, taskItem.id) // 正在推送 (%1$d/%2$d): Task %3$s...
                            syncController.pushToSmb(context, taskItem, server, shareName, targetLocalDir).collect { progress ->
                                logText = progress.error?.let {
                                    msgPushFailedFmt.format(taskItem.id, it) // 任务 %1$s 推送失败: %2$s
                                } ?: progress.statusText
                            }
                        }
                        refreshTrigger++
                        isOperating = false
                    }
                },
                enabled = !isOperating && isSmbAvailable && taskList.isNotEmpty(),
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
            ) {
                Icon(Icons.Default.CloudUpload, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.btn_push))
            }

            Button(
                onClick = {
                    coroutineScope.launch {
                        isOperating = true
                        val tasksToSync = if (isSyncAllMode) taskList else listOfNotNull(currentTask)
                        for ((index, taskItem) in tasksToSync.withIndex()) {
                            val targetLocalDir = File(taskItem.localUri)
                            targetLocalDir.mkdirs()
                            logText = msgPullProgressFmt.format(index + 1, tasksToSync.size, taskItem.id) // 正在拉取 (%1$d/%2$d): Task %3$s...
                            syncController.pullFromSmb(context, taskItem, server, shareName, targetLocalDir).collect { progress ->
                                logText = progress.error?.let {
                                    msgPullFailedFmt.format(taskItem.id, it) // 任务 %1$s 同步失败: %2$s
                                } ?: progress.statusText
                            }
                        }
                        refreshTrigger++
                        isOperating = false
                    }
                },
                enabled = !isOperating && isSmbAvailable && taskList.isNotEmpty(),
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
            ) {
                Icon(Icons.Default.CloudDownload, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.btn_sync))
            }
        }

        Text(stringResource(R.string.home_sync_log_title), style = MaterialTheme.typography.titleMedium) // 同步实时日志

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.medium
        ) {
            Box(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = logText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }

    // 任务管理与选择弹窗
    if (showTaskManageDialog) {
        AlertDialog(
            onDismissRequest = { showTaskManageDialog = false },
            title = { Text(stringResource(R.string.home_task_manage_title)) }, // 映射任务管理
            text = {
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
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 全选所有任务
                        Surface(
                            color = if (isSyncAllMode) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onActiveTaskSelected(TASK_SYNC_ALL_ID)
                                    showTaskManageDialog = false
                                }
                        ) {
                            Text(
                                text = stringResource(R.string.home_task_select_all, taskList.size), // 全选所有任务 (%1$d 个)
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }

                        HorizontalDivider()

                        taskList.forEach { task ->
                            val isSelected = !isSyncAllMode && task.id == currentTask?.id
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Surface(
                                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                    shape = MaterialTheme.shapes.small,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                onActiveTaskSelected(task.id)
                                                showTaskManageDialog = false
                                            },
                                            onLongClick = {
                                                taskForMenu = task
                                            }
                                        )
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        Text(
                                            text = stringResource(R.string.home_task_rule_name_prefix) + task.id, // 规则名称: 
                                            style = MaterialTheme.typography.titleSmall
                                        )
                                        Text(
                                            text = stringResource(R.string.home_task_local_prefix_short) + task.localUri, // 本地: 
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Text(
                                            text = stringResource(R.string.home_task_remote_prefix_short) + task.remotePath, // 远端: 
                                            style = MaterialTheme.typography.bodySmall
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
                                        expanded = (taskForMenu?.id == task.id),
                                        onDismissRequest = { taskForMenu = null }
                                    ) {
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
            },
            confirmButton = {
                TextButton(onClick = { showTaskManageDialog = false }) {
                    Text(stringResource(R.string.common_close)) // 关闭
                }
            }
        )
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
                            onTaskRenamed(targetTask, newTaskIdInput.trim())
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
}
