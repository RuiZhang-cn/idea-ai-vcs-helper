package dev.local.aivcshelper.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConnectionTestResult
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.IdeProxyResolver
import dev.local.aivcshelper.spi.NoopCancellationHandle
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.X509ExtendedTrustManager

class OpenAiCompatibleClient(
    private val ideProxyResolver: IdeProxyResolver? = null,
    private val gson: Gson = Gson(),
    private val maxTransientRetries: Int = DEFAULT_MAX_TRANSIENT_RETRIES,
    private val initialRetryDelayMs: Long = DEFAULT_INITIAL_RETRY_DELAY_MS
) : AiGatewayClient {

    override fun chatCompletion(
        profile: AiProfile,
        apiKey: String?,
        systemPrompt: String,
        userPrompt: String,
        cancellation: CancellationHandle
    ): String {
        val messages = JsonArray().apply {
            if (systemPrompt.isNotBlank()) {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", systemPrompt)
                })
            }
            add(JsonObject().apply {
                addProperty("role", "user")
                addProperty("content", userPrompt)
            })
        }
        val payload = JsonObject().apply {
            addProperty("model", profile.model.trim())
            add("messages", messages)
            addProperty("temperature", 0.2)
        }

        val responseJson = executeChatRequest(
            profile = profile,
            apiKey = apiKey,
            payload = payload,
            cancellation = cancellation,
            retryTransientErrors = true
        )
        return extractAssistantContent(responseJson, apiKey)
    }

    override fun testConnection(
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle
    ): ConnectionTestResult {
        ensureNotCancelled(cancellation)
        val startNanos = System.nanoTime()
        return try {
            val messages = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "ping")
                })
            }
            val payload = JsonObject().apply {
                addProperty("model", profile.model.trim())
                add("messages", messages)
                addProperty("max_tokens", 1)
                addProperty("temperature", 0.0)
            }
            val responseJson = executeChatRequest(
                profile = profile,
                apiKey = apiKey,
                payload = payload,
                cancellation = cancellation,
                retryTransientErrors = false
            )
            val latencyMs = elapsedMillis(startNanos)
            val hasChoices = responseJson.has("choices") &&
                responseJson.get("choices").isJsonArray &&
                responseJson.getAsJsonArray("choices").size() > 0
            val hasMeta = responseJson.has("id") || responseJson.has("model")
            if (!hasChoices && !hasMeta) {
                ConnectionTestResult(
                    success = false,
                    latencyMs = latencyMs,
                    message = "连接成功但响应格式不符合 OpenAI 协议（缺少 choices 或 id 字段）"
                )
            } else {
                val respondedModel = responseJson.stringOrNull("model")?.takeIf { it.isNotBlank() }
                    ?: profile.model.trim()
                ConnectionTestResult(
                    success = true,
                    latencyMs = latencyMs,
                    message = "连接成功（模型: $respondedModel，耗时 ${latencyMs}ms）"
                )
            }
        } catch (e: AiVcsException) {
            if (e.code == AiVcsErrorCode.CANCELLED) {
                throw e
            }
            val latencyMs = elapsedMillis(startNanos)
            ConnectionTestResult(
                success = false,
                latencyMs = latencyMs,
                message = sanitizeMessage(e.message, apiKey)
            )
        } catch (e: Exception) {
            val latencyMs = elapsedMillis(startNanos)
            ConnectionTestResult(
                success = false,
                latencyMs = latencyMs,
                message = sanitizeMessage(e.message ?: e::class.java.simpleName, apiKey)
            )
        }
    }

    private fun executeChatRequest(
        profile: AiProfile,
        apiKey: String?,
        payload: JsonObject,
        cancellation: CancellationHandle,
        retryTransientErrors: Boolean
    ): JsonObject {
        ensureNotCancelled(cancellation)
        if (profile.model.isBlank()) {
            throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "AI 模型名称不能为空")
        }
        val endpointUrl = normalizeChatCompletionsUrl(profile.baseUrl)
        val endpointUri = try {
            URI.create(endpointUrl)
        } catch (e: Exception) {
            throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "AI 接口地址无效: ${e.message}", e)
        }

        val bodyJson = gson.toJson(payload)
        val maxRetries = if (retryTransientErrors) maxTransientRetries.coerceAtLeast(0) else 0
        var attempt = 0
        while (true) {
            val (statusCode, body) = sendSingleHttpRequest(
                endpointUri = endpointUri,
                profile = profile,
                apiKey = apiKey,
                bodyJson = bodyJson,
                cancellation = cancellation
            )
            if (statusCode in RETRYABLE_HTTP_STATUSES && attempt < maxRetries) {
                val backoffMs = initialRetryDelayMs.coerceAtLeast(0L) * (1L shl attempt.coerceAtMost(4))
                sleepWithCancellation(backoffMs, cancellation)
                attempt++
                continue
            }
            return handleHttpResponse(statusCode, body, apiKey, retriesAttempted = attempt)
        }
    }

    private fun sendSingleHttpRequest(
        endpointUri: URI,
        profile: AiProfile,
        apiKey: String?,
        bodyJson: String,
        cancellation: CancellationHandle
    ): Pair<Int, String> {
        ensureNotCancelled(cancellation)
        val timeoutSeconds = profile.timeoutSeconds.toLong()
        val clientBuilder = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(timeoutSeconds))
            .proxy(buildProxySelector(profile))

        if (profile.allowSelfSignedSsl) {
            clientBuilder.sslContext(createPermissiveSslContext())
        }

        val client = clientBuilder.build()
        var aborted = false
        try {
            val requestBuilder = HttpRequest.newBuilder()
                .uri(endpointUri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .setHeader("Content-Type", "application/json; charset=UTF-8")
                .setHeader("Accept", "application/json")

            if (!apiKey.isNullOrBlank()) {
                requestBuilder.setHeader("Authorization", "Bearer ${apiKey.trim()}")
            }

            for ((rawKey, rawValue) in profile.customHeaders) {
                val key = rawKey.trim()
                if (key.isEmpty()) continue
                try {
                    requestBuilder.setHeader(key, rawValue)
                } catch (e: IllegalArgumentException) {
                    throw AiVcsException(
                        AiVcsErrorCode.AI_CONFIG_MISSING,
                        "自定义 HTTP Header 非法 ($key): ${e.message}",
                        e
                    )
                }
            }

            val request = requestBuilder
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                .build()

            val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)

            val response: HttpResponse<String> = try {
                var result: HttpResponse<String>? = null
                while (result == null) {
                    ensureNotCancelled(cancellation)
                    val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                    if (remainingMillis <= 0L) {
                        aborted = true
                        future.cancel(true)
                        throw AiVcsException(
                            AiVcsErrorCode.AI_NETWORK_ERROR,
                            "AI 请求超时（超过 ${profile.timeoutSeconds}s）"
                        )
                    }
                    val waitMillis = minOf(POLL_INTERVAL_MS, remainingMillis)
                    try {
                        result = future.get(waitMillis, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        // Poll again until deadline or cancellation.
                    }
                }
                result
            } catch (e: AiVcsException) {
                aborted = true
                future.cancel(true)
                throw e
            } catch (e: InterruptedException) {
                aborted = true
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw AiVcsException(AiVcsErrorCode.CANCELLED, "AI 请求已被中断", e)
            } catch (e: CancellationException) {
                aborted = true
                future.cancel(true)
                throw AiVcsException(AiVcsErrorCode.CANCELLED, "AI 请求已取消", e)
            } catch (e: ExecutionException) {
                aborted = true
                future.cancel(true)
                throw mapExecutionException(e.cause ?: e, profile, apiKey)
            }

            return response.statusCode() to response.body().orEmpty()
        } finally {
            if (aborted) {
                client.shutdownNow()
            } else {
                client.close()
            }
        }
    }

    private fun sleepWithCancellation(delayMs: Long, cancellation: CancellationHandle) {
        if (delayMs <= 0L) {
            ensureNotCancelled(cancellation)
            return
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
        while (true) {
            ensureNotCancelled(cancellation)
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMs <= 0L) {
                return
            }
            try {
                Thread.sleep(minOf(POLL_INTERVAL_MS, remainingMs))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AiVcsException(AiVcsErrorCode.CANCELLED, "AI 请求已被中断", e)
            }
        }
    }

    private fun buildProxySelector(profile: AiProfile): ProxySelector {
        return when (profile.proxyMode) {
            ProxyMode.DIRECT -> ProxySelector.of(null)
            ProxyMode.FOLLOW_IDE -> object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    val proxy = ideProxyResolver?.resolveProxyForUrl(uri.toString())
                    return listOf(proxy ?: Proxy.NO_PROXY)
                }

                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                    // Errors surface through HttpClient sendAsync ExecutionException.
                }
            }
            ProxyMode.CUSTOM_HTTP -> {
                val host = profile.customProxyHost.trim()
                if (host.isEmpty()) {
                    throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "自定义 HTTP 代理主机不能为空")
                }
                if (profile.customProxyPort !in 1..65535) {
                    throw AiVcsException(
                        AiVcsErrorCode.AI_CONFIG_MISSING,
                        "自定义 HTTP 代理端口无效: ${profile.customProxyPort}（需在 1..65535）"
                    )
                }
                ProxySelector.of(InetSocketAddress.createUnresolved(host, profile.customProxyPort))
            }
        }
    }

    private fun mapExecutionException(cause: Throwable, profile: AiProfile, apiKey: String?): AiVcsException {
        if (cause is AiVcsException) return cause
        if (cause is CancellationException) {
            return AiVcsException(AiVcsErrorCode.CANCELLED, "AI 请求已取消", cause)
        }
        if (cause is HttpTimeoutException) {
            return AiVcsException(
                AiVcsErrorCode.AI_NETWORK_ERROR,
                "AI 请求超时（超过 ${profile.timeoutSeconds}s）",
                cause
            )
        }
        if (cause is SSLException) {
            val sslHint = if (!profile.allowSelfSignedSsl) {
                "（若为内网自签名证书，请在 Profile 中勾选「允许自签名 SSL 证书」）"
            } else {
                ""
            }
            return AiVcsException(
                AiVcsErrorCode.AI_NETWORK_ERROR,
                "AI HTTPS/SSL 连接失败: ${sanitizeMessage(cause.message ?: cause::class.java.simpleName, apiKey)}$sslHint",
                cause
            )
        }
        val detail = sanitizeMessage(cause.message ?: cause::class.java.simpleName, apiKey)
        return AiVcsException(AiVcsErrorCode.AI_NETWORK_ERROR, "AI 网络请求失败: $detail", cause)
    }

    private fun handleHttpResponse(
        statusCode: Int,
        body: String,
        apiKey: String?,
        retriesAttempted: Int = 0
    ): JsonObject {
        val errorSummary = extractErrorSnippet(body, apiKey)
        when (statusCode) {
            401, 403 -> throw AiVcsException(
                AiVcsErrorCode.AI_AUTH_ERROR,
                "AI 鉴权失败 (HTTP $statusCode): $errorSummary"
            )
            429 -> throw AiVcsException(
                AiVcsErrorCode.AI_RATE_LIMITED,
                "AI 接口触发限流 (HTTP 429): $errorSummary"
            )
            in 400..499 -> throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 请求被拒绝 (HTTP $statusCode): $errorSummary"
            )
            in 500..599 -> {
                val retryHint = when {
                    retriesAttempted > 0 ->
                        "（已自动重试 ${retriesAttempted} 次仍失败，属于上游模型或网关暂时不可用，请稍后重试或在设置中切换备用模型）"
                    statusCode in RETRYABLE_HTTP_STATUSES ->
                        "（上游模型或网关暂时不可用，请稍后重试或切换备用模型）"
                    else -> ""
                }
                throw AiVcsException(
                    AiVcsErrorCode.AI_NETWORK_ERROR,
                    "AI 服务端错误 (HTTP $statusCode): $errorSummary$retryHint"
                )
            }
        }

        if (statusCode !in 200..299) {
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 返回异常 HTTP 状态码 $statusCode: $errorSummary"
            )
        }

        val parsed = try {
            JsonParser.parseString(body)
        } catch (e: Exception) {
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 响应体不是合法 JSON: ${sanitizeMessage(e.message ?: "parse error", apiKey)}",
                e
            )
        }

        if (parsed == null || !parsed.isJsonObject) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "AI 响应根节点必须是 JSON 对象")
        }

        val root = parsed.asJsonObject
        if (root.has("error") && !root.get("error").isJsonNull) {
            val msg = extractErrorObjectMessage(root.get("error")) ?: errorSummary
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "AI 响应包含错误: ${sanitizeMessage(msg, apiKey)}")
        }
        return root
    }

    private fun extractAssistantContent(root: JsonObject, apiKey: String?): String {
        val choicesElem = root.get("choices")
        if (choicesElem == null || !choicesElem.isJsonArray || choicesElem.asJsonArray.size() == 0) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "AI 响应缺少非空 choices 数组")
        }
        val firstChoice = choicesElem.asJsonArray[0]
        if (firstChoice == null || !firstChoice.isJsonObject) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "AI 响应 choices[0] 不是 JSON 对象")
        }
        val choiceObj = firstChoice.asJsonObject

        val content = extractTextFromMessageElement(choiceObj.get("message"))
            ?: choiceObj.stringOrNull("text")
            ?: extractTextFromMessageElement(choiceObj.get("delta"))

        if (content.isNullOrBlank()) {
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                sanitizeMessage("AI 响应 choices[0] 缺少有效的文本内容", apiKey)
            )
        }
        return content
    }

    private fun extractTextFromMessageElement(element: JsonElement?): String? {
        if (element == null || !element.isJsonObject) return null
        val msgObj = element.asJsonObject
        val contentElem = msgObj.get("content") ?: return null
        if (contentElem.isJsonNull) return null
        if (contentElem.isJsonPrimitive) {
            return contentElem.asString
        }
        if (contentElem.isJsonArray) {
            val sb = StringBuilder()
            for (part in contentElem.asJsonArray) {
                if (part != null && part.isJsonObject) {
                    val partObj = part.asJsonObject
                    val text = partObj.stringOrNull("text") ?: partObj.stringOrNull("content")
                    if (!text.isNullOrEmpty()) {
                        sb.append(text)
                    }
                }
            }
            return sb.toString().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun extractErrorSnippet(body: String, apiKey: String?): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return "空响应体"
        val extracted = try {
            val elem = JsonParser.parseString(trimmed)
            if (elem != null && elem.isJsonObject) {
                val obj = elem.asJsonObject
                extractErrorObjectMessage(obj.get("error"))
                    ?: obj.stringOrNull("message")
                    ?: obj.stringOrNull("detail")
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
        val raw = (extracted ?: trimmed).replace(Regex("\\s+"), " ").take(300)
        return sanitizeMessage(raw, apiKey)
    }

    private fun extractErrorObjectMessage(errElem: JsonElement?): String? {
        if (errElem == null || errElem.isJsonNull) return null
        if (errElem.isJsonPrimitive) return errElem.asString
        if (errElem.isJsonObject) {
            val obj = errElem.asJsonObject
            return obj.stringOrNull("message")
                ?: obj.stringOrNull("error")
                ?: obj.stringOrNull("code")
                ?: obj.toString()
        }
        return errElem.toString()
    }

    private fun sanitizeMessage(message: String, apiKey: String?): String {
        var sanitized = message
        val key = apiKey?.trim().orEmpty()
        if (key.isNotEmpty()) {
            sanitized = sanitized.replace(key, "***")
        }
        return sanitized
    }

    private fun elapsedMillis(startNanos: Long): Long {
        return maxOf(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
    }

    companion object {
        private const val POLL_INTERVAL_MS = 100L
        private const val DEFAULT_MAX_TRANSIENT_RETRIES = 2
        private const val DEFAULT_INITIAL_RETRY_DELAY_MS = 1_500L
        private val RETRYABLE_HTTP_STATUSES = setOf(502, 503, 504)

        fun normalizeChatCompletionsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) {
                throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "AI 接口地址 baseUrl 不能为空")
            }

            val uri = try {
                URI(trimmed)
            } catch (e: Exception) {
                throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "AI 接口地址格式非法: ${e.message}", e)
            }

            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw AiVcsException(
                    AiVcsErrorCode.AI_CONFIG_MISSING,
                    "AI 接口地址必须以 http:// 或 https:// 开头: $trimmed"
                )
            }
            if (uri.rawAuthority.isNullOrBlank() || uri.host.isNullOrBlank()) {
                throw AiVcsException(AiVcsErrorCode.AI_CONFIG_MISSING, "AI 接口地址缺少主机名: $trimmed")
            }

            val trimmedPath = (uri.rawPath ?: "").trimEnd('/')
            val normalizedPath = when {
                trimmedPath.endsWith("/chat/completions", ignoreCase = true) -> trimmedPath
                trimmedPath.isEmpty() -> "/v1/chat/completions"
                else -> "$trimmedPath/chat/completions"
            }

            val result = StringBuilder()
                .append(scheme)
                .append("://")
                .append(uri.rawAuthority)
                .append(normalizedPath)

            if (!uri.rawQuery.isNullOrBlank()) {
                result.append('?').append(uri.rawQuery)
            }
            return result.toString()
        }

        internal fun createPermissiveSslContext(): SSLContext {
            val trustManager = object : X509ExtendedTrustManager() {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkClientTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                    socket: Socket?
                ) {}

                override fun checkServerTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                    socket: Socket?
                ) {}

                override fun checkClientTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                    engine: SSLEngine?
                ) {}

                override fun checkServerTrusted(
                    chain: Array<out X509Certificate>?,
                    authType: String?,
                    engine: SSLEngine?
                ) {}

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), SecureRandom())
            }
        }
    }
}
