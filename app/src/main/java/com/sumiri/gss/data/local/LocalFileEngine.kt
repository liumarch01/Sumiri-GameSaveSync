package com.sumiri.gss.data.local

import com.sumiri.gss.data.model.FileEntry
import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.util.AndroidDataPathUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * 本地文件处理与 MD5 增量计算引擎
 */
object LocalFileEngine {

    /**
     * 遍历本地文件夹并生成包含所有文件 MD5 的 Manifest 清单。
     * @param taskId 任务 ID
     * @param baseDir 本地游戏存档根目录 File
     */
    suspend fun generateManifest(
        taskId: String,
        baseDir: File
    ): Manifest = withContext(Dispatchers.IO) {
        // Android 11+ 访问 /Android/data 用带零宽字符的路径（幂等，非受限目录原样返回）
        val accessibleDir = AndroidDataPathUtil.toAccessibleFile(baseDir)
        val fileEntries = mutableListOf<FileEntry>()

        if (accessibleDir.exists() && accessibleDir.isDirectory) {
            traverseDirectory(accessibleDir, accessibleDir, fileEntries)
        }
        Manifest(
            taskId = taskId,
            timestamp = System.currentTimeMillis(),
            files = fileEntries
        )
    }

    /**
     * 计算输入流的 MD5 哈希值
     */
    fun calculateMd5(inputStream: InputStream): String {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(8192)
        var bytesRead: Int
        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            digest.update(buffer, 0, bytesRead)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 计算文件的 MD5 哈希值
     */
    fun calculateMd5(file: File): String {
        return file.inputStream().use { calculateMd5(it) }
    }

    private fun traverseDirectory(
        rootDir: File,
        currentDir: File,
        result: MutableList<FileEntry>
    ) {
        val files = currentDir.listFiles() ?: throw IllegalStateException("无法列出本地目录")
        for (file in files) {
            if (file.isDirectory) {
                traverseDirectory(rootDir, file, result)
            } else if (file.isFile) {
                // 排除同步清单文件：它们只属于远端（记录远端 MD5 缓存），
                // 不应该被当成普通存档同步。否则本地若存在同名文件，
                // 上传时会覆盖远端 manifest.json，导致同步状态错乱。
                if (isManifestFileName(file.name)) continue
                val relativePath = rootDir.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                val size = file.length()
                val lastModified = file.lastModified()

                // 直接计算 MD5。
                //
                // 注意：这里曾经有一个优化——「大小相同且时间戳相差 < 1 秒时复用缓存的 MD5」。
                // 该优化对游戏存档是危险的：存档通常是“覆盖写、大小不变”，
                // 例如每秒自动存档一次、只改动几个字节，此时大小相同、时间在 1 秒内，
                // 会被误判为“没变化”而复用旧 MD5，导致改动永远同步不上去。
                // 因此这里始终真实计算 MD5，正确性优先于性能。
                val md5 = try {
                    calculateMd5(file)
                } catch (e: java.io.IOException) {
                    throw IllegalStateException("无法读取本地文件（${file.length()} 字节）", e)
                } catch (e: SecurityException) {
                    throw IllegalStateException("无权读取本地文件（${file.length()} 字节）", e)
                }

                result.add(
                    FileEntry(
                        relativePath = relativePath,
                        size = size,
                        lastModified = lastModified,
                        md5 = md5
                    )
                )
            }
        }
    }

    /**
     * 是否是同步清单文件（manifest.json / manifest.json.tmp）。
     *
     * 它们只属于远端（记录远端 MD5 缓存），不应进入本地清单同步范围。
     * 规则与远端的排除规则保持一致（见 SmbStorageClient / WebdavStorageClient）。
     */
    private fun isManifestFileName(name: String): Boolean {
        val upper = name.uppercase()
        return upper == "MANIFEST.JSON" || upper == "MANIFEST.JSON.TMP"
    }
}
