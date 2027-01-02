package com.sumiri.gss.ui

import androidx.compose.foundation.BorderStroke
import android.content.Intent
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import com.sumiri.gss.R
import com.sumiri.gss.data.local.PreferencesManager
import com.sumiri.gss.data.model.AppConfig
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.remote.SmbStorageClient
import com.sumiri.gss.data.remote.WebdavStorageClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

@Composable
fun SettingsScreen(
    server: RemoteServer,
    showHiddenFiles: Boolean,
    themeMode: String,
    onServerChanged: (RemoteServer, String) -> Unit,
    onShowHiddenFilesChanged: (Boolean) -> Unit,
    onThemeModeChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLanguageChanged: (String) -> Unit = {},
    /** 协议切换回调，用于让文件管理页跟随设置同步切换 */
    onProtocolChanged: (String) -> Unit = {},
    /** 是否使用独立的推送 / 同步按钮（false = 主页显示「智能同步」） */
    useExplicitActionButtons: Boolean = false,
    onUseExplicitActionButtonsChanged: (Boolean) -> Unit = {},
    webdavConcurrentTransfer: Boolean = false,
    onWebdavConcurrentTransferChanged: (Boolean) -> Unit = {},
    webdavConcurrentLimit: Int = PreferencesManager.WEBDAV_CONCURRENT_DEFAULT,
    onWebdavConcurrentLimitChanged: (Int) -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val prefsManager = remember { PreferencesManager(context) }

    // 协议类型持久化 ("SMB", "WEBDAV")
    var selectedProtocol by remember { mutableStateOf(prefsManager.getProtocol()) }
    var showProtocolDialog by remember { mutableStateOf(false) }

    // SMB 独立配置数据
    val savedSmb = remember { prefsManager.loadSmbConfig() }
    var smbIpInput by remember { mutableStateOf(savedSmb.ip) }
    var smbShareInput by remember { mutableStateOf(savedSmb.shareName) }
    var smbUsernameInput by remember { mutableStateOf(savedSmb.user) }
    var smbPasswordInput by remember { mutableStateOf(savedSmb.pass) }

    // WebDAV 独立配置数据
    val savedWebdav = remember { prefsManager.loadWebdavConfig() }
    var webdavUrlInput by remember { mutableStateOf(savedWebdav.url) }
    var webdavUsernameInput by remember { mutableStateOf(savedWebdav.user) }
    var webdavPasswordInput by remember { mutableStateOf(savedWebdav.pass) }

    var testStatusText by remember { mutableStateOf<String?>(null) }
    var isTestError by remember { mutableStateOf(false) } // 测试结果是否为失败（用于决定文字颜色）
    var isTesting by remember { mutableStateOf(false) }

    // 主题外观 / 系统语言统一使用下拉菜单（与 WebDAV 预设地址一致的交互）
    var showThemeMenu by remember { mutableStateOf(false) }
    var showLanguageMenu by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showWebdavConcurrentLimitDialog by remember { mutableStateOf(false) }

    // 使用指南 WebView 弹窗状态
    var showGuideWebView by remember { mutableStateOf(false) }

    var currentLanguage by remember { mutableStateOf(prefsManager.getAppLanguage()) } // "ZH", "EN", "JA"

    // 检查更新状态
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var updateResultStatus by remember { mutableStateOf<UpdateStatus?>(null) }

    val smbClient = remember { SmbStorageClient() }
    val webdavClient = remember { WebdavStorageClient() }

    // 密码明文显示开关（SMB / WebDAV 各自独立）
    var showSmbPassword by remember { mutableStateOf(false) }
    // WebDAV 预设地址下拉菜单的展开状态
    var showWebdavPresets by remember { mutableStateOf(false) }
    var showWebdavPassword by remember { mutableStateOf(false) }

    // 在 Composable 作用域内提前解析字符串资源。
    // 协程/挂起上下文不允许调用 stringResource（@Composable），
    // 也不应在协程内读取 LocalContext 的资源值（会触发 lint），所以在组合阶段取好。
    val msgTestingConnection = stringResource(R.string.settings_testing_connection)
    val msgConnectionOkFmt = stringResource(R.string.settings_connection_ok) // 连接成功！%1$s 存储服务响应正常。
    val msgConnectionFailedFmt = stringResource(R.string.settings_connection_failed)
    val msgCheckConfig = stringResource(R.string.settings_connection_check_config)
    val concurrentLimitDesc = stringResource(
        R.string.settings_webdav_concurrent_transfer_desc, webdavConcurrentLimit
    ) // 并发开启时最多同时传输 %1$d 个文件；点击此项可修改

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 顶部协议切换标题 (点击触发弹窗)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clickable { showProtocolDialog = true }
                .padding(vertical = 4.dp)
        ) {
            Text(
                text = stringResource( // WebDAV(网盘) 配置 / SMB(局域网) 配置
                    if (selectedProtocol == "WEBDAV") R.string.settings_protocol_webdav_title
                    else R.string.settings_protocol_smb_title
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(2.dp))

            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = stringResource(R.string.settings_switch_protocol_hint), //切换协议图标
                tint = MaterialTheme.colorScheme.primary
            )

            Text(//有注释也看不懂何意味的代码之小三角后面的空白占位
                text = ("  "),//棍母？
                //text = stringResource(R.string.settings_switch_protocol_hint), // (切换协议)
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (selectedProtocol == "SMB") {
            OutlinedTextField(
                value = smbIpInput,
                onValueChange = { newIp ->
                    smbIpInput = newIp
                    prefsManager.saveSmbConfig(newIp, smbShareInput, smbUsernameInput, smbPasswordInput)
                    onServerChanged(server.copy(baseUrl = newIp.trim(), username = smbUsernameInput.trim(), password = smbPasswordInput), smbShareInput.trim())
                },
                label = { Text(stringResource(R.string.settings_smb_ip_label)) }, // 远端IP地址
                placeholder = { Text(stringResource(R.string.settings_smb_ip_placeholder)) }, // 例如: 192.168.78.91
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = smbShareInput,
                onValueChange = { newShare ->
                    smbShareInput = newShare
                    prefsManager.saveSmbConfig(smbIpInput, newShare, smbUsernameInput, smbPasswordInput)
                    onServerChanged(server.copy(baseUrl = smbIpInput.trim(), username = smbUsernameInput.trim(), password = smbPasswordInput), newShare.trim())
                },
                label = { Text(stringResource(R.string.settings_smb_share_label)) }, // 共享文件夹名称
                placeholder = { Text(stringResource(R.string.settings_smb_share_placeholder)) }, // 例如: D$(整个D盘)或 GameSave
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = smbUsernameInput,
                onValueChange = { newUser ->
                    smbUsernameInput = newUser
                    prefsManager.saveSmbConfig(smbIpInput, smbShareInput, newUser, smbPasswordInput)
                    onServerChanged(server.copy(baseUrl = smbIpInput.trim(), username = newUser.trim(), password = smbPasswordInput), smbShareInput.trim())
                },
                label = { Text(stringResource(R.string.settings_smb_user_label)) }, // 用户名
                placeholder = { Text(stringResource(R.string.settings_smb_user_placeholder)) }, // 例如: Administrator
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = smbPasswordInput,
                onValueChange = { newPass ->
                    smbPasswordInput = newPass
                    prefsManager.saveSmbConfig(smbIpInput, smbShareInput, smbUsernameInput, newPass)
                    onServerChanged(server.copy(baseUrl = smbIpInput.trim(), username = smbUsernameInput.trim(), password = newPass), smbShareInput.trim())
                },
                label = { Text(stringResource(R.string.settings_smb_pass_label)) }, // 账户密码
                placeholder = { Text(stringResource(R.string.settings_smb_pass_placeholder)) }, // 无密码留空
                visualTransformation = if (showSmbPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showSmbPassword = !showSmbPassword }) {
                        Icon(
                            imageVector = if (showSmbPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(
                                if (showSmbPassword) R.string.password_hide else R.string.password_show
                            )
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            // WebDAV 独立表单 (即时自动保存)
            OutlinedTextField(
                value = webdavUrlInput,
                onValueChange = { newUrl ->
                    webdavUrlInput = newUrl
                    prefsManager.saveWebdavConfig(newUrl, webdavUsernameInput, webdavPasswordInput)
                    onServerChanged(
                        RemoteServer(
                            id = "default_server",
                            name = "WebDAV",
                            protocol = ProtocolType.WEBDAV,
                            baseUrl = newUrl.trim(),
                            username = webdavUsernameInput.trim(),
                            password = webdavPasswordInput
                        ),
                        ""
                    )
                },
                label = { Text(stringResource(R.string.settings_webdav_url_label)) }, // WebDAV 服务器 URL
                placeholder = { Text(stringResource(R.string.settings_webdav_url_placeholder)) }, // 例如: https://dav.jianguoyun.com/dav/
                trailingIcon = {
                    // 预设地址：点击弹出常用 WebDAV 服务，选中后自动填入并可继续修改
                    Box {
                        IconButton(onClick = { showWebdavPresets = !showWebdavPresets }) {
                            Icon(
                                imageVector = Icons.Default.ArrowDropDown,
                                contentDescription = stringResource(R.string.webdav_presets)
                            )
                        }
                        DropdownMenu(
                            expanded = showWebdavPresets,
                            onDismissRequest = { showWebdavPresets = false }
                        ) {
                            WEBDAV_PRESETS.forEach { preset ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(preset.name, style = MaterialTheme.typography.bodyMedium)
                                            Text(
                                                preset.url,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    onClick = {
                                        webdavUrlInput = preset.url
                                        prefsManager.saveWebdavConfig(preset.url, webdavUsernameInput, webdavPasswordInput)
                                        onServerChanged(
                                            RemoteServer(
                                                id = "default_server",
                                                name = "WebDAV",
                                                protocol = ProtocolType.WEBDAV,
                                                baseUrl = preset.url,
                                                username = webdavUsernameInput.trim(),
                                                password = webdavPasswordInput
                                            ),
                                            ""
                                        )
                                        showWebdavPresets = false
                                    }
                                )
                            }
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = webdavUsernameInput,
                onValueChange = { newUser ->
                    webdavUsernameInput = newUser
                    prefsManager.saveWebdavConfig(webdavUrlInput, newUser, webdavPasswordInput)
                    onServerChanged(
                        RemoteServer(
                            id = "default_server",
                            name = "WebDAV",
                            protocol = ProtocolType.WEBDAV,
                            baseUrl = webdavUrlInput.trim(),
                            username = newUser.trim(),
                            password = webdavPasswordInput
                        ),
                        ""
                    )
                },
                label = { Text(stringResource(R.string.settings_webdav_user_label)) }, // WebDAV 账号
                placeholder = { Text(stringResource(R.string.settings_webdav_user_placeholder)) }, // 例如: user@example.com
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = webdavPasswordInput,
                onValueChange = { newPass ->
                    webdavPasswordInput = newPass
                    prefsManager.saveWebdavConfig(webdavUrlInput, webdavUsernameInput, newPass)
                    onServerChanged(
                        RemoteServer(
                            id = "default_server",
                            name = "WebDAV",
                            protocol = ProtocolType.WEBDAV,
                            baseUrl = webdavUrlInput.trim(),
                            username = webdavUsernameInput.trim(),
                            password = newPass
                        ),
                        ""
                    )
                },
                label = { Text(stringResource(R.string.settings_webdav_pass_label)) }, // WebDAV 密码/应用独立密码
                visualTransformation = if (showWebdavPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showWebdavPassword = !showWebdavPassword }) {
                        Icon(
                            imageVector = if (showWebdavPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = stringResource(
                                if (showWebdavPassword) R.string.password_hide else R.string.password_show
                            )
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Button(//Outlined
            onClick = {
                coroutineScope.launch {
                    isTesting = true
                    testStatusText = msgTestingConnection // 正在测试连接...
                    if (selectedProtocol == "SMB") {
                        val testServer = server.copy(
                            baseUrl = smbIpInput.trim(),
                            username = smbUsernameInput.trim(),
                            password = smbPasswordInput
                        )
                        val res = smbClient.testConnection(testServer, smbShareInput.trim())
                        if (res.isSuccess && res.getOrDefault(false)) {
                            // 连接成功！%1$s 存储服务响应正常。
                            testStatusText = msgConnectionOkFmt.format("SMB")
                            isTestError = false
                        } else {
                            val reason = res.exceptionOrNull()?.message ?: msgCheckConfig // 请检查服务器配置
                            testStatusText = msgConnectionFailedFmt.format(reason) // 连接失败: %1$s
                            isTestError = true
                        }
                    } else {
                        // WebDAV 测试：用当前的 URL / 账号 / 密码实时测试
                        val testServer = server.copy(
                            protocol = ProtocolType.WEBDAV,
                            baseUrl = webdavUrlInput.trim(),
                            username = webdavUsernameInput.trim(),
                            password = webdavPasswordInput
                        )
                        val res = webdavClient.testConnection(testServer, "")
                        if (res.isSuccess && res.getOrDefault(false)) {
                            // 连接成功！%1$s 存储服务响应正常。
                            testStatusText = msgConnectionOkFmt.format("WebDAV")
                            isTestError = false
                        } else {
                            val reason = res.exceptionOrNull()?.message ?: msgCheckConfig // 请检查服务器配置
                            testStatusText = msgConnectionFailedFmt.format(reason) // 连接失败: %1$s
                            isTestError = true
                        }
                    }
                    isTesting = false
                }
            },
            enabled = !isTesting,
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
        ) {
            Text( // 测试中... / 测试连接
                stringResource(if (isTesting) R.string.settings_testing else R.string.settings_test_connection)
            )
        }

        testStatusText?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                // 不再依赖文案内容判断颜色，改用状态变量
                color = if (isTestError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }

        HorizontalDivider(Modifier.alpha(0.7f))

        // 同一主题作用域内显示，不从组合的 Column 内返回，也不会遮挡开关区域。
        if (showWebdavConcurrentLimitDialog && selectedProtocol == "WEBDAV") {
            WebdavConcurrentLimitDialog(
                currentLimit = webdavConcurrentLimit,
                onDismiss = { showWebdavConcurrentLimitDialog = false },
                onConfirm = { limit ->
                    onWebdavConcurrentLimitChanged(limit)
                    showWebdavConcurrentLimitDialog = false
                }
            )
        }

        Text(stringResource(R.string.settings_general),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 6.dp, start = 6.dp),
        ) // 常规设置

        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_show_hidden_title)) }, // 显示隐藏文件
            supportingContent = { Text(stringResource(R.string.settings_show_hidden_desc)) }, // 在文件管理器中显示系统隐藏文件
            trailingContent = {
                Switch(
                    checked = showHiddenFiles,
                    onCheckedChange = onShowHiddenFilesChanged,
                    // 未开启态默认取 surfaceContainerHighest / outline（均未定义→Material 默认紫），
                    // 显式指定为已有颜色，跟随主题配色。
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
        )

        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_explicit_actions_title)) }, // 使用具体操作按钮
            supportingContent = { Text(stringResource(R.string.settings_explicit_actions_desc)) }, // 显示独立的「推送」和「同步」按钮
            trailingContent = {
                Switch(
                    checked = useExplicitActionButtons,
                    onCheckedChange = onUseExplicitActionButtonsChanged,
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
        )

        if (selectedProtocol == "WEBDAV") {
            ListItem(
                headlineContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.settings_webdav_concurrent_transfer_title)) // WebDAV 并发传输
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = null
                        )
                    }
                },
                supportingContent = { Text(concurrentLimitDesc) }, // 使用 %1$d 层并发传输 (试验版)
                trailingContent = {
                    Switch(
                        checked = webdavConcurrentTransfer,
                        onCheckedChange = onWebdavConcurrentTransferChanged,
                        colors = SwitchDefaults.colors(
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                },
                modifier = Modifier.clickable {
                    showWebdavConcurrentLimitDialog = true
                },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
            )
        } else {
            ListItem(
                headlineContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.settings_smb_concurrent_transfer_title)) // SMB 并发传输
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = null
                        )
                    }
                },
                supportingContent = { Text(concurrentLimitDesc) }, // 使用 %1$d 层并发传输 (试验版)
                trailingContent = {
                    Switch(
                        checked = webdavConcurrentTransfer,
                        onCheckedChange = onWebdavConcurrentTransferChanged,
                        colors = SwitchDefaults.colors(
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                },
                modifier = Modifier.clickable {
                    showWebdavConcurrentLimitDialog = true
                },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
            )
        }

        // 主题外观 / 系统语言 —— 两项统一使用「下拉菜单」交互。
        // 整行可点击（点击后由箭头所在位置弹出菜单），不再只限制在右侧箭头上。
        // 箭头用普通 Icon 而不是 IconButton，避免同一区域出现两个竞争的手势。
        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_theme_title)) }, // 主题外观
            supportingContent = {
                Text(
                    when (themeMode) {
                        "LIGHT" -> stringResource(R.string.settings_theme_light) // 浅色模式
                        "DARK" -> stringResource(R.string.settings_theme_dark) // 深色模式
                        else -> stringResource(R.string.settings_theme_system) // 跟随系统
                    }
                )
            },
            trailingContent = {
                Box {
                    Icon(
                        imageVector = Icons.Default.ArrowDropDown,
                        contentDescription = stringResource(R.string.settings_theme_dialog_title) // 选择主题外观
                    )
                    DropdownMenu(
                        expanded = showThemeMenu,
                        onDismissRequest = { showThemeMenu = false }
                    ) {
                        THEME_MODES.forEach { (mode, labelRes) ->
                            DropdownMenuItem(
                                text = { Text(stringResource(labelRes)) },
                                onClick = {
                                    onThemeModeChanged(mode)
                                    showThemeMenu = false
                                }
                            )
                        }
                    }
                }
            },
            modifier = Modifier
                .clickable { showThemeMenu = true }
                .fillMaxWidth(),
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
        )

        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_language_title)) }, // 系统语言
            supportingContent = {
                Text(
                    when (currentLanguage) {
                        "EN" -> stringResource(R.string.lang_english)
                        "JA" -> stringResource(R.string.lang_japanese)
                        else -> stringResource(R.string.lang_chinese)
                    }
                )
            },
            trailingContent = {
                Box {
                    Icon(
                        imageVector = Icons.Default.ArrowDropDown,
                        contentDescription = stringResource(R.string.settings_language_dialog_title) // 选择系统语言
                    )
                    DropdownMenu(
                        expanded = showLanguageMenu,
                        onDismissRequest = { showLanguageMenu = false }
                    ) {
                        LANGUAGES.forEach { (code, labelRes) ->
                            DropdownMenuItem(
                                text = { Text(stringResource(labelRes)) },
                                onClick = {
                                    // 语言切换需要走 AppCompatDelegate 重建 Activity，
                                    // 这里交给上层回调处理，本页只负责发出选择
                                    onLanguageChanged(code)
                                    currentLanguage = code
                                    showLanguageMenu = false
                                }
                            )
                        }
                    }
                }
            },
            modifier = Modifier
                .clickable { showLanguageMenu = true }
                .fillMaxWidth(),
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
        )

        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_about_title)) }, // 关于 GameSaveSync
            supportingContent = { Text(stringResource(R.string.settings_about_version, AppConfig.APP_VERSION)) }, // 版本 %1$s
            modifier = Modifier
                .clickable { showAboutDialog = true }
                .fillMaxWidth(),
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)
        )
    }

    // 存储协议选择弹窗
    if (showProtocolDialog) {
        AlertDialog(
            onDismissRequest = { showProtocolDialog = false },
            title = { Text(stringResource(R.string.settings_protocol_dialog_title)) }, // 选择存储协议
            text = {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedProtocol = "SMB"
                                prefsManager.saveProtocol("SMB")
                                onProtocolChanged("SMB")
                                onServerChanged(
                                    RemoteServer(
                                        id = "default_server",
                                        name = "Windows PC Share",
                                        protocol = ProtocolType.SMB,
                                        baseUrl = smbIpInput.trim(),
                                        username = smbUsernameInput.trim(),
                                        password = smbPasswordInput
                                    ),
                                    smbShareInput.trim()
                                )
                                showProtocolDialog = false
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedProtocol == "SMB", onClick = null)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.settings_protocol_smb)) // SMB (局域网)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedProtocol = "WEBDAV"
                                prefsManager.saveProtocol("WEBDAV")
                                onProtocolChanged("WEBDAV")
                                onServerChanged(
                                    RemoteServer(
                                        id = "default_server",
                                        name = "WebDAV",
                                        protocol = ProtocolType.WEBDAV,
                                        baseUrl = webdavUrlInput.trim(),
                                        username = webdavUsernameInput.trim(),
                                        password = webdavPasswordInput
                                    ),
                                    ""
                                )
                                showProtocolDialog = false
                            }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedProtocol == "WEBDAV", onClick = null)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.settings_protocol_webdav)) // WebDAV (网盘)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showProtocolDialog = false }) {
                    Text(stringResource(R.string.common_cancel)) // 取消
                }
            }
        )
    }

    // 关于详情弹窗 (GitHub / 检查更新 / 使用指南)
    if (showAboutDialog) {
        Dialog(onDismissRequest = { showAboutDialog = false }) {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(stringResource(R.string.settings_about_title), style = MaterialTheme.typography.headlineSmall) // 关于 GameSaveSync
                    Text(stringResource(R.string.settings_about_version_label, AppConfig.APP_VERSION)) // 版本号: %1$s

                    // 检查更新状态显示
                    if (isCheckingUpdate) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_checking_update), // 正在查询 GitHub Releases...
                                modifier = Modifier.padding(8.dp),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    } else {
                        updateResultStatus?.let { status ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth(),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
                            ) {
                                when (status) {
                                    is UpdateStatus.NewVersion -> {
                                        Text(
                                            text = status.message,
                                            color = MaterialTheme.colorScheme.primary,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier
                                                .clickable {
                                                    val intent = Intent(
                                                        Intent.ACTION_VIEW,
                                                        status.url.toUri()
                                                    )
                                                    context.startActivity(intent)
                                                }
                                                .padding(8.dp)
                                        )
                                    }
                                    is UpdateStatus.UpToDate -> {
                                        Text(
                                            text = status.message,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(8.dp)
                                        )
                                    }
                                    is UpdateStatus.Error -> {
                                        Text(
                                            text = status.message,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 大按钮：检查更新
                    Button(
                        onClick = {
                            coroutineScope.launch {
                                isCheckingUpdate = true
                                updateResultStatus = checkGithubRelease(context)
                                isCheckingUpdate = false
                            }
                        },
                        enabled = !isCheckingUpdate,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.1f)),
                    ) {
                        Text(stringResource(R.string.settings_check_update)) // 检查更新
                    }

                    // 大按钮：使用指南（应用内 WebView）
                    OutlinedButton(
                        onClick = {
                            showGuideWebView = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.settings_guide)) // 使用指南
                    }

                    // 底部超链接样式：GitHub 仓库
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        TextButton(
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW, AppConfig.GITHUB_REPO_URL.toUri())
                                context.startActivity(intent)
                            }
                        ) {
                            Text(
                                text = stringResource(R.string.settings_github_link), // GitHub：GameSaveSync
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }
    }

    // 方案 A：使用指南全屏 WebView 界面
    if (showGuideWebView) {
        GuideWebViewScreen(
            onDismiss = { showGuideWebView = false }
        )
    }
}

@Composable
private fun WebdavConcurrentLimitDialog(
    currentLimit: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var input by remember { mutableStateOf(currentLimit.toString()) }
    val parsedLimit = input.toIntOrNull()
    val limitIsValid = parsedLimit != null &&
        parsedLimit in PreferencesManager.WEBDAV_CONCURRENT_MIN..PreferencesManager.WEBDAV_CONCURRENT_MAX
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_webdav_concurrent_limit_title)) }, // 设置 WebDAV 并发数
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { value ->
                        input = value.filter { it in '0'..'9' }.take(2)
                    },
                    label = { Text(stringResource(R.string.settings_webdav_concurrent_limit_label)) }, // 同时传输的文件数
                    isError = !limitIsValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (!limitIsValid) {
                    Text(
                        text = stringResource(R.string.settings_webdav_concurrent_limit_error), // 请输入 1–64 的整数
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { parsedLimit?.let(onConfirm) },
                enabled = limitIsValid
            ) {
                Text(stringResource(R.string.common_confirm)) // 确定
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel)) // 取消
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GuideWebViewScreen(
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.settings_guide_title)) }, // 使用指南
                        navigationIcon = {
                            IconButton(onClick = onDismiss) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.settings_guide_back) // 返回关于页面
                                )
                            }
                        }
                    )
                }
            ) { innerPadding ->
                AndroidView(
                    factory = { context ->
                        WebView(context).apply {
                            // 使用指南只放文本/图片/超链接/视频，不需要 JavaScript，
                            // 关闭 JS 可消除 XSS 风险（lint: setJavaScriptEnabled）
                            settings.javaScriptEnabled = false
                            settings.domStorageEnabled = false
                            settings.allowFileAccess = true
                            settings.defaultTextEncodingName = "UTF-8"
                            webViewClient = WebViewClient()
                            loadUrl(AppConfig.LOCAL_GUIDE_URL)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
        }
    }
}

/**
 * WebDAV 常用服务预设地址。
 *
 * 只是「填入模板」的快捷方式，选中后仍可自由编辑，
 * 不会限制用户使用任何其他 WebDAV 服务。
 */
private data class WebdavPreset(val name: String, val url: String)

private val WEBDAV_PRESETS = listOf(
    WebdavPreset("坚果云(国内)", "dav.jianguoyun.com/dav/"),
    WebdavPreset("Koofr(欧洲)", "app.koofr.net/dav/Koofr"),
    WebdavPreset("InfiniCloud(日本)", "domi.teracloud.jp/dav/")
)

private fun updateAppLanguage(langCode: String) {
    val localeList = when (langCode) {
        "EN" -> LocaleListCompat.forLanguageTags("en")
        "JA" -> LocaleListCompat.forLanguageTags("ja")
        "ZH" -> LocaleListCompat.forLanguageTags("zh-CN")
        else -> LocaleListCompat.getEmptyLocaleList()
    }
    AppCompatDelegate.setApplicationLocales(localeList)
}

// 结果密封类
sealed class UpdateStatus {
    data class NewVersion(val message: String, val url: String) : UpdateStatus()
    data class UpToDate(val message: String) : UpdateStatus()
    data class Error(val message: String) : UpdateStatus()
}

/**
 * 检查 GitHub Releases。非 Composable 函数，无法使用 stringResource，因此传入 Context 取字符串资源。
 */
private suspend fun checkGithubRelease(context: android.content.Context): UpdateStatus = withContext(Dispatchers.IO) {
    val res = context.resources
    try {
        val url = URL(AppConfig.GITHUB_RELEASES_API)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "GameSaveSync-App")
        conn.connectTimeout = 5000
        conn.readTimeout = 5000

        if (conn.responseCode == 200) {
            val response = conn.inputStream.bufferedReader().use { it.readText() }
            val tagName = response.substringAfter("\"tag_name\":\"").substringBefore("\"")

            val releaseWebUrl = "https://github.com/liumarch01/Sumiri-GameSaveSync/releases/tag/$tagName"

            if (tagName.isNotBlank() && tagName != "v${AppConfig.APP_VERSION}" && tagName != AppConfig.APP_VERSION) {
                // 发现新版本: %1$s！点击此处下载。
                UpdateStatus.NewVersion(res.getString(R.string.update_new_version, tagName), releaseWebUrl)
            } else {
                // 当前已是最新版本 (%1$s)
                UpdateStatus.UpToDate(res.getString(R.string.update_up_to_date, AppConfig.APP_VERSION))
            }
        } else {
            // 获取更新失败 (HTTP %1$d)
            UpdateStatus.Error(res.getString(R.string.update_failed_http, conn.responseCode))
        }
    } catch (e: Exception) {
        // 检查更新失败: %1$s
        val reason = e.message ?: res.getString(R.string.update_failed_network) // 网络异常
        UpdateStatus.Error(res.getString(R.string.update_failed, reason))
    }
}

// ==================== 设置项选项表 ====================

/**
 * 主题外观可选值：mode 值 → 显示名资源。
 *
 * 用静态列表而不是在 UI 里手写多份 DropdownMenuItem，
 * 保证「显示顺序」和「取值」集中在一处，新增选项只需改这个列表。
 */
private val THEME_MODES: List<Pair<String, Int>> = listOf(
    "SYSTEM" to R.string.settings_theme_system, // 跟随系统
    "LIGHT" to R.string.settings_theme_light, // 浅色模式
    "DARK" to R.string.settings_theme_dark // 深色模式
)

/** 系统语言可选值：语言代码 → 显示名资源 */
private val LANGUAGES: List<Pair<String, Int>> = listOf(
    "ZH" to R.string.lang_chinese, // 简体中文
    "EN" to R.string.lang_english, // English
    "JA" to R.string.lang_japanese // 日本語
)
