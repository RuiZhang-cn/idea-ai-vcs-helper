package dev.local.aivcshelper

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.local.aivcshelper.ai.DefaultConflictAiResolver
import dev.local.aivcshelper.ai.DefaultSplitCommitPlanner
import dev.local.aivcshelper.ai.OpenAiCompatibleClient
import dev.local.aivcshelper.idea.PsiConflictSyntaxChecker
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiRoutingSettings
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.GroupCommitStatus
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.model.SplitCommitGroup
import dev.local.aivcshelper.model.SplitCommitPlan
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.settings.AiVcsSettingsState
import dev.local.aivcshelper.settings.DefaultSettingsRepository
import dev.local.aivcshelper.settings.InMemorySecretStore
import dev.local.aivcshelper.settings.RegexSensitiveDataScanner
import dev.local.aivcshelper.spi.CommandOutput
import dev.local.aivcshelper.ui.commit.CommitExecutionOutcome
import dev.local.aivcshelper.ui.commit.SplitCommitController
import dev.local.aivcshelper.ui.conflict.ConflictItemResolutionState
import dev.local.aivcshelper.ui.conflict.ConflictResolveController
import dev.local.aivcshelper.ui.conflict.ConflictUserAction
import dev.local.aivcshelper.vcs.CompositeVcsService
import dev.local.aivcshelper.vcs.ProcessVcsCommandExecutor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class EndToEndVcsAiSmokeTest {

    private val executor = ProcessVcsCommandExecutor()

    @Test
    fun `real Git end-to-end flow covers precheck, add, AI split, single update, strict file commit, hook failure resume, and 3-way conflict resolution`(
        @TempDir tempDir: Path
    ) {
        val bareRepo = tempDir.resolve("remote.git")
        val clone1 = tempDir.resolve("clone1")
        val clone2 = tempDir.resolve("clone2")

        Files.createDirectories(bareRepo)
        runGitRaw(bareRepo, "init", "--bare")
        runGitRaw(tempDir, "clone", bareRepo.toString(), clone1.toString())
        configureLocalGitRepo(clone1)

        Files.createDirectories(clone1.resolve("src"))
        Files.writeString(clone1.resolve(".gitignore"), "*.ignored\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod1.txt"), "mod1 line1\nmod1 base\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod2.txt"), "mod2 line1\nmod2 base\n", StandardCharsets.UTF_8)
        Files.writeString(
            clone1.resolve("src/OrderService.kt"),
            "package demo\n\nclass OrderService {\n    fun label(): String {\n        return \"base\"\n    }\n}\n",
            StandardCharsets.UTF_8
        )
        Files.writeString(
            clone1.resolve("src/ConflictOurs.kt"),
            "package demo\n\nclass ConflictOurs {\n    val policy = \"base\"\n}\n",
            StandardCharsets.UTF_8
        )
        Files.writeString(
            clone1.resolve("src/ConflictTheirs.kt"),
            "package demo\n\nclass ConflictTheirs {\n    val policy = \"base\"\n}\n",
            StandardCharsets.UTF_8
        )
        runGitRaw(clone1, "add", ".")
        runGitRaw(clone1, "commit", "-m", "chore: initial baseline")
        val branchName = runGitRaw(clone1, "symbolic-ref", "--short", "HEAD").stdout.trim()
        runGitRaw(clone1, "push", "-u", "origin", branchName)

        // clone2 pushes an upstream change so updateBeforeCommit proves real remote sync
        runGitRaw(tempDir, "clone", bareRepo.toString(), clone2.toString())
        configureLocalGitRepo(clone2)
        Files.writeString(clone2.resolve("remote_sync.txt"), "remote baseline update\n", StandardCharsets.UTF_8)
        runGitRaw(clone2, "add", "remote_sync.txt")
        runGitRaw(clone2, "commit", "-m", "feat: upstream sync file")
        runGitRaw(clone2, "push", "origin", branchName)

        // Prepare 2 unversioned new files + 2 modified files in clone1 (plus ignored & build artifacts)
        Files.createDirectories(clone1.resolve("src/featureA"))
        Files.createDirectories(clone1.resolve("src/featureB"))
        Files.createDirectories(clone1.resolve("build"))
        Files.writeString(clone1.resolve("ignored.ignored"), "should be ignored\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("build/Gen.class"), "bytecode", StandardCharsets.UTF_8)
        Files.writeString(
            clone1.resolve("src/featureA/added1.kt"),
            "package demo.featureA\n\nfun featureA() = \"A\"\n",
            StandardCharsets.UTF_8
        )
        Files.writeString(
            clone1.resolve("src/featureB/added2.kt"),
            "package demo.featureB\n\nfun featureB() = \"B\"\n",
            StandardCharsets.UTF_8
        )
        Files.writeString(clone1.resolve("mod1.txt"), "mod1 line1\nmod1 updated for group 1\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod2.txt"), "mod2 line1\nmod2 updated for group 2\n", StandardCharsets.UTF_8)

        val capturedRequests = CopyOnWriteArrayList<CapturedHttpRequest>()
        val aiMode = AtomicInteger(0)
        val server = startLocalHttpServer { exchange ->
            val req = readRequest(exchange)
            capturedRequests.add(req)
            val reply = when (aiMode.get()) {
                0 -> """
                    {
                      "groups": [
                        {
                          "orderIndex": 0,
                          "title": "功能 A 与配置更新",
                          "commitMessage": "feat(a): update mod1 and add featureA",
                          "rationale": "功能 A 独立变更",
                          "filePaths": ["mod1.txt", "src/featureA/added1.kt"]
                        },
                        {
                          "orderIndex": 1,
                          "title": "功能 B 与配置更新",
                          "commitMessage": "feat(b): update mod2 and add featureB",
                          "rationale": "功能 B 独立变更",
                          "filePaths": ["mod2.txt", "src/featureB/added2.kt"]
                        }
                      ],
                      "warnings": []
                    }
                """.trimIndent()
                1 -> """
                    {
                      "status": "RESOLVED",
                      "reason": "初次合并遗留了冲突标记",
                      "confidence": 0.90,
                      "mergedContent": "package demo\n<<<<<<< HEAD\nclass OrderService {}\n=======\n>>>>>>> branch-theirs\n",
                      "suggestedOptions": []
                    }
                """.trimIndent()
                2 -> """
                    {
                      "status": "RESOLVED",
                      "reason": "保留本地校验并合并远端 tag 逻辑",
                      "confidence": 0.96,
                      "mergedContent": "package demo\n\nclass OrderService {\n    fun label(): String {\n        return \"ours-validated+theirs-tag\"\n    }\n}\n",
                      "suggestedOptions": []
                    }
                """.trimIndent()
                else -> """
                    {
                      "status": "CANNOT_RESOLVE",
                      "reason": "双方业务策略互斥，无法自动合并",
                      "confidence": 0.15,
                      "mergedContent": null,
                      "suggestedOptions": ["保留本地（Ours）", "保留远端（Theirs）"]
                    }
                """.trimIndent()
            }
            respondJson(exchange, 200, openAiChatResponse(reply))
        }

        try {
            val vcsService = CompositeVcsService(executor)
            val settingsRepo = DefaultSettingsRepository(AiVcsSettingsState(), InMemorySecretStore())
            val secretApiKey = "sk-e2e-git-token"
            val profile = AiProfile(
                id = "e2e-git",
                name = "Local Mock OpenAI",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "qwen2.5-coder",
                proxyMode = ProxyMode.DIRECT,
                timeoutSeconds = 15
            )
            settingsRepo.saveSnapshot(
                PluginSettingsSnapshot(
                    profiles = listOf(profile),
                    routing = AiRoutingSettings(
                        splitCommitProfileId = profile.id,
                        conflictResolveProfileId = profile.id
                    ),
                    convention = CommitConventionSettings(
                        style = CommitStyle.CONVENTIONAL_COMMITS,
                        language = CommitLanguage.ZH_CN
                    )
                )
            )
            settingsRepo.saveApiKey(profile.id, secretApiKey)

            val aiClient = OpenAiCompatibleClient()
            val planner = DefaultSplitCommitPlanner(aiClient)
            val conflictResolver = DefaultConflictAiResolver(aiClient)
            val sensitiveScanner = RegexSensitiveDataScanner()

            // 1. PreCheck environment detection
            val clone1Path = clone1.toString()
            val envInfo = vcsService.getEnvironmentInfo(clone1Path)
            assertEquals(VcsType.GIT, envInfo.vcsType)
            assertTrue(envInfo.repositoryUrl.contains("remote.git"))
            assertEquals(branchName, envInfo.branchOrRevision)
            assertTrue(envInfo.clientAvailable)
            assertTrue(envInfo.clientVersion.isNotBlank())

            // 2. Unversioned file discovery & addition
            val unversioned = vcsService.listUnversionedFiles(envInfo.rootPath, listOf(clone1Path))
            assertEquals(
                listOf("src/featureA/added1.kt", "src/featureB/added2.kt"),
                unversioned.map { it.relativePath }
            )
            val addedCount = vcsService.addUnversionedFiles(
                envInfo.rootPath,
                unversioned.map { it.relativePath }
            )
            assertEquals(2, addedCount)
            assertTrue(vcsService.listUnversionedFiles(envInfo.rootPath, listOf(clone1Path)).isEmpty())

            // Also stage Group 2 modified file mod2.txt so index holds both Group 2 files before Group 1 commits
            runGitRaw(clone1, "add", "mod2.txt")

            // 3. Collect changes, run sensitive scan, and generate 2-group plan via real HttpServer
            val changes = vcsService.listChangedFiles(envInfo.rootPath, listOf(clone1Path))
            val statusByPath = changes.associateBy { it.relativePath }
            assertEquals(
                setOf("mod1.txt", "mod2.txt", "src/featureA/added1.kt", "src/featureB/added2.kt"),
                statusByPath.keys
            )
            assertEquals(VcsFileStatus.MODIFIED, statusByPath["mod1.txt"]?.status)
            assertEquals(VcsFileStatus.MODIFIED, statusByPath["mod2.txt"]?.status)
            assertEquals(VcsFileStatus.ADDED, statusByPath["src/featureA/added1.kt"]?.status)
            assertEquals(VcsFileStatus.ADDED, statusByPath["src/featureB/added2.kt"]?.status)
            assertTrue(changes.all { it.diffText.isNotBlank() })

            val scanResult = sensitiveScanner.scanAndRedact(changes)
            assertTrue(scanResult.findings.isEmpty())

            val splitProfile = settingsRepo.resolveProfileForSplit()!!
            val splitApiKey = settingsRepo.getApiKey(splitProfile.id)
            val plan = planner.plan(
                rootPath = envInfo.rootPath,
                vcsType = envInfo.vcsType,
                changes = scanResult.redactedFiles,
                convention = settingsRepo.getSnapshot().convention,
                profile = splitProfile,
                apiKey = splitApiKey
            )
            assertEquals(2, plan.groups.size)
            assertEquals(1, capturedRequests.size)
            assertEquals("/v1/chat/completions", capturedRequests[0].path)
            assertEquals("Bearer $secretApiKey", capturedRequests[0].firstHeader("Authorization"))
            assertTrue(capturedRequests[0].body.contains("src/featureA/added1.kt"))
            assertTrue(capturedRequests[0].body.contains("mod2.txt"))

            // 4. Commit Group 1 with updateBeforeCommit=true -> pulls remote_sync.txt once, isolates Group 2 files
            val splitController = SplitCommitController(vcsService)
            splitController.loadPlan(
                plan = plan,
                environment = envInfo,
                scopePaths = listOf(clone1Path),
                changedFiles = changes,
                updateBeforeCommit = true
            )

            val g1Report = splitController.commitSingleGroup(plan.groups[0].id)
            assertEquals(CommitExecutionOutcome.COMPLETED, g1Report.outcome, g1Report.summary)
            assertEquals(1, g1Report.succeededGroups)
            assertTrue(splitController.getState().alreadyUpdatedThisSession)
            assertTrue(Files.exists(clone1.resolve("remote_sync.txt")))

            val headFilesG1 = runGitRaw(
                clone1,
                "-c", "core.quotepath=false",
                "show", "--name-only", "--pretty=format:", "HEAD"
            ).stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            assertEquals(setOf("mod1.txt", "src/featureA/added1.kt"), headFilesG1)

            // Critical isolation assertion: Group 2's added2.kt & mod2.txt remain uncommitted in workspace
            val remainingAfterG1 = vcsService.listChangedFiles(envInfo.rootPath, listOf(clone1Path))
                .map { it.relativePath }
                .toSet()
            assertEquals(setOf("mod2.txt", "src/featureB/added2.kt"), remainingAfterG1)

            // Push another remote commit that must NOT be pulled on Group 2 commit (single-update guarantee)
            Files.writeString(clone2.resolve("remote_after_g1.txt"), "must not pull twice\n", StandardCharsets.UTF_8)
            runGitRaw(clone2, "add", "remote_after_g1.txt")
            runGitRaw(clone2, "commit", "-m", "feat: later remote commit")
            runGitRaw(clone2, "push", "origin", branchName)

            // 5. Simulate pre-commit hook failure on Group 2 -> immediate abort -> clear flag -> resume Group 2
            val hookFile = clone1.resolve(".git/hooks/pre-commit")
            Files.createDirectories(hookFile.parent)
            Files.writeString(
                hookFile,
                "#!/bin/sh\nif [ -f \".git/block-group2.flag\" ]; then\n  echo \"pre-commit hook blocked group 2\" >&2\n  exit 1\nfi\nexit 0\n",
                StandardCharsets.UTF_8
            )
            hookFile.toFile().setExecutable(true)
            val blockFlag = clone1.resolve(".git/block-group2.flag")
            Files.writeString(blockFlag, "block", StandardCharsets.UTF_8)

            val failReport = splitController.commitAllRemaining()
            assertEquals(CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE, failReport.outcome)
            assertEquals(plan.groups[1].id, failReport.failedGroupId)
            assertTrue(failReport.failedReason.orEmpty().contains("pre-commit hook blocked group 2"))
            val stateAfterFail = splitController.getState()
            assertEquals(GroupCommitStatus.SUCCESS, stateAfterFail.groups[0].status)
            assertEquals(GroupCommitStatus.FAILED, stateAfterFail.groups[1].status)
            assertFalse(Files.exists(clone1.resolve("remote_after_g1.txt")))

            // Fix hook failure and resume remaining group
            Files.deleteIfExists(blockFlag)
            val resumeReport = splitController.commitAllRemaining()
            assertEquals(CommitExecutionOutcome.COMPLETED, resumeReport.outcome, resumeReport.summary)
            assertEquals(1, resumeReport.succeededGroups)
            assertTrue(splitController.getState().groups.all { it.status == GroupCommitStatus.SUCCESS })
            assertTrue(vcsService.listChangedFiles(envInfo.rootPath, listOf(clone1Path)).isEmpty())
            assertFalse(Files.exists(clone1.resolve("remote_after_g1.txt")))

            val headFilesG2 = runGitRaw(
                clone1,
                "-c", "core.quotepath=false",
                "show", "--name-only", "--pretty=format:", "HEAD"
            ).stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            assertEquals(setOf("mod2.txt", "src/featureB/added2.kt"), headFilesG2)
            Files.deleteIfExists(hookFile)

            // 6. Dual-branch conflict on src/OrderService.kt -> 3-way load -> gate downgrade -> retry with hint -> confirm & commit
            runGitRaw(clone1, "checkout", "-b", "branch-theirs")
            Files.writeString(
                clone1.resolve("src/OrderService.kt"),
                "package demo\n\nclass OrderService {\n    fun label(): String {\n        return \"theirs-tag\"\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            runGitRaw(clone1, "commit", "-am", "feat: theirs tag")

            runGitRaw(clone1, "checkout", branchName)
            Files.writeString(
                clone1.resolve("src/OrderService.kt"),
                "package demo\n\nclass OrderService {\n    fun label(): String {\n        return \"ours-validated\"\n    }\n}\n",
                StandardCharsets.UTF_8
            )
            runGitRaw(clone1, "commit", "-am", "feat: ours validation")

            val merge1 = executor.execute(clone1Path, listOf(gitExe(), "merge", "branch-theirs"))
            assertTrue(merge1.exitCode != 0)

            val conflictController = ConflictResolveController(
                vcsService = vcsService,
                conflictAiResolver = conflictResolver,
                syntaxChecker = PsiConflictSyntaxChecker(null)
            )
            val scanned = conflictController.scanConflicts(envInfo.rootPath, listOf(clone1Path))
            assertEquals(1, scanned.size)
            assertEquals("src/OrderService.kt", scanned[0].conflictFile.relativePath)
            assertEquals(VcsConflictType.TEXT, scanned[0].conflictFile.conflictType)

            // Attempt 1: residual marker gate blocks automatic READY_TO_APPLY
            aiMode.set(1)
            val conflictProfile = settingsRepo.resolveProfileForConflict()!!
            val conflictKey = settingsRepo.getApiKey(conflictProfile.id)
            val analyzed1 = conflictController.analyzeAll(conflictProfile, conflictKey)
            val item1 = analyzed1.single()
            val threeWay1 = item1.threeWayContent ?: error("threeWayContent must not be null")
            assertTrue(threeWay1.baseContent.orEmpty().contains("\"base\""))
            assertTrue(threeWay1.oursContent.orEmpty().contains("ours-validated"))
            assertTrue(threeWay1.theirsContent.orEmpty().contains("theirs-tag"))
            assertTrue(threeWay1.workingContent.orEmpty().contains("<<<<<<<"))
            assertEquals(ConflictResolutionStatus.UNCERTAIN, item1.aiResult?.status)
            assertEquals(ConflictItemResolutionState.NEEDS_DECISION, item1.state)
            assertFalse(item1.markerGatePassed ?: true)
            assertTrue(item1.statusReason.contains("残留冲突标记"))
            assertTrue(Files.readString(clone1.resolve("src/OrderService.kt"), StandardCharsets.UTF_8).contains("<<<<<<<"))

            // Attempt 2: retry with user hint -> passes gates -> confirm writes file and marks resolved
            aiMode.set(2)
            val retried = conflictController.analyzeItem(
                relativePath = "src/OrderService.kt",
                userHint = "保留本地校验并合并远端 tag",
                profile = conflictProfile,
                apiKey = conflictKey
            )!!
            assertTrue(capturedRequests.last().body.contains("保留本地校验并合并远端 tag"))
            assertEquals(ConflictItemResolutionState.READY_TO_APPLY, retried.state)
            assertEquals(true, retried.markerGatePassed)
            assertEquals(true, retried.syntaxGatePassed)
            assertTrue(
                Files.readString(clone1.resolve("src/OrderService.kt"), StandardCharsets.UTF_8).contains("<<<<<<<"),
                "Must not overwrite disk before explicit user confirmation"
            )

            assertTrue(conflictController.confirmApplyResolved("src/OrderService.kt"))
            val appliedItem = conflictController.getSnapshot().items.single()
            assertEquals(ConflictItemResolutionState.APPLIED, appliedItem.state)
            assertEquals(
                "package demo\n\nclass OrderService {\n    fun label(): String {\n        return \"ours-validated+theirs-tag\"\n    }\n}\n",
                Files.readString(clone1.resolve("src/OrderService.kt"), StandardCharsets.UTF_8)
            )
            assertTrue(vcsService.listConflicts(envInfo.rootPath, listOf(clone1Path)).isEmpty())
            runGitRaw(clone1, "commit", "--no-edit")

            // 7. CANNOT_RESOLVE scenario with USE_OURS and USE_THEIRS
            runGitRaw(clone1, "checkout", "-b", "branch-unresolvable")
            Files.writeString(clone1.resolve("src/ConflictOurs.kt"), "theirs-ours-file\n", StandardCharsets.UTF_8)
            Files.writeString(clone1.resolve("src/ConflictTheirs.kt"), "theirs-theirs-file\n", StandardCharsets.UTF_8)
            runGitRaw(clone1, "commit", "-am", "feat: theirs conflicting strategies")

            runGitRaw(clone1, "checkout", branchName)
            Files.writeString(clone1.resolve("src/ConflictOurs.kt"), "ours-ours-file\n", StandardCharsets.UTF_8)
            Files.writeString(clone1.resolve("src/ConflictTheirs.kt"), "ours-theirs-file\n", StandardCharsets.UTF_8)
            runGitRaw(clone1, "commit", "-am", "feat: ours conflicting strategies")

            val merge2 = executor.execute(clone1Path, listOf(gitExe(), "merge", "branch-unresolvable"))
            assertTrue(merge2.exitCode != 0)

            aiMode.set(3)
            val unresolvableItems = conflictController.scanConflicts(envInfo.rootPath, listOf(clone1Path))
            assertEquals(2, unresolvableItems.size)
            val analyzedUnresolvable = conflictController.analyzeAll(conflictProfile, conflictKey)
            for (item in analyzedUnresolvable) {
                assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, item.aiResult?.status)
                assertEquals(ConflictItemResolutionState.NEEDS_DECISION, item.state)
                assertTrue(item.statusReason.contains("互斥"))
                assertTrue(item.availableActions.containsAll(ConflictUserAction.entries))
            }

            assertTrue(conflictController.applyKeepOurs("src/ConflictOurs.kt"))
            assertTrue(conflictController.applyKeepTheirs("src/ConflictTheirs.kt"))

            val oursContentOnDisk = Files.readString(clone1.resolve("src/ConflictOurs.kt"), StandardCharsets.UTF_8)
            val theirsContentOnDisk = Files.readString(clone1.resolve("src/ConflictTheirs.kt"), StandardCharsets.UTF_8)
            assertTrue(oursContentOnDisk.contains("ours-ours-file"))
            assertFalse(oursContentOnDisk.contains("theirs-ours-file"))
            assertFalse(oursContentOnDisk.contains("<<<<<<<"))
            assertTrue(theirsContentOnDisk.contains("theirs-theirs-file"))
            assertFalse(theirsContentOnDisk.contains("ours-theirs-file"))
            assertFalse(theirsContentOnDisk.contains("<<<<<<<"))

            assertTrue(vcsService.listConflicts(envInfo.rootPath, listOf(clone1Path)).isEmpty())
            runGitRaw(clone1, "commit", "--no-edit")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `real SVN end-to-end flow covers precheck, add, AI 2-group targets commits, concurrent update conflict, and AI resolve`(
        @TempDir tempDir: Path
    ) {
        val svnRepo = tempDir.resolve("svn-repo")
        val wc1 = tempDir.resolve("wc1")
        val wc2 = tempDir.resolve("wc2")

        val svnadminExe = findExecutable(listOf("svnadmin.exe", "svnadmin"))
        val adminRes = executor.execute(tempDir.toString(), listOf(svnadminExe, "create", svnRepo.toString()))
        assertEquals(0, adminRes.exitCode, adminRes.stderr)

        val repoUri = svnRepo.toUri().toASCIIString().trimEnd('/')
        runSvnRaw(tempDir, "checkout", repoUri, wc1.toString())

        Files.writeString(wc1.resolve("mod1.txt"), "svn mod1 base\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("mod2.txt"), "svn mod2 base\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("shared.txt"), "line1\nsvn-base\nline3\n", StandardCharsets.UTF_8)
        runSvnRaw(wc1, "add", "mod1.txt", "mod2.txt", "shared.txt")
        runSvnRaw(wc1, "propset", "svn:ignore", "*.ignored", ".")
        runSvnRaw(wc1, "commit", "-m", "chore: initial svn baseline")
        runSvnRaw(wc1, "update")

        runSvnRaw(tempDir, "checkout", repoUri, wc2.toString())

        // Create unversioned new files + modified files in wc1
        Files.createDirectories(wc1.resolve("sub"))
        Files.createDirectories(wc1.resolve("build"))
        Files.writeString(wc1.resolve("skip.ignored"), "ignored file\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("build/Tmp.class"), "bytecode", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("sub/added1.kt"), "package sub\nfun added1() = 1\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("sub/added2.kt"), "package sub\nfun added2() = 2\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("mod1.txt"), "svn mod1 base\nsvn mod1 group1\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("mod2.txt"), "svn mod2 base\nsvn mod2 group2\n", StandardCharsets.UTF_8)

        val aiPhase = AtomicInteger(0)
        val server = startLocalHttpServer { exchange ->
            readRequest(exchange)
            val reply = if (aiPhase.get() == 0) {
                """
                {
                  "groups": [
                    {
                      "orderIndex": 0,
                      "title": "SVN 第一组提交",
                      "commitMessage": "feat(svn): add added1 and update mod1",
                      "rationale": "第一组隔离提交",
                      "filePaths": ["sub/added1.kt", "mod1.txt"]
                    },
                    {
                      "orderIndex": 1,
                      "title": "SVN 第二组提交",
                      "commitMessage": "feat(svn): add added2 and update mod2",
                      "rationale": "第二组隔离提交",
                      "filePaths": ["sub/added2.kt", "mod2.txt"]
                    }
                  ],
                  "warnings": []
                }
                """.trimIndent()
            } else {
                """
                {
                  "status": "RESOLVED",
                  "reason": "合并双工作副本对 shared.txt 的编辑",
                  "confidence": 0.95,
                  "mergedContent": "line1\nsvn-merged-ours-and-theirs\nline3\n",
                  "suggestedOptions": []
                }
                """.trimIndent()
            }
            respondJson(exchange, 200, openAiChatResponse(reply))
        }

        try {
            val vcsService = CompositeVcsService(executor)
            val settingsRepo = DefaultSettingsRepository(AiVcsSettingsState(), InMemorySecretStore())
            val profile = AiProfile(
                id = "e2e-svn",
                name = "Local SVN Mock OpenAI",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "qwen2.5-coder",
                proxyMode = ProxyMode.DIRECT,
                timeoutSeconds = 15
            )
            val secretApiKey = "sk-e2e-svn-token"
            settingsRepo.saveSnapshot(
                PluginSettingsSnapshot(
                    profiles = listOf(profile),
                    routing = AiRoutingSettings(profile.id, profile.id)
                )
            )
            settingsRepo.saveApiKey(profile.id, secretApiKey)

            val aiClient = OpenAiCompatibleClient()
            val planner = DefaultSplitCommitPlanner(aiClient)
            val conflictResolver = DefaultConflictAiResolver(aiClient)

            val wc1Path = wc1.toString()
            val envInfo = vcsService.getEnvironmentInfo(wc1Path)
            assertEquals(VcsType.SVN, envInfo.vcsType)
            assertEquals(repoUri, envInfo.repositoryUrl.trimEnd('/'))
            assertTrue(envInfo.branchOrRevision.startsWith("r1"))
            assertTrue(envInfo.clientAvailable)
            assertTrue(envInfo.clientVersion.isNotBlank())

            // Unversioned detection & svn add
            val unversioned = vcsService.listUnversionedFiles(envInfo.rootPath, listOf(wc1Path))
            assertEquals(listOf("sub/added1.kt", "sub/added2.kt"), unversioned.map { it.relativePath })
            assertEquals(2, vcsService.addUnversionedFiles(envInfo.rootPath, unversioned.map { it.relativePath }))
            assertTrue(vcsService.listUnversionedFiles(envInfo.rootPath, listOf(wc1Path)).isEmpty())

            // Collect changes & AI split
            val changes = vcsService.listChangedFiles(envInfo.rootPath, listOf(wc1Path))
            assertEquals(
                setOf("mod1.txt", "mod2.txt", "sub/added1.kt", "sub/added2.kt"),
                changes.map { it.relativePath }.toSet()
            )
            val plan = planner.plan(
                rootPath = envInfo.rootPath,
                vcsType = VcsType.SVN,
                changes = changes,
                convention = settingsRepo.getSnapshot().convention,
                profile = profile,
                apiKey = secretApiKey
            )
            assertEquals(2, plan.groups.size)

            // Commit Group 1 via --targets and verify Group 2 files remain untouched
            val splitController = SplitCommitController(vcsService)
            splitController.loadPlan(plan, envInfo, listOf(wc1Path), changes, updateBeforeCommit = true)

            val g1Report = splitController.commitSingleGroup(plan.groups[0].id)
            assertEquals(CommitExecutionOutcome.COMPLETED, g1Report.outcome, g1Report.summary)
            assertEquals("r2", splitController.getState().groups[0].revisionOrHash)
            assertEquals(
                setOf("mod2.txt", "sub/added2.kt"),
                vcsService.listChangedFiles(envInfo.rootPath, listOf(wc1Path)).map { it.relativePath }.toSet()
            )
            val r2Log = runSvnRaw(wc1, "log", "-v", "-r", "2", "--non-interactive").stdout
            assertTrue(r2Log.contains("mod1.txt"))
            assertTrue(r2Log.contains("sub/added1.kt"))
            assertFalse(r2Log.contains("mod2.txt"))
            assertFalse(r2Log.contains("sub/added2.kt"))

            val g2Report = splitController.commitAllRemaining()
            assertEquals(CommitExecutionOutcome.COMPLETED, g2Report.outcome, g2Report.summary)
            assertEquals("r3", splitController.getState().groups[1].revisionOrHash)
            assertTrue(vcsService.listChangedFiles(envInfo.rootPath, listOf(wc1Path)).isEmpty())

            // Concurrent edits in wc2 & wc1 -> updateBeforeCommit triggers SVN conflict
            runSvnRaw(wc2, "update", "--non-interactive")
            Files.writeString(wc2.resolve("shared.txt"), "line1\nsvn-theirs-change\nline3\n", StandardCharsets.UTF_8)
            runSvnRaw(wc2, "commit", "-m", "feat: wc2 edit shared")

            Files.writeString(wc1.resolve("shared.txt"), "line1\nsvn-ours-change\nline3\n", StandardCharsets.UTF_8)
            val conflictPlan = SplitCommitPlan(
                rootPath = envInfo.rootPath,
                vcsType = VcsType.SVN,
                groups = listOf(
                    SplitCommitGroup(
                        id = "svn-shared",
                        orderIndex = 0,
                        title = "shared update",
                        commitMessage = "feat: update shared",
                        filePaths = listOf("shared.txt")
                    )
                )
            )
            splitController.loadPlan(conflictPlan, envInfo, listOf(wc1Path), emptyList(), updateBeforeCommit = true)
            val updateConflictReport = splitController.commitAllRemaining()
            assertEquals(CommitExecutionOutcome.STOPPED_ON_UPDATE_CONFLICT, updateConflictReport.outcome)
            assertTrue(updateConflictReport.conflictedFiles.contains("shared.txt"))
            assertTrue(splitController.getState().blockedByUpdateConflict)

            // Resolve SVN conflict via Base/Ours/Theirs + AI merge + svn resolve/resolved
            aiPhase.set(1)
            val conflictController = ConflictResolveController(
                vcsService = vcsService,
                conflictAiResolver = conflictResolver,
                syntaxChecker = PsiConflictSyntaxChecker(null)
            )
            val conflicts = conflictController.scanConflicts(envInfo.rootPath, listOf(wc1Path))
            assertEquals(1, conflicts.size)
            assertEquals(VcsConflictType.TEXT, conflicts[0].conflictFile.conflictType)

            val analyzed = conflictController.analyzeAll(profile, secretApiKey).single()
            val svnThreeWay = analyzed.threeWayContent ?: error("threeWayContent must not be null")
            assertTrue(svnThreeWay.baseContent.orEmpty().contains("svn-base"))
            assertTrue(svnThreeWay.oursContent.orEmpty().contains("svn-ours-change"))
            assertTrue(svnThreeWay.theirsContent.orEmpty().contains("svn-theirs-change"))
            assertTrue(svnThreeWay.workingContent.orEmpty().contains("<<<<<<<"))
            assertEquals(ConflictItemResolutionState.READY_TO_APPLY, analyzed.state)
            assertEquals(true, analyzed.markerGatePassed)
            assertEquals(true, analyzed.syntaxGatePassed)

            assertTrue(conflictController.confirmApplyResolved("shared.txt"))
            assertEquals(ConflictItemResolutionState.APPLIED, conflictController.getSnapshot().items.single().state)
            assertEquals(
                "line1\nsvn-merged-ours-and-theirs\nline3\n",
                Files.readString(wc1.resolve("shared.txt"), StandardCharsets.UTF_8)
            )
            assertTrue(vcsService.listConflicts(envInfo.rootPath, listOf(wc1Path)).isEmpty())

            val resolvedCommit = vcsService.commitFiles(
                envInfo.rootPath,
                listOf("shared.txt"),
                "fix: commit resolved svn conflict"
            )
            assertTrue(resolvedCommit.success, resolvedCommit.errorMessage ?: "")
            assertEquals("r5", resolvedCommit.revisionOrHash)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `XML serialization security audit never persists plaintext apiKey`() {
        val state = AiVcsSettingsState()
        val secretStore = InMemorySecretStore()
        val repo = DefaultSettingsRepository(state, secretStore)

        val rawApiKey = "sk-secret-audit-12345"
        val profile = AiProfile(
            id = "audit-profile",
            name = "Audit Gateway",
            baseUrl = "https://llm.audit.local/v1",
            model = "deepseek-chat",
            customHeaders = linkedMapOf("X-Audit" to "true"),
            timeoutSeconds = 45,
            proxyMode = ProxyMode.CUSTOM_HTTP,
            customProxyHost = "127.0.0.1",
            customProxyPort = 8899,
            allowSelfSignedSsl = false
        )
        val snapshot = PluginSettingsSnapshot(
            profiles = listOf(profile),
            routing = AiRoutingSettings(
                splitCommitProfileId = profile.id,
                conflictResolveProfileId = profile.id
            ),
            convention = CommitConventionSettings(
                style = CommitStyle.CONVENTIONAL_COMMITS,
                language = CommitLanguage.ZH_CN,
                ticketPrefixTemplate = "[#AUDIT] ",
                customPrompt = "Keep commits minimal"
            ),
            enableSensitiveScan = true,
            defaultUpdateBeforeCommit = true
        )

        repo.saveSnapshot(snapshot)
        repo.saveApiKey(profile.id, rawApiKey)
        assertEquals(rawApiKey, repo.getApiKey(profile.id))

        val element = XmlSerializer.serialize(state.state)
        val xmlText = JDOMUtil.writeElement(element)

        assertTrue(xmlText.contains("audit-profile"))
        assertTrue(xmlText.contains("Audit Gateway"))
        assertTrue(xmlText.contains("https://llm.audit.local/v1"))
        assertFalse(xmlText.contains(rawApiKey), "XML must NEVER contain plaintext apiKey")
        assertFalse(xmlText.contains("apiKey", ignoreCase = true), "XML must NEVER contain apiKey attribute/tag")

        val deserialized = XmlSerializer.deserialize(element, AiVcsSettingsState.State::class.java)
        val restored = AiVcsSettingsState()
        restored.loadState(deserialized)
        assertEquals(snapshot, restored.toSnapshot())
    }

    private fun configureLocalGitRepo(repoDir: Path) {
        runGitRaw(repoDir, "config", "user.name", "Smoke Tester")
        runGitRaw(repoDir, "config", "user.email", "smoke@example.local")
        runGitRaw(repoDir, "config", "commit.gpgsign", "false")
        runGitRaw(repoDir, "config", "core.autocrlf", "false")
    }

    private fun runGitRaw(dir: Path, vararg args: String): CommandOutput =
        executor.execute(dir.toString(), listOf(gitExe()) + args.toList()).also {
            assertEquals(0, it.exitCode, "git ${args.joinToString(" ")} failed: ${it.stderr}\n${it.stdout}")
        }

    private fun runSvnRaw(dir: Path, vararg args: String): CommandOutput =
        executor.execute(dir.toString(), listOf(svnExe()) + args.toList()).also {
            assertEquals(0, it.exitCode, "svn ${args.joinToString(" ")} failed: ${it.stderr}\n${it.stdout}")
        }

    private fun gitExe(): String = findExecutable(listOf("git.exe", "git"))
    private fun svnExe(): String = findExecutable(listOf("svn.exe", "svn"))

    private fun findExecutable(candidates: List<String>): String {
        val pathEnv = System.getenv("PATH").orEmpty()
        if (pathEnv.isNotEmpty()) {
            val isWin = System.getProperty("os.name", "").lowercase().contains("win")
            for (dir in pathEnv.split(File.pathSeparatorChar).filter { it.isNotBlank() }) {
                for (candidate in candidates) {
                    val file = runCatching { Paths.get(dir, candidate) }.getOrNull() ?: continue
                    if (Files.isRegularFile(file) && (isWin || Files.isExecutable(file))) {
                        return file.toAbsolutePath().normalize().toString()
                    }
                }
            }
        }
        return candidates.first()
    }

    private fun startLocalHttpServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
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

    private fun openAiChatResponse(content: String, model: String = "qwen2.5-coder"): String {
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
            addProperty("id", "chatcmpl-smoke-1")
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choiceObj) })
        }
        return root.toString()
    }

    private data class CapturedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String
    ) {
        fun firstHeader(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }
}
