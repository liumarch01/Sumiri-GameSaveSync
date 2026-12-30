package com.sumiri.gss.data.local

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.sumiri.gss.data.model.ProtocolType
import com.sumiri.gss.data.model.RemoteServer
import com.sumiri.gss.data.model.SyncTask

data class SmbConfig(
    val ip: String,
    val shareName: String,
    val user: String,
    val pass: String
)

data class WebdavConfig(
    val url: String,
    val user: String,
    val pass: String
)

class PreferencesManager(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("gss_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    // 协议类型 ("SMB" 或 "WEBDAV")
    fun saveProtocol(protocol: String) {
        prefs.edit().putString("selected_protocol", protocol).apply()
    }

    fun getProtocol(): String {
        return prefs.getString("selected_protocol", "SMB") ?: "SMB"
    }

    // 独立 SMB 配置
    fun saveSmbConfig(ip: String, shareName: String, user: String, pass: String) {
        prefs.edit()
            .putString("smb_ip", ip)
            .putString("smb_share", shareName)
            .putString("smb_user", user)
            .putString("smb_pass", pass)
            .apply()
    }

    fun loadSmbConfig(): SmbConfig {
        val ip = prefs.getString("smb_ip", prefs.getString("server_ip", "")) ?: ""
        val share = prefs.getString("smb_share", prefs.getString("server_share", "")) ?: ""
        val user = prefs.getString("smb_user", prefs.getString("server_user", "")) ?: ""
        val pass = prefs.getString("smb_pass", prefs.getString("server_pass", "")) ?: ""
        return SmbConfig(ip, share, user, pass)
    }

    // 独立 WebDAV 配置
    fun saveWebdavConfig(url: String, user: String, pass: String) {
        prefs.edit()
            .putString("webdav_url", url)
            .putString("webdav_user", user)
            .putString("webdav_pass", pass)
            .apply()
    }

    fun loadWebdavConfig(): WebdavConfig {
        val url = prefs.getString("webdav_url", "") ?: ""
        val user = prefs.getString("webdav_user", "") ?: ""
        val pass = prefs.getString("webdav_pass", "") ?: ""
        return WebdavConfig(url, user, pass)
    }

    fun saveServer(server: RemoteServer, shareName: String) {
        // 按协议分别保存，避免在 WebDAV 模式下把 URL 写进 SMB 的 IP 槽位
        when (server.protocol) {
            ProtocolType.WEBDAV -> {
                saveWebdavConfig(server.baseUrl, server.username, server.password)
                saveProtocol("WEBDAV")
            }
            ProtocolType.SMB -> {
                saveSmbConfig(server.baseUrl, shareName, server.username, server.password)
                saveProtocol("SMB")
            }
        }
    }

    fun loadServer(): Pair<RemoteServer, String> {
        // 根据当前选择的协议返回对应的服务器配置。
        // 之前这里固定返回 SMB，导致即使在设置页切到 WebDAV，同步仍然走 SMB。
        return when (getProtocol()) {
            "WEBDAV" -> {
                val dav = loadWebdavConfig()
                val server = RemoteServer(
                    id = "default_server",
                    name = "WebDAV",
                    protocol = ProtocolType.WEBDAV,
                    baseUrl = dav.url,
                    username = dav.user,
                    password = dav.pass
                )
                Pair(server, "")
            }
            else -> {
                val smb = loadSmbConfig()
                val server = RemoteServer(
                    id = "default_server",
                    name = "Windows PC Share",
                    protocol = ProtocolType.SMB,
                    baseUrl = smb.ip,
                    username = smb.user,
                    password = smb.pass
                )
                Pair(server, smb.shareName)
            }
        }
    }

    /**
     * 按指定协议获取服务器配置，返回 (服务器, 共享名)。
     *
     * 与 [loadServer] 的区别：不依赖全局「当前协议」，而是由调用方指定，
     * 从而支持同时存在 SMB 映射与 WebDAV 映射。
     */
    fun loadServerFor(protocol: ProtocolType?): Pair<RemoteServer, String> {
        // protocol 可能为 null（旧数据 / Gson 反序列化），统一兜底为 SMB
        return when (protocol) {
            ProtocolType.WEBDAV -> {
                val dav = loadWebdavConfig()
                Pair(
                    RemoteServer(
                        id = "webdav_server",
                        name = "WebDAV",
                        protocol = ProtocolType.WEBDAV,
                        baseUrl = dav.url,
                        username = dav.user,
                        password = dav.pass
                    ),
                    ""
                )
            }
            ProtocolType.SMB, null -> {
                val smb = loadSmbConfig()
                Pair(
                    RemoteServer(
                        id = "smb_server",
                        name = "Windows PC Share",
                        protocol = ProtocolType.SMB,
                        baseUrl = smb.ip,
                        username = smb.user,
                        password = smb.pass
                    ),
                    smb.shareName
                )
            }
        }
    }

    fun saveTaskList(taskList: List<SyncTask>) = synchronized(taskListLock) {
        val json = gson.toJson(taskList)
        prefs.edit().putString("task_list_json", json).commit()
        Unit
    }

    /** 校验和改名后一次提交映射，避免保存和旧基准迁移之间出现待改名任务。 */
    fun renameTask(original: SyncTask, newName: String): List<SyncTask> = synchronized(taskListLock) {
        val current = loadTaskList("")
        val protocol = original.protocol ?: ProtocolType.SMB
        val updated = current.map {
            if (it.id == original.id && (it.protocol ?: ProtocolType.SMB) == protocol) {
                it.copy(id = newName, displayName = newName)
            } else it
        }
        val saved = prefs.edit().putString("task_list_json", gson.toJson(updated)).commit()
        if (!saved) return@synchronized current
        if (updated == current) return@synchronized current
        updated
    }

    fun loadTaskList(defaultLocalPath: String): List<SyncTask> {
        return decodeTaskList(defaultLocalPath)
    }

    /** 比较已保存的映射；旧数据的 protocol null 同样按 SMB 补齐。 */
    fun peekTaskList(defaultLocalPath: String): List<SyncTask> = synchronized(taskListLock) {
        decodeTaskList(defaultLocalPath)
    }

    private fun decodeTaskList(defaultLocalPath: String): List<SyncTask> {
        val json = prefs.getString("task_list_json", null)
        if (json.isNull_or_blank()) {
            return emptyList()
        }
        val type = object : TypeToken<List<SyncTask>>() {}.type
        val parsed: List<SyncTask?>? = gson.fromJson(json, type)
        // 关键：Gson 反序列化会绕过 Kotlin 构造函数的默认值。
        // 旧版本保存的映射没有 protocol 字段，反序列化后该字段为 null，
        // 尽管声明成了非空类型 ProtocolType，运行时仍可能是 null，
        // 一旦参与比较/解构就会 NullPointerException（表现为启动即闪退）。
        // 这里显式补齐为 SMB，兼容升级前的数据。
        return parsed.orEmpty()
            .filterNotNull()
            .map { task ->
                @Suppress("USELESS_ELVIS")
                val protocol: ProtocolType = task.protocol ?: ProtocolType.SMB
                val serverId: String = if (task.serverId.isNullOrBlank()) {
                    if (protocol == ProtocolType.WEBDAV) "webdav_server" else "smb_server"
                } else task.serverId
                if (task.protocol == null || task.serverId != serverId) task.copy(protocol = protocol, serverId = serverId)
                else task
            }
    }

    fun saveActiveTaskId(taskId: String) {
        prefs.edit().putString("active_task_id", taskId).apply()
    }

    fun getActiveTaskId(): String {
        return prefs.getString("active_task_id", "") ?: ""
    }

    fun setShowHiddenFiles(show: Boolean) {
        prefs.edit().putBoolean("show_hidden_files", show).apply()
    }

    fun getShowHiddenFiles(): Boolean {
        return prefs.getBoolean("show_hidden_files", false)
    }

    /**
     * 是否使用「独立的推送 / 同步按钮」。
     *
     * - false（默认）：主页显示一个「智能同步」大按钮，自动判断该推送还是该同步
     * - true：主页显示原来那组独立的【推送】【同步】按钮
     */
    fun setUseExplicitActionButtons(useExplicit: Boolean) {
        prefs.edit().putBoolean("use_explicit_action_buttons", useExplicit).apply()
    }

    fun getUseExplicitActionButtons(): Boolean {
        return prefs.getBoolean("use_explicit_action_buttons", false)
    }

    /** WebDAV 批量传输：关闭时逐个传输；默认关闭，SMB 始终逐个传输。 */
    fun setWebdavConcurrentTransfer(concurrent: Boolean) {
        prefs.edit().putBoolean("webdav_concurrent_transfer", concurrent).apply()
    }

    fun getWebdavConcurrentTransfer(): Boolean {
        return prefs.getBoolean("webdav_concurrent_transfer", false)
    }

    /** 仅控制 WebDAV 并发开启时的上限；关闭并发时仍只有一个传输工作者。 */
    fun setWebdavConcurrentLimit(limit: Int) {
        val safeLimit = limit.coerceIn(WEBDAV_CONCURRENT_MIN, WEBDAV_CONCURRENT_MAX)
        prefs.edit().putInt("webdav_concurrent_limit", safeLimit).apply()
    }

    fun getWebdavConcurrentLimit(): Int {
        return prefs.getInt("webdav_concurrent_limit", WEBDAV_CONCURRENT_DEFAULT)
            .coerceIn(WEBDAV_CONCURRENT_MIN, WEBDAV_CONCURRENT_MAX)
    }

    fun setThemeMode(mode: String) {
        prefs.edit().putString("theme_mode", mode).apply()
    }

    fun getThemeMode(): String {
        return prefs.getString("theme_mode", "SYSTEM") ?: "SYSTEM"
    }

    fun setAppLanguage(lang: String) {
        prefs.edit().putString("app_language", lang).apply()
    }

    fun getAppLanguage(): String {
        return prefs.getString("app_language", "ZH") ?: "ZH"
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun String?.isNull_or_blank(): Boolean = this == null || this.trim().isEmpty()

    companion object {
        private val taskListLock = Any()
        const val WEBDAV_CONCURRENT_MIN = 1
        const val WEBDAV_CONCURRENT_DEFAULT = 3
        const val WEBDAV_CONCURRENT_MAX = 64
    }
}
