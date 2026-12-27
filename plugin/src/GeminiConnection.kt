package automix

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.nio.file.Path

/** Route only the Gemini request. Never change SPW's global proxy selector or JVM properties. */
internal object GeminiConnection {
    private val endpoint = URI("https://generativelanguage.googleapis.com/v1beta/decisions")

    private val embedding = URI("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-2:embedContent")

    fun open(trace: GeminiTrace, embed: Boolean = false): HttpURLConnection {
        val target = if (embed) embedding else endpoint
        val configured = ProxySelector.getDefault()?.select(target).orEmpty()
        val useJvm = configured.any { it.type() != Proxy.Type.DIRECT } ||
            !System.getProperty("https.proxyHost").isNullOrBlank() ||
            !System.getProperty("socksProxyHost").isNullOrBlank()
        val proxy = if (useJvm) null else windowsProxy()
        val route = when {
            useJvm -> "JVM"
            proxy != null -> "Windows-HTTP"
            else -> "default"
        }
        trace.next("连接 Gemini", "route=$route")
        val url = target.toURL()
        val connection = if (proxy != null) url.openConnection(proxy) else url.openConnection()
        return (connection as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 8_000
            readTimeout = 35_000
            useCaches = false
        }
    }

    private fun windowsProxy(): Proxy? {
        val windows = System.getenv("SystemRoot") ?: return null
        return try {
            val system = Path.of(windows, "System32")
            val winHttp = NativeLibrary.getInstance(system.resolve("winhttp.dll").toString())
            val read = winHttp.getFunction("WinHttpGetIEProxyConfigForCurrentUser")
            val free = NativeLibrary.getInstance("kernel32").getFunction("GlobalFree")
            // WINHTTP_CURRENT_USER_IE_PROXY_CONFIG: aligned BOOL, then three owned wide strings.
            val stride = Native.POINTER_SIZE.toLong()
            Memory(4 * stride).use { config ->
                config.clear()
                if (read.invokeInt(arrayOf(config)) == 0) return null
                try {
                    val server = config.getPointer(2 * stride)?.getWideString(0) ?: return null
                    val bypass = config.getPointer(3 * stride)?.getWideString(0).orEmpty()
                    parse(server, bypass)
                } finally {
                    for (slot in 1..3) {
                        config.getPointer(slot * stride)?.let { free.invokePointer(arrayOf(it)) }
                    }
                }
            }
        } catch (e: LinkageError) {
            AutoMixLog.failure("Windows 代理接口不可用，沿用 JVM 设置", e)
            null
        } catch (e: Exception) {
            AutoMixLog.failure("读取 Windows 代理失败，沿用 JVM 设置", e)
            null
        }
    }

    internal fun parse(server: String, bypass: String): Proxy? {
        for (rule in bypass.split(';', ' ')) {
            val host = rule.trim().removeSuffix(":443")
            if (host.isEmpty()) continue
            val pattern = host.split('*').joinToString(".*") { Regex.escape(it) }
            if (Regex(pattern, RegexOption.IGNORE_CASE).matches(endpoint.host)) return null
        }
        val servers = server.split(';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        val address = servers.firstOrNull { it.startsWith("https=", ignoreCase = true) }?.substringAfter('=')
            ?: servers.firstOrNull { '=' !in it } ?: return null
        val uri = URI(if ("://" in address) address else "http://$address")
        if (!uri.scheme.equals("http", ignoreCase = true) || uri.userInfo != null) return null
        val host = uri.host ?: return null
        val port = if (uri.port == -1) 80 else uri.port
        if (port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))
    }
}
