package automix

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.HttpURLConnection
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

internal class GeminiFailure(message: String, val rateLimited: Boolean = false) : IOException(message)

internal object GeminiClient {
    const val MODEL = "gemini-decision-2"

    fun send(
        nextKey: GeminiKeySource, body: ByteArray, trace: GeminiTrace, embed: Boolean = false,
        onUploadStart: () -> Unit = {},
        ensureCurrent: () -> Unit = ::checkDspInterrupted
    ): JsonObject {
        val model = if (embed) "gemini-embedding-2" else MODEL
        val tried = mutableSetOf<Int>()
        while (true) {
            ensureCurrent()
            trace.next("选择代理", "model=$model requestBytes=${body.size}")
            val connection = GeminiConnection.open(trace, embed)
            var keyLabel: String? = null
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json")
                checkDspInterrupted()
                val key = nextKey(tried)
                if (!GeminiKeyStore.validKey(key.value)) throw GeminiFailure("请检查 Gemini 密钥。")
                keyLabel = key.label
                connection.setRequestProperty("x-goog-api-key", key.value)
                ensureCurrent()
                connection.outputStream.use {
                    ensureCurrent()
                    trace.next("上传音频", "proxy=${connection.usingProxy()}")
                    onUploadStart()
                    it.write(body)
                }
                trace.next("等待 Gemini 响应", "uploadedBytes=${body.size}")
                val status = connection.responseCode
                trace.next("读取 Gemini 响应", "HTTP=$status")
                when (status) {
                    200 -> {
                        val bytes = connection.inputStream.use { it.readNBytes(262_145) }
                        if (bytes.size > 262_144) throw GeminiFailure("Gemini 响应过长。")
                        trace.next("解析 Gemini 响应", "responseBytes=${bytes.size}")
                        return Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                    }
                    400 -> throw GeminiFailure("请求无效，请检查密钥和请求参数（HTTP 400）。")
                    401, 403 -> throw GeminiFailure("请检查密钥和访问权限（HTTP $status）。")
                    429 -> {
                        val failure = GeminiFailure("额度或请求频率受限（HTTP 429）。", rateLimited = true)
                        val pause = key.pauseUntil ?: throw failure
                        val number = key.number ?: throw failure
                        pause(retryAt(connection))
                        tried.add(number)
                        trace.requestFailed(key.label, failure)
                        continue
                    }
                    in 500..599 -> throw GeminiFailure("Gemini 服务暂不可用（HTTP $status）。")
                    else -> throw GeminiFailure("服务器返回 HTTP $status。")
                }
            } catch (failure: Exception) {
                if (keyLabel != null && failure !is CancellationException && failure !is InterruptedException) {
                    trace.requestFailed(keyLabel, failure)
                }
                throw failure
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun retryAt(connection: HttpURLConnection): Instant {
        // Read only the structured limit details. Never log the response body.
        val header = runCatching { connection.getHeaderField("Retry-After") }.getOrNull()
        val details = runCatching {
            val bytes = connection.errorStream?.use { it.readNBytes(16_384) } ?: return@runCatching null
            Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject["error"]
                ?.jsonObject?.get("details")?.jsonArray
        }.getOrNull()
        return retryAt(header, details, Instant.now())
    }

    internal fun retryAt(header: String?, details: JsonArray?, now: Instant): Instant {
        val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        var resume = runCatching {
            if (seconds != null) now.plusSeconds(seconds)
            else header?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
        }.getOrNull()?.takeIf { it > now }

        for (item in details.orEmpty()) {
            val detail = item as? JsonObject ?: continue
            val delay = (detail["retryDelay"] as? JsonPrimitive)?.content
            if (delay != null && delay.endsWith("s")) {
                val value = delay.dropLast(1).toDoubleOrNull()
                if (value != null && value.isFinite() && value > 0) {
                    val until = now.plusMillis(ceil(value * 1000).toLong())
                    resume = maxOf(resume ?: now, until)
                }
            }
            val violations = detail["violations"] as? JsonArray ?: continue
            for (violation in violations) {
                val quota = violation as? JsonObject ?: continue
                val id = (quota["quotaId"] as? JsonPrimitive)?.content.orEmpty()
                if (id.contains("PerDay", ignoreCase = true)) {
                    val pacific = ZoneId.of("America/Los_Angeles")
                    val tomorrow = now.atZone(pacific).toLocalDate().plusDays(1)
                    resume = maxOf(resume ?: now, tomorrow.atStartOfDay(pacific).toInstant())
                }
            }
        }
        return resume ?: now.plusSeconds(60)
    }
}
