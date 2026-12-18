package dev.local.aivcshelper.model

import com.google.gson.Gson
import dev.local.aivcshelper.spi.CommandOutput
import dev.local.aivcshelper.spi.NoopCancellationHandle
import dev.local.aivcshelper.spi.SensitiveScanResult
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoreModelContractTest {

    @Test
    fun `all frozen enums expose exact values`() {
        assertEquals(listOf("GIT", "SVN", "UNKNOWN"), VcsType.entries.map { it.name })
        assertEquals(
            listOf("ADDED", "MODIFIED", "DELETED", "RENAMED", "MOVED", "UNVERSIONED", "CONFLICTED"),
            VcsFileStatus.entries.map { it.name }
        )
        assertEquals(listOf("TEXT", "BINARY", "TREE"), VcsConflictType.entries.map { it.name })
        assertEquals(listOf("USE_OURS", "USE_THEIRS", "CUSTOM_CONTENT"), ConflictChoice.entries.map { it.name })
        assertEquals(listOf("DIRECT", "FOLLOW_IDE", "CUSTOM_HTTP"), ProxyMode.entries.map { it.name })
        assertEquals(
            listOf("CONVENTIONAL_COMMITS", "SIMPLE_CHINESE", "CUSTOM"),
            CommitStyle.entries.map { it.name }
        )
        assertEquals(listOf("ZH_CN", "EN_US"), CommitLanguage.entries.map { it.name })
        assertEquals(listOf("PENDING", "RUNNING", "SUCCESS", "FAILED"), GroupCommitStatus.entries.map { it.name })
        assertEquals(
            listOf("RESOLVED", "UNCERTAIN", "CANNOT_RESOLVE"),
            ConflictResolutionStatus.entries.map { it.name }
        )
        assertEquals(
            listOf(
                "VCS_NOT_FOUND",
                "VCS_COMMAND_FAILED",
                "VCS_UPDATE_CONFLICT",
                "VCS_COMMIT_FAILED",
                "AI_CONFIG_MISSING",
                "AI_NETWORK_ERROR",
                "AI_AUTH_ERROR",
                "AI_RATE_LIMITED",
                "AI_BAD_RESPONSE",
                "VALIDATION_ERROR",
                "CANCELLED"
            ),
            AiVcsErrorCode.entries.map { it.name }
        )
    }

    @Test
    fun `frozen data models use expected defaults`() {
        val env = VcsEnvironmentInfo(
            vcsType = VcsType.GIT,
            rootPath = "C:/repo",
            repositoryUrl = "https://example.com/repo.git",
            branchOrRevision = "main",
            clientPath = "git",
            clientVersion = "2.48.1",
            clientAvailable = true
        )
        assertNull(env.errorMessage)

        val changed = VcsChangedFile(
            rootPath = "C:/repo",
            relativePath = "src/Main.kt",
            absolutePath = "C:/repo/src/Main.kt",
            status = VcsFileStatus.MODIFIED
        )
        assertNull(changed.oldRelativePath)
        assertEquals("", changed.diffText)
        assertFalse(changed.isBinary)

        val conflict = VcsConflictFile(
            rootPath = "C:/repo",
            relativePath = "src/Conflict.kt",
            absolutePath = "C:/repo/src/Conflict.kt",
            conflictType = VcsConflictType.TEXT
        )
        assertEquals("", conflict.description)

        val threeWay = ThreeWayContent(
            relativePath = "src/Conflict.kt",
            baseContent = "base",
            oursContent = "ours",
            theirsContent = "theirs",
            workingContent = "working"
        )
        assertEquals("UTF-8", threeWay.charsetName)

        val updateResult = VcsUpdateResult(success = true, updated = false, summary = "Already up to date")
        assertFalse(updateResult.hasConflicts)
        assertTrue(updateResult.conflictedFiles.isEmpty())
        assertNull(updateResult.errorMessage)

        val commitResult = VcsCommitResult(success = true)
        assertNull(commitResult.revisionOrHash)
        assertEquals("", commitResult.summary)
        assertNull(commitResult.errorMessage)

        val profile = AiProfile(
            id = "default",
            name = "Local",
            baseUrl = "http://localhost:11434/v1",
            model = "qwen2.5-coder"
        )
        assertTrue(profile.customHeaders.isEmpty())
        assertEquals(60, profile.timeoutSeconds)
        assertEquals(ProxyMode.DIRECT, profile.proxyMode)
        assertEquals("", profile.customProxyHost)
        assertEquals(8080, profile.customProxyPort)
        assertFalse(profile.allowSelfSignedSsl)

        val routing = AiRoutingSettings()
        assertEquals("", routing.splitCommitProfileId)
        assertEquals("", routing.conflictResolveProfileId)

        val convention = CommitConventionSettings()
        assertEquals(CommitStyle.CONVENTIONAL_COMMITS, convention.style)
        assertEquals(CommitLanguage.ZH_CN, convention.language)
        assertEquals("", convention.ticketPrefixTemplate)
        assertEquals("", convention.customPrompt)

        val snapshot = PluginSettingsSnapshot()
        assertTrue(snapshot.profiles.isEmpty())
        assertEquals(routing, snapshot.routing)
        assertEquals(convention, snapshot.convention)
        assertTrue(snapshot.enableSensitiveScan)
        assertTrue(snapshot.defaultUpdateBeforeCommit)

        val group = SplitCommitGroup(
            id = "g1",
            orderIndex = 0,
            title = "feat: model",
            commitMessage = "feat: add core model",
            filePaths = listOf("a.kt", "b.kt")
        )
        assertEquals("", group.rationale)
        assertEquals(setOf("a.kt", "b.kt"), group.selectedFilePaths)
        assertEquals(GroupCommitStatus.PENDING, group.status)
        assertNull(group.lastError)
        assertNull(group.revisionOrHash)

        val plan = SplitCommitPlan(
            rootPath = "C:/repo",
            vcsType = VcsType.SVN,
            groups = listOf(group)
        )
        assertTrue(plan.warnings.isEmpty())

        val conflictResult = AiConflictResult(
            relativePath = "src/Conflict.kt",
            status = ConflictResolutionStatus.RESOLVED,
            reason = "merged cleanly"
        )
        assertEquals(0.0, conflictResult.confidence)
        assertNull(conflictResult.mergedContent)
        assertTrue(conflictResult.suggestedOptions.isEmpty())

        val scanResult = SensitiveScanResult(findings = emptyList(), redactedFiles = listOf(changed))
        assertTrue(scanResult.findings.isEmpty())
        assertEquals(1, scanResult.redactedFiles.size)

        val commandOutput = CommandOutput(exitCode = 0, stdout = "ok", stderr = "")
        assertEquals(0, commandOutput.exitCode)
    }

    @Test
    fun `AiVcsException preserves error code message cause and RuntimeException hierarchy`() {
        val cause = IllegalStateException("root cause")
        assertTrue(RuntimeException::class.java.isAssignableFrom(AiVcsException::class.java))
        for (code in AiVcsErrorCode.entries) {
            val ex = AiVcsException(code = code, message = "failed: $code", cause = cause)
            assertEquals(code, ex.code)
            assertEquals("failed: $code", ex.message)
            assertEquals(cause, ex.cause)
        }
    }

    @Test
    fun `NoopCancellationHandle never cancels`() {
        assertFalse(NoopCancellationHandle.isCancelled())
        assertDoesNotThrow { NoopCancellationHandle.checkCancelled() }
    }

    @Test
    fun `boundary validations reject invalid inputs and allow boundary limits`() {
        assertDoesNotThrow {
            VcsUnversionedFile("C:/repo", "empty.txt", "C:/repo/empty.txt", 0L)
            AiProfile("p0", "", "", "", timeoutSeconds = 1, customProxyPort = 0)
            AiProfile("p1", "n", "u", "m", timeoutSeconds = 300, customProxyPort = 65535)
            SensitiveFinding("a.kt", "rule", "***", 0)
            SplitCommitGroup("g0", 0, "t", "m", filePaths = emptyList())
            AiConflictResult("a.kt", ConflictResolutionStatus.UNCERTAIN, "border", confidence = 0.0)
            AiConflictResult("a.kt", ConflictResolutionStatus.RESOLVED, "border", confidence = 1.0)
            ConnectionTestResult(true, 0L, "ok")
        }

        assertThrows(IllegalArgumentException::class.java) {
            VcsUnversionedFile("C:/repo", "bad.txt", "C:/repo/bad.txt", -1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThreeWayContent("a.kt", null, null, null, null, charsetName = "   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiProfile("p", "n", "u", "m", timeoutSeconds = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiProfile("p", "n", "u", "m", timeoutSeconds = -5)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiProfile("p", "n", "u", "m", customProxyPort = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiProfile("p", "n", "u", "m", customProxyPort = 65536)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SensitiveFinding("a.kt", "rule", "***", -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SplitCommitGroup("g", -1, "t", "m", filePaths = emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiConflictResult("a.kt", ConflictResolutionStatus.UNCERTAIN, "bad", confidence = -0.1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiConflictResult("a.kt", ConflictResolutionStatus.UNCERTAIN, "bad", confidence = 1.1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AiConflictResult("a.kt", ConflictResolutionStatus.UNCERTAIN, "bad", confidence = Double.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConnectionTestResult(false, -1L, "negative latency")
        }
    }

    @Test
    fun `IDEA 2026_3 local jars resolve Gson and VCS plugin classes without initializing IDEA app`() {
        val gson = Gson()
        val json = gson.toJson(mapOf("status" to "ok"))
        assertTrue(json.contains("\"status\":\"ok\""))

        val loader = javaClass.classLoader
        assertNotNull(Class.forName("com.intellij.openapi.components.PersistentStateComponent", false, loader))
        assertNotNull(Class.forName("com.intellij.ide.passwordSafe.PasswordSafe", false, loader))
        assertNotNull(Class.forName("com.intellij.openapi.vcs.VcsException", false, loader))
        assertNotNull(Class.forName("git4idea.repo.GitRepository", false, loader))
        assertNotNull(Class.forName("org.jetbrains.idea.svn.SvnVcs", false, loader))
    }
}
