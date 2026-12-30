package com.sumiri.gss.service

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 主页状态检测的结论状态（图标选择用）。
 */
enum class AutoCheckState { NONE, ERROR, SYNCED, INFO }

/**
 * 主页「同步操作」的**进程级**运行状态。
 *
 * 之前这些状态是 HomeScreen 的 `remember`，同步协程也挂在 `rememberCoroutineScope()` 上：
 * 一旦切到其它 Tab（文件管理 / 设置）或应用退到后台，HomeScreen 离开组合，
 * 协程被取消、状态丢失 —— 表现为「同步到一半被中断」。
 *
 * 这里把它们挪到单例：
 *  - 协程挂在 [scope]（进程级），离开页面不会取消
 *  - 界面状态用 Compose 的 mutableState 承载，回到主页时自动读到最新值
 *  - 主页不可见（离开组合 / 应用不在前台）期间，进度改为显示到通知栏（复用原有的进行中通知）
 *  - 检测结论（[autoCheckTip] 等）同样放这里，从其它页面返回时直接沿用，不必重扫
 */
object HomeSyncState {

    /**
     * 进程级协程作用域：不随某个 Composable 的销毁而取消。
     *
     * **必须用主线程调度器**：这里的协程体会直接写 Compose state（`pendingConflicts`、
     * `logText`、`isOperating` 等）并调用 Toast，这些都是 UI 线程操作。
     * 真正耗时的 IO 都在 SyncController 的 `flowOn(Dispatchers.IO)` 与
     * LocalFileEngine 的 `withContext(Dispatchers.IO)` 里完成，主线程只做轻量收集。
     */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 应用 Context，用于在主页不可见时更新通知；由 MainApplication 初始化 */
    @Volatile
    private var appContext: Context? = null

    /** 在 MainApplication.onCreate 里调用一次 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 是否有同步操作正在进行 */
    var isOperating by mutableStateOf(false)

    /** 当前正在执行的操作描述（显示在弹窗进度提示里） */
    var operatingText by mutableStateOf("")

    /** 当前操作的进度：已完成数量 / 总数量（0/0 表示总量未知） */
    var operatingDone by mutableIntStateOf(0)
    var operatingTotal by mutableIntStateOf(0)

    /** 首页「实时同步日志」的文本；空串表示还没写入过（界面显示初始提示） */
    var logText by mutableStateOf("")

    // ==================== 状态检测结论（跨页面保留） ====================

    /** 检测提示文本；null 表示还没检测过 */
    var autoCheckTip by mutableStateOf<String?>(null)

    /** 检测状态（决定提示卡片的图标） */
    var autoCheckState by mutableStateOf(AutoCheckState.NONE)

    /** 远端是否连通（决定推送/同步按钮是否可用） */
    var isSmbAvailable by mutableStateOf(false)

    /** 是否正在检测 */
    var isCheckingDiff by mutableStateOf(false)

    /**
     * 主页是否在前台显示。
     *
     * = [homeInComposition]（HomeScreen 在组合中） && [appForeground]（Activity 处于 RESUMED）。
     * 任一不满足即视为「不在前台」，此时同步进度改为走通知。
     */
    @Volatile
    var homeVisible: Boolean = false

    /** HomeScreen 是否在组合中（切到文件管理 / 设置页时为 false） */
    @Volatile
    var homeInComposition: Boolean = false

    /** Activity 是否处于 RESUMED（退到桌面 / 锁屏时为 false） */
    @Volatile
    var appForeground: Boolean = false

    /**
     * 重新推导 [homeVisible]，并在「刚变为不可见」时立刻把进度挂到通知栏。
     */
    fun refreshHomeVisible() {
        val visible = homeInComposition && appForeground
        val wasVisible = homeVisible
        homeVisible = visible
        if (wasVisible && !visible) {
            // 从「主页可见」变成「不可见」（切页 / 退后台）：如果正在同步就显示进度通知
            notifyProgressIfHidden()
        }
    }

    /** 标记一次操作开始（清空上次的进度；主页不可见时显示进度通知） */
    fun beginOperation() {
        isOperating = true
        operatingDone = 0
        operatingTotal = 0
        notifyProgressIfHidden()
    }

    /** 更新进度（主页不可见时同步刷新通知里的进度条） */
    fun updateProgress(done: Int, total: Int) {
        operatingDone = done
        operatingTotal = total
        notifyProgressIfHidden()
    }

    /** 标记一次操作结束 */
    fun endOperation(failed: Boolean = false) {
        isOperating = false
        operatingDone = 0
        operatingTotal = 0
        operatingText = ""
        // 主页不可见时：把「进行中」通知换成结果通知（复用原有的结果通知文案）
        if (!homeVisible) {
            val ctx = appContext ?: return
            SyncNotificationPoster.cancelProgress(ctx)
            val titleRes = if (failed) {
                com.sumiri.gss.R.string.notif_title_failed
            } else {
                com.sumiri.gss.R.string.notif_title_finished
            }
            SyncNotificationPoster.post(
                ctx,
                NotifySpec(SyncNotifications.CHANNEL_RESULT, titleRes, logText)
            )
        }
    }

    /**
     * 主页不可见且正在操作时，把进度写到「进行中」通知。
     *
     * 主页可见时不需要通知：页面自己的进度条已经显示了。
     */
    fun notifyProgressIfHidden() {
        if (homeVisible) return
        val ctx = appContext ?: return
        if (!isOperating) return
        SyncNotificationPoster.showProgress(ctx, done = operatingDone, total = operatingTotal)
    }
}
