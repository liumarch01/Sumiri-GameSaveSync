package com.sumiri.gss.ui

import android.app.Activity
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.sync.SyncController
import com.sumiri.gss.ui.theme.GameSSTheme
import com.sumiri.gss.util.MappingConflict
import com.sumiri.gss.util.TaskMappingReference
import com.sumiri.gss.util.TaskMappingValidator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    modifier: Modifier = Modifier,
    onThemeModeChanged: (String) -> Unit = {}
) {
    val baseContext = LocalContext.current
    val prefsManager = remember { PreferencesManager(baseContext) }
    fun showFastToast(message: String) {
        Toast.makeText(baseContext, message, Toast.LENGTH_SHORT).show()
    }
    fun mappingReferenceOf(task: SyncTask, protocol: ProtocolType): TaskMappingReference =
        task.mappingReference(protocol) {
            val (server, share) = prefsManager.loadServerFor(protocol)
            server to share
        }

    // 语言切换依赖 Activity 重建 + AppCompatDelegate.setApplicationLocales，
    // stringResource 会自动跟随新 Locale，无需手动创建本地化 Context
    var currentLanguage by remember { mutableStateOf(prefsManager.getAppLanguage()) }

    // 用于映射改名时迁移 base 快照文件
    val renameSyncController = remember { SyncController() }

    // 系统返回手势/按键拦截逻辑
    var selectedTab by remember { mutableIntStateOf(0) } // 0: 主页, 1: 文件管理, 2: 设置

    BackHandler(enabled = selectedTab == 0) {
        (baseContext as? Activity)?.moveTaskToBack(true)
    }

    BackHandler(enabled = selectedTab == 2) {
        selectedTab = 0
    }

    // 主题控制
    var themeMode by remember { mutableStateOf(prefsManager.getThemeMode()) }
    val isDarkTheme = when (themeMode) {
        "LIGHT" -> false
        "DARK" -> true
        else -> isSystemInDarkTheme()
    }

    // 文件管理页直接跟随「设置里选择的协议」，不单独提供切换入口。
    // settingsProtocolVersion 用于在设置页切换协议后触发重新读取。
    var settingsProtocolVersion by remember { mutableIntStateOf(0) }
    val browsingProtocol = remember(settingsProtocolVersion) {
        if (prefsManager.getProtocol() == "WEBDAV") ProtocolType.WEBDAV else ProtocolType.SMB
    }

    // 按 browsingProtocol 加载对应的服务器配置，SMB 与 WebDAV 各自独立
    val (loadedServer, loadedShare) = remember(browsingProtocol) {
        prefsManager.loadServerFor(browsingProtocol)
    }
    var currentServer by remember(browsingProtocol) { mutableStateOf(loadedServer) }
    var shareName by remember(browsingProtocol) { mutableStateOf(loadedShare) }
    val msgDuplicateTaskName = stringResource(R.string.home_rename_task_duplicate) // 已存在重名任务
    val msgDuplicateTaskPath = stringResource(R.string.home_rename_task_duplicate_path) // 已存在相同任务

    // 加载隐藏文件显示设置
    var showHiddenFiles by remember { mutableStateOf(prefsManager.getShowHiddenFiles()) }

    // 是否使用独立的【推送】【同步】按钮（false = 主页显示「智能同步」）
    var useExplicitActionButtons by remember { mutableStateOf(prefsManager.getUseExplicitActionButtons()) }
    var webdavConcurrentTransfer by remember { mutableStateOf(prefsManager.getWebdavConcurrentTransfer()) }
    var webdavConcurrentLimit by remember { mutableStateOf(prefsManager.getWebdavConcurrentLimit()) }

    // 加载 Task ID 任务映射列表与当前激活 ID（取消默认规则，未添加时为空列表）
    val defaultLocalPath = remember { Environment.getExternalStorageDirectory().absolutePath }
    var taskList by remember { mutableStateOf(prefsManager.loadTaskList(defaultLocalPath)) }
    var activeTaskId by remember { mutableStateOf(prefsManager.getActiveTaskId()) }

    var showResetDialog by remember { mutableStateOf(false) }
    var showCreateTaskDialogInTab1 by remember { mutableStateOf(false) }

    // 文件管理页的状态提升（保证切换到其他 Tab 再回来时，路径不丢失）
    var fmActivePane by remember { mutableIntStateOf(0) }
    var fmCurrentLocalDir by remember { mutableStateOf(Environment.getExternalStorageDirectory()) }
    var fmCurrentRemotePath by remember { mutableStateOf("") }

    GameSSTheme(darkTheme = isDarkTheme) {
        Scaffold(
            topBar = {
                // 顶栏底色与底部 Tab 栏保持一致，都用 surfaceContainer，
                // 形成「上下两个栏同色、中间的页面内容区另色」的结构。
                // 若不给 colors，TopAppBar 会回退到 surface，与主页的任务卡片撞色。
                Column {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            titleContentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        title = {
                            // 顶栏用 title_*，与底栏 Tab 的 tab_* 分开，可各自独立改名。
                            //
                            // LineBreak(strategy = Balanced, strictness = Normal, wordBreak = Phrase)：
                            // 只允许在单词边界换行，禁止把单词从中间劈开。
                            // 否则英文标题（File Manager and Mapping）会在 "Mapping" 的音节边界断开，
                            // 两个半截单词各自占一行。加上该配置后会优先在 & 或空格处换行。
                            Text(
                                text = when (selectedTab) {
                                    0 -> stringResource(R.string.title_home)
                                    1 -> stringResource(R.string.title_file_manager)
                                    else -> stringResource(R.string.title_settings)
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.merge(
                                    TextStyle(
                                        lineBreak = LineBreak(
                                            strategy = LineBreak.Strategy.Balanced,
                                            strictness = LineBreak.Strictness.Normal,
                                            wordBreak = LineBreak.WordBreak.Phrase
                                        )
                                    )
                                )
                            )
                        },
                        actions = {
                            if (selectedTab == 1) {
                                TextButton(onClick = { showCreateTaskDialogInTab1 = true }) {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = stringResource(R.string.main_action_add_mapping) // 添加映射
                                    )
                                    Text(stringResource(R.string.main_action_add_mapping)) // 添加映射
                                }
                            } else if (selectedTab == 2) {
                                TextButton(onClick = { showResetDialog = true }) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = stringResource(R.string.main_action_reset), // 重置
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                    Text(stringResource(R.string.main_action_reset), color = MaterialTheme.colorScheme.error) // 重置
                                }
                            }
                        }
                    )
                    // 标题栏下边缘的分割线：颜色很淡，只用于和内容区划开
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.08f)
                    )
                }
            },
            bottomBar = {
                // 与顶部标题栏同色（surfaceContainer），两者始终一致
                Column {
                    // Tab 栏上边缘的分割线：与标题栏的分割线对称
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.08f)
                    )
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        // 选中指示器背景：用已有的次色（secondary），与主题配色一致
                        val navItemColors = NavigationBarItemDefaults.colors(
                            indicatorColor = MaterialTheme.colorScheme.secondary,
                            // 选中文字跟图标同色（onSurface），否则会和指示器底色撞色看不清
                            selectedIconColor = MaterialTheme.colorScheme.onSurface,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = { Icon(Icons.Default.Home, contentDescription = null) },
                            label = { Text(stringResource(R.string.tab_home)) },
                            colors = navItemColors
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = { Icon(Icons.Default.Folder, contentDescription = null) },
                            label = { Text(stringResource(R.string.tab_file_manager)) },
                            colors = navItemColors
                        )
                        NavigationBarItem(
                            selected = selectedTab == 2,
                            onClick = { selectedTab = 2 },
                            icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                            label = { Text(stringResource(R.string.tab_settings)) },
                            colors = navItemColors
                        )
                    }
                }
            },
            modifier = modifier
        ) { innerPadding ->
            when (selectedTab) {
                0 -> HomeScreen(
                    taskList = taskList,
                    activeTaskId = activeTaskId,
                    useExplicitActionButtons = useExplicitActionButtons,
                    webdavConcurrentTransfer = webdavConcurrentTransfer,
                    webdavConcurrentLimit = webdavConcurrentLimit,
                    onActiveTaskSelected = { newTaskId ->
                        activeTaskId = newTaskId
                        prefsManager.saveActiveTaskId(newTaskId)
                    },
                    onTaskDeleted = { taskToDelete ->
                        // 只删掉「协议 + 任务名」都匹配的那一项
                        val updated = taskList.filter {
                            !(it.id == taskToDelete.id && it.protocol == taskToDelete.protocol)
                        }
                        taskList = updated
                        prefsManager.saveTaskList(updated)
                        if (activeTaskId == taskUniqueKey(taskToDelete)) {
                            val nextId = updated.firstOrNull()?.let { taskUniqueKey(it) } ?: ""
                            activeTaskId = nextId
                            prefsManager.saveActiveTaskId(nextId)
                        }
                    },
                    onTaskRenamed = { targetTask, newTaskId ->
                        val conflict = synchronized(renameSyncController) {
                            val newId = newTaskId.trim()
                            val protocol = targetTask.protocol ?: ProtocolType.SMB
                            val original = mappingReferenceOf(targetTask, protocol)
                            val existing = prefsManager.peekTaskList(defaultLocalPath)
                                .map { mappingReferenceOf(it, protocol) }
                            val conflict = TaskMappingValidator.checkRename(
                                existing, original, newId, original.serverAddress, original.shareName
                            )
                            if (conflict == null && newId.isNotBlank()) {
                                val updated = prefsManager.renameTask(targetTask, newId)
                                // 确认能够保存任务，才迁移快照；拒绝时不移动或删除旧 name 的基准。
                                renameSyncController.renameBaseManifest(
                                    context = baseContext,
                                    oldTaskId = targetTask.id,
                                    newTaskId = newId,
                                    protocol = protocol
                                )
                                taskList = updated
                                if (activeTaskId == taskUniqueKey(targetTask)) {
                                    activeTaskId = taskUniqueKey(targetTask.copy(id = newId))
                                    prefsManager.saveActiveTaskId(activeTaskId)
                                }
                            }
                            conflict
                        }
                        if (conflict != null) {
                            showFastToast(
                                if (conflict == MappingConflict.DUPLICATE_NAME) msgDuplicateTaskName
                                else msgDuplicateTaskPath
                            )
                        }
                    },
                    modifier = Modifier.padding(innerPadding)
                )
                1 -> {
                    val activeTask = taskList.find { taskUniqueKey(it) == activeTaskId }
                        ?: taskList.firstOrNull()
                        ?: SyncTask(
                            id = "new-task",
                            displayName = "new-task", // 仅占位，创建映射后会被用户输入的实际任务名替换
                            localUri = defaultLocalPath,
                            serverId = currentServer.id,
                            remotePath = "GameSS",
                            protocol = browsingProtocol
                        )
                    FileManagerScreen(
                        server = currentServer,
                        shareName = shareName,
                        currentTask = activeTask,
                        showHiddenFiles = showHiddenFiles,
                        showCreateTaskDialog = showCreateTaskDialogInTab1,
                        activePane = fmActivePane,
                        onActivePaneChange = { fmActivePane = it },
                        currentLocalDir = fmCurrentLocalDir,
                        onLocalDirChange = { fmCurrentLocalDir = it },
                        currentRemotePath = fmCurrentRemotePath,
                        onRemotePathChange = { fmCurrentRemotePath = it },
                        onTaskCreated = { newTask ->
                            val candidate = newTask.copy(id = newTask.id.trim(), displayName = newTask.id.trim())
                            val protocol = candidate.protocol ?: ProtocolType.SMB
                            val current = prefsManager.peekTaskList(defaultLocalPath)
                            val conflict = if (candidate.id.isBlank()) MappingConflict.DUPLICATE_NAME else
                                TaskMappingValidator.checkNew(
                                    current.map { mappingReferenceOf(it, protocol) },
                                    mappingReferenceOf(candidate, protocol)
                                )
                            if (conflict != null) {
                                showFastToast(
                                    if (conflict == MappingConflict.DUPLICATE_NAME) msgDuplicateTaskName
                                    else msgDuplicateTaskPath
                                )
                                return@FileManagerScreen
                            }
                            // 唯一键是「协议 + 任务名」：允许同名任务分别属于 SMB 与 WebDAV
                            val updated = current + candidate
                            taskList = updated
                            activeTaskId = taskUniqueKey(candidate)
                            prefsManager.saveTaskList(updated)
                            prefsManager.saveActiveTaskId(activeTaskId)
                            showCreateTaskDialogInTab1 = false
                            selectedTab = 0
                        },
                        onDismissCreateTaskDialog = {
                            showCreateTaskDialogInTab1 = false
                        },
                        onNavigateToHome = {
                            selectedTab = 0
                        },
                        modifier = Modifier.padding(innerPadding)
                    )
                }
                else -> SettingsScreen(
                    server = currentServer,
                    showHiddenFiles = showHiddenFiles,
                    themeMode = themeMode,
                    useExplicitActionButtons = useExplicitActionButtons,
                    webdavConcurrentTransfer = webdavConcurrentTransfer,
                    webdavConcurrentLimit = webdavConcurrentLimit,
                    onUseExplicitActionButtonsChanged = { useExplicit ->
                        useExplicitActionButtons = useExplicit
                        prefsManager.setUseExplicitActionButtons(useExplicit)
                    },
                    onWebdavConcurrentTransferChanged = { concurrent ->
                        webdavConcurrentTransfer = concurrent
                        prefsManager.setWebdavConcurrentTransfer(concurrent)
                    },
                    onWebdavConcurrentLimitChanged = { limit ->
                        webdavConcurrentLimit = limit
                        prefsManager.setWebdavConcurrentLimit(limit)
                    },
                    onServerChanged = { newServer, newShare ->
                        currentServer = newServer
                        shareName = newShare
                        prefsManager.saveServer(newServer, newShare)
                    },
                    onShowHiddenFilesChanged = { show ->
                        showHiddenFiles = show
                        prefsManager.setShowHiddenFiles(show)
                    },
                    onThemeModeChanged = { mode ->
                        themeMode = mode
                        prefsManager.setThemeMode(mode)
                        onThemeModeChanged(mode)
                    },
                    onLanguageChanged = { newLang ->
                        currentLanguage = newLang
                        prefsManager.setAppLanguage(newLang)
                        val localeList = when (newLang) {
                            "EN" -> LocaleListCompat.forLanguageTags("en")
                            "JA" -> LocaleListCompat.forLanguageTags("ja")
                            "ZH" -> LocaleListCompat.forLanguageTags("zh-CN")
                            else -> LocaleListCompat.getEmptyLocaleList()
                        }
                        AppCompatDelegate.setApplicationLocales(localeList)
                    },
                    onProtocolChanged = {
                        // 设置里切换协议后，文件管理页需要跟着换到对应协议的存储
                        settingsProtocolVersion++
                        // 两个协议的目录结构不互通，重置远端浏览路径
                        fmCurrentRemotePath = ""
                    },
                    modifier = Modifier.padding(innerPadding)
                )
            }
        }

        // 重置配置弹窗：必须放在 GameSSTheme 的作用域内，
        // 否则拿不到主题配色，会回退成 Material 默认的紫色。
        if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.main_dialog_reset_config_title)) }, // 重置配置
            text = { Text(stringResource(R.string.main_dialog_reset_config_message)) }, // 确定要清除保存的所有服务器与 Task ID 映射配置吗？此操作无法撤销！
            confirmButton = {
                TextButton(
                    onClick = {
                        prefsManager.clearAll()
                        taskList = prefsManager.loadTaskList(defaultLocalPath)
                        activeTaskId = prefsManager.getActiveTaskId()
                        val (resetAddress, resetShare) = prefsManager.loadServerFor(browsingProtocol)
                        currentServer = resetAddress
                        shareName = resetShare
                        showHiddenFiles = prefsManager.getShowHiddenFiles()
                        webdavConcurrentTransfer = prefsManager.getWebdavConcurrentTransfer()
                        webdavConcurrentLimit = prefsManager.getWebdavConcurrentLimit()
                        themeMode = prefsManager.getThemeMode()
                        currentLanguage = prefsManager.getAppLanguage()
                        showResetDialog = false
                    }
                ) {
                    Text(stringResource(R.string.main_dialog_reset_confirm), color = MaterialTheme.colorScheme.error) // 确定重置
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }
    }
}

/**
 * 映射任务的全局唯一键：「协议:任务名」。
 *
 * 允许同一任务名同时存在于 SMB 与 WebDAV 两套存储中，两者互不覆盖。
 */
fun taskUniqueKey(task: SyncTask): String {
    @Suppress("USELESS_ELVIS")
    val proto = (task.protocol ?: ProtocolType.SMB).name
    return "$proto:${task.id}"
}

private fun SyncTask.mappingReference(
    protocol: ProtocolType,
    peers: () -> Pair<RemoteServer, String>
): TaskMappingReference {
    val (server, shareName) = peers()
    return TaskMappingReference(
        protocol = protocol,
        id = id,
        localUri = localUri,
        remotePath = remotePath,
        serverId = serverId ?: server.id,
        serverAddress = server.baseUrl.trim(),
        shareName = if (protocol == ProtocolType.WEBDAV) "" else shareName.trim().removePrefix("\\\\").substringBefore('/')
    )
}
