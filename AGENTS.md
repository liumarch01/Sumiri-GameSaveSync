# GameSS 开发交接文档

> 安卓游戏存档同步工具（Kotlin + Compose，SMB / WebDAV 双协议，类 Git 的 3-Way 同步）

## 开发者本人的话

- 此文档由 agent 生成于 2026/12/02，**使用前先确认当前实际日期**；间隔过久可能已与代码不符，需重新核对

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
- ⚠️ 现状：中文表 key 远多于 `values-en` / `values-ja`（两表只覆盖「应用信息 / Tab 与标题 / 通用按钮」前三组），其余回退显示中文。**不是三表 key 全等**，新增文案不要顺手往 en/ja 里补

### 7. 修改纪律

- **改动限定范围**，不碰正常工作且用户未要求改的部分
- 删除或修改任何东西前，先确认没有其他使用点
- 建议性 warning 默认不动，只修红色 error

---

## 二、项目结构

```
data/model/    Manifest FileEntry SyncTask RemoteServer RemoteFileItem AppConfig
data/local/    LocalFileEngine PreferencesManager
data/remote/   StorageClient(接口) StorageClientFactory ResultExt
               SmbStorageClient WebdavStorageClient
sync/          DiffEngine SyncController
ui/            MainScreen HomeScreen FileManagerScreen SettingsScreen theme/
util/          FileOpener
```

包名 `com.sumiri.gss`，applicationId 同为 `com.sumiri.gss`。

技术栈（版本见 `gradle/libs.versions.toml`）：Kotlin 2.2.10 + Compose BOM 2026.02.01 + Material3，
SMB 用 smbj 0.15.0，WebDAV 用 OkHttp 4.12.0，序列化用 Gson 2.15.0，AGP 9.2.1。

构建参数：`compileSdk 35` / `minSdk 26` / `targetSdk 35` / `buildToolsVersion 35.0.0`。

权限（`AndroidManifest.xml`）：`INTERNET`、`ACCESS_NETWORK_STATE`、
`READ_EXTERNAL_STORAGE`(≤32)、`WRITE_EXTERNAL_STORAGE`(≤29)、`MANAGE_EXTERNAL_STORAGE`，
另有 `FileProvider`（authority `${applicationId}.fileprovider`，配置见 `res/xml/file_paths.xml`）。

---

## 三、雷区（不能乱改）

### 1. `SmbStorageClient.kt` 已稳定，不要改

- SMB 走局域网，已完全可用；**改 WebDAV 时绝不触碰此文件**
- `writeManifest` 是**直接覆盖写**，不要改回 `.tmp + rename`
  - Windows SMB 上 rename 会返回 `ACCESS_DENIED`，导致「实际成功却报错」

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
  `remoteAddedOutsideApp`、`remoteManifestMissing`

改动任一分支后，必须检查这三处口径是否一致：

1. `SyncController.pushToSmb`（约 108 行）的拦截顺序
2. `SyncController.pullFromSmb`（约 319 行）的拦截顺序
3. `HomeScreen` 状态检测的统计逻辑

⚠️ 三处不一致会出现「提示已同步，点按钮却弹冲突」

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

- 本机 **`git` 不在 PATH**，助手无法执行 git 命令；需要看仓库状态时可读 `.git/index`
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
| 外部删除（manifest 有但磁盘无） | 远端文件不存在弹窗 |
| 外部新增（磁盘有但 manifest 无） | 未知来源弹窗 |
| base 丢失且两边有文件 | 基准选择弹窗 |
| 远端被清空 | 清空确认弹窗 |
| 本地有未推送变动但点了同步 | 提示先推送 |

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
- 分组顺序与界面结构保持一致（现有 11 组，见中文表分组标题）
- 新建语言表时，key 必须存在于中文表中，不要引入中文表没有的 key

---

## 七、给助手的新会话开场提示

```text
这是 GameSS 安卓项目（Kotlin + Compose + SMB/WebDAV 存档同步）。
请先读 AGENTS.md，然后读 StorageClient.kt、SyncController.kt、
DiffEngine.kt、HomeScreen.kt 了解现状。
注意：不要执行任何 git 写操作，提交由我用 GitHub Desktop 手动完成。
```
