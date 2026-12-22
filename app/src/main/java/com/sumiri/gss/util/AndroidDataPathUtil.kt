package com.sumiri.gss.util

import android.os.Build
import java.io.File

/**
 * Android 11+ 访问 `/Android/data`（以及 `/Android/obb`）的变通处理。
 *
 * Android 11 起 FUSE（MediaProvider）对 `/Android/data` 做**路径前缀匹配**：
 * 访问路径匹配到该受控目录时，会校验「发起请求的 App 包名」是否等于「目标文件夹包名」，
 * 不一致就拒绝（`listFiles()` 表现为空列表 / 抛异常）。
 *
 * 变通：在路径的 `Android/data` 后插入一个零宽空格（`\u200B`）。
 *  - FUSE 的字符串匹配认为这是个普通目录，不再做包名校验
 *  - 内核的文件系统规范化（sdcardfs / ext4·f2fs 的 Unicode 规范化）会忽略该不可见字符，
 *    最终命中真实的物理目录
 *
 * 注意：这是利用系统实现细节的绕过，**不是官方支持**。
 * 厂商 ROM 可能不生效；新版本 Android 也可能随时修掉。
 * 访问失败时需要回退提示用户（本工具只负责「试」）。
 */
object AndroidDataPathUtil {

    /** 零宽空格（Zero-Width Space） */
    private const val ZERO_WIDTH = "\u200B"

    /** 访问受限目录时，需要在目录名后插入零宽字符的目录名（小写比较） */
    private val RESTRICTED_DIRS = setOf("data", "obb")

    /**
     * 把 `current` 转成「可访问的」路径：
     *  - 若路径已在受限目录（`/Android/data` 或 `/Android/obb`）下 → 返回带零宽字符的版本
     *  - 否则原样返回
     *
     * 只在 Android 11+ 需要这样；更低版本直接返回原路径。
     */
    fun toAccessibleFile(current: File): File {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return current
        val path = current.absolutePath
        val converted = insertZeroWidth(path) ?: return current
        return if (converted == path) current else File(converted)
    }

    /**
     * 在路径的 `Android/data` 或 `Android/obb` 之后插入零宽字符。
     *
     * 例：`/storage/emulated/0/Android/data/com.foo.game/save`
     *  → `/storage/emulated/0/Android/data\u200B/com.foo.game/save`
     *
     * 若路径里还没有受限目录段（例如当前在 `/storage/emulated/0`），返回 null（无需转换）。
     */
    fun insertZeroWidth(path: String): String? {
        val sep = if (path.contains('\\')) '\\' else '/'
        val parts = path.split(sep)
        for (i in parts.indices) {
            val part = parts[i]
            if (!part.equals("Android", ignoreCase = true)) continue
            if (i + 1 >= parts.size) continue
            val next = parts[i + 1]
            // 已带零宽字符：视为已处理
            if (next.contains(ZERO_WIDTH)) return path
            if (!RESTRICTED_DIRS.contains(next.lowercase())) continue
            val mutable = parts.toMutableList()
            mutable[i + 1] = next + ZERO_WIDTH
            return mutable.joinToString(sep.toString())
        }
        return null
    }

    /**
     * 去掉路径里的零宽字符，用于界面显示 / 保存给用户看。
     */
    fun stripZeroWidth(path: String): String = path.replace(ZERO_WIDTH, "")

    /** File 版本的去零宽字符（用于显示） */
    fun stripZeroWidth(file: File): File = File(stripZeroWidth(file.absolutePath))
}
