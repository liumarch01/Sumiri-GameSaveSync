# GameSS 开发交接文档

> 安卓游戏存档同步工具（Kotlin + Compose，SMB / WebDAV 双协议，类 Git 的 3-Way 同步）

## 开发者本人的话

- 此文档由 agent 生成于2026/12/17，版本号v0.0.9，**使用前先确认当前实际日期**；间隔过久可能已与实际代码不符，需重新核对

---

## 一、硬性要求

### 1. 做不到时必须报告

- 权限不足、无法验证结果、发现更省事的做法时，**立即停止并说明**：卡在哪、试过什么、需要用户做什么
- 同一问题试 2~3 次不成就停，不要无限重试、不要盲目翻文件
- 有设计取舍时先问再动手

### 2. 存档权归用户（最高优先级）

- **绝对不要执行 `git commit` / `git push` / `git add`**，也不要调用任何会改指数的操作
- 用户用 **GitHub Desktop 手动提交**，节奏由用户决定；助手只负责把工作区改对
- 需要提交时，告诉用户「改了什么、在客户端里会看到哪些文件」，由用户自己点 Commit

### 3. UI 与文案规范

- **绝对不用 emoji，只用 Android 原生 Material 图标**（`material-icons-extended` 已引入）
- 所有界面文案走 `stringResource(R.string.xxx)`，不允许硬编码中文
- `.kt` 里每处 `stringResource` 行尾注释原文中文

  ```kotlin
  Text(stringResource(R.string.home_sync_log_title)) // 同步实时日志
  ```

- 提示文案必须准确对应实际操作

### 4. 不要自行尝试编译

- **构建 / 编译一律由用户在 Android Studio 里完成**，助手不需要也不要尝试运行 Gradle、编译或安装
- 遇到编译或运行问题，用户会贴报错原文过来，助手据此定位并修改代码
- 静态检查仍要照常做（语法解析、引用一致性、资源 key 校验等，见第四节），只是**不越界去构建**

### 5. 不要频繁修改本文档

- `AGENTS.md` 只服务于**更换窗口 / 更换模型时的交接**，不是日常任务清单
- **默认不修改**：除非用户明确要求「看一下 / 改一下 AGENTS.md」，否则不要主动编辑它
- 任务中的新约定先用对话说明；用户认为需要沉淀时，再按其指示写入

### 6. 翻译维护

- **只维护中文表** `values/strings.xml`（默认语言，按界面结构分组）
- 新增文案加 `zh-new` 标记，翻译完成后删掉标记
- 查待翻译项：在中文表搜索 `zh-new`
- **不动英文/日文现有内容**
- ⚠️ 现状：中文表 key 远多于 `values-en` / `values-ja`（两表只覆盖少量内容），其余回退显示中文。**不是三表 key 全等**，新增文案不要顺手往 en/ja 里补

### 7. 修改纪律

- **改动限定范围**，不碰正常工作且用户未要求改的部分
- 删除或修改任何东西前，先确认没有其他使用点
- 建议性 warning 默认不动，只修红色 error

---

## 二、项目结构

```
MainActivity.kt / MainApplication.kt
data/model/    Manifest FileEntry SyncTask RemoteServer RemoteFileItem AppConfig
data/local/    LocalFileEngine PreferencesManager
data/remote/   StorageClient(接口) StorageClientFactory ResultExt
               SmbStorageClient WebdavStorageClient
sync/          DiffEngine SyncController SyncInspector AutoSyncEngine
service/       LocalizedContext NotifySpec SyncRunState SyncTileService TileSyncRunner
               SyncNotifications SyncNotificationPoster SyncForegroundService
ui/            MainScreen HomeScreen FileManagerScreen SettingsScreen theme/
util/          FileOpener
```

包名 `com.sumiri.gss`，applicationId 同为 `com.sumiri.gss`。

技术栈（版本见 `gradle/libs.versions.toml`）：Kotlin 2.2.10 + Compose BOM 2026.02.01 + Material3，
SMB 用 smbj 0.15.0，WebDAV 用 OkHttp 4.12.0，序列化用 Gson 2.15.0，AGP 9.2.1。

构建参数：`compileSdk 35` / `minSdk 26` / `targetSdk 35` / `buildToolsVersion 35.0.0`。

权限（`AndroidManifest.xml`）：`INTERNET`、`ACCESS_NETWORK_STATE`、
`READ_EXTERNAL_STORAGE`(≤32)、`WRITE_EXTERNAL_STORAGE`(≤29)、`MANAGE_EXTERNAL_STORAGE`、
`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`，
另有 `FileProvider`（authority `${applicationId}.fileprovider`，配置见 `res/xml/file_paths.xml`）。

组件：
- `MainActivity`：主界面；带 `QS_TILE_PREFERENCES` intent-filter（长按快捷磁贴打开应用）。
- `SyncTileService`：控制中心快捷磁贴（`QS_TILE`），点击直接启动 `TileSyncRunner`（进程内协程，不起前台服务）；
  磁贴状态由 `SyncRunState` + `SyncTileService.refreshStates()` 维护。
- `SyncForegroundService`：前台服务（备用，磁贴当前不走它）。
- `MainApplication`：创建通知通道（`SyncNotifications.createChannels`）。

---

## 三、雷区（不能乱改）

### 1. `SmbStorageClient.kt` 已稳定，不要改

- SMB 走局域网，已完全可用；**改 WebDAV 时绝不触碰此文件**
- `writeManifest` 是**直接覆盖写**，不要改回 `.tmp + rename`
  - Windows SMB 上 rename 会返回 `ACCESS_DENIED`，导致「实际成功却报错」
- `SMBClient` / `DiskShare` 已做连接复用 + 失败重试（`executeOnShare` 内 `isTransportFailure` 判断）；
  改动时不要破坏「同一 key（server|share）复用、失败重置重建」的逻辑

### 2. `StorageClient` 接口改一处影响两端

- 任何方法签名变更必须**同步修改 `SmbStorageClient` 和 `WebdavStorageClient`**
- 新增方法时两个实现都要处理

### 3. base 快照命名不能简化

```kotlin
manifest_base_${协议}_${taskId}.json   // 必须带协议
```

- 只用 taskId 会让同名 SMB / WebDAV 映射**互相覆盖**
- `loadBaseManifest` 里的**旧文件名回退逻辑**不要删，否则老用户基准丢失
- **改名映射必须调 `renameBaseManifest`**，否则新名字找不到旧基准，会误弹「基准丢失」

### 4. 持久化模型加字段必须处理 Gson

- Gson **绕过 Kotlin 构造函数的默认值**，旧数据反序列化得到的是 `null`
- 给 `SyncTask` / `Manifest` / `RemoteServer` 加字段后，必须在读取处**补齐 null**
- 曾导致：`protocol` 为 null → 一访问就闪退，App 打不开

### 5. `DiffEngine` 是同步核心，改动需全局检查

`Diff3WayResult` 的四个队列与若干特殊标记互相联动：

- 四队列：`pushUpload` / `pushDeleteRemote` / `pullDownload` / `pullDeleteLocal`
- 冲突与基准：`conflicts`、`needsBaseRebuildChoice`、`canPushSafely`、`canPullSafely`
- 远端异常标记：`remoteWipedOut`、`remoteDeletedButLocalExists`、`remoteDeletedNormally`、
  `remoteAddedOutsideApp`、`remoteModifiedOutsideApp`、`remoteManifestMissing`
- 并发标记：`hasConcurrentChanges`（本地和远端都相对 base 改过，**即使改了不同文件**，也不能逐文件合并）

改动任一分支后，必须检查这**三处**口径是否一致：

1. `SyncController.pushToSmb` 的拦截顺序
2. `SyncController.pullFromSmb` 的拦截顺序
3. `HomeScreen` 状态检测的统计逻辑（经 `SyncInspector.inspect`）

两处流程的拦截顺序（必须一致）：

```
4.1  base 丢失 / 远端被清空   → 基准选择弹窗（清空时另一套文案）
4.15 并发修改（hasConcurrentChanges）→ 以本地为准 / 以远端为准（+二次确认）
4.2  冲突（conflicts）        → 冲突弹窗
4.3  外部删除（remoteDeletedButLocalExists）→ 远端文件不存在弹窗
4.4  外部新增（remoteAddedOutsideApp）      → 未知来源弹窗
4.5  外部修改（remoteModifiedOutsideApp）   → 外部修改弹窗（以远端为准 / 以本地为准）
4.5(拉取)  本地有未推送变动 → 提示先推送
```

⚠️ 三处不一致会出现「提示已同步，点按钮却弹冲突」

“外部修改”的判据：**远端磁盘文件大小** vs **远端 manifest.json 记录的 size** 不一致
（App 写完会重写清单，正常同步不会不一致）。检测在 `buildRemoteManifest`，按相对路径精确匹配
`storedMap[relativePath]`（不能用「文件名+大小」兜底匹配，大小不同兜底键命中不了）。

### 6. manifest.json 的排除规则

- 扫描远端时必须**同时排除** `manifest.json` 和 `manifest.json.tmp`
- 漏掉任何一个都会让它被误认为「来源未知」，表现为永远差 1 项未同步

### 7. WebDAV 的编码与状态码（改了就坏）

- `resolveUrl` **禁止手动 URL 编码**（OkHttp 会自动编码，手动会导致中文双重编码）
- `urlPathOf` **必须调 `decodePath`**（服务器返回 %XX 编码，不解码会显示乱码）
- 所有 WebDAV 响应判断必须**显式接受 207**

  ```kotlin
  if (response.isSuccessful || code == 207)
  ```

- `PROPFIND` / `MKCOL` / `MOVE` **只能用 OkHttp**，`HttpURLConnection` 有方法白名单会直接拒绝
  （`WebdavStorageClient.kt` 中 `HttpURLConnection` 仅出现在说明该问题的注释里，不要误当成待修代码）

### 8. `HomeScreen` 的字符串预解析

- 所有 `stringResource` 必须在**组合函数体内**提前取成 `val`
- 绝不能写在 `remember {}`、`onClick`、`onDismissRequest`、`LaunchedEffect`、`coroutineScope.launch` 里
- 协程里只能使用预解析好的变量

### 9. 协议隔离

- 唯一键必须用 `taskUniqueKey(task)`（格式 `"协议:任务名"`），不能只用 `task.id`
- 所有按任务取服务器配置的地方必须用 `serverForTask(task)`
- 文件管理页**跟随设置里的协议**，不要加回切换按钮

### 10. 重建基准必须同时写远端清单

`forceRebuild(preferLocal = false)`（以远端为准）的结尾第 3 步除了 `saveBaseManifestAligned`
还要 `writeManifest`，把重建后的远端状态回写。
**曾经漏写**，导致远端文件曾被外部修改后，清单里的 size 仍是旧值 → 下次扫描再次判「外部修改」→
「同步完却仍提示未同步」。
`forceRebuild(preferLocal = true)` 本来就写，两分支都要写。

---

## 四、静态检查（不构建）

**构建由用户负责**（见 1.4）。助手只做静态检查，用于在用户编译前把明显错误挡掉：

**1. 语法解析**（只解析、不链接，依赖缺失报错可忽略）：

```powershell
$env:JAVA_HOME = "D:\Android Studio\jbr"
# 用 kotlin-compiler-embeddable 仅做语法检查，只看语法错误
```

**判断标准**：

- 真问题：`expecting` / `Unexpected` / `unexpected token` / `Unclosed`
- 误报：`unresolved reference 'compose' | 'androidx' | 'okhttp' | 'R'`（缺依赖，一律忽略）

**2. 引用与资源一致性**（这些检查要保留，很有用）：

- 新增的 `R.string.xxx` 必须都能在 `values/strings.xml` 找到对应 key，且无未引用 key
- `strings.xml` 必须是合法 XML（可用 `[xml]` 转换校验）
- 改动 `StorageClient` 接口后，确认两个实现都已更新
- 改动取值逻辑后，确认调用点没有遗漏

其他环境事实：

- 本机有git，但由用户控制非特别要求不允许使用；需要看仓库状态时可读 `.git/index`
- Gradle 缓存与 `.gradle` 目录在工作区外，助手无写权限（这也是无法构建的原因之一）

---

## 五、同步语义（Steam 云存档 + 手动触发）

### 按钮行为

- **推送**：本地 → 远端，上传新增/修改 + 删除远端已删文件，无弹窗
- **同步**：只拉取，下载新增/修改 + 删除本地已删文件

### 需要弹窗/中止的情况

| 情况 | 处理 |
|---|---|
| 两边都改 / 一边删一边改 | 冲突弹窗 |
| 本地与远端都相对 base 改过（即使改了不同文件） | 并发修改弹窗（整体选边 + 二次确认） |
| 外部删除（manifest 有但磁盘无） | 远端文件不存在弹窗 |
| 外部新增（磁盘有但 manifest 无） | 未知来源弹窗 |
| 外部修改（远端磁盘大小 ≠ manifest 记录大小） | 外部修改弹窗（以远端为准 / 以本地为准） |
| base 丢失且两边有文件 | 基准选择弹窗 |
| 远端被清空 | 清空确认弹窗 |
| 本地有未推送变动但点了同步 | 提示先推送 |

弹窗按钮约定：**取消按钮放 `dismissButton`（最左）**，决策选项放 `confirmButton`；
不要把取消塞进 `confirmButton` 的 Row 里（会夹在选项中间）。

**推送时若发现远端删了文件**：正规删除提示点同步，外部删除弹窗询问。

### 远端状态来源

```text
buildRemoteManifest() =
    递归扫描真实文件（scanRemoteTree）
  + manifest.json 仅作 MD5 缓存
  → 合并出真实远端状态
```

- manifest 丢失且内容一致 → **刷新时静默补回**

---

## 六、字符串 XML 格式约束

- 含单引号的必须**用双引号包裹**

  ```xml
  <string name="fm_rename_dialog_title">"重命名 '%1$s'"</string>
  ```

- XML 注释里**不能出现 `--`**，分隔线用 `═` 或 `─`
- 分组顺序与界面结构保持一致（现有 7 个大分组 `[1]`~`[7]`，大组内用 `4.1` 这类小分组，见中文表分组标题）
- 新建语言表时，key 必须存在于中文表中，不要引入中文表没有的 key

---

## 七、现有功能与机制（2026/12/17-v0.0.9）

### 同步入口（首页）

- **双按钮模式**（设置开关 `use_explicit_action_buttons`）：分别有「推送」「同步」按钮。
- **单按钮模式**（默认）：一个「智能同步」按钮；点击后先 `SyncInspector.inspect`：
  - 有需用户决策的问题 → 走 `runPush()` 触发对应弹窗
  - 本地有改动 / 远端有改动 / 两边都有 → 分别推送 / 拉取 / 并发处理
  - 都没有 → 提示「已同步」
- 推送/拉取的核心逻辑在 `HomeScreen` 的 `runPush` / `runPull` 两个 lambda 里，两模式共用。

### 状态检测与校验（应用内与磁贴共用）

- `SyncInspector.inspect(...)` 统一做「本地扫描 + 远端扫描 + 3-Way 比对」，返回 `TaskInspection`
  （计数 + 标记 + `needsUserDecision`）。
- 应用内刷新：`allowManifestRebuild = true`（远端清单丢失且内容一致时可静默补回）。
- 磁贴路径：`allowManifestRebuild = false`（磁贴**绝不写远端**，清单丢失 → 交给用户到应用内处理）。
- `AutoSyncEngine` 基于 `TaskInspection` 决定：推 / 拉 / 需要到应用内决策（`NeedsUserAction`）。
- 磁贴同步流程：`TileSyncRunner.start` → `SyncRunState.tryAcquire` → 发进度通知 → `runOnce`（逐个任务）
  → 释放锁 → 刷新磁贴 → 发结果通知（`SyncNotificationPoster`，独立通知 ID，避免被进度通知压制）。

### 设置项（`PreferencesManager`）

- 存储协议（SMB / WebDAV，在设置页里点标题行切换；文件管理页不提供切换按钮）
- 显示隐藏文件（仅影响文件管理列表显示；`isHiddenFile` 还包含 manifest.json / .tmp）
- 使用具体操作按钮（`use_explicit_action_buttons`）
- 主题外观（LIGHT / DARK / 跟随系统，`themeMode`）
- 系统语言（`appLanguage`）

### 主题与配色约定

- 所有颜色定义在 `ui/theme/Theme.kt`，基础色在 `ui/theme/Color.kt`；界面一律引用
  `MaterialTheme.colorScheme.*`（未定义字段会回退 Material 默认紫，所以要新增/改用已有字段）。
- **弹窗必须写在 `GameSSTheme { }` 作用域内**，否则拿不到主题配色（曾经重置弹窗写在作用域外 → 变紫）。
- 深浅模式判断：用 `LocalIsDarkTheme`（`Theme.kt` 提供，跟随 `GameSSTheme(darkTheme=...)`），
  **不要用 `isSystemInDarkTheme()`**（应用有强制浅色/深色选项）。
- 卡片统一：底色 `surface`、shape `shapes.medium`、`shadowElevation = 1.dp`、**不要设 `tonalElevation`**
  （`ElevatedCard` 内部只传 shadowElevation；设了 tonal 会叠色调，浅色模式会不一致）。
- `error` / `errorContainer` / `onErrorContainer` 保持 Material 默认红（不覆盖）。
- 分割线 / 分隔符：用 `onSurfaceVariant.copy(alpha = ~0.12f)`，太深或太浅都会看不见。

### 文件管理页

- 左右双栏（本地 / 远端），跟随设置里的协议；分割线只在文件列表下方一处；
  路径条上方那条分割线由全局标题栏统一提供，**不要重复加**。
- 复制文件夹时无条件排除 Windows 系统文件（`isWindowsSystemFile`）；
  列表显示隐藏文件受开关控制（`isHiddenFile`）。
- 新建文件夹（FAB）无阴影（与卡片样式统一）。