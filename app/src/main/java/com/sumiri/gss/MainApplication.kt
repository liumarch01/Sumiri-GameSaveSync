package com.sumiri.gss

import android.app.Application
import androidx.annotation.Keep
import com.sumiri.gss.service.HomeSyncState
import com.sumiri.gss.service.SyncNotifications

class MainApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // 快捷同步的通知通道：通道创建后重要性无法再修改，必须在首次使用前建好
        SyncNotifications.createChannels(this)
        // 主页同步的运行状态需要应用 Context 才能在后台时更新通知
        HomeSyncState.init(this)
    }

    /**
     * 魅族 Flyme 专用的夜间模式豁免声明方法
     * Flyme 的 MzNightModeManager 会通过反射调用此方法：
     * 返回 2 代表应用已自适配深色模式，指示 Flyme 彻底禁用系统层的强制反色/二次刷色。
     */
    @Keep
    fun mzNightModeUseOf(): Int {
        return 2
    }
}
