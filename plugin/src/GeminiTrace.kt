package automix

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.UUID
import javax.net.ssl.SSLException

internal class GeminiTrace {
    private val id = "AI-" + UUID.randomUUID().toString().take(8)
    private val start = System.nanoTime()
    private var since = start
    private var stage = "准备"

    private fun timing(): String {
        val now = System.nanoTime()
        return "阶段耗时=${(now - since) / 1_000_000}ms 总耗时=${(now - start) / 1_000_000}ms"
    }

    fun next(name: String, details: String = "") {
        AutoMixLog.info("$id $stage 完成 ${timing()} $details → $name")
        stage = name
        since = System.nanoTime()
    }

    fun finish(details: String) = AutoMixLog.info("$id $stage 结束 ${timing()} $details")

    fun badCache(error: Throwable) = AutoMixLog.failure("$id 缓存解析失败，忽略旧结果", error)

    fun failure(error: Exception): GeminiFailure {
        AutoMixLog.failure("$id $stage 失败 ${timing()}", error)
        val reason = when (error) {
            is GeminiFailure -> error.message
            is UnknownHostException -> "无法解析服务器地址，请检查 DNS 或代理。"
            is ConnectException -> "无法连接服务器，请检查网络或代理。"
            is SocketTimeoutException -> "请求超时，请检查网络或代理。"
            is SSLException -> "安全连接失败，请检查证书和代理。"
            is AccessDeniedException -> "没有文件访问权限。"
            is NoSuchFileException -> "找不到所需的文件。"
            else -> "请查看诊断日志。"
        }
        return GeminiFailure("$stage 失败 · $reason（$id）")
    }
}
