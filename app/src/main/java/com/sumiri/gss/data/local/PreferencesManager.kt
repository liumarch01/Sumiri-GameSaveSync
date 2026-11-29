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
        saveSmbConfig(server.baseUrl, shareName, server.username, server.password)
    }

    fun loadServer(): Pair<RemoteServer, String> {
        val smb = loadSmbConfig()
        val server = RemoteServer(
            id = "default_server",
            name = "Windows PC Share",
            protocol = ProtocolType.SMB,
            baseUrl = smb.ip,
            username = smb.user,
            password = smb.pass
        )
        return Pair(server, smb.shareName)
    }

    fun saveTaskList(taskList: List<SyncTask>) {
        val json = gson.toJson(taskList)
        prefs.edit().putString("task_list_json", json).apply()
    }

    fun loadTaskList(defaultLocalPath: String): List<SyncTask> {
        val json = prefs.getString("task_list_json", null)
        if (json.isNull_or_blank()) {
            return emptyList()
        }
        val type = object : TypeToken<List<SyncTask>>() {}.type
        return gson.fromJson(json, type) ?: emptyList()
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
}
