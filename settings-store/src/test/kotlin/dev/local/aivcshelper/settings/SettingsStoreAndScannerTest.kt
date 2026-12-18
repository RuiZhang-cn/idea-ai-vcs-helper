package dev.local.aivcshelper.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiRoutingSettings
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsFileStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingsStoreAndScannerTest {

    @Test
    fun `preset templates and profile CRUD with routing resolution and fallback`() {
        val state = AiVcsSettingsState()
        val secretStore = InMemorySecretStore()
        val repo = DefaultSettingsRepository(state, secretStore)

        val templates = DefaultSettingsRepository.createDefaultTemplates()
        assertEquals(4, templates.size)
        val openAi = templates[0]
        val deepSeek = templates[1]
        val ollama = templates[2]
        val intranet = templates[3]
        assertEquals("https://api.openai.com/v1", openAi.baseUrl)
        assertEquals(ProxyMode.FOLLOW_IDE, openAi.proxyMode)
        assertEquals("https://api.deepseek.com/v1", deepSeek.baseUrl)
        assertEquals(ProxyMode.FOLLOW_IDE, deepSeek.proxyMode)
        assertEquals("http://127.0.0.1:11434/v1", ollama.baseUrl)
        assertEquals(ProxyMode.DIRECT, ollama.proxyMode)
        assertEquals(ProxyMode.DIRECT, intranet.proxyMode)

        assertNull(repo.resolveProfileForSplit())
        assertNull(repo.resolveProfileForConflict())

        val incomplete = AiProfile(
            id = "broken-1",
            name = "Broken",
            baseUrl = "",
            model = ""
        )
        repo.saveProfile(incomplete, "sk-broken-key-1234567890")
        assertNull(repo.resolveProfileForSplit())

        repo.saveProfile(openAi, "sk-openai-secret-9999999999")
        repo.saveProfile(deepSeek, "sk-deepseek-secret-8888888888")
        val copied = DefaultSettingsRepository.duplicateProfile(ollama, newId = "ollama-copy")
        assertEquals("Ollama Local (Copy)", copied.name)
        repo.saveProfile(copied)

        assertEquals(4, repo.listProfiles().size)
        assertEquals("sk-openai-secret-9999999999", repo.getApiKey(openAi.id))

        // Unconfigured routing falls back to first usable profile (skipping broken-1)
        assertEquals(openAi.id, repo.resolveProfileForSplit()?.id)
        assertEquals(openAi.id, repo.resolveProfileForConflict()?.id)

        // Update routing explicitly
        repo.updateRouting(
            AiRoutingSettings(
                splitCommitProfileId = deepSeek.id,
                conflictResolveProfileId = copied.id
            )
        )
        assertEquals(deepSeek.id, repo.resolveProfileForSplit()?.id)
        assertEquals(copied.id, repo.resolveProfileForConflict()?.id)

        // Missing or unusable routed target falls back to first usable profile
        repo.updateRouting(
            AiRoutingSettings(
                splitCommitProfileId = "non-existent",
                conflictResolveProfileId = incomplete.id
            )
        )
        assertEquals(openAi.id, repo.resolveProfileForSplit()?.id)
        assertEquals(openAi.id, repo.resolveProfileForConflict()?.id)

        // In-place update preserves position and updates fields
        val updatedOpenAi = openAi.copy(model = "gpt-4.1", timeoutSeconds = 90)
        repo.saveProfile(updatedOpenAi)
        assertEquals("gpt-4.1", repo.getProfile(openAi.id)?.model)
        assertEquals(90, repo.getProfile(openAi.id)?.timeoutSeconds)

        // Deleting a profile removes it, clears routing references, and deletes its secret
        repo.updateRouting(
            AiRoutingSettings(
                splitCommitProfileId = deepSeek.id,
                conflictResolveProfileId = deepSeek.id
            )
        )
        repo.deleteProfile(deepSeek.id)
        assertNull(repo.getProfile(deepSeek.id))
        assertNull(repo.getApiKey(deepSeek.id))
        assertEquals("", repo.getSnapshot().routing.splitCommitProfileId)
        assertEquals("", repo.getSnapshot().routing.conflictResolveProfileId)
        assertEquals(openAi.id, repo.resolveProfileForSplit()?.id)

        // saveSnapshot rejects blank / duplicate IDs and cleans up orphaned API keys
        assertThrows(IllegalArgumentException::class.java) {
            repo.saveSnapshot(
                PluginSettingsSnapshot(profiles = listOf(openAi.copy(id = "  ")))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            repo.saveSnapshot(
                PluginSettingsSnapshot(profiles = listOf(openAi, openAi.copy(name = "Dup")))
            )
        }
        repo.saveSnapshot(PluginSettingsSnapshot(profiles = listOf(copied)))
        assertNull(repo.getApiKey(openAi.id))
        assertNull(repo.getApiKey(incomplete.id))
    }

    @Test
    fun `xml serialization round trip via XmlSerializer and XmlSerializerUtil never contains plaintext apiKey`() {
        val state = AiVcsSettingsState()
        val secretStore = InMemorySecretStore()
        val repo = DefaultSettingsRepository(state, secretStore)

        val secret1 = "sk-proj-ULTRASECRET9876543210ABCDEF"
        val secret2 = "sk-intranet-TOPSECRET112233445566"

        val profile1 = AiProfile(
            id = "corp-gw",
            name = "Corp Gateway",
            baseUrl = "https://llm.corp.internal/v1",
            model = "qwen2.5-coder-32b",
            customHeaders = linkedMapOf("X-Tenant" to "platform", "X-Env" to "dev"),
            timeoutSeconds = 120,
            proxyMode = ProxyMode.CUSTOM_HTTP,
            customProxyHost = "proxy.corp.internal",
            customProxyPort = 8888,
            allowSelfSignedSsl = true
        )
        val profile2 = DefaultSettingsRepository.createTemplateProfile(AiProfileTemplate.DEEPSEEK, id = "ds-1")

        val expectedSnapshot = PluginSettingsSnapshot(
            profiles = listOf(profile1, profile2),
            routing = AiRoutingSettings(
                splitCommitProfileId = profile1.id,
                conflictResolveProfileId = profile2.id
            ),
            convention = CommitConventionSettings(
                style = CommitStyle.CUSTOM,
                language = CommitLanguage.EN_US,
                ticketPrefixTemplate = "[#\${ticket}] ",
                customPrompt = "Keep commits atomic."
            ),
            enableSensitiveScan = false,
            defaultUpdateBeforeCommit = false
        )

        repo.saveSnapshot(expectedSnapshot)
        repo.saveApiKey(profile1.id, secret1)
        repo.saveApiKey(profile2.id, secret2)

        val element = XmlSerializer.serialize(state.state)
        val xmlText = JDOMUtil.writeElement(element)

        assertTrue(xmlText.contains("Corp Gateway"))
        assertTrue(xmlText.contains("https://llm.corp.internal/v1"))
        assertTrue(xmlText.contains("X-Tenant"))
        assertFalse(xmlText.contains(secret1), "Serialized XML must never contain plaintext apiKey")
        assertFalse(xmlText.contains(secret2), "Serialized XML must never contain plaintext apiKey")
        assertFalse(xmlText.contains("apiKey", ignoreCase = true), "Serialized XML must not have any apiKey field")

        val deserialized = XmlSerializer.deserialize(element, AiVcsSettingsState.State::class.java)
        val restoredState = AiVcsSettingsState()
        restoredState.loadState(deserialized)

        assertEquals(expectedSnapshot, restoredState.toSnapshot())
        assertNotSame(deserialized.profiles, restoredState.state.profiles)
        assertNotSame(
            deserialized.profiles.first().customHeaders,
            restoredState.state.profiles.first().customHeaders
        )

        // Defensive recovery from corrupted/invalid XML values
        val dirtyState = AiVcsSettingsState.State(
            profiles = mutableListOf(
                AiVcsSettingsState.ProfileState(
                    id = "dirty",
                    name = "Dirty",
                    baseUrl = "http://localhost:8080/v1",
                    model = "m",
                    timeoutSeconds = -5,
                    proxyMode = "UNKNOWN_MODE",
                    customProxyPort = 70000
                )
            ),
            convention = AiVcsSettingsState.ConventionState(
                style = "BAD_STYLE",
                language = "BAD_LANG"
            )
        )
        restoredState.loadState(dirtyState)
        val sanitized = restoredState.toSnapshot()
        assertEquals(60, sanitized.profiles.single().timeoutSeconds)
        assertEquals(8080, sanitized.profiles.single().customProxyPort)
        assertEquals(ProxyMode.DIRECT, sanitized.profiles.single().proxyMode)
        assertEquals(CommitStyle.CONVENTIONAL_COMMITS, sanitized.convention.style)
        assertEquals(CommitLanguage.ZH_CN, sanitized.convention.language)
    }

    @Test
    fun `InMemorySecretStore and PasswordSafeSecretStore read write delete and attributes`() {
        val memStore = InMemorySecretStore()
        assertNull(memStore.getApiKey("p1"))
        memStore.saveApiKey("  ", "ignored")
        assertEquals(0, memStore.size())

        memStore.saveApiKey("p1", "  key-alpha  ")
        assertEquals("key-alpha", memStore.getApiKey("p1"))
        memStore.saveApiKey("p1", "key-beta")
        assertEquals("key-beta", memStore.getApiKey("p1"))
        memStore.saveApiKey("p1", "   ")
        assertNull(memStore.getApiKey("p1"))

        memStore.saveApiKey("p2", "key-gamma")
        memStore.deleteApiKey("p2")
        assertNull(memStore.getApiKey("p2"))

        val attrs1 = PasswordSafeSecretStore.createCredentialAttributes("profile-1")
        val attrs2 = PasswordSafeSecretStore.createCredentialAttributes("profile-2")
        assertTrue(attrs1.serviceName.contains(PasswordSafeSecretStore.SERVICE_NAME))
        assertTrue(attrs2.serviceName.contains(PasswordSafeSecretStore.SERVICE_NAME))
        assertFalse(attrs1.serviceName == attrs2.serviceName)
        assertEquals("profile-1", attrs1.userName)
        assertEquals("profile-2", attrs2.userName)

        val stubSafe = FakePasswordSafe()
        val psStore = PasswordSafeSecretStore(
            fallback = null,
            passwordSafeProvider = { stubSafe }
        )
        psStore.saveApiKey("profile-1", "secret-one")
        psStore.saveApiKey("profile-2", "secret-two")
        assertEquals("secret-one", psStore.getApiKey("profile-1"))
        assertEquals("secret-two", psStore.getApiKey("profile-2"))
        psStore.deleteApiKey("profile-1")
        assertNull(psStore.getApiKey("profile-1"))
        assertEquals("secret-two", psStore.getApiKey("profile-2"))
        psStore.saveApiKey("profile-2", "")
        assertNull(psStore.getApiKey("profile-2"))

        // Container-less fallback behavior
        val fallbackStore = PasswordSafeSecretStore(
            fallback = InMemorySecretStore(),
            passwordSafeProvider = { null }
        )
        fallbackStore.saveApiKey("p-mem", "mem-secret")
        assertEquals("mem-secret", fallbackStore.getApiKey("p-mem"))
        fallbackStore.deleteApiKey("p-mem")
        assertNull(fallbackStore.getApiKey("p-mem"))

        val strictStore = PasswordSafeSecretStore(
            fallback = null,
            passwordSafeProvider = { null }
        )
        assertThrows(IllegalStateException::class.java) {
            strictStore.saveApiKey("p-fail", "secret")
        }
        assertThrows(IllegalStateException::class.java) {
            strictStore.getApiKey("p-fail")
        }
        assertThrows(IllegalStateException::class.java) {
            strictStore.deleteApiKey("p-fail")
        }
    }

    @Test
    fun `RegexSensitiveDataScanner detects and redacts all secret categories with exact original line numbers`() {
        val awsAk = "AKIAIOSFODNN7EXAMPLE"
        val aliyunAk = "LTAI5tB1234567890AbCdEf"
        val genericSk = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
        val bearerToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload123.sig456"
        val basicToken = "dXNlcjpzdXBlcnNlY3JldHBhc3N3b3Jk"
        val openAiKey = "sk-proj-AbCdEf1234567890GhIjKlMnOpQrStUv"
        val pemBodyLine1 = "MIIEowIBAAKCAQEA0Z3VS5JJcds3xfn/ygWyF8PbnGy0AHB7"
        val pemBodyLine2 = "QIDAQABAoIBAF0X7FakePrivateKeyMaterialLine2AbCdEf"
        val jdbcPwd1 = "DbS3cretPass!99"
        val jdbcPwd2 = "PgPassWord#2026"
        val redisPwd = "RedisAuthPass#1"
        val mongoPwd = "MongoClusterPwd#2"

        val unifiedDiff = """
            diff --git a/config/secrets.yml b/config/secrets.yml
            index 1111111..2222222 100644
            --- a/config/secrets.yml
            +++ b/config/secrets.yml
            @@ -10,4 +10,16 @@
             app:
               name: demo-service
            +  awsKey: $awsAk
            +  aliyunKey: $aliyunAk
            +  aws_secret_key: "$genericSk"
            -  oldHeader: "Authorization: Bearer $bearerToken"
            +  basicAuth: "Authorization: Basic $basicToken"
            +  openAiKey: "$openAiKey"
            +  privateKey: |
            +    -----BEGIN RSA PRIVATE KEY-----
            +    $pemBodyLine1
            +    $pemBodyLine2
            +    -----END RSA PRIVATE KEY-----
            +  mysqlUrl: "jdbc:mysql://db.internal:3306/app?useSSL=false&password=$jdbcPwd1"
            +  pgUrl: "jdbc:postgresql://app_user:$jdbcPwd2@pg.internal:5432/app"
            +  redisUrl: "redis://:$redisPwd@127.0.0.1:6379/0"
            +  mongoUrl: "mongodb+srv://admin:$mongoPwd@cluster0.example.com/prod"
        """.trimIndent()

        val plainTextDiff = """
            val safeTask = "1234567890abcdef"
            val placeholderHeader = "Authorization: Bearer ${'$'}{API_TOKEN}"
            val leakedInlinePem = "-----BEGIN PRIVATE KEY-----INLINEKEYMATERIAL12345-----END PRIVATE KEY-----"
            val leakedBearer = "Bearer $bearerToken"
        """.trimIndent()

        val cleanDiff = """
            @@ -1,2 +1,3 @@
             fun greet(): String {
            +    val task = "1234567890abcdef"
                 return "ok"
             }
        """.trimIndent()

        val secretFile = VcsChangedFile(
            rootPath = "C:/repo",
            relativePath = "config/secrets.yml",
            absolutePath = "C:/repo/config/secrets.yml",
            status = VcsFileStatus.MODIFIED,
            diffText = unifiedDiff
        )
        val plainFile = VcsChangedFile(
            rootPath = "C:/repo",
            relativePath = "src/AuthHelper.kt",
            absolutePath = "C:/repo/src/AuthHelper.kt",
            status = VcsFileStatus.ADDED,
            diffText = plainTextDiff
        )
        val cleanFile = VcsChangedFile(
            rootPath = "C:/repo",
            relativePath = "src/Clean.kt",
            absolutePath = "C:/repo/src/Clean.kt",
            status = VcsFileStatus.MODIFIED,
            diffText = cleanDiff
        )
        val binaryFile = VcsChangedFile(
            rootPath = "C:/repo",
            relativePath = "assets/key.bin",
            absolutePath = "C:/repo/assets/key.bin",
            status = VcsFileStatus.MODIFIED,
            diffText = "-----BEGIN PRIVATE KEY-----\n$pemBodyLine1\n-----END PRIVATE KEY-----",
            isBinary = true
        )

        val scanner = RegexSensitiveDataScanner()
        val result = scanner.scanAndRedact(listOf(secretFile, plainFile, cleanFile, binaryFile))

        val secretFindings = result.findings.filter { it.filePath == "config/secrets.yml" }
        val plainFindings = result.findings.filter { it.filePath == "src/AuthHelper.kt" }
        assertTrue(result.findings.none { it.filePath == "src/Clean.kt" })
        assertTrue(result.findings.none { it.filePath == "assets/key.bin" })

        // Verify exact line numbers in unified diff hunk (starts at -10 / +10)
        // Line 10: app:, Line 11: name:, Line 12: awsKey, Line 13: aliyunKey, Line 14: aws_secret_key
        // Removed line (-12) oldHeader: oldLine = 12
        // Line 15: basicAuth, Line 16: openAiKey, Line 17: privateKey: |, Line 18: -----BEGIN RSA...
        // Line 22: mysqlUrl, Line 23: pgUrl, Line 24: redisUrl, Line 25: mongoUrl
        assertEquals(
            listOf(
                RegexSensitiveDataScanner.RULE_CLOUD_ACCESS_KEY to 12,
                RegexSensitiveDataScanner.RULE_CLOUD_ACCESS_KEY to 13,
                RegexSensitiveDataScanner.RULE_AK_SK_CREDENTIAL to 14,
                RegexSensitiveDataScanner.RULE_BEARER_TOKEN to 12,
                RegexSensitiveDataScanner.RULE_AUTHORIZATION_TOKEN to 15,
                RegexSensitiveDataScanner.RULE_SK_API_KEY to 16,
                RegexSensitiveDataScanner.RULE_PEM_PRIVATE_KEY to 18,
                RegexSensitiveDataScanner.RULE_JDBC_PASSWORD to 22,
                RegexSensitiveDataScanner.RULE_JDBC_PASSWORD to 23,
                RegexSensitiveDataScanner.RULE_REDIS_PASSWORD to 24,
                RegexSensitiveDataScanner.RULE_MONGO_PASSWORD to 25
            ),
            secretFindings.map { it.ruleName to it.lineNumber }
        )

        // Plain multi-line text uses 1-based line numbers and ignores placeholders / non-matching identifiers
        assertEquals(
            listOf(
                RegexSensitiveDataScanner.RULE_PEM_PRIVATE_KEY to 3,
                RegexSensitiveDataScanner.RULE_BEARER_TOKEN to 4
            ),
            plainFindings.map { it.ruleName to it.lineNumber }
        )

        val rawSecrets = listOf(
            awsAk,
            aliyunAk,
            genericSk,
            bearerToken,
            basicToken,
            openAiKey,
            pemBodyLine1,
            pemBodyLine2,
            jdbcPwd1,
            jdbcPwd2,
            redisPwd,
            mongoPwd,
            "INLINEKEYMATERIAL12345"
        )
        for (finding in result.findings) {
            for (raw in rawSecrets) {
                assertFalse(
                    finding.maskedSnippet.contains(raw),
                    "maskedSnippet leaked raw secret [$raw]: ${finding.maskedSnippet}"
                )
            }
        }

        val redactedSecretFile = result.redactedFiles[0]
        val redactedPlainFile = result.redactedFiles[1]
        assertEquals("config/secrets.yml", redactedSecretFile.relativePath)
        assertEquals("src/AuthHelper.kt", redactedPlainFile.relativePath)
        assertEquals(cleanDiff, result.redactedFiles[2].diffText)
        assertEquals(binaryFile.diffText, result.redactedFiles[3].diffText)

        for (raw in rawSecrets) {
            assertFalse(
                redactedSecretFile.diffText.contains(raw),
                "Redacted diff leaked raw secret [$raw]"
            )
            assertFalse(
                redactedPlainFile.diffText.contains(raw),
                "Redacted plain diff leaked raw secret [$raw]"
            )
        }

        // Preserve non-sensitive context and connection structure
        assertTrue(redactedSecretFile.diffText.contains("name: demo-service"))
        assertTrue(redactedSecretFile.diffText.contains("jdbc:mysql://db.internal:3306/app?useSSL=false&password=[REDACTED:JDBC_CONNECTION_PASSWORD]"))
        assertTrue(redactedSecretFile.diffText.contains("jdbc:postgresql://app_user:[REDACTED:JDBC_CONNECTION_PASSWORD]@pg.internal:5432/app"))
        assertTrue(redactedSecretFile.diffText.contains("redis://:[REDACTED:REDIS_CONNECTION_PASSWORD]@127.0.0.1:6379/0"))
        assertTrue(redactedSecretFile.diffText.contains("mongodb+srv://admin:[REDACTED:MONGO_CONNECTION_PASSWORD]@cluster0.example.com/prod"))
        assertTrue(redactedPlainFile.diffText.contains("val safeTask = \"1234567890abcdef\""))
        assertTrue(redactedPlainFile.diffText.contains("Authorization: Bearer \${API_TOKEN}"))
    }

    private class FakePasswordSafe : PasswordSafe() {
        private val store = mutableMapOf<Pair<String, String?>, Credentials>()
        override var isRememberPasswordByDefault: Boolean = true
        override val isMemoryOnly: Boolean = false

        override operator fun get(attributes: CredentialAttributes): Credentials? =
            store[attributes.serviceName to attributes.userName]

        override operator fun set(attributes: CredentialAttributes, credentials: Credentials?) {
            val key = attributes.serviceName to attributes.userName
            if (credentials == null) {
                store.remove(key)
            } else {
                store[key] = credentials
            }
        }

        override operator fun set(attributes: CredentialAttributes, credentials: Credentials?, memoryOnly: Boolean) {
            set(attributes, credentials)
        }

        override fun isPasswordStoredOnlyInMemory(attributes: CredentialAttributes, credentials: Credentials): Boolean =
            false
    }
}
