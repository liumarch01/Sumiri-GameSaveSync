package com.sumiri.gss.service

import android.util.Log

/**
 * 快捷同步的**进程级**运行状态与互斥。
 *
 * 这里必须放在单例里，而不是 Service 的实例字段：
 *  - Service 实例可能被系统销毁重建，实例字段会丢失，导致状态/锁卡死
 *  - 磁贴与服务要看到同一份状态
 *
 * 所有状态变更都由 try/finally 保证回归，避免出现「只有第一次能点」的情况。
 */
object SyncRunState {

    private const val TAG = "GameSS.SyncRunState"

    /** 进程内互斥锁与「已占用」标记 */
    private val lock = Any()
     
    @Volatile
    private var busy: Boolean = false

    /** 最近一次开始时间，用于在检测到卡死时自动放开 */
    @Volatile
    private var startedAt: Long = 0L

    /** 兜底：超过该时长仍占用，视为上次异常未释放（正常同步远小于此时长） */
    private const val STALE_TIMEOUT_MS = 3 * 60 * 1000L

    /** 当前是否应显示为「激活」 */
    fun isActive(): Boolean = synchronized(lock) {
        if (!busy) return false
        // 读状态时也顺手清理过期占用，保证磁贴不会永久卡在激活
        if (System.currentTimeMillis() - startedAt > STALE_TIMEOUT_MS) {
            Log.w(TAG, "stale lock cleared on read")
            busy = false
            startedAt = 0L
            return false
        }
        true
    }

    /**
     * 尝试占用。返回 false 表示已有同步在跑。
     *
     * 若上一次占用已超过 [STALE_TIMEOUT_MS]，会强制放开并重新占用，
     * 防止因进程内异常导致永久卡死（这是「只有第一次能用」的兜底）。
     */
    fun tryAcquire(): Boolean = synchronized(lock) {
        if (busy) {
            val age = System.currentTimeMillis() - startedAt
            if (age < STALE_TIMEOUT_MS) {
                Log.w(TAG, "busy, age=${age}ms")
                return false
            }
            Log.w(TAG, "stale lock detected (age=${age}ms), force release")
        }
        busy = true
        startedAt = System.currentTimeMillis()
        true
    }

    /** 释放占用；必须与 [tryAcquire] 成对调用（放在 finally 里） */
    fun release() {
        synchronized(lock) {
            busy = false
            startedAt = 0L
        }
    }
}
