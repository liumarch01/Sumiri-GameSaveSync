package com.sumiri.gss.data.model

import com.sumiri.gss.BuildConfig

/**
 * 应用全局配置接口，所有版本信息和全局链接统一在此集中维护
 * 你可以在这里直接修改网址，版本号会自动从 app/build.gradle.kts 中的 versionName 读取
 */
object AppConfig {
    /** 当前应用版本名称（自动从 build.gradle.kts 的 versionName 读取） */
    val APP_VERSION: String get() = BuildConfig.VERSION_NAME

    /** 本地使用指南 HTML 文件路径 */
    const val LOCAL_GUIDE_URL = "file:///android_asset/guide.html"

    /** GitHub 仓库相关链接（填入你自己的 GitHub 用户名和仓库名） */
    const val GITHUB_RELEASES_API = "https://api.github.com/repos/liumarch01/Sumiri-GameSaveSync/releases/latest"
    const val GITHUB_REPO_URL = "https://github.com/liumarch01/Sumiri-GameSaveSync"
}
