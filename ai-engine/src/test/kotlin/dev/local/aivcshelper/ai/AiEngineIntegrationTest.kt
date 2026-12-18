package dev.local.aivcshelper.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.IdeProxyResolver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class AiEngineIntegrationTest {

    @Test
    fun `normalizeChatCompletionsUrl handles root, v1, full endpoint, custom prefix, and query`() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("https://api.openai.com")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("https://api.openai.com/")
        )
        assertEquals(
            "http://localhost:11434/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("http://localhost:11434/v1")
        )
        assertEquals(
            "http://localhost:11434/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("http://localhost:11434/v1/")
        )
        assertEquals(
            "https://gateway.internal/openai/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("https://gateway.internal/openai")
        )
        assertEquals(
            "https://gateway.internal/v1/chat/completions?api-version=2024-06-01",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl(
                "https://gateway.internal/v1/chat/completions?api-version=2024-06-01"
            )
        )

        val missingEx = assertThrows(AiVcsException::class.java) {
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("   ")
        }
        assertEquals(AiVcsErrorCode.AI_CONFIG_MISSING, missingEx.code)
    }

    @Test
    fun `chatCompletion sends OpenAI payload, omits Authorization when apiKey blank, and honors customHeaders override`() {
        val capturedRequests = CopyOnWriteArrayList<CapturedHttpRequest>()
        val server = startLocalHttpServer { exchange ->
            capturedRequests.add(readRequest(exchange))
            respondJson(exchange, 200, openAiChatResponse("""{"ok":true}""", model = "qwen2.5-coder"))
        }

        try {
            val client = OpenAiCompatibleClient()

            // 1. Blank apiKey -> no Authorization header
            val ollamaProfile = AiProfile(
                id = "ollama",
                name = "Ollama Local",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                model = "qwen2.5-coder"
            )
            val resp1 = client.chatCompletion(
                profile = ollamaProfile,
                apiKey = "   ",
                systemPrompt = "sys-prompt",
                userPrompt = "user-prompt"
            )
            assertEquals("""{"ok":true}""", resp1)
            assertEquals(1, capturedRequests.size)
            val req1 = capturedRequests[0]
            assertEquals("/v1/chat/completions", req1.path)
            assertNull(req1.firstHeader("Authorization"))
            val body1 = JsonParser.parseString(req1.body).asJsonObject
            assertEquals("qwen2.5-coder", body1.get("model").asString)
            val msgs1 = body1.getAsJsonArray("messages")
            assertEquals(2, msgs1.size())
            assertEquals("system", msgs1[0].asJsonObject.get("role").asString)
            assertEquals("sys-prompt", msgs1[0].asJsonObject.get("content").asString)
            assertEquals("user", msgs1[1].asJsonObject.get("role").asString)
            assertEquals("user-prompt", msgs1[1].asJsonObject.get("content").asString)

            // 2. Bearer apiKey + customHeaders override Authorization and add X-Gateway-Token
            val customProfile = ollamaProfile.copy(
                baseUrl = "http://127.0.0.1:${server.address.port}/v1/chat/completions",
                customHeaders = mapOf(
                    "Authorization" to "CustomToken override-123",
                    "X-Gateway-Token" to "gw-999"
                )
            )
            client.chatCompletion(
                profile = customProfile,
                apiKey = "sk-should-be-overridden",
                systemPrompt = "s",
                userPrompt = "u"
            )
            val req2 = capturedRequests[1]
            assertEquals(listOf("CustomToken override-123"), req2.headerValues("Authorization"))
            assertEquals("gw-999", req2.firstHeader("X-Gateway-Token"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `chatCompletion maps 401, 403, 429, timeout, and cancellation to exact AiVcsErrorCode`() {
        val mode = AtomicInteger(401)
        val server = startLocalHttpServer { exchange ->
            readRequest(exchange)
            when (mode.get()) {
                401 -> respondJson(exchange, 401, """{"error":{"message":"Invalid API key"}}""")
                403 -> respondJson(exchange, 403, """{"error":{"message":"Forbidden"}}""")
                429 -> respondJson(exchange, 429, """{"error":{"message":"Rate limit exceeded"}}""")
                2000 -> {
                    Thread.sleep(2200)
                    respondJson(exchange, 200, openAiChatResponse("late"))
                }
                else -> respondJson(exchange, 200, openAiChatResponse("ok"))
            }
        }

        try {
            val client = OpenAiCompatibleClient()
            val profile = AiProfile(
                id = "err",
                name = "ErrorTest",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "test-model",
                timeoutSeconds = 1
            )

            mode.set(401)
            val ex401 = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile, "secret-token-xyz", "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_AUTH_ERROR, ex401.code)
            assertFalse(ex401.message.contains("secret-token-xyz"))

            mode.set(403)
            val ex403 = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile, "secret-token-xyz", "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_AUTH_ERROR, ex403.code)

            mode.set(429)
            val ex429 = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile, "secret-token-xyz", "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_RATE_LIMITED, ex429.code)

            mode.set(2000)
            val exTimeout = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile, null, "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_NETWORK_ERROR, exTimeout.code)

            val cancelledFlag = AtomicBoolean(false)
            val handle = object : CancellationHandle {
                override fun isCancelled(): Boolean = cancelledFlag.get()
                override fun checkCancelled() {
                    if (cancelledFlag.get()) {
                        throw AiVcsException(AiVcsErrorCode.CANCELLED, "user cancelled")
                    }
                }
            }
            val cancellerThread = Thread {
                Thread.sleep(150)
                cancelledFlag.set(true)
            }
            cancellerThread.start()
            val exCancelled = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile.copy(timeoutSeconds = 10), null, "s", "u", handle)
            }
            cancellerThread.join(1000)
            assertEquals(AiVcsErrorCode.CANCELLED, exCancelled.code)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `chatCompletion automatically retries transient HTTP 503 and supports cancel during backoff`() {
        val hits = AtomicInteger(0)
        val failUntilAttempt = AtomicInteger(3)
        val server = startLocalHttpServer { exchange ->
            readRequest(exchange)
            val attempt = hits.incrementAndGet()
            if (attempt < failUntilAttempt.get()) {
                respondJson(
                    exchange,
                    503,
                    """{"error":{"message":"This model is temporarily unavailable. Please try again later."}}"""
                )
            } else {
                respondJson(exchange, 200, openAiChatResponse("recovered-after-503"))
            }
        }

        try {
            val client = OpenAiCompatibleClient(maxTransientRetries = 2, initialRetryDelayMs = 15L)
            val profile = AiProfile(
                id = "retry-503",
                name = "Retry503",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "test-model",
                timeoutSeconds = 5
            )

            // Case A: 两次 503 后第 3 次成功恢复
            val ok = client.chatCompletion(profile, "sk-test", "s", "u")
            assertEquals("recovered-after-503", ok)
            assertEquals(3, hits.get())

            // Case B: 持续 503 -> 自动重试 2 次后抛出 AI_NETWORK_ERROR（共 3 次请求）
            hits.set(0)
            failUntilAttempt.set(99)
            val ex503 = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(profile, "sk-test", "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_NETWORK_ERROR, ex503.code)
            assertEquals(3, hits.get())
            assertTrue(ex503.message.contains("HTTP 503"))
            assertTrue(ex503.message.contains("已自动重试 2 次"))

            // Case C: 退避等待期间取消 -> 立即中断并不再继续重试
            hits.set(0)
            val slowRetryClient = OpenAiCompatibleClient(maxTransientRetries = 2, initialRetryDelayMs = 2_000L)
            val cancelledFlag = AtomicBoolean(false)
            val handle = object : CancellationHandle {
                override fun isCancelled(): Boolean = cancelledFlag.get()
                override fun checkCancelled() {
                    if (cancelledFlag.get()) {
                        throw AiVcsException(AiVcsErrorCode.CANCELLED, "user cancelled during backoff")
                    }
                }
            }
            val cancellerThread = Thread {
                Thread.sleep(100)
                cancelledFlag.set(true)
            }
            cancellerThread.start()
            val cancelledEx = assertThrows(AiVcsException::class.java) {
                slowRetryClient.chatCompletion(profile, "sk-test", "s", "u", handle)
            }
            cancellerThread.join(1000)
            assertEquals(AiVcsErrorCode.CANCELLED, cancelledEx.code)
            assertEquals(1, hits.get())

            // Case D: testConnection 快速失败，不等待退避重试
            hits.set(0)
            val connRes = slowRetryClient.testConnection(profile, "sk-test")
            assertFalse(connRes.success)
            assertEquals(1, hits.get())
            assertTrue(connRes.message.contains("HTTP 503"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `proxy modes DIRECT, FOLLOW_IDE, and CUSTOM_HTTP behave accurately`() {
        val directHits = AtomicInteger(0)
        val proxyHits = AtomicInteger(0)
        val resolverInvocations = AtomicInteger(0)

        val targetServer = startLocalHttpServer { exchange ->
            readRequest(exchange)
            directHits.incrementAndGet()
            respondJson(exchange, 200, openAiChatResponse("from-direct"))
        }

        val proxyServer = startLocalHttpServer { exchange ->
            val req = readRequest(exchange)
            proxyHits.incrementAndGet()
            respondJson(exchange, 200, openAiChatResponse("via-proxy:${req.uri}"))
        }

        try {
            val resolver = object : IdeProxyResolver {
                override fun resolveProxyForUrl(targetUrl: String): Proxy {
                    resolverInvocations.incrementAndGet()
                    return Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyServer.address.port))
                }
            }
            val client = OpenAiCompatibleClient(ideProxyResolver = resolver)

            // DIRECT must NOT invoke IdeProxyResolver and connects straight to targetServer
            val directProfile = AiProfile(
                id = "direct",
                name = "Direct",
                baseUrl = "http://127.0.0.1:${targetServer.address.port}/v1",
                model = "m1",
                proxyMode = ProxyMode.DIRECT
            )
            assertEquals("from-direct", client.chatCompletion(directProfile, null, "s", "u"))
            assertEquals(1, directHits.get())
            assertEquals(0, resolverInvocations.get())
            assertEquals(0, proxyHits.get())

            // FOLLOW_IDE uses IdeProxyResolver to route unreachable host via proxyServer
            val followIdeProfile = AiProfile(
                id = "follow-ide",
                name = "FollowIde",
                baseUrl = "http://mock-ai.invalid:18080/v1",
                model = "m1",
                proxyMode = ProxyMode.FOLLOW_IDE
            )
            val followResp = client.chatCompletion(followIdeProfile, null, "s", "u")
            assertTrue(followResp.startsWith("via-proxy:"))
            assertEquals(1, resolverInvocations.get())
            assertEquals(1, proxyHits.get())

            // CUSTOM_HTTP routes traffic directly through customProxyHost:customProxyPort
            val customProxyProfile = AiProfile(
                id = "custom-proxy",
                name = "CustomProxy",
                baseUrl = "http://mock-ai.invalid:18080/v1",
                model = "m1",
                proxyMode = ProxyMode.CUSTOM_HTTP,
                customProxyHost = "127.0.0.1",
                customProxyPort = proxyServer.address.port
            )
            val customResp = client.chatCompletion(customProxyProfile, null, "s", "u")
            assertTrue(customResp.startsWith("via-proxy:"))
            assertEquals(2, proxyHits.get())
        } finally {
            targetServer.stop(0)
            proxyServer.stop(0)
        }
    }

    @Test
    fun `allowSelfSignedSsl rejects untrusted cert when false and succeeds when true`(@TempDir tempDir: Path) {
        val httpsServer = startSelfSignedHttpsServer(tempDir) { exchange ->
            readRequest(exchange)
            respondJson(exchange, 200, openAiChatResponse("tls-ok"))
        }

        try {
            val client = OpenAiCompatibleClient()
            val strictProfile = AiProfile(
                id = "ssl-strict",
                name = "Strict",
                baseUrl = "https://127.0.0.1:${httpsServer.address.port}/v1",
                model = "m1",
                allowSelfSignedSsl = false,
                timeoutSeconds = 5
            )
            val strictEx = assertThrows(AiVcsException::class.java) {
                client.chatCompletion(strictProfile, "k", "s", "u")
            }
            assertEquals(AiVcsErrorCode.AI_NETWORK_ERROR, strictEx.code)

            val permissiveProfile = strictProfile.copy(allowSelfSignedSsl = true)
            val resp = client.chatCompletion(permissiveProfile, "k", "s", "u")
            assertEquals("tls-ok", resp)
        } finally {
            httpsServer.stop(0)
        }
    }

    @Test
    fun `testConnection returns latency and success on 200 and structured failure on 401`() {
        val statusCode = AtomicInteger(200)
        val captured = CopyOnWriteArrayList<CapturedHttpRequest>()
        val server = startLocalHttpServer { exchange ->
            captured.add(readRequest(exchange))
            if (statusCode.get() == 200) {
                respondJson(exchange, 200, openAiChatResponse("pong", model = "deepseek-chat"))
            } else {
                respondJson(exchange, 401, """{"error":{"message":"Unauthorized key secret-probe-key"}}""")
            }
        }

        try {
            val client = OpenAiCompatibleClient()
            val profile = AiProfile(
                id = "probe",
                name = "Probe",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "deepseek-chat"
            )

            val ok = client.testConnection(profile, "secret-probe-key")
            assertTrue(ok.success)
            assertTrue(ok.latencyMs >= 0L)
            assertTrue(ok.message.contains("deepseek-chat"))

            val reqJson = JsonParser.parseString(captured[0].body).asJsonObject
            assertEquals(1, reqJson.get("max_tokens").asInt)

            statusCode.set(401)
            val fail = client.testConnection(profile, "secret-probe-key")
            assertFalse(fail.success)
            assertTrue(fail.latencyMs >= 0L)
            assertTrue(fail.message.contains("401"))
            assertFalse(fail.message.contains("secret-probe-key"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DiffBudgetTrimmer filters lockfiles, build artifacts, and binary files while enforcing budget`() {
        val trimmer = DiffBudgetTrimmer(
            maxTotalChars = 1200,
            maxPerFileChars = 600,
            twoStageCharThreshold = 1500,
            twoStageFileThreshold = 10
        )

        val largeKotlinDiff = buildString {
            appendLine("diff --git a/src/BigService.kt b/src/BigService.kt")
            appendLine("--- a/src/BigService.kt")
            appendLine("+++ b/src/BigService.kt")
            appendLine("@@ -1,50 +1,80 @@")
            repeat(80) { idx ->
                appendLine("+    val generatedLine$idx = computeValue($idx) // extra padding text for budget test")
            }
        }

        val changes = listOf(
            VcsChangedFile("C:/repo", "package-lock.json", "C:/repo/package-lock.json", VcsFileStatus.MODIFIED, diffText = "+lock"),
            VcsChangedFile("C:/repo", "target/classes/App.class", "C:/repo/target/classes/App.class", VcsFileStatus.MODIFIED, diffText = "bytes"),
            VcsChangedFile("C:/repo", "assets/logo.png", "C:/repo/assets/logo.png", VcsFileStatus.ADDED, diffText = "Binary files differ", isBinary = true),
            VcsChangedFile("C:/repo", "src/Small.kt", "C:/repo/src/Small.kt", VcsFileStatus.MODIFIED, diffText = "@@ -1 +1 @@\n-val a = 1\n+val a = 2"),
            VcsChangedFile("C:/repo", "src/BigService.kt", "C:/repo/src/BigService.kt", VcsFileStatus.MODIFIED, diffText = largeKotlinDiff)
        )

        val result = trimmer.trim(changes)
        assertEquals(5, result.files.size)
        assertTrue(result.totalChars <= trimmer.maxTotalChars)
        assertTrue(result.requiresTwoStageGrouping)
        assertEquals(
            listOf("package-lock.json", "target/classes/App.class", "assets/logo.png"),
            result.omittedDiffPaths
        )

        val small = result.files.first { it.relativePath == "src/Small.kt" }
        assertFalse(small.truncated)
        assertEquals(1, small.addedLines)
        assertEquals(1, small.removedLines)

        val big = result.files.first { it.relativePath == "src/BigService.kt" }
        assertTrue(big.truncated)
        assertEquals(80, big.addedLines)
        assertTrue(big.diffSnippet.length <= 600)
        assertTrue(big.diffSnippet.contains("+80 -0"))
    }

    @Test
    fun `DefaultSplitCommitPlanner handles conventions, markdown fence extraction, repair retry, hallucination removal, and missing fallback`() {
        val requestBodies = CopyOnWriteArrayList<String>()
        val callCounter = AtomicInteger(0)

        val server = startLocalHttpServer { exchange ->
            val req = readRequest(exchange)
            requestBodies.add(req.body)
            val attempt = callCounter.incrementAndGet()
            val replyContent = when (attempt) {
                // Attempt 1: intentionally broken JSON to trigger single automatic repair retry
                1 -> """{"groups": [{"orderIndex": 1, "title": "broken", """
                // Attempt 2: repaired JSON with <think>, ```json fence, unsorted orderIndex, hallucinated path, duplicate path, and missing path!
                2 -> """
                    <think>analyzing changes...</think>
                    ```json
                    {
                      "groups": [
                        {
                          "orderIndex": 2,
                          "title": "业务服务与单测",
                          "commitMessage": "feat(service): 实现用户查询接口",
                          "rationale": "依赖 UserDto",
                          "filePaths": [
                            "src/service/UserService.kt",
                            "src/ghost/NonExistent.kt",
                            "src/model/UserDto.kt"
                          ]
                        },
                        {
                          "orderIndex": 0,
                          "title": "基础模型定义",
                          "commitMessage": "feat(model): 新增 UserDto",
                          "rationale": "基础数据结构需先提交",
                          "filePaths": [
                            "src\\model\\UserDto.kt"
                          ]
                        }
                      ],
                      "warnings": ["注意同步检查接口权限"]
                    }
                    ```
                """.trimIndent()
                else -> openAiChatResponse("""{"groups":[]}""")
            }
            respondJson(exchange, 200, openAiChatResponse(replyContent))
        }

        try {
            val client = OpenAiCompatibleClient()
            val planner = DefaultSplitCommitPlanner(client)
            val profile = AiProfile(
                id = "split",
                name = "Split",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "deepseek-v3"
            )
            val convention = CommitConventionSettings(
                style = CommitStyle.CONVENTIONAL_COMMITS,
                language = CommitLanguage.ZH_CN,
                ticketPrefixTemplate = "[#PROJ-42]",
                customPrompt = "每条提交控制在72字符内"
            )
            val changes = listOf(
                VcsChangedFile("C:/repo", "src/model/UserDto.kt", "C:/repo/src/model/UserDto.kt", VcsFileStatus.ADDED, diffText = "+data class UserDto"),
                VcsChangedFile("C:/repo", "src/service/UserService.kt", "C:/repo/src/service/UserService.kt", VcsFileStatus.MODIFIED, diffText = "+fun findUser()"),
                VcsChangedFile("C:/repo", "README.md", "C:/repo/README.md", VcsFileStatus.MODIFIED, diffText = "+updated docs")
            )

            val plan = planner.plan("C:/repo", VcsType.GIT, changes, convention, profile, "k-123")

            // Verify convention prompt & high-cohesion grouping rules were sent in attempt 1
            val firstSystemPrompt = JsonParser.parseString(requestBodies[0]).asJsonObject
                .getAsJsonArray("messages")[0].asJsonObject.get("content").asString
            assertTrue(firstSystemPrompt.contains("[#PROJ-42]"))
            assertTrue(firstSystemPrompt.contains("每条提交控制在72字符内"))
            assertTrue(firstSystemPrompt.contains("Conventional Commits"))
            assertTrue(firstSystemPrompt.contains("高内聚"))
            assertTrue(firstSystemPrompt.contains("禁止按代码分层硬拆"))
            assertTrue(firstSystemPrompt.contains("碎片提交"))

            // Attempt 1 failed -> Attempt 2 repaired
            assertEquals(2, callCounter.get())

            // Group 0: UserDto (orderIndex 0), Group 1: UserService (UserDto deduplicated, NonExistent stripped), Group 2: fallback README.md
            assertEquals(3, plan.groups.size)
            assertEquals(0, plan.groups[0].orderIndex)
            assertEquals(listOf("src/model/UserDto.kt"), plan.groups[0].filePaths)
            assertEquals("feat(model): 新增 UserDto", plan.groups[0].commitMessage)

            assertEquals(1, plan.groups[1].orderIndex)
            assertEquals(listOf("src/service/UserService.kt"), plan.groups[1].filePaths)

            assertEquals(2, plan.groups[2].orderIndex)
            assertEquals(listOf("README.md"), plan.groups[2].filePaths)
            assertTrue(plan.groups[2].commitMessage.startsWith("[#PROJ-42]"))

            assertTrue(plan.warnings.any { it.contains("已自动修复重试成功") })
            assertTrue(plan.warnings.any { it.contains("src/ghost/NonExistent.kt") })
            assertTrue(plan.warnings.any { it.contains("README.md") })
            assertTrue(plan.warnings.any { it.contains("注意同步检查接口权限") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DefaultSplitCommitPlanner executes two-stage grouping when diff exceeds threshold`() {
        val callCounter = AtomicInteger(0)
        val server = startLocalHttpServer { exchange ->
            readRequest(exchange)
            val idx = callCounter.incrementAndGet()
            val content = if (idx <= 2) {
                "批次摘要 $idx：包含模块文件修改"
            } else {
                """
                {
                  "groups": [
                    {
                      "orderIndex": 0,
                      "title": "批量更新",
                      "commitMessage": "feat: update a and b",
                      "rationale": "two-stage result",
                      "filePaths": ["a/File1.kt", "b/File2.kt", "c/File3.kt"]
                    }
                  ]
                }
                """.trimIndent()
            }
            respondJson(exchange, 200, openAiChatResponse(content))
        }

        try {
            val trimmer = DiffBudgetTrimmer(
                maxTotalChars = 1000,
                maxPerFileChars = 500,
                twoStageCharThreshold = 100,
                twoStageFileThreshold = 2
            )
            val planner = DefaultSplitCommitPlanner(OpenAiCompatibleClient(), trimmer)
            val profile = AiProfile(
                id = "2stage",
                name = "TwoStage",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "m"
            )
            val changes = listOf(
                VcsChangedFile("C:/repo", "a/File1.kt", "C:/repo/a/File1.kt", VcsFileStatus.MODIFIED, diffText = "a".repeat(80)),
                VcsChangedFile("C:/repo", "b/File2.kt", "C:/repo/b/File2.kt", VcsFileStatus.MODIFIED, diffText = "b".repeat(80)),
                VcsChangedFile("C:/repo", "c/File3.kt", "C:/repo/c/File3.kt", VcsFileStatus.MODIFIED, diffText = "c".repeat(80))
            )

            val plan = planner.plan("C:/repo", VcsType.SVN, changes, CommitConventionSettings(), profile, null)
            assertTrue(callCounter.get() >= 2)
            assertTrue(plan.warnings.any { it.contains("两阶段分组摘要") })
            assertEquals(listOf("a/File1.kt", "b/File2.kt", "c/File3.kt"), plan.groups.flatMap { it.filePaths })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DefaultCommitMessageGenerator respects conventions, sanitizes markdown fences, and supports two-stage large diffs`() {
        val requests = CopyOnWriteArrayList<CapturedHttpRequest>()
        val scenario = AtomicInteger(1)
        val server = startLocalHttpServer { exchange ->
            val req = readRequest(exchange)
            requests.add(req)
            val reply = when (scenario.get()) {
                1 -> "```text\n[#TASK-99] feat(order): 支持订单超时自动关闭\n\n- 新增超时扫描任务\n- 补充单元测试\n```"
                2 -> "\"优化库存扣减并发锁逻辑\""
                3 -> {
                    if (req.body.contains("代码变更摘要助手")) {
                        "批次摘要: 修改了模块核心类"
                    } else {
                        "feat(core): 批量重构核心模块并更新配置"
                    }
                }
                else -> "   "
            }
            respondJson(exchange, 200, openAiChatResponse(reply))
        }

        try {
            val client = OpenAiCompatibleClient(maxTransientRetries = 0)
            val profile = AiProfile(
                id = "msg-gen",
                name = "MsgGen",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "mock-model"
            )
            val singleChange = listOf(
                VcsChangedFile(
                    rootPath = "C:/repo",
                    relativePath = "./src\\order\\OrderTimeoutJob.kt",
                    absolutePath = "C:/repo/src/order/OrderTimeoutJob.kt",
                    status = VcsFileStatus.MODIFIED,
                    diffText = "--- a/src/order/OrderTimeoutJob.kt\n+++ b/src/order/OrderTimeoutJob.kt\n@@ -1 +1 @@\n-old\n+new\n"
                )
            )

            // 1. Conventional Commits + ZH_CN + ticketPrefix + Markdown fence cleanup
            val generator = DefaultCommitMessageGenerator(client)
            assertThrows(AiVcsException::class.java) {
                generator.generate(VcsType.SVN, emptyList(), CommitConventionSettings(), profile, null)
            }.let { assertEquals(AiVcsErrorCode.VALIDATION_ERROR, it.code) }

            val convMsg = generator.generate(
                vcsType = VcsType.SVN,
                changes = singleChange,
                convention = CommitConventionSettings(
                    style = CommitStyle.CONVENTIONAL_COMMITS,
                    language = CommitLanguage.ZH_CN,
                    ticketPrefixTemplate = "[#TASK-99]"
                ),
                profile = profile,
                apiKey = null
            )
            assertEquals(
                "[#TASK-99] feat(order): 支持订单超时自动关闭\n\n- 新增超时扫描任务\n- 补充单元测试",
                convMsg
            )
            val body1 = JsonParser.parseString(requests[0].body).asJsonObject.getAsJsonArray("messages")
            assertTrue(body1[0].asJsonObject.get("content").asString.contains("[#TASK-99]"))
            assertTrue(body1[1].asJsonObject.get("content").asString.contains("src/order/OrderTimeoutJob.kt"))

            // 2. Simple Chinese + quote stripping
            scenario.set(2)
            val simpleMsg = generator.generate(
                vcsType = VcsType.GIT,
                changes = singleChange,
                convention = CommitConventionSettings(style = CommitStyle.SIMPLE_CHINESE, language = CommitLanguage.ZH_CN),
                profile = profile,
                apiKey = null
            )
            assertEquals("优化库存扣减并发锁逻辑", simpleMsg)

            // 3. Two-stage large diff summarization
            requests.clear()
            scenario.set(3)
            val twoStageGen = DefaultCommitMessageGenerator(
                client,
                DiffBudgetTrimmer(
                    maxTotalChars = 1000,
                    maxPerFileChars = 500,
                    twoStageCharThreshold = 100,
                    twoStageFileThreshold = 2
                )
            )
            val largeChanges = (1..16).map { idx ->
                VcsChangedFile(
                    "C:/repo",
                    "mod$idx/File$idx.kt",
                    "C:/repo/mod$idx/File$idx.kt",
                    if (idx % 2 == 0) VcsFileStatus.ADDED else VcsFileStatus.MODIFIED,
                    diffText = "line-$idx\n".repeat(10)
                )
            }
            val largeMsg = twoStageGen.generate(
                vcsType = VcsType.SVN,
                changes = largeChanges,
                convention = CommitConventionSettings(style = CommitStyle.CONVENTIONAL_COMMITS, language = CommitLanguage.EN_US),
                profile = profile,
                apiKey = null
            )
            assertEquals("feat(core): 批量重构核心模块并更新配置", largeMsg)
            assertEquals(3, requests.size, "Expected 2 stage-one batches (15 + 1 files) + 1 final synthesis call")

            // 4. Blank reply throws AI_BAD_RESPONSE
            scenario.set(4)
            assertThrows(AiVcsException::class.java) {
                generator.generate(VcsType.GIT, singleChange, CommitConventionSettings(), profile, null)
            }.let { assertEquals(AiVcsErrorCode.AI_BAD_RESPONSE, it.code) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `DefaultConflictAiResolver handles RESOLVED, residual marker downgrade to UNCERTAIN, CANNOT_RESOLVE, and non-text short-circuit`() {
        val scenario = AtomicInteger(1)
        val httpCalls = AtomicInteger(0)
        val capturedPrompts = CopyOnWriteArrayList<String>()

        val server = startLocalHttpServer { exchange ->
            val req = readRequest(exchange)
            httpCalls.incrementAndGet()
            capturedPrompts.add(req.body)
            val reply = when (scenario.get()) {
                1 -> """
                    ```json
                    {
                      "status": "RESOLVED",
                      "reason": "保留本地校验并合并远端新增字段",
                      "confidence": 0.94,
                      "mergedContent": "class Order(val id: String, val tag: String)\n",
                      "suggestedOptions": []
                    }
                    ```
                """.trimIndent()
                2 -> """
                    {
                      "status": "RESOLVED",
                      "reason": "看似合并完成",
                      "confidence": 0.91,
                      "mergedContent": "class Order(\n<<<<<<< HEAD\nval id: String\n=======\nval id: Long\n>>>>>>> main\n)",
                      "suggestedOptions": []
                    }
                """.trimIndent()
                else -> """
                    {
                      "status": "CANNOT_RESOLVE",
                      "reason": "双方对同一字段类型进行了互斥变更（String vs Long）",
                      "confidence": 0.25,
                      "mergedContent": "should-be-cleared",
                      "suggestedOptions": ["保留本地 String", "保留远端 Long"]
                    }
                """.trimIndent()
            }
            respondJson(exchange, 200, openAiChatResponse(reply))
        }

        try {
            val resolver = DefaultConflictAiResolver(OpenAiCompatibleClient())
            val profile = AiProfile(
                id = "conflict",
                name = "Conflict",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "gpt-4o"
            )
            val textFile = VcsConflictFile(
                rootPath = "C:/repo",
                relativePath = "src/Order.kt",
                absolutePath = "C:/repo/src/Order.kt",
                conflictType = VcsConflictType.TEXT
            )
            val threeWay = ThreeWayContent(
                relativePath = "src/Order.kt",
                baseContent = "class Order(val id: String)",
                oursContent = "class Order(val id: String) // validated",
                theirsContent = "class Order(val id: String, val tag: String)",
                workingContent = "<<<<<<< HEAD\nclass Order(val id: String) // validated\n=======\nclass Order(val id: String, val tag: String)\n>>>>>>> feature"
            )

            // 1. Clean RESOLVED with userHint
            scenario.set(1)
            val res1 = resolver.resolve(textFile, threeWay, "保留本地校验并合入 tag 字段", profile, "k")
            assertEquals(ConflictResolutionStatus.RESOLVED, res1.status)
            assertEquals("class Order(val id: String, val tag: String)\n", res1.mergedContent)
            assertEquals(0.94, res1.confidence)
            assertTrue(capturedPrompts[0].contains("保留本地校验并合入 tag 字段"))

            // 2. Claimed RESOLVED but residual conflict markers -> auto-downgrade to UNCERTAIN
            scenario.set(2)
            val res2 = resolver.resolve(textFile, threeWay, null, profile, "k")
            assertEquals(ConflictResolutionStatus.UNCERTAIN, res2.status)
            assertTrue(res2.reason.contains("残留冲突标记"))
            assertTrue(res2.confidence <= 0.3)
            assertTrue(res2.suggestedOptions.isNotEmpty())

            // 3. Model CANNOT_RESOLVE
            scenario.set(3)
            val res3 = resolver.resolve(textFile, threeWay, null, profile, "k")
            assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, res3.status)
            assertNull(res3.mergedContent)
            assertTrue(res3.reason.contains("互斥变更"))
            assertEquals(3, httpCalls.get())

            // 4. BINARY and TREE short-circuit without calling HTTP server
            val binaryRes = resolver.resolve(
                textFile.copy(relativePath = "img/logo.png", conflictType = VcsConflictType.BINARY),
                threeWay,
                null,
                profile,
                "k"
            )
            assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, binaryRes.status)
            assertTrue(binaryRes.reason.contains("二进制"))

            val treeRes = resolver.resolve(
                textFile.copy(conflictType = VcsConflictType.TREE, description = "local delete vs remote edit"),
                threeWay,
                null,
                profile,
                "k"
            )
            assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, treeRes.status)
            assertTrue(treeRes.reason.contains("树冲突"))
            assertEquals(3, httpCalls.get())
        } finally {
            server.stop(0)
        }
    }

    private fun startLocalHttpServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        return server
    }

    private fun startSelfSignedHttpsServer(tempDir: Path, handler: (HttpExchange) -> Unit): HttpsServer {
        val keystoreFile = tempDir.resolve("test-keystore.p12").toFile()
        val password = "changeit"
        val keytoolName = if (System.getProperty("os.name").lowercase().contains("win")) "keytool.exe" else "keytool"
        val keytoolPath = File(System.getProperty("java.home"), "bin/$keytoolName").absolutePath

        val process = ProcessBuilder(
            keytoolPath,
            "-genkeypair",
            "-alias", "mockserver",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "1",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", password,
            "-keypass", password,
            "-dname", "CN=localhost"
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "keytool failed: $output")

        val keyStore = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { keyStore.load(it, password.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password.toCharArray())
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }

        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        return server
    }

    private fun readRequest(exchange: HttpExchange): CapturedHttpRequest {
        val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
        val headers = LinkedHashMap<String, List<String>>()
        for ((k, v) in exchange.requestHeaders) {
            headers[k] = v.toList()
        }
        return CapturedHttpRequest(
            method = exchange.requestMethod,
            uri = exchange.requestURI.toString(),
            path = exchange.requestURI.path.orEmpty(),
            headers = headers,
            body = body
        )
    }

    private fun respondJson(exchange: HttpExchange, statusCode: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=UTF-8")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun openAiChatResponse(content: String, model: String = "mock-model"): String {
        val messageObj = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", content)
        }
        val choiceObj = JsonObject().apply {
            addProperty("index", 0)
            add("message", messageObj)
            addProperty("finish_reason", "stop")
        }
        val root = JsonObject().apply {
            addProperty("id", "chatcmpl-test-1")
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choiceObj) })
        }
        return root.toString()
    }

    private data class CapturedHttpRequest(
        val method: String,
        val uri: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String
    ) {
        fun firstHeader(name: String): String? {
            return headerValues(name).firstOrNull()
        }

        fun headerValues(name: String): List<String> {
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
        }
    }
}
