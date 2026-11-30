package com.sumiri.gss.data.remote

/**
 * Result 的失败转换辅助函数。
 *
 * SMB 与 WebDAV 两个客户端都需要把底层异常翻译成用户可读的提示，
 * 因此提取为公共顶层函数（原来是 SmbStorageClient 的私有方法）。
 */
internal inline fun <T> Result<T>.mapFailure(transform: (Throwable) -> Throwable): Result<T> {
    val exception = exceptionOrNull() ?: return this
    return Result.failure(transform(exception))
}
