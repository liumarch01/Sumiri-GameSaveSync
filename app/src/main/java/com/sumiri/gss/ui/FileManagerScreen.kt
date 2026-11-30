package com.sumiri.gss.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.sumiri.gss.R
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.util.FileOpener
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    server: RemoteServer,
    shareName: String,
    currentTask: SyncTask,
    showHiddenFiles: Boolean,
    showCreateTaskDialog: Boolean,
    currentLocalDir: File,
    onLocalDirChange: (File) -> Unit,
    currentRemotePath: String,
    onRemotePathChange: (String) -> Unit,
    activePane: Int,
    onActivePaneChange: (Int) -> Unit,
    onTaskCreated: (SyncTask) -> Unit,
    onDismissCreateTaskDialog: () -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToHome: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var showNewFolderDialog by remember { mutableStateOf(false) }

    // 长按选中的文件项与弹窗 (isLocal, item)
    var itemForMenu by remember { mutableStateOf<Pair<Boolean, RemoteFileItem>?>(null) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // 1秒自动取消/覆盖的 Toast 引用
    var activeToast by remember { mutableStateOf<Toast?>(null) }

    fun showFastToast(msg: String) {
        activeToast?.cancel()
        val toast = Toast.makeText(context, msg, Toast.LENGTH_SHORT)
        activeToast = toast
        toast.show()
        coroutineScope.launch {
            @Suppress("DEPRECATION") // 用 Long 毫秒版本的 delay 是为了避免额外引入 kotlin.time 依赖
            delay(1000L)
            if (activeToast == toast) {
                toast.cancel()
            }
        }
    }

    // 刷新计数器
    var refreshCounter by remember { mutableIntStateOf(0) }

    // 在 Composable 作用域内提前解析字符串资源。
    // 协程内不允许调用 stringResource（@Composable），
    // 也不应在协程内通过 LocalContext 取资源值（会触发 lint: Querying resource values using LocalContext.current）。
    val msgRemoteError = stringResource(R.string.fm_remote_error)                              // 读取远端目录失败
    val msgCopyingToRemoteFmt = stringResource(R.string.fm_toast_copying_to_remote)            // 正在复制到远端: %1$s...
    val msgCopiedToRemoteFmt = stringResource(R.string.fm_toast_copied_to_remote)              // 已成功复制到远端: %1$s
    val msgCopiedToLocalFmt = stringResource(R.string.fm_toast_copying_to_local)               // 正在复制到本地: %1$s...
    val msgCopyToLocalDoneFmt = stringResource(R.string.fm_toast_copied_to_local)              // 已成功复制到本地: %1$s
    val msgRemoteNeedCopyFirst = stringResource(R.string.fm_toast_remote_need_copy_first)      // 远端文件需先复制到本地才能打开

    // 存储权限检查与申请 launcher
    var hasStoragePermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        )
    }

    val requestPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        hasStoragePermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            permissions[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        }
    }

    val rootDir = remember { Environment.getExternalStorageDirectory() }

    // 系统返回手势/按键拦截逻辑
    BackHandler {
        when {
            activePane == 0 && currentLocalDir.parentFile != null && currentLocalDir != rootDir -> {
                onLocalDirChange(currentLocalDir.parentFile ?: rootDir)
            }
            activePane == 1 && currentRemotePath.isNotBlank() -> {
                val lastSlash = currentRemotePath.lastIndexOf('/')
                val newRemote = if (lastSlash > 0) currentRemotePath.substring(0, lastSlash) else ""
                onRemotePathChange(newRemote)
            }
            else -> onNavigateToHome()
        }
    }

    val localFiles = remember(currentLocalDir, hasStoragePermission, showHiddenFiles, refreshCounter) {
        if (!hasStoragePermission) emptyList()
        else {
            currentLocalDir.listFiles()
                ?.filter { file -> showHiddenFiles || !isHiddenFile(file.name) }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                ?.map { file ->
                    RemoteFileItem(
                        name = file.name,
                        path = file.absolutePath,
                        isDirectory = file.isDirectory,
                        size = file.length(),
                        lastModified = file.lastModified()
                    )
                } ?: emptyList()
        }
    }

    // 远端文件列表状态（客户端按协议动态选择：SMB / WebDAV）
    val storageClient = remember(server) { StorageClientFactory.create(server) }
    var remoteFiles by remember { mutableStateOf<List<RemoteFileItem>>(emptyList()) }
    var isRemoteLoading by remember { mutableStateOf(false) }
    var remoteError by remember { mutableStateOf<String?>(null) }

    // 下拉刷新状态（本地 / 远端各一个）
    var isLocalRefreshing by remember { mutableStateOf(false) }
    var isRemoteRefreshing by remember { mutableStateOf(false) }

    // 自动加载远端目录
    LaunchedEffect(server, shareName, currentRemotePath, showHiddenFiles, refreshCounter) {
        if (server.baseUrl.isNotBlank()) {
            isRemoteLoading = true
            remoteError = null
            val res = storageClient.listRemoteFiles(server, shareName, currentRemotePath)
            res.onSuccess { list ->
                remoteFiles = list
                    .filter { item -> showHiddenFiles || !isHiddenFile(item.name) }
                    .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            }.onFailure { err ->
                remoteError = err.message ?: msgRemoteError // 读取远端目录失败
            }
            isRemoteLoading = false
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {

            // 权限请求红框 Banner
            if (!hasStoragePermission) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.fm_permission_msg), // 读取存储中的文件需要授予读取权限
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        "package:${context.packageName}".toUri()
                                    )
                                    context.startActivity(intent)
                                } else {
                                    requestPermissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.READ_EXTERNAL_STORAGE,
                                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                                        )
                                    )
                                }
                            }
                        ) {
                            Text(stringResource(R.string.fm_grant_permission), style = MaterialTheme.typography.bodySmall) // 去授权
                        }
                    }
                }
            }

            // 28dp 超紧凑单栏合并路径条（跟随当前激活窗口）
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (activePane == 0) {
                        if (currentLocalDir.parentFile != null && currentLocalDir != rootDir) {
                            TextButton(
                                onClick = { onLocalDirChange(currentLocalDir.parentFile ?: rootDir) },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(stringResource(R.string.fm_back), style = MaterialTheme.typography.labelSmall) // 返回
                            }
                        }
                        Text(
                            text = stringResource(R.string.fm_local_path_prefix) + currentLocalDir.absolutePath, // 本地路径: 
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        if (currentRemotePath.isNotBlank()) {
                            TextButton(
                                onClick = {
                                    val lastSlash = currentRemotePath.lastIndexOf('/')
                                    val newRemote = if (lastSlash > 0) currentRemotePath.substring(0, lastSlash) else ""
                                    onRemotePathChange(newRemote)
                                },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(stringResource(R.string.fm_back), style = MaterialTheme.typography.labelSmall) // 返回
                            }
                        }
                        // 协议标签：让用户一眼看出右侧浏览的是 SMB 还是 WebDAV
                        ProtocolBadge(protocol = server.protocol)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.fm_remote_path_prefix) + currentRemotePath, // 远端路径: /
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            //左右 50%/50% 双窗口高密度布局（非激活面板呈现 3dp 无重叠四边内凹阴影）
            Row(modifier = Modifier.fillMaxSize()) {

                // ==================== 左窗口: 本地文件目录 (50%) ====================
                val isLeftActive = activePane == 0
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.any { it.pressed }) {
                                        onActivePaneChange(0) // 手指一接触/滑动/点击，立刻激活！
                                    }
                                }
                            }
                        }
                        .drawWithContent {
                            drawContent()
                            if (!isLeftActive) {
                                val s = 3.dp.toPx()
                                val shadowColor = Color.Black.copy(alpha = 0.15f)
                                // 1. 顶部阴影
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(shadowColor, Color.Transparent),
                                        startY = 0f,
                                        endY = s
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(size.width, s)
                                )
                                // 2. 底部阴影
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, shadowColor),
                                        startY = size.height - s,
                                        endY = size.height
                                    ),
                                    topLeft = Offset(0f, size.height - s),
                                    size = Size(size.width, s)
                                )
                                // 3. 左侧阴影
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(shadowColor, Color.Transparent),
                                        startX = 0f,
                                        endX = s
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(s, size.height)
                                )
                                // 4. 右侧阴影
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, shadowColor),
                                        startX = size.width - s,
                                        endX = size.width
                                    ),
                                    topLeft = Offset(size.width - s, 0f),
                                    size = Size(s, size.height)
                                )
                            }
                        },
                    color = if (isLeftActive) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    FilePaneListView(
                        items = localFiles,
                        emptyText = if (hasStoragePermission) {
                            stringResource(R.string.fm_local_empty) // 目录为空
                        } else {
                            stringResource(R.string.fm_need_permission) // 请先授权
                        },
                        isLocalPane = true,
                        activeItemForMenu = itemForMenu,
                        onItemClick = { item ->
                            onActivePaneChange(0)
                            if (item.isDirectory) onLocalDirChange(File(item.path))
                        },
                        onItemLongClick = { item ->
                            onActivePaneChange(0)
                            itemForMenu = Pair(true, item)
                        },
                        onDismissMenu = { itemForMenu = null },
                        onOpenWithClick = { item ->
                            itemForMenu = null
                            FileOpener.openFile(context, File(item.path))
                        },
                        onCopyClick = { item ->
                            itemForMenu = null
                            coroutineScope.launch {
                                showFastToast(msgCopyingToRemoteFmt.format(item.name)) // 正在复制到远端: %1$s...
                                val targetRemotePath = if (currentRemotePath.isEmpty()) item.name else "$currentRemotePath/${item.name}"
                                val file = File(item.path)
                                if (file.isFile) {
                                    file.inputStream().use { input ->
                                        storageClient.uploadFile(server, shareName, targetRemotePath, input)
                                    }
                                }
                                showFastToast(msgCopiedToRemoteFmt.format(item.name)) // 已成功复制到远端: %1$s
                                refreshCounter++
                            }
                        },
                        onRenameClick = { showRenameDialog = true },
                        onDeleteClick = { showDeleteDialog = true },
                        isRefreshing = isLocalRefreshing,
                        onRefresh = {
                            isLocalRefreshing = true
                            coroutineScope.launch {
                                // 本地列表由 refreshCounter 触发重建，这里稍作延迟以便看到刷新指示器
                                delay(300)
                                refreshCounter++
                                isLocalRefreshing = false
                            }
                        }
                    )
                }

                VerticalDivider(modifier = Modifier.fillMaxHeight())

                // ==================== 右窗口: 远端 SMB 目录 (50%) ====================
                val isRightActive = activePane == 1
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.any { it.pressed }) {
                                        onActivePaneChange(1) // 手指一接触/滑动/点击，立刻激活！
                                    }
                                }
                            }
                        }
                        .drawWithContent {
                            drawContent()
                            if (!isRightActive) {
                                val s = 3.dp.toPx()
                                val shadowColor = Color.Black.copy(alpha = 0.15f)
                                // 1. 顶部阴影
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(shadowColor, Color.Transparent),
                                        startY = 0f,
                                        endY = s
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(size.width, s)
                                )
                                // 2. 底部阴影
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, shadowColor),
                                        startY = size.height - s,
                                        endY = size.height
                                    ),
                                    topLeft = Offset(0f, size.height - s),
                                    size = Size(size.width, s)
                                )
                                // 3. 左侧阴影
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(shadowColor, Color.Transparent),
                                        startX = 0f,
                                        endX = s
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(s, size.height)
                                )
                                // 4. 右侧阴影
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, shadowColor),
                                        startX = size.width - s,
                                        endX = size.width
                                    ),
                                    topLeft = Offset(size.width - s, 0f),
                                    size = Size(s, size.height)
                                )
                            }
                        },
                    color = if (isRightActive) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    when {
                        server.baseUrl.isBlank() -> {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.fm_remote_not_configured), style = MaterialTheme.typography.bodySmall) // 未配置 SMB IP
                            }
                        }
                        isRemoteLoading -> {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            }
                        }
                        remoteError != null -> {
                            // 加载失败时也支持下拉重试，否则用户只能离开页面再回来
                            PullToRefreshBox(
                                isRefreshing = isRemoteRefreshing,
                                onRefresh = {
                                    isRemoteRefreshing = true
                                    coroutineScope.launch {
                                        remoteError = null
                                        val res = storageClient.listRemoteFiles(server, shareName, currentRemotePath)
                                        res.onSuccess { list ->
                                            remoteFiles = list
                                                .filter { item -> showHiddenFiles || !isHiddenFile(item.name) }
                                                .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                                        }.onFailure { err ->
                                            remoteError = err.message ?: msgRemoteError
                                        }
                                        isRemoteRefreshing = false
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            ) {
                                LazyColumn(modifier = Modifier.fillMaxSize()) {
                                    item {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(360.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = remoteError ?: "",
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.padding(8.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            FilePaneListView(
                                items = remoteFiles,
                                emptyText = stringResource(R.string.fm_remote_empty), // 远端目录为空
                                isLocalPane = false,
                                activeItemForMenu = itemForMenu,
                                onItemClick = { item ->
                                    onActivePaneChange(1)
                                    if (item.isDirectory) onRemotePathChange(item.path)
                                },
                                onItemLongClick = { item ->
                                    onActivePaneChange(1)
                                    itemForMenu = Pair(false, item)
                                },
                                onDismissMenu = { itemForMenu = null },
                                onOpenWithClick = {
                                    itemForMenu = null
                                    showFastToast(
                                        msgRemoteNeedCopyFirst // 远端文件需先复制到本地才能打开
                                    )
                                },
                                onCopyClick = { item ->
                                    itemForMenu = null
                                    coroutineScope.launch {
                                        showFastToast(msgCopiedToLocalFmt.format(item.name)) // 正在复制到本地: %1$s...
                                        val targetLocalFile = File(currentLocalDir, item.name)
                                        targetLocalFile.outputStream().use { output ->
                                            storageClient.downloadFile(server, shareName, item.path, output)
                                        }
                                        showFastToast(msgCopyToLocalDoneFmt.format(item.name)) // 已成功复制到本地: %1$s
                                        refreshCounter++
                                    }
                                },
                                onRenameClick = { showRenameDialog = true },
                                onDeleteClick = { showDeleteDialog = true },
                                isRefreshing = isRemoteRefreshing,
                                onRefresh = {
                                    isRemoteRefreshing = true
                                    coroutineScope.launch {
                                        // 重新拉取当前远端目录，保留当前路径
                                        remoteError = null
                                        val res = storageClient.listRemoteFiles(server, shareName, currentRemotePath)
                                        res.onSuccess { list ->
                                            remoteFiles = list
                                                .filter { item -> showHiddenFiles || !isHiddenFile(item.name) }
                                                .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                                        }.onFailure { err ->
                                            remoteError = err.message ?: msgRemoteError // 读取远端目录失败
                                        }
                                        isRemoteRefreshing = false
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        // 右下角仅 UI 图标的【新建文件夹】悬浮按钮 (FAB)
        FloatingActionButton(
            onClick = { showNewFolderDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Default.CreateNewFolder, contentDescription = stringResource(R.string.fm_new_folder)) // 新建文件夹
        }
    }

    // 新建文件夹弹窗
    if (showNewFolderDialog) {
        NewFolderDialog(
            activePane = activePane,
            onDismiss = { showNewFolderDialog = false },
            onConfirm = { folderName ->
                showNewFolderDialog = false
                coroutineScope.launch {
                    if (activePane == 0) {
                        File(currentLocalDir, folderName).mkdirs()
                    } else {
                        val remoteFolderPath = if (currentRemotePath.isEmpty()) folderName else "$currentRemotePath/$folderName"
                        storageClient.createDirectory(server, shareName, remoteFolderPath)
                    }
                    refreshCounter++
                }
            }
        )
    }

    // 新建 Task ID 映射弹窗
    if (showCreateTaskDialog) {
        CreateTaskDialog(
            currentLocalPath = currentLocalDir.absolutePath,
            currentRemotePath = currentRemotePath.ifBlank { "GameSS" },
            defaultTask = currentTask,
            protocol = server.protocol,
            onDismiss = onDismissCreateTaskDialog,
            onConfirm = { newTask ->
                onTaskCreated(newTask)
            }
        )
    }

    // 重命名弹窗
    if (showRenameDialog && itemForMenu != null) {
        val (isLocal, targetItem) = itemForMenu!!
        var newNameInput by remember { mutableStateOf(targetItem.name) }

        AlertDialog(
            onDismissRequest = {
                showRenameDialog = false
                itemForMenu = null
            },
            title = { Text(stringResource(R.string.fm_rename_dialog_title, targetItem.name)) }, // 重命名 'xxx'
            text = {
                OutlinedTextField(
                    value = newNameInput,
                    onValueChange = { newNameInput = it },
                    label = { Text(stringResource(R.string.fm_rename_label)) }, // 新名称
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newNameInput.isNotBlank() && newNameInput.trim() != targetItem.name) {
                            val newName = newNameInput.trim()
                            coroutineScope.launch {
                                if (isLocal) {
                                    val oldFile = File(targetItem.path)
                                    val newFile = File(oldFile.parentFile, newName)
                                    oldFile.renameTo(newFile)
                                } else {
                                    storageClient.renameItem(server, shareName, targetItem.path, newName, targetItem.isDirectory)
                                }
                                refreshCounter++
                                showRenameDialog = false
                                itemForMenu = null
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.common_confirm)) // 确定
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRenameDialog = false
                    itemForMenu = null
                }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // 删除确认弹窗
    if (showDeleteDialog && itemForMenu != null) {
        val (isLocal, targetItem) = itemForMenu!!
        AlertDialog(
            onDismissRequest = {
                showDeleteDialog = false
                itemForMenu = null
            },
            title = { Text(stringResource(R.string.fm_delete_dialog_title)) }, // 确认删除
            text = { Text(stringResource(R.string.fm_delete_dialog_message, targetItem.name)) }, // 确定要删除 'xxx' 吗？此操作无法撤销。
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        itemForMenu = null
                        coroutineScope.launch {
                            if (isLocal) {
                                File(targetItem.path).deleteRecursively()
                            } else {
                                storageClient.deleteItem(server, shareName, targetItem.path, targetItem.isDirectory)
                            }
                            refreshCounter++
                        }
                    }
                ) {
                    Text(stringResource(R.string.fm_delete_confirm), color = MaterialTheme.colorScheme.error) // 确定删除
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    itemForMenu = null
                }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }
}

private fun isHiddenFile(name: String): Boolean {
    val upper = name.uppercase()
    // 使用 raw 字符串或普通字符串时，$ 会被当作模板起始符，因此 "$RECYCLE" 里的 $ 必须转义
    val recycleDollar = "$" + "RECYCLE"
    return name.startsWith(".") ||
            upper.startsWith("%RECYCLE") ||
            upper.startsWith(recycleDollar) ||
            upper == "SYSTEM VOLUME INFORMATION" ||
            upper == "THUMBS.DB"
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    // 使用 kotlin.math：ln() 是自然对数（等价于 Math.log），log(x, base) 是带底数版本
    val exp = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceAtMost(3)
    val pre = "KMGT"[exp - 1]
    val value = bytes / 1024.0.pow(exp.toDouble())
    return String.format(Locale.US, "%.1f %cB", value, pre)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun FilePaneListView(
    items: List<RemoteFileItem>,
    emptyText: String,
    isLocalPane: Boolean,
    activeItemForMenu: Pair<Boolean, RemoteFileItem>?,
    onItemClick: (RemoteFileItem) -> Unit,
    onItemLongClick: (RemoteFileItem) -> Unit,
    onDismissMenu: () -> Unit,
    onOpenWithClick: (RemoteFileItem) -> Unit,
    onCopyClick: (RemoteFileItem) -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit = {}
) {
    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize()
    ) {
        if (items.isEmpty()) {
            // 空目录时也保留可下拉的滚动容器，否则无法触发下拉刷新
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(emptyText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(4.dp))
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 2.dp)
            ) {
                items(items) { item ->
                    val isSelectedForMenu = activeItemForMenu?.first == isLocalPane && activeItemForMenu.second.path == item.path

                    Box(modifier = Modifier.fillMaxWidth()) {
                        // MT管理器风格高密度行 (~38dp 高度)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 38.dp)
                                .combinedClickable(
                                    onClick = { onItemClick(item) },
                                    onLongClick = { onItemLongClick(item) }
                                )
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (item.isDirectory) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (item.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!item.isDirectory) {
                                    Text(
                                        text = formatFileSize(item.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // 靠右紧贴 16.dp 的浮动小卡片菜单
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 16.dp)
                    ) {
                        DropdownMenu(
                            expanded = isSelectedForMenu,
                            onDismissRequest = onDismissMenu
                        ) {
                            if (!item.isDirectory && isLocalPane) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.fm_menu_open_with)) }, // 打开方式
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null) },
                                    onClick = { onOpenWithClick(item) }
                                )
                            }
                            DropdownMenuItem(
                                text = {
                                    Text( // 复制 >
                                        stringResource(
                                            if (isLocalPane) R.string.fm_menu_copy_to_remote else R.string.fm_menu_copy_to_local
                                        )
                                    )
                                },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                                onClick = { onCopyClick(item) }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.common_rename)) }, // 重命名
                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                onClick = onRenameClick
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.common_delete), // 删除
                                        color = MaterialTheme.colorScheme.error
                                    )
                                },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                onClick = onDeleteClick
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
            }
        }
    }
}

@Composable
private fun NewFolderDialog(
    activePane: Int,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var folderName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text(stringResource(if (activePane == 0) R.string.fm_new_local_folder_title else R.string.fm_new_remote_folder_title)) }, // 新建本地文件夹 / 新建远端文件夹
        text = {
            OutlinedTextField(
                value = folderName,
                onValueChange = { folderName = it },
                label = { Text(stringResource(R.string.fm_new_folder_label)) }, // 文件夹名称
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (folderName.isNotBlank()) {
                        onConfirm(folderName.trim())
                    }
                }
            ) {
                Text(stringResource(R.string.fm_create)) // 创建
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) {
                Text(stringResource(R.string.common_cancel)) // 取消
            }
        }
    )
}

@Composable
private fun CreateTaskDialog(
    currentLocalPath: String,
    currentRemotePath: String,
    defaultTask: SyncTask,
    protocol: ProtocolType,
    onDismiss: () -> Unit,
    onConfirm: (SyncTask) -> Unit
) {
    // 默认 Task ID: 优先使用远端存储目录名称
    val suggestedTaskId = remember(currentRemotePath, currentLocalPath) {
        val remoteName = currentRemotePath.substringAfterLast('/').ifBlank { "" }
        if (remoteName.isNotBlank() && remoteName != "GameSS") {
            remoteName
        } else {
            currentLocalPath.substringAfterLast('/').ifBlank { "GameSave" }
        }
    }

    var taskId by remember { mutableStateOf(suggestedTaskId) }

    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text(stringResource(R.string.fm_create_mapping_title)) }, // 创建文件映射规则
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = currentLocalPath,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.fm_create_mapping_local_label)) }, // 映射当前本地路径
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = currentRemotePath,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.fm_create_mapping_remote_label)) }, // 映射当前远端路径
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = taskId,
                    onValueChange = { taskId = it },
                    label = { Text(stringResource(R.string.fm_create_mapping_name_label)) }, // 映射任务名称
                    placeholder = { Text(stringResource(R.string.fm_create_mapping_name_placeholder)) }, // 如: Galgame
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (taskId.isNotBlank()) {
                        onConfirm(
                            SyncTask(
                                id = taskId,
                                displayName = taskId,
                                localUri = currentLocalPath,
                                serverId = defaultTask.serverId,
                                remotePath = currentRemotePath,
                                protocol = protocol
                            )
                        )
                    }
                }
            ) {
                Text(stringResource(R.string.fm_create_mapping_confirm)) // 确定映射
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) {
                Text(stringResource(R.string.common_cancel)) // 取消
            }
        }
    )
}
