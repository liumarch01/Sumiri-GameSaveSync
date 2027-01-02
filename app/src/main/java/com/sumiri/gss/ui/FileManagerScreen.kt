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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask
import com.sumiri.gss.data.remote.StorageClient
import com.sumiri.gss.data.remote.StorageClientFactory
import com.sumiri.gss.util.AndroidDataPathUtil
import com.sumiri.gss.util.FileOpener
import com.sumiri.gss.util.MappingConflict
import com.sumiri.gss.util.TaskMappingReference
import com.sumiri.gss.util.TaskMappingValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
            delay(2000L)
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
    val msgCopyFailedFmt = stringResource(R.string.fm_toast_copy_failed)                       // 复制失败: %1$s
    val msgCopyFailedReasonFmt = stringResource(R.string.fm_toast_copy_failed_reason)          // 复制失败: %1$s（%2$s）
    val msgRemoteNeedCopyFirst = stringResource(R.string.fm_toast_remote_need_copy_first)      // 远端文件需先复制到本地才能打开
    val msgDuplicateName = stringResource(R.string.home_rename_task_duplicate) // 已存在重名任务
    val msgDuplicatePath = stringResource(R.string.home_rename_task_duplicate_path) // 已存在相同任务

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
            // Android 11+ 访问 /Android/data 时用零宽字符路径（见 AndroidDataPathUtil）
            AndroidDataPathUtil.toAccessibleFile(currentLocalDir).listFiles()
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

            // 路径条与顶部标题栏的分割线由 MainScreen 的全局标题栏统一提供，这里不再重复画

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
                    // 路径滚动状态在这里统一声明（不放进 if/else 分支内），
                    // 否则切换左右面板时 Compose 会把它当成不同的调用点而重建，
                    // 导致滚动位置意外重置。
                    val pathScroll = rememberScrollState()
                    // 当前显示哪条路径，用于路径变化后自动滚到末尾
                    val shownPath = if (activePane == 0) AndroidDataPathUtil.stripZeroWidth(currentLocalDir.absolutePath) else currentRemotePath
                    LaunchedEffect(shownPath) {
                        // 等一帧拿到最新的 maxValue 再滚，否则首次进入时 maxValue 还是 0
                        withFrameNanos { }
                        pathScroll.scrollTo(pathScroll.maxValue)
                    }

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
                        // 路径完整显示、可横向滑动；默认停在末尾（最外层文件夹在左，当前文件夹在右），
                        // 向左拖动可回看前面的层级
                        Text(
                            text = stringResource(R.string.fm_local_path_prefix) + AndroidDataPathUtil.stripZeroWidth(currentLocalDir.absolutePath), // 本地路径: 
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(pathScroll)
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
                        // 远端路径同样完整显示、可横向滑动，默认停在末尾
                        Text(
                            text = stringResource(R.string.fm_remote_path_prefix) + currentRemotePath, // 远端路径: /
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(pathScroll)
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
                    // 激活的面板用亮一级的 surfaceBright，未激活的用 surfaceDim，
                    // 形成「当前操作的这一侧更亮、另一侧更暗」的层次。
                    // 之前写反了：激活用 surface、未激活用 surfaceContainerLowest，
                    // 导致未激活的一侧反而更亮，激活状态看不出来。
                    color = if (isLeftActive) MaterialTheme.colorScheme.surfaceBright else MaterialTheme.colorScheme.surfaceDim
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
                                if (file.isDirectory) {
                                    // 目录：递归创建远端目录结构并逐个上传文件。
                                    // 之前这里只判断 isFile，目录会被整段跳过，导致「复制了但什么都没发生」。
                                    copyLocalDirToRemote(
                                        dir = file,
                                        remoteBasePath = targetRemotePath,
                                        storageClient = storageClient,
                                        server = server,
                                        shareName = shareName
                                    ).onFailure {
                                        showFastToast(msgCopyFailedFmt.format(item.name)) // 复制失败: %1$s
                                        return@launch
                                    }
                                } else {
                                    file.inputStream().use { input ->
                                        storageClient.uploadFile(server, shareName, targetRemotePath, input)
                                            .onFailure {
                                                showFastToast(msgCopyFailedFmt.format(item.name)) // 复制失败: %1$s
                                                return@launch
                                            }
                                    }
                                }
                                showFastToast(msgCopiedToRemoteFmt.format(item.name)) // 已成功复制到远端: %1$s
                                refreshCounter++
                            }
                        },
                        onRenameClick = { showRenameDialog = true },
                        onDeleteClick = { showDeleteDialog = true },
                        // 指示器只在「用户手拉的那一侧」显示；数据则是两侧一起刷新
                        isRefreshing = isLocalRefreshing,
                        onRefresh = {
                            // 下拉刷新同时刷新左右两栏：
                            // 用户拉一下是希望「整个界面都拿到最新状态」，
                            // 只刷新本侧会让人误以为另一侧没有变化。
                            // 但刷新指示器只在本侧显示，不污染另一侧的外观。
                            isLocalRefreshing = true
                            coroutineScope.launch {
                                // 本地列表由 refreshCounter 触发重建
                                refreshCounter++

                                // 远端目录也重新拉取（静默：不设置 isRemoteRefreshing）
                                remoteError = null
                                val res = storageClient.listRemoteFiles(server, shareName, currentRemotePath)
                                res.onSuccess { list ->
                                    remoteFiles = list
                                        .filter { item -> showHiddenFiles || !isHiddenFile(item.name) }
                                        .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                                }.onFailure { err ->
                                    remoteError = err.message ?: msgRemoteError // 读取远端目录失败
                                }

                                // 稍作延迟，让用户看到本侧的刷新指示器
                                delay(300)
                                isLocalRefreshing = false
                            }
                        }
                    )
                }

                VerticalDivider(modifier = Modifier.fillMaxHeight().alpha(0.7f))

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
                    // 同左侧：激活亮、未激活暗
                    color = if (isRightActive) MaterialTheme.colorScheme.surfaceBright else MaterialTheme.colorScheme.surfaceDim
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
                                        // Android 11+ 访问 /Android/data 用零宽字符路径
                                        val targetLocalFile = File(AndroidDataPathUtil.toAccessibleFile(currentLocalDir), item.name)
                                        if (item.isDirectory) {
                                            // 目录：递归下载整棵子树。
                                            // 之前直接把目录路径当文件下载，服务器会返回空内容，
                                            // 结果在本地生成一个与目录同名的 0 字节文件。
                                            copyRemoteDirToLocal(
                                                remoteDirPath = item.path,
                                                localDir = targetLocalFile,
                                                storageClient = storageClient,
                                                server = server,
                                                shareName = shareName
                                                // 复制文件夹时内部会无条件跳过 Windows 系统文件，
                                                // 不受「显示隐藏文件」开关影响
                                            ).onFailure { err ->
                                                // 带上真实失败原因，便于定位是哪一个文件、什么错误
                                                showFastToast(
                                                    msgCopyFailedReasonFmt.format(
                                                        item.name,
                                                        err.message ?: err.javaClass.simpleName
                                                    )
                                                )
                                                return@launch
                                            }
                                        } else {
                                            try {
                                                // 写文件前先确保父目录存在（与复制文件夹路径一致）
                                                targetLocalFile.parentFile?.mkdirs()
                                                targetLocalFile.outputStream().use { output ->
                                                    storageClient.downloadFile(server, shareName, item.path, output)
                                                        .onFailure { err ->
                                                            showFastToast(
                                                                msgCopyFailedReasonFmt.format(
                                                                    item.name,
                                                                    err.message ?: err.javaClass.simpleName
                                                                )
                                                            )
                                                            return@launch
                                                        }
                                                }
                                            } catch (e: Exception) {
                                                // 本地写入失败时不要崩溃，提示失败原因
                                                showFastToast(
                                                    msgCopyFailedReasonFmt.format(
                                                        item.name,
                                                        e.message ?: e.javaClass.simpleName
                                                    )
                                                )
                                                return@launch
                                            }
                                        }
                                        showFastToast(msgCopyToLocalDoneFmt.format(item.name)) // 已成功复制到本地: %1$s
                                        refreshCounter++
                                    }
                                },
                                onRenameClick = { showRenameDialog = true },
                                onDeleteClick = { showDeleteDialog = true },
                                // 指示器只在「用户手拉的那一侧」显示；数据则是两侧一起刷新
                                isRefreshing = isRemoteRefreshing,
                                onRefresh = {
                                    // 与左窗口一致：数据两侧一起刷新，指示器只显示在本侧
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

                                        // 本地列表静默重建（不设置 isLocalRefreshing）
                                        refreshCounter++

                                        delay(300)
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
            // 默认容器色是 primaryContainer（未定义→回退 Material 默认紫），
            // 显式用已有的主色，跟随主题配色。
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            // 去掉默认阴影（6dp），与卡片样式统一
            elevation = FloatingActionButtonDefaults.elevation(
                defaultElevation = 0.dp,
                pressedElevation = 0.dp,
                focusedElevation = 0.dp,
                hoveredElevation = 0.dp
            ),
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
                        // Android 11+ 访问 /Android/data 用零宽字符路径
                        File(AndroidDataPathUtil.toAccessibleFile(currentLocalDir), folderName).mkdirs()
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
            // 显示用：去掉零宽字符，避免用户看到怪字符
            currentLocalPath = AndroidDataPathUtil.stripZeroWidth(currentLocalDir.absolutePath),
            // 保存用：保留零宽字符（Android 11+ 访问 /Android/data 需要）
            localUri = currentLocalDir.absolutePath,
            currentRemotePath = currentRemotePath.ifBlank { "GameSS" },
            defaultTask = currentTask,
            protocol = server.protocol,
            onDismiss = onDismissCreateTaskDialog,
            onConfirm = { newTask ->
                val candidate = newTask.copy(id = newTask.id.trim(), displayName = newTask.id.trim())
                val prefs = PreferencesManager(context)
                val conflict = if (candidate.id.isBlank()) MappingConflict.DUPLICATE_NAME else {
                    val (savedServer, savedShare) = prefs.loadServerFor(candidate.protocol)
                    val remoteIdsMatch = candidate.serverId == savedServer.id
                    TaskMappingValidator.checkNew(
                        prefs.peekTaskList("").map { stored ->
                            stored.toMappingReference(
                                if (remoteIdsMatch && stored.serverId == candidate.serverId) server else savedServer,
                                if (remoteIdsMatch && stored.serverId == candidate.serverId) shareName else savedShare
                            )
                        },
                        candidate.toMappingReference(
                            if (remoteIdsMatch) server else savedServer,
                            if (remoteIdsMatch) shareName else savedShare
                        ),
                        serverMatches = remoteIdsMatch
                    )
                }
                if (conflict != null) {
                    showFastToast(if (conflict == MappingConflict.DUPLICATE_NAME) msgDuplicateName else msgDuplicatePath)
                    return@CreateTaskDialog
                }
                onTaskCreated(candidate)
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

/**
 * 判断是否应视为「系统隐藏项」——仅用于**列表显示**过滤。
 *
 * 这些项在文件列表里默认不显示（「显示隐藏文件」开关可临时显示），
 * 但复制文件夹时的排除规则更严格，见 [isWindowsSystemFile]。
 */
private fun isHiddenFile(name: String): Boolean {
    val upper = name.uppercase()
    // 使用 raw 字符串或普通字符串时，$ 会被当作模板起始符，因此 "$RECYCLE" 里的 $ 必须转义
    val recycleDollar = "$" + "RECYCLE"
    return name.startsWith(".") ||
            upper.startsWith("%RECYCLE") ||
            upper.startsWith(recycleDollar) ||
            upper == "SYSTEM VOLUME INFORMATION" ||
            // 本应用自己写的同步清单，不该出现在正常列表里，避免被误删。
            // 需要查看/清理时，打开「显示隐藏文件」即可看到。
            upper == "MANIFEST.JSON" ||
            upper == "MANIFEST.JSON.TMP" ||
            isWindowsSystemFile(name)
}

/**
 * Windows 系统文件判断——用于**复制文件夹时无条件排除**。
 *
 * 与 [isHiddenFile] 的区别：
 *  - [isHiddenFile] 只影响列表里是否显示，受「显示隐藏文件」开关控制
 *  - 本函数用于批量复制：**不管开关状态**，这些文件一律不复制到手机
 *
 * 如果用户确实需要其中某个文件，可以对它单独长按 → 复制，
 * 单文件复制走的是另一条路径，不受本函数限制。
 */
private fun isWindowsSystemFile(name: String): Boolean {
    val upper = name.uppercase()
    val recycleDollar = "$" + "RECYCLE"
    return upper == "THUMBS.DB" ||                     // 缩略图缓存（每个目录都可能生成）
            upper == "DESKTOP.INI" ||                   // 文件夹显示配置
            upper == "PAGEFILE.SYS" ||                  // 虚拟内存分页文件
            upper == "HIBERFIL.SYS" ||                  // 休眠文件
            upper == "SWAPFILE.SYS" ||                  // 交换文件
            upper == "SYSTEM VOLUME INFORMATION" ||     // 系统卷信息目录
            upper.startsWith(recycleDollar) ||          // 回收站（$RECYCLE.BIN）
            upper.startsWith("%RECYCLE")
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
    // 用于按真实宽度测量文件名的工具（见下方 fitFileName）
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current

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
                                imageVector = fileIconFor(item),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (item.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                // 中段省略保留扩展名，按「真实测量宽度」决定截多长。
                                //
                                // 为什么不能靠估算字符数：中英文、数字、标点的宽度差异很大
                                // （如 "图标背景.png" 和 "ic_launcher.png" 同字符数但宽度差一倍），
                                // 一旦估算偏小就会超宽，Text 的 Ellipsis 会把结尾的扩展名再截一刀，
                                // 显示成 "xxx…p..."。
                                //
                                // 名字最多显示两行：
                                //  - 一行放得下 → 一行
                                //  - 两行放得下 → 自动折成两行（行高随之变高）
                                //  - 两行仍放不下 → 第二行末尾显示省略号
                                //
                                // 为什么不能全靠 Text 自带的多行 + Ellipsis：
                                // Compose 的 Ellipsis 加在末尾，会把扩展名也吃掉
                                // （显示成 "xxx…p..."）。这里用 rememberTextMeasurer
                                // 按「两行可用宽度」真实测量，自己算出「主干…扩展名」，
                                // 保证扩展名可见、且总高度不超过两行。
                                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                    val style = MaterialTheme.typography.bodyMedium
                                    val wide = maxWidth
                                    val fitted = remember(item.name, wide, style) {
                                        fitFileName(
                                            name = item.name,
                                            maxWidthDp = wide.value,
                                            style = style,
                                            measurer = measurer,
                                            density = density,
                                            maxLines = FILE_NAME_MAX_LINES
                                        )
                                    }
                                    Text(
                                        text = fitted,
                                        style = style,
                                        maxLines = FILE_NAME_MAX_LINES,
                                        overflow = TextOverflow.Clip
                                    )
                                }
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
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f))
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
        },
        modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
        }
    )
}

@Composable
private fun CreateTaskDialog(
    currentLocalPath: String,
    localUri: String,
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
                                id = taskId.trim(),
                                displayName = taskId.trim(),
                                localUri = localUri,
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
        },
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

private fun SyncTask.toMappingReference(server: RemoteServer, shareName: String): TaskMappingReference =
    TaskMappingReference(
        protocol = protocol ?: ProtocolType.SMB,
        id = id,
        localUri = localUri,
        remotePath = remotePath,
        serverId = serverId ?: server.id,
        serverAddress = server.baseUrl,
        shareName = shareName.trim().removePrefix("\\\\").substringBefore('/')
    )

/**
 * 名字最多显示的行数。
 *
 * 1 行放不下时会自动折成 2 行（只影响这一行的高度，不是所有行都变高）；
 * 2 行仍放不下时才省略。
 */
private const val FILE_NAME_MAX_LINES = 2

/**
 * 把文件名裁成「主干…扩展名」的形式，且保证**渲染宽度**不超过 [maxWidthDp] × [maxLines]。
 *
 * 为什么必须真实测量而不能按字符数估算：
 * 中文、英文、数字、标点的宽度差异很大——「图标背景.png」（8 字符）比
 * 「ic_launcher.png」（15 字符）还宽。任何按「字符数 × 平均宽度」的估算
 * 都会在某些文件名上偏小，导致超宽被 Compose 的 Ellipsis 二次截断，
 * 把结尾的扩展名切掉，显示成 "xxxxxx…p..."。
 *
 * 做法：
 * 1. 先量完整文件名，放得下就直接返回；
 * 2. 否则拆出扩展名，对「主干前缀 + … + 扩展名」二分查找最长的可放下形式；
 * 3. 主干连 1 个字符都放不下时，退化为「…扩展名」。
 *
 * @param measurer 由 rememberTextMeasurer() 提供，布局阶段可用
 * @param maxWidthDp 这一列可用的宽度（dp）
 */
private fun fitFileName(
    name: String,
    maxWidthDp: Float,
    style: TextStyle,
    measurer: TextMeasurer,
    density: Density,
    maxLines: Int = 1
): String {
    val maxWidthPx = with(density) { maxWidthDp.dp.toPx() }
    // 允许 N 行时，实际可用宽度是 N 倍（按折行后的总容量算）
    val totalWidthPx = maxWidthPx * maxLines

    fun widthOf(text: String): Int = measurer.measure(
        text = AnnotatedString(text),
        style = style,
        maxLines = 1,
        softWrap = false
    ).size.width

    // 放得下就用原名（折行由 Text 自己处理），不做任何处理
    if (widthOf(name) <= totalWidthPx) return name

    // 找扩展名：最后一个点，且不能在开头或结尾
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) {
        // 目录等没有扩展名的：只做尾部省略，保留开头部分（主干…）。
        // 按多行总容量算，才能在两行内放下更多字符。
        return tailEllipsize(name, totalWidthPx, ::widthOf)
    }

    val ext = name.substring(dot + 1)
    val base = name.substring(0, dot)
    val suffix = "…" + ext

    // 二分：找最大的 k，使 base.take(k) + suffix 放得下（按总容量）
    var lo = 0
    var hi = base.length
    var best = 0
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (widthOf(base.take(mid) + suffix) <= totalWidthPx) {
            best = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return if (best <= 0) suffix else base.take(best) + suffix
}

/**
 * 尾部省略：把 [name] 截成「前缀…」的形式，保证渲染宽度不超过 [maxWidthPx]。
 *
 * 用于没有扩展名的名字（目录名等）。与 [fitFileName] 的「主干…扩展名」互补。
 */
private fun tailEllipsize(
    name: String,
    maxWidthPx: Float,
    widthOf: (String) -> Int
): String {
    val ellipsis = "…"
    // 连省略号都放不下时，直接给省略号（避免返回空串导致行高变化）
    if (widthOf(ellipsis) > maxWidthPx) return ellipsis

    var lo = 0
    var hi = name.length
    var best = 0
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (widthOf(name.take(mid) + ellipsis) <= maxWidthPx) {
            best = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return if (best <= 0) ellipsis else name.take(best) + ellipsis
}

/**
 * 根据文件名扩展名自动匹配文件图标：
 * - 文件夹: Folder
 * - 视频: VideoFile (video_file_24)
 * - 图片: Photo (photo_24)
 * - 音乐: AudioFile (audio_file_24)
 * - 安装包: Android (apk_document_24)
 * - 压缩包: FolderZip (folder_zip_24)
 * - 文档: Description (description_24)
 * - 其他/未配备: InsertDriveFile (draft_24)
 */
private fun fileIconFor(item: RemoteFileItem): ImageVector {
    if (item.isDirectory) return Icons.Default.Folder

    val extension = item.name.substringAfterLast('.', "").lowercase()
    return when (extension) {
        // 视频文件 (video_file_24)
        "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "3gp", "ts" ->
            Icons.Default.VideoFile

        // 图片文件 (photo_24)
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "ico", "heic", "tiff" ->
            Icons.Default.Photo

        // 音乐 / 音频文件 (audio_file_24)
        "mp3", "flac", "wav", "aac", "ogg", "m4a", "wma", "opus", "mid" ->
            Icons.Default.AudioFile

        // 安装包文件 (apk_document_24)
        "apk", "xapk", "apks", "aab" ->
            Icons.Default.Android

        // 压缩包文件 (folder_zip_24)
        "zip", "7z", "rar", "tar", "gz", "bz2", "xz", "iso", "tgz" ->
            Icons.Default.FolderZip

        // 文档文件 (description_24: Word, Excel, PPT, PDF, TXT 等)
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "pdf", "txt", "csv", "md", "json", "xml", "log", "rtf", "html", "htm" ->
            Icons.Default.Description

        // 兜底默认文件 (draft_24)
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
}

// ==================== 目录复制（递归） ====================

/**
 * 把本地目录递归上传到远端。
 *
 * 之前复制目录时只判断 isFile，目录会被整段跳过，表现为「点了复制却没反应」。
 *
 * 做法：
 * 1. 先创建远端目录（createDirectory 会逐级建好父目录）；
 * 2. 遍历本地目录下的所有文件（相对路径由 toRelativeString 得到）；
 * 3. 逐个上传到「远端目标目录 + 相对路径」。
 *
 * @param dir 本地源目录
 * @param remoteBasePath 远端目标目录（相对共享根）
 * @return 成功或第一个失败的异常
 */
private suspend fun copyLocalDirToRemote(
    dir: File,
    remoteBasePath: String,
    storageClient: StorageClient,
    server: RemoteServer,
    shareName: String
): Result<Unit> = withContext(Dispatchers.IO) {
    val client = storageClient
    try {
        // 1. 建目标目录
        client.createDirectory(server, shareName, remoteBasePath).getOrThrow()

        // 2. 递归收集所有文件（跳过目录本身）
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        for (file in files) {
            // 计算相对路径并统一成 '/' 分隔（Windows 的 File.relativeTo 用 '\'）
            val rel = file.relativeTo(dir).path.replace('\\', '/')
            val remoteFilePath = "$remoteBasePath/$rel"
            file.inputStream().use { input ->
                client.uploadFile(server, shareName, remoteFilePath, input).getOrThrow()
            }
        }
        // 3. 空目录也要在远端建出来
        if (files.isEmpty()) {
            client.createDirectory(server, shareName, remoteBasePath).getOrThrow()
        }
        Result.success(Unit)
    } catch (e: Exception) {
        Result.failure(e)
    }
}

/**
 * 把远端目录递归下载到本地。
 *
 * 之前直接把目录路径当文件下载，服务器返回空内容，
 * 结果在本地生成一个与目录同名的 0 字节文件——这就是「文件夹变成同名空文件」的原因。
 *
 * 做法：用 listRemoteFiles 逐层列出子项，目录递归、文件下载。
 *
 * **系统文件一律排除**：Windows 共享目录里常带 `Thumbs.db`、`desktop.ini` 这类系统文件，
 * 它们既不是用户数据，也不该被批量带到手机里。复制整个文件夹时**无条件跳过**，
 * 与「显示隐藏文件」开关无关（开关只影响列表里是否显示）。
 * 若确实需要某个系统文件，用户可以对它单独长按 → 复制，那条路径不受此限制。
 *
 * @param remoteDirPath 远端源目录（相对共享根）
 * @param localDir 本地目标目录（不存在会自动创建）
 */
private suspend fun copyRemoteDirToLocal(
    remoteDirPath: String,
    localDir: File,
    storageClient: StorageClient,
    server: RemoteServer,
    shareName: String
): Result<Unit> = withContext(Dispatchers.IO) {
    val client = storageClient
    try {
        // 目标目录必须先建出来，否则空目录会丢失
        if (!localDir.exists()) localDir.mkdirs()

        val children = client.listRemoteFiles(server, shareName, remoteDirPath).getOrThrow()
        for (child in children) {
            // 复制文件夹时一律跳过 Windows 系统文件（不看「显示隐藏文件」开关）。
            // 需要这些文件时，用户可以单独长按该文件 → 复制。
            if (isWindowsSystemFile(child.name)) continue
            val childLocal = File(localDir, child.name)
            if (child.isDirectory) {
                // 递归子目录
                copyRemoteDirToLocal(
                    remoteDirPath = child.path,
                    localDir = childLocal,
                    storageClient = client,
                    server = server,
                    shareName = shareName
                ).getOrThrow()
            } else {
                childLocal.parentFile?.mkdirs()
                childLocal.outputStream().use { output ->
                    client.downloadFile(server, shareName, child.path, output).getOrThrow()
                }
            }
        }
        Result.success(Unit)
    } catch (e: Exception) {
        Result.failure(e)
    }
}
