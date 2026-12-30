package com.sumiri.gss.data.remote

import android.util.Xml
import com.google.gson.Gson
import com.sumiri.gss.data.model.Manifest
import com.sumiri.gss.data.model.RemoteFileItem
import com.sumiri.gss.data.model.RemoteServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebDAV 客户端，基于 OkHttp。
 *
 * 为什么用 OkHttp 而不是 HttpURLConnection：
 * WebDAV 依赖 PROPFIND / MKCOL / MOVE 等非标准 HTTP 方法，
 * 而 HttpURLConnection 内部对请求方法有白名单（只允许 OPTIONS/GET/HEAD/POST/
 * PUT/DELETE/TRACE/PATCH），设置 PROPFIND 会直接抛
 * "Expected one of OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH, but was PROPFIND"。
 * OkHttp 允许任意方法，是 Android 上可靠的实现方式。
 *
 * 支持：PROPFIND 列目录/递归扫描、GET 下载、PUT 上传、DELETE 删除、
 * MKCOL 建目录、MOVE 重命名。认证使用 HTTP Basic。
 */
class WebdavStorageClient(
    private val gson: Gson = Gson(),
    private val isolatedConnections: Boolean = false
) : StorageClient {

    companion object {
        const val MANIFEST_FILE_NAME = "manifest.json"

        private const val TIMEOUT_SECONDS = 30L

        /**
         * 数据流拷贝缓冲区大小（上传 / 下载共用）。
         *
         * 下载原先用 `copyTo` 的默认 8KB，上传是 64KB，两者不一致；
         * 统一到 128KB 后，大文件传输的读写次数大幅减少，
         * 对高延迟链路（如直连欧洲服务器）尤其明显。
         */
        private const val COPY_BUFFER_SIZE = 128 * 1024

        /** getlastmodified 的备用日期格式（部分服务器不返回标准 RFC-1123） */
        private val EXTRA_DATE_PATTERNS = listOf(
            DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", java.util.Locale.US),
            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", java.util.Locale.US),
            DateTimeFormatter.ISO_OFFSET_DATE_TIME,
            DateTimeFormatter.ISO_LOCAL_DATE_TIME
        )

        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()

        /** 规范化路径：统一分隔符并去掉首尾斜杠 */
        internal fun cleanPath(path: String): String =
            path.replace('\\', '/').trim().trim('/')

        /** PROPFIND 请求体：只要名称、是否目录、大小、修改时间 */
        private val PROPFIND_BODY: String = """
            <?xml version="1.0" encoding="utf-8" ?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:displayname/>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent()
    }

    /** 普通共享客户端复用连接；只有并发批次创建的独立工作者使用自己的连接池。 */
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .apply {
                if (isolatedConnections) connectionPool(ConnectionPool())
            }
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** 各传输工作者各自建一个连接池；不能使用 by lazy，否则所有实例仍是同一个客户端。 */
    override fun forTransferWorker(): StorageClient = WebdavStorageClient(gson, isolatedConnections = true)

    private val transferPoolClosed = AtomicBoolean(false)

    override fun closeTransferWorker() {
        if (isolatedConnections && transferPoolClosed.compareAndSet(false, true)) {
            httpClient.connectionPool.evictAll()
        }
    }

    // ==================== 对外 API ====================

    override suspend fun testConnection(server: RemoteServer, shareName: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = buildBaseUrl(server)
                val request = newRequest(server, base)
                    .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
                    .header("Depth", "0")
                    .build()

                execute(request).use { response ->
                    val code = response.code
                    // WebDAV 的 PROPFIND 成功返回 207 Multi-Status，必须显式接受
                    if (response.isSuccessful || code == 207) {
                        true
                    } else {
                        val hint = when (code) {
                            401 -> "认证失败：账号或密码错误（部分网盘需使用「应用密码」）"
                            403 -> "拒绝访问：请检查该账号是否有此目录的读写权限"
                            404 -> "路径不存在：请检查 URL 是否正确（很多服务需要 /dav/ 这样的基础路径）"
                            405 -> "服务器不支持 PROPFIND（HTTP 405）"
                            409 -> "目录冲突（HTTP 409）"
                            in 500..599 -> "服务器内部错误（HTTP $code）"
                            else -> "WebDAV 返回 HTTP $code"
                        }
                        val detail = runCatching { response.body?.string()?.take(300) }.getOrNull()
                        error(if (!detail.isNullOrBlank()) "$hint\n$detail" else hint)
                    }
                }
            }.mapFailure { translateException(it) }
        }

    override suspend fun listRemoteFiles(
        server: RemoteServer,
        shareName: String,
        folderPath: String
    ): Result<List<RemoteFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val dirUrl = resolveUrl(server, folderPath)
            val entries = propfind(server, dirUrl, depth = "1")
            val selfPath = urlPathOf(dirUrl)
            entries
                .filter { cleanPath(it.path) != cleanPath(selfPath) }
                .map { it.toRemoteFileItem(folderPath) }
        }.mapFailure { translateException(it) }
    }

    override suspend fun scanRemoteTree(
        server: RemoteServer,
        shareName: String,
        rootPath: String
    ): Result<Map<String, RemoteFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val rootUrl = resolveUrl(server, rootPath)

            // 优先用 Depth: infinity 一次性拉取整棵子树（只发 1 个请求）。
            // 这是 WebDAV 场景下的关键性能优化：
            // 逐层扫描时每个目录都要一次网络往返，访问境外/公网服务器时
            // 每层 300~500ms，深目录会累积到数秒，表现为“同步特别慢”。
            val viaInfinity = scanWithDepthInfinity(server, rootUrl, rootPath)
            if (viaInfinity != null) {
                return@runCatching viaInfinity
            }

            // 服务器不支持 Depth: infinity 时，降级为原来的逐层递归，
            // 行为与优化前完全一致，保证兼容性。
            scanLayerByLayer(server, rootUrl, rootPath)
        }.mapFailure { translateException(it) }
    }

    /**
     * 尝试用 Depth: infinity 一次性扫描。
     *
     * @return 成功时返回扫描结果；服务器不支持（400/403/501 等）时返回 null，
     *         由调用方降级为逐层扫描。
     * @throws java.io.IOException 网络层错误（连接失败/超时）会直接抛出，
     *         避免误判为“不支持 infinity”而多走一轮慢速降级。
     */
    private fun scanWithDepthInfinity(
        server: RemoteServer,
        rootUrl: String,
        rootPath: String
    ): Map<String, RemoteFileItem>? {
        val entries = try {
            propfind(server, rootUrl, depth = "infinity")
        } catch (e: java.io.IOException) {
            // 网络故障：直接向上抛，没必要降级再试
            throw e
        } catch (_: Exception) {
            // 非 IO 异常多为服务器返回了错误码（不支持 infinity）→ 交给调用方降级
            return null
        }
        // 只拿到自身一条说明服务器可能忽略了 infinity，结果不可信，降级处理
        if (entries.size <= 1) return null

        val rootFullPath = cleanPath(urlPathOf(rootUrl))
        val result = LinkedHashMap<String, RemoteFileItem>()
        for (entry in entries) {
            val fullPath = cleanPath(entry.path)
            if (fullPath == rootFullPath) continue
            val relative = relativizePath(fullPath, rootFullPath) ?: continue
            if (relative.isEmpty()) continue
            if (entry.isDirectory) continue
            if (relative == MANIFEST_FILE_NAME) continue
            result[relative] = entry.toRemoteFileItem("")
        }
        return result
    }

    /**
     * 把服务器返回的完整路径 `fullPath` 转成相对 `rootPath` 的路径。
     *
     * 为什么不能直接用 `removePrefix`：
     * `cleanPath` 会去掉首尾斜杠，于是 `rootPath = "saves/game1"` 时，
     * `"saves/game10/slot.sav".removePrefix("saves/game1")` 会得到 `"0/slot.sav"`——
     * 前缀被错误地拦腰截断，相对路径完全错位，表现为「只有部分文件匹配不上、
     * 被反复下载校验」。
     *
     * 这里改为按路径段比较：必须以 `rootPath + "/"` 作为完整前缀，
     * 或整串恰好等于 `rootPath`。不满足时返回 null（该条目不属于本任务目录）。
     *
     * @return 相对路径；不属于该根目录时返回 null
     */
    private fun relativizePath(fullPath: String, rootPath: String): String? {
        if (rootPath.isEmpty()) return fullPath.trimStart('/')
        if (fullPath == rootPath) return ""
        val prefix = "$rootPath/"
        return if (fullPath.startsWith(prefix)) {
            fullPath.removePrefix(prefix)
        } else {
            null
        }
    }

    /**
     * 逐层递归扫描（兼容不支持 Depth: infinity 的服务器）。
     *
     * 每个目录一次 PROPFIND，网络往返次数 = 目录数。
     */
    private fun scanLayerByLayer(
        server: RemoteServer,
        rootUrl: String,
        rootPath: String
    ): Map<String, RemoteFileItem> {
        val rootFullPath = cleanPath(urlPathOf(rootUrl))
        val result = LinkedHashMap<String, RemoteFileItem>()

        val queue = ArrayDeque<String>()
        queue.add(rootUrl)
        val visited = mutableSetOf<String>()

        while (queue.isNotEmpty()) {
            val currentUrl = queue.removeFirst()
            if (!visited.add(currentUrl)) continue

            val entries = try {
                propfind(server, currentUrl, depth = "1")
            } catch (_: Exception) {
                continue
            }
            val currentSelfPath = cleanPath(urlPathOf(currentUrl))

            for (entry in entries) {
                val fullPath = cleanPath(entry.path)
                if (fullPath == currentSelfPath) continue
                val relative = relativizePath(fullPath, rootFullPath) ?: continue
                if (relative.isEmpty()) continue

                if (entry.isDirectory) {
                    queue.add(entry.url ?: resolveUrl(server, relative))
                } else {
                    if (relative == MANIFEST_FILE_NAME) continue
                    result[relative] = entry.toRemoteFileItem("")
                }
            }
        }
        return result
    }

    override suspend fun createDirectory(
        server: RemoteServer,
        shareName: String,
        folderPath: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // 逐级创建，避免中间目录不存在导致 MKCOL 失败
            val parts = cleanPath(folderPath).split('/').filter { it.isNotBlank() }
            var accumulated = ""
            for (part in parts) {
                accumulated = if (accumulated.isEmpty()) part else "$accumulated/$part"
                val url = resolveUrl(server, accumulated)
                val request = newRequest(server, url)
                    .method("MKCOL", ByteArray(0).toRequestBody(null))
                    .build()
                execute(request).use { response ->
                    // 405 = 已存在，视为成功
                    if (!response.isSuccessful && response.code != 405) {
                        error("建目录失败: HTTP ${response.code} ($accumulated)")
                    }
                }
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun renameItem(
        server: RemoteServer,
        shareName: String,
        oldPath: String,
        newName: String,
        isDirectory: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanOld = cleanPath(oldPath)
            val parent = if (cleanOld.contains('/')) cleanOld.substringBeforeLast('/') else ""
            val newRelative = if (parent.isEmpty()) newName else "$parent/$newName"

            val fromUrl = resolveUrl(server, cleanOld)
            val toUrl = resolveUrl(server, newRelative)

            val request = newRequest(server, fromUrl)
                .method("MOVE", ByteArray(0).toRequestBody(null))
                .header("Destination", toUrl)
                .header("Overwrite", "T")
                .build()
            execute(request).use { response ->
                if (!response.isSuccessful && response.code !in 200..299) {
                    error("重命名失败: HTTP ${response.code}")
                }
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun deleteItem(
        server: RemoteServer,
        shareName: String,
        itemPath: String,
        isDirectory: Boolean
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = resolveUrl(server, itemPath)
            val request = newRequest(server, url)
                .delete()
                .build()
            execute(request).use { response ->
                // 404 视为已删除
                if (!response.isSuccessful && response.code != 404) {
                    error("删除失败: HTTP ${response.code}")
                }
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun readManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String
    ): Result<Manifest?> = withContext(Dispatchers.IO) {
        runCatching {
            val path = joinPath(remoteTaskFolder, MANIFEST_FILE_NAME)
            val url = resolveUrl(server, path)
            val request = newRequest(server, url).get().build()

            execute(request).use { response ->
                when {
                    response.code == 404 -> null
                    !response.isSuccessful -> error("读取清单失败: HTTP ${response.code}")
                    else -> gson.fromJson(response.body?.string(), Manifest::class.java)
                }
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun writeManifest(
        server: RemoteServer,
        shareName: String,
        remoteTaskFolder: String,
        manifest: Manifest
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val path = joinPath(remoteTaskFolder, MANIFEST_FILE_NAME)
            val url = resolveUrl(server, path)
            val payload = gson.toJson(manifest).toByteArray(Charsets.UTF_8)
            val request = newRequest(server, url)
                .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            execute(request).use { response ->
                if (!response.isSuccessful) error("写入清单失败: HTTP ${response.code}")
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun uploadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        inputStream: InputStream
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val targetPath = cleanPath(remoteFilePath)
            val parent = if (targetPath.contains('/')) targetPath.substringBeforeLast('/') else ""
            if (parent.isNotEmpty()) {
                // 确保父目录存在（失败不阻断，部分服务器 PUT 会自动建目录）
                try {
                    createDirectory(server, shareName, parent).getOrThrow()
                } catch (_: Exception) {
                    // 忽略
                }
            }

            val url = resolveUrl(server, targetPath)
            // 用流式请求体，避免把整个存档读进内存
            val body = object : RequestBody() {
                override fun contentType() = OCTET_MEDIA_TYPE
                override fun contentLength() = -1L
                override fun writeTo(sink: BufferedSink) {
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = inputStream.read(buffer)
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                    }
                }
            }
            val request = newRequest(server, url).put(body).build()
            execute(request).use { response ->
                if (!response.isSuccessful) error("上传失败: HTTP ${response.code}")
            }
        }.mapFailure { translateException(it) }
    }

    override suspend fun downloadFile(
        server: RemoteServer,
        shareName: String,
        remoteFilePath: String,
        outputStream: OutputStream
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = resolveUrl(server, remoteFilePath)
            val request = newRequest(server, url).get().build()
            execute(request).use { response ->
                if (!response.isSuccessful) error("下载失败: HTTP ${response.code}")
                val body = response.body ?: error("下载失败: 响应体为空")
                // 用 128KB 缓冲区替代 copyTo 的默认 8KB
                body.byteStream().use { input ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        outputStream.write(buffer, 0, read)
                    }
                }
            }
            // 显式返回 Unit，与方法的返回类型保持一致
            Unit
        }.mapFailure { translateException(it) }
    }

    // ==================== PROPFIND ====================

    private data class PropEntry(
        val path: String,
        val url: String?,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long
    ) {
        fun toRemoteFileItem(parentPath: String): RemoteFileItem {
            val name = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
            val itemPath = if (parentPath.isBlank()) name else "${cleanPath(parentPath)}/$name"
            return RemoteFileItem(
                name = name,
                path = itemPath,
                isDirectory = isDirectory,
                size = size,
                lastModified = lastModified
            )
        }
    }

    private fun propfind(server: RemoteServer, url: String, depth: String): List<PropEntry> {
        val request = newRequest(server, url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .header("Depth", depth)
            .build()

        execute(request).use { response ->
            val code = response.code
            if (!response.isSuccessful && code != 207) {
                error("PROPFIND 失败: HTTP $code")
            }
            val body = response.body?.bytes() ?: ByteArray(0)
            return parseMultiStatus(body)
        }
    }

    /** 解析 WebDAV multistatus XML（用 Android 自带的 XmlPullParser） */
    private fun parseMultiStatus(xmlBytes: ByteArray): List<PropEntry> {
        val result = mutableListOf<PropEntry>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")

        var href: String? = null
        var isDir = false
        var size = 0L
        var lastModified = 0L
        var inResponse = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name.lowercase()) {
                        "response" -> {
                            inResponse = true
                            href = null; isDir = false; size = 0L; lastModified = 0L
                        }
                        "href" -> if (inResponse) href = parser.nextText().trim()
                        "collection" -> if (inResponse) isDir = true
                        "getcontentlength" -> if (inResponse) {
                            // 解析失败时保留 -1（未知），而不是 0：
                            // 若误记成 0，所有文件的大小都会与清单不符，
                            // 导致「每次都全量下载校验」；用 -1 可以让上层明确知道「大小未知」。
                            size = parser.nextText().trim().toLongOrNull() ?: -1L
                        }
                        "getlastmodified" -> if (inResponse) {
                            lastModified = parseHttpDate(parser.nextText().trim())
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.lowercase() == "response" && inResponse) {
                        inResponse = false
                        val rawHref = href
                        if (rawHref != null) {
                            result.add(
                                PropEntry(
                                    path = urlPathOf(rawHref),
                                    url = rawHref.takeIf { it.startsWith("http") },
                                    isDirectory = isDir,
                                    size = size,
                                    lastModified = lastModified
                                )
                            )
                        }
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    /**
     * 解析 WebDAV 的 getlastmodified（RFC-1123 日期）。
     *
     * 注意：解析失败返回 0 会让该文件的时间戳变成「1970」，
     * 与 manifest 中缓存的时间戳永远对不上，导致每次状态检查都整文件下载。
     * 因此这里尽量宽松地尝试多种常见格式，全部失败才返回 0。
     */
    private fun parseHttpDate(raw: String): Long {
        if (raw.isBlank()) return 0L
        // 1. 标准 RFC-1123（服务器普遍使用，如 "Wed, 21 Oct 2015 07:28:00 GMT"）
        try {
            return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
        } catch (_: Exception) {
            // 继续尝试其它格式
        }
        // 2. 部分服务器返回 RFC-1123 的宽松变体（星期/年月日顺序或时区名不同）
        for (pattern in EXTRA_DATE_PATTERNS) {
            try {
                return java.time.LocalDateTime.parse(raw, pattern)
                    .atZone(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
            } catch (_: Exception) {
                // 继续尝试下一个
            }
            try {
                return java.time.OffsetDateTime.parse(raw, pattern).toInstant().toEpochMilli()
            } catch (_: Exception) {
                // 继续尝试下一个
            }
        }
        return 0L
    }

    // ==================== OkHttp 基础 ====================

    private fun newRequest(server: RemoteServer, url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        // 显式设置 Basic 认证，避免 OkHttp 的 401 挑战流程在某些服务器上失败
        val user = server.username
        if (user.isNotBlank()) {
            builder.header("Authorization", Credentials.basic(user, server.password))
        }
        return builder
    }

    /**
     * 同步执行请求。
     *
     * 因为整个方法体已经运行在 Dispatchers.IO 上，这里直接 execute() 即可，
     * 不需要 OkHttp 的 enqueue 回调。
     */
    private fun execute(request: Request): Response = httpClient.newCall(request).execute()

    // ==================== URL / 路径 ====================

    private fun buildBaseUrl(server: RemoteServer): String {
        var base = server.baseUrl.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "https://$base"
        }
        return if (base.endsWith("/")) base else "$base/"
    }

    private fun resolveUrl(server: RemoteServer, relativePath: String): String {
        val base = buildBaseUrl(server)
        val clean = cleanPath(relativePath)
        if (clean.isEmpty()) return base
        // 注意：这里不要再手动 URL 编码。
        // OkHttp 会按 RFC 3986 自动对 URL 中的非 ASCII 字符做百分号编码；
        // 若这里再 encode 一次，中文文件名会被双重编码（如 %25E4%25B8%25AD），
        // 服务器无法识别，表现为“中文文件传不上去”。
        return base + clean
    }

    /**
     * 把请求返回的 href / 完整 URL 还原成「未编码的路径」。
     *
     * WebDAV 服务器在 <href> 中返回的是百分号编码的路径（中文文件名尤其明显），
     * 必须解码后才能作为展示用的文件名、以及后续拼接路径使用，
     * 否则会显示成 %E4%B8%AD%E6%96%87 这样的乱码。
     */
    private fun urlPathOf(urlOrHref: String): String {
        val rawPath = try {
            if (urlOrHref.startsWith("http")) {
                URL(urlOrHref).path
            } else {
                urlOrHref.substringBefore('?')
            }
        } catch (_: Exception) {
            urlOrHref
        }
        return decodePath(rawPath)
    }

    /**
     * 逐段做 URL 解码，并把 '+' 还原为空格的位置交给 decode（这里 href 中的 + 是字面量，
     * 因此不使用 URLDecoder 的 form 语义，直接按百分号解码）。
     */
    private fun decodePath(path: String): String {
        if (!path.contains('%')) return path
        val out = StringBuilder(path.length)
        var i = 0
        val bytes = java.io.ByteArrayOutputStream()
        while (i < path.length) {
            val c = path[i]
            if (c == '%' && i + 2 < path.length) {
                val hex = path.substring(i + 1, i + 3)
                val value = hex.toIntOrNull(16)
                if (value != null) {
                    bytes.write(value)
                    i += 3
                    continue
                }
            }
            // 冲刷累积的多字节字符
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), Charsets.UTF_8))
                bytes.reset()
            }
            out.append(c)
            i++
        }
        if (bytes.size() > 0) {
            out.append(String(bytes.toByteArray(), Charsets.UTF_8))
        }
        return out.toString()
    }

    private fun joinPath(base: String, child: String): String {
        val b = cleanPath(base)
        val c = cleanPath(child)
        return when {
            b.isEmpty() -> c
            c.isEmpty() -> b
            else -> "$b/$c"
        }
    }

    private fun translateException(t: Throwable): Exception {
        val msg = t.message.orEmpty()
        val friendly = when {
            msg.contains("401") || msg.contains("403") ->
                "认证失败：请检查 WebDAV 账号与密码（部分网盘需使用「应用密码」）"
            msg.contains("404") ->
                "路径不存在：请检查 WebDAV 地址与远端目录是否正确"
            msg.contains("405") ->
                "服务器不允许该操作（HTTP 405）"
            msg.contains("SSL") || msg.contains("Certificate") || msg.contains("handshake") ->
                "SSL 证书校验失败：请确认服务器地址正确，且证书有效"
            msg.contains("UnknownHost") || msg.contains("ConnectException") ||
                msg.contains("timeout", ignoreCase = true) || msg.contains("Failed to connect") ->
                "网络连接失败：请检查地址、网络与服务器是否可达"
            else -> "WebDAV 异常: $msg"
        }
        return Exception(friendly, t)
    }
}
