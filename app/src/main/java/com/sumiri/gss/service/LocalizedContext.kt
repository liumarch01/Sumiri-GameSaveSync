package com.sumiri.gss.service

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import com.sumiri.gss.data.local.PreferencesManager
import java.util.Locale

/**
 * 按「应用内选择的语言」包装 Context。
 *
 * 应用内语言是通过 `AppCompatDelegate.setApplicationLocales(...)` 实现的，
 * 它只会接管 AppCompat 体系内的 Activity。TileService 与 Service 不在接管范围内，
 * 因此直接取 `context.getString(...)` 会得到**系统语言**的文案，
 * 表现出来就是：应用内切到日文、系统是中文时，通知仍然是中文。
 *
 * 这里按 [PreferencesManager.getAppLanguage] 手动覆盖 locale，保证通知文案与应用内一致。
 */
object LocalizedContext {

    /**
     * 返回一个按应用内语言本地化的 Context。
     *
     * 注意返回值只用于取字符串资源 / 构建 Notification，不要拿去启动 Activity。
     */
    fun wrap(context: Context): Context {
        val langCode = runCatching { PreferencesManager(context).getAppLanguage() }.getOrDefault("ZH")
        val locale = when (langCode) {
            "EN" -> Locale.ENGLISH
            "JA" -> Locale.JAPANESE
            // 与 MainActivity 中 setApplicationLocales("zh-CN") 保持一致
            "ZH" -> Locale.SIMPLIFIED_CHINESE
            // "SYSTEM" 或其他值：不覆盖，沿用系统
            else -> return context
        }

        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList(locale))
        return context.createConfigurationContext(config)
    }
}
