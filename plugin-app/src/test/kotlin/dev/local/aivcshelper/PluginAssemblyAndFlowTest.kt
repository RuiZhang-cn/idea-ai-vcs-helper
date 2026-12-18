package dev.local.aivcshelper

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.serviceContainer.NonInjectable
import dev.local.aivcshelper.action.GenerateCommitMessageAction
import dev.local.aivcshelper.action.GenerateSplitCommitAction
import dev.local.aivcshelper.action.ResolveConflictAction
import dev.local.aivcshelper.idea.AiVcsAppServices
import dev.local.aivcshelper.idea.ConflictSyntaxChecker
import dev.local.aivcshelper.idea.GitIdeaVcsBridge
import dev.local.aivcshelper.idea.IDEA_VCS_BRIDGE_EP
import dev.local.aivcshelper.idea.IdeaCommitChangesExtractor
import dev.local.aivcshelper.idea.IdeaProjectSupport
import dev.local.aivcshelper.idea.SvnIdeaVcsBridge
import dev.local.aivcshelper.idea.SyntaxCheckResult
import dev.local.aivcshelper.model.AiConflictResult
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.ConnectionTestResult
import dev.local.aivcshelper.model.GroupCommitStatus
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.SplitCommitGroup
import dev.local.aivcshelper.model.SplitCommitPlan
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsCommitResult
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.model.VcsUnversionedFile
import dev.local.aivcshelper.model.VcsUpdateResult
import dev.local.aivcshelper.settings.AiProfileTemplate
import dev.local.aivcshelper.settings.AiVcsSettingsState
import dev.local.aivcshelper.settings.DefaultSettingsRepository
import dev.local.aivcshelper.settings.InMemorySecretStore
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.ConflictAiResolver
import dev.local.aivcshelper.spi.IdeaVcsBridge
import dev.local.aivcshelper.spi.VcsService
import dev.local.aivcshelper.ui.commit.CommitExecutionOutcome
import dev.local.aivcshelper.ui.commit.SplitCommitController
import dev.local.aivcshelper.ui.commit.SplitCommitPanelFormatting
import dev.local.aivcshelper.ui.commit.SplitCommitService
import dev.local.aivcshelper.ui.commit.SplitCommitSessionState
import dev.local.aivcshelper.ui.conflict.ConflictItemResolutionState
import dev.local.aivcshelper.ui.conflict.ConflictResolveController
import dev.local.aivcshelper.ui.conflict.ConflictUserAction
import dev.local.aivcshelper.ui.precheck.ExtensionGroupSummary
import dev.local.aivcshelper.ui.precheck.PreCheckDialog
import dev.local.aivcshelper.ui.precheck.UnversionedExtensionGrouper
import dev.local.aivcshelper.ui.settings.AiVcsSettingsConfigurable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.jvm.internal.DefaultConstructorMarker

class PluginAssemblyAndFlowTest {

    @Test
    fun `plugin descriptors and component assembly are valid and complete`() {
        val cl = this::class.java.classLoader

        val pluginDoc = parseXmlResource(cl, "META-INF/plugin.xml")
        val gitDoc = parseXmlResource(cl, "META-INF/plugin-git.xml")
        val svnDoc = parseXmlResource(cl, "META-INF/plugin-svn.xml")

        assertNotNull(cl.getResource("icons/ai-vcs-helper.svg"), "Vector icon must exist")
        assertNotNull(cl.getResource("icons/ai-generate-message.svg"), "Generate message icon must exist")
        assertNotNull(cl.getResource("icons/ai-resolve-conflict.svg"), "Resolve conflict icon must exist")

        val pluginId = "io.github.ruizhangcn.aivcshelper"
        assertEquals(pluginId, firstTagText(pluginDoc, "id"))
        assertEquals("https://hongyan.pro/ai-vcs-helper", elementsByTag(pluginDoc, "vendor").single().getAttribute("url"))
        assertTrue(firstTagText(pluginDoc, "description").contains("https://hongyan.pro/ai-vcs-helper"))
        assertTrue(firstTagText(pluginDoc, "change-notes").contains("1.0.0"))
        assertEquals("$pluginId.ideaVcsBridge", IDEA_VCS_BRIDGE_EP.name)
        for (optionalDoc in listOf(gitDoc, svnDoc)) {
            assertEquals(pluginId, elementsByTag(optionalDoc, "extensions").single().getAttribute("defaultExtensionNs"))
        }
        assertEquals("AI VCS Helper", firstTagText(pluginDoc, "name"))

        val genMsgActionNode = elementsByTag(pluginDoc, "action")
            .firstOrNull { it.getAttribute("id") == "AiVcsHelper.GenerateCommitMessage" }
        assertNotNull(genMsgActionNode, "GenerateCommitMessage action must be declared in plugin.xml")
        val addToGroups = (0 until genMsgActionNode!!.getElementsByTagName("add-to-group").length)
            .map { genMsgActionNode.getElementsByTagName("add-to-group").item(it) as Element }
            .map { it.getAttribute("group-id") }
        assertTrue("Vcs.MessageActionGroup" in addToGroups)

        val epElements = elementsByTag(pluginDoc, "extensionPoint")
        assertTrue(
            epElements.any {
                it.getAttribute("name") == "ideaVcsBridge" &&
                    it.getAttribute("interface") == IdeaVcsBridge::class.java.name
            }
        )

        val classAttributes = mutableListOf<String>()
        elementsByTag(pluginDoc, "applicationService").forEach {
            classAttributes.add(it.getAttribute("serviceInterface"))
            classAttributes.add(it.getAttribute("serviceImplementation"))
        }
        elementsByTag(pluginDoc, "applicationConfigurable").forEach {
            val clazz = it.getAttribute("instance")
            classAttributes.add(clazz)
            val loaded = Class.forName(clazz)
            assertTrue(Configurable::class.java.isAssignableFrom(loaded))
        }
        elementsByTag(pluginDoc, "toolWindow").forEach {
            val clazz = it.getAttribute("factoryClass")
            classAttributes.add(clazz)
            val loaded = Class.forName(clazz)
            assertTrue(ToolWindowFactory::class.java.isAssignableFrom(loaded))
            assertNotNull(loaded.getConstructor().newInstance())
        }
        elementsByTag(pluginDoc, "action").forEach {
            val clazz = it.getAttribute("class")
            classAttributes.add(clazz)
            val loaded = Class.forName(clazz)
            assertTrue(AnAction::class.java.isAssignableFrom(loaded))
            val action = loaded.getConstructor().newInstance() as AnAction
            assertEquals(ActionUpdateThread.BGT, action.actionUpdateThread)
        }

        for (fqcn in classAttributes) {
            assertTrue(fqcn.isNotBlank())
            Class.forName(fqcn)
        }

        val gitImpls = elementsByTag(gitDoc, "ideaVcsBridge").map { it.getAttribute("implementation") }
        assertEquals(listOf(GitIdeaVcsBridge::class.java.name), gitImpls)
        val gitBridge = Class.forName(gitImpls.single()).getConstructor().newInstance() as IdeaVcsBridge
        assertEquals(VcsType.GIT, gitBridge.supportedVcsType)
        assertFalse(gitBridge.isActivelyMapped("/nonexistent", "/nonexistent"))

        val svnImpls = elementsByTag(svnDoc, "ideaVcsBridge").map { it.getAttribute("implementation") }
        assertEquals(listOf(SvnIdeaVcsBridge::class.java.name), svnImpls)
        val svnBridge = Class.forName(svnImpls.single()).getConstructor().newInstance() as IdeaVcsBridge
        assertEquals(VcsType.SVN, svnBridge.supportedVcsType)
        assertFalse(svnBridge.isActivelyMapped("/nonexistent", "/nonexistent"))

        val splitAction = GenerateSplitCommitAction()
        val conflictAction = ResolveConflictAction()
        val msgAction = GenerateCommitMessageAction()
        assertEquals(ActionUpdateThread.BGT, splitAction.actionUpdateThread)
        assertEquals(ActionUpdateThread.BGT, conflictAction.actionUpdateThread)
        assertEquals(ActionUpdateThread.BGT, msgAction.actionUpdateThread)

        val appServices = AiVcsAppServices()
        assertNotNull(appServices.settingsRepository)
        assertNotNull(appServices.sensitiveDataScanner)
        assertNotNull(appServices.ideProxyResolver)
        assertNotNull(appServices.aiGatewayClient)
        assertNotNull(appServices.diffBudgetTrimmer)
        assertNotNull(appServices.splitCommitPlanner)
        assertNotNull(appServices.commitMessageGenerator)
        assertNotNull(appServices.conflictAiResolver)
        assertNotNull(appServices.vcsService)

        val repo = DefaultSettingsRepository(AiVcsSettingsState(), InMemorySecretStore())
        val ollama = DefaultSettingsRepository.createTemplateProfile(AiProfileTemplate.OLLAMA, id = "ollama-1")
        repo.saveSnapshot(PluginSettingsSnapshot(profiles = listOf(ollama)))
        val configurable = AiVcsSettingsConfigurable(repo, FakeGatewayClient())
        assertEquals(AiVcsSettingsConfigurable.CONFIGURABLE_ID, configurable.id)
        assertEquals("AI VCS Helper", configurable.displayName)
        assertFalse(configurable.isModified)
        configurable.disposeUIResources()
    }

    @Test
    fun `IDEA services and configurable expose unambiguous injectable constructors with NonInjectable guards`() {
        val noArgServiceClasses = listOf(
            DefaultSettingsRepository::class.java,
            AiVcsAppServices::class.java,
            AiVcsSettingsConfigurable::class.java
        )
        for (clazz in noArgServiceClasses) {
            val ctors = clazz.declaredConstructors.toList()
            val nonInjectable = ctors.filter { it.isAnnotationPresent(NonInjectable::class.java) }
            val injectable = ctors.filterNot { it.isAnnotationPresent(NonInjectable::class.java) }

            assertTrue(
                nonInjectable.isNotEmpty(),
                "${clazz.simpleName} must annotate test/injection constructors with @NonInjectable"
            )
            assertEquals(
                1,
                injectable.size,
                "${clazz.simpleName} must have exactly one non-@NonInjectable constructor, found: $injectable"
            )
            val sole = injectable.single()
            assertTrue(Modifier.isPublic(sole.modifiers), "${clazz.simpleName} no-arg constructor must be public")
            assertFalse(sole.isSynthetic, "${clazz.simpleName} injectable constructor must not be synthetic")
            assertEquals(0, sole.parameterCount, "${clazz.simpleName} injectable constructor must be 0-arg")

            assertTrue(
                ctors.none { ctor -> DefaultConstructorMarker::class.java in ctor.parameterTypes },
                "${clazz.simpleName} must not emit Kotlin DefaultConstructorMarker synthetic constructors: $ctors"
            )
        }

        val splitCtors = SplitCommitService::class.java.declaredConstructors.toList()
        assertEquals(1, splitCtors.size, "SplitCommitService must have exactly one constructor")
        val splitCtor = splitCtors.single()
        assertTrue(Modifier.isPublic(splitCtor.modifiers))
        assertFalse(splitCtor.isSynthetic)
        assertFalse(splitCtor.isAnnotationPresent(NonInjectable::class.java))
        assertEquals(listOf(Project::class.java), splitCtor.parameterTypes.toList())
    }

    @Test
    fun `SplitCommitController runs update once before first commit, aborts on update conflict, and resumes after group failure`() {
        val fakeVcs = FakeVcsService()
        val refreshedRoots = mutableListOf<String>()
        val controller = SplitCommitController(
            vcsService = fakeVcs,
            onAfterVcsMutation = { refreshedRoots.add(it) }
        )

        val env = sampleEnv()
        val groups = listOf(
            SplitCommitGroup("g1", 0, "feat: part 1", "feat: part 1", filePaths = listOf("a.kt")),
            SplitCommitGroup("g2", 1, "feat: part 2", "feat: part 2", filePaths = listOf("b.kt")),
            SplitCommitGroup("g3", 2, "feat: part 3", "feat: part 3", filePaths = listOf("c.kt"))
        )
        val plan = SplitCommitPlan("/repo", VcsType.GIT, groups)

        // Case 1: Update triggers conflict -> abort immediately with zero commits
        fakeVcs.nextUpdateResult = VcsUpdateResult(
            success = false,
            updated = true,
            summary = "conflict",
            hasConflicts = true,
            conflictedFiles = listOf("a.kt")
        )
        controller.loadPlan(plan, env, listOf("/repo"), emptyList(), updateBeforeCommit = true)

        val conflictReport = controller.commitAllRemaining()
        assertEquals(CommitExecutionOutcome.STOPPED_ON_UPDATE_CONFLICT, conflictReport.outcome)
        assertEquals(listOf("a.kt"), conflictReport.conflictedFiles)
        assertEquals(1, fakeVcs.updateCalls.size)
        assertEquals(0, fakeVcs.commitCalls.size)
        assertTrue(controller.getState().blockedByUpdateConflict)
        assertFalse(controller.getState().alreadyUpdatedThisSession)

        // Resolve conflict and switch to Case 2: group 2 fails -> stop group 3, keep group 1 SUCCESS
        controller.clearConflictBlock()
        fakeVcs.updateCalls.clear()
        fakeVcs.commitCalls.clear()
        refreshedRoots.clear()

        fakeVcs.nextUpdateResult = VcsUpdateResult(success = true, updated = true, summary = "updated")
        fakeVcs.failingMessages.add("feat: part 2")

        val partialReport = controller.commitAllRemaining()
        assertEquals(CommitExecutionOutcome.STOPPED_ON_GROUP_FAILURE, partialReport.outcome)
        assertEquals("g2", partialReport.failedGroupId)
        assertEquals(1, partialReport.succeededGroups)
        assertEquals(1, fakeVcs.updateCalls.size)
        assertEquals(listOf(listOf("a.kt"), listOf("b.kt")), fakeVcs.commitCalls.map { it.paths })

        val midState = controller.getState()
        assertTrue(midState.alreadyUpdatedThisSession)
        assertFalse(controller.setUpdateBeforeCommit(false), "Cannot toggle update after session update ran")
        assertEquals(GroupCommitStatus.SUCCESS, midState.groups[0].status)
        assertEquals(GroupCommitStatus.FAILED, midState.groups[1].status)
        assertEquals(GroupCommitStatus.PENDING, midState.groups[2].status)
        assertTrue(controller.hasCommittedOrFailedGroups())
        assertTrue(controller.hasRemainingPendingGroups())

        // Fix group 2 failure and resume -> must NOT update again and must NOT re-commit group 1
        fakeVcs.failingMessages.clear()
        val resumeReport = controller.commitAllRemaining()
        assertEquals(CommitExecutionOutcome.COMPLETED, resumeReport.outcome)
        assertEquals(2, resumeReport.succeededGroups)
        assertEquals(1, fakeVcs.updateCalls.size, "Update must only run once across the session")
        assertEquals(
            listOf(listOf("a.kt"), listOf("b.kt"), listOf("b.kt"), listOf("c.kt")),
            fakeVcs.commitCalls.map { it.paths }
        )

        val finalState = controller.getState()
        assertTrue(finalState.groups.all { it.status == GroupCommitStatus.SUCCESS })
        assertFalse(controller.hasRemainingPendingGroups())
        assertTrue(refreshedRoots.size >= 4)
    }

    @Test
    fun `SplitCommitController supports group reordering, creation, merging, empty deletion, file moving, and message edits`() {
        val fakeVcs = FakeVcsService()
        val controller = SplitCommitController(vcsService = fakeVcs)

        val g1 = SplitCommitGroup("g1", 0, "group 1", "chore: g1", filePaths = listOf("a.kt", "b.kt"))
        val g2 = SplitCommitGroup("g2", 1, "group 2", "chore: g2", filePaths = listOf("c.kt"))
        controller.loadPlan(
            SplitCommitPlan("/repo", VcsType.SVN, listOf(g1, g2)),
            sampleEnv(VcsType.SVN),
            listOf("/repo"),
            emptyList(),
            updateBeforeCommit = false
        )

        assertTrue(controller.moveFileToGroup("b.kt", "g1", "g2"))
        var st = controller.getState()
        assertEquals(listOf("a.kt"), st.groups[0].filePaths)
        assertEquals(listOf("c.kt", "b.kt"), st.groups[1].filePaths)

        assertTrue(controller.moveGroupUp("g2"))
        st = controller.getState()
        assertEquals(listOf("g2", "g1"), st.groups.map { it.id })
        assertEquals(listOf(0, 1), st.groups.map { it.orderIndex })

        assertTrue(controller.moveGroupDown("g2"))
        st = controller.getState()
        assertEquals(listOf("g1", "g2"), st.groups.map { it.id })

        val emptyGroup = controller.createEmptyGroup("empty", "chore: empty")
        assertFalse(controller.deleteEmptyGroup("g1"), "Non-empty group must not be deleted")
        assertTrue(controller.deleteEmptyGroup(emptyGroup.id))

        assertTrue(controller.updateCommitMessage("g2", "fix: edited message\n\nbody details"))
        st = controller.getState()
        assertEquals("fix: edited message", st.groups[1].title)
        assertEquals("fix: edited message\n\nbody details", st.groups[1].commitMessage)

        val emptyForMerge = controller.createEmptyGroup("extra", "chore: extra")
        assertTrue(controller.moveFileToGroup("a.kt", "g1", emptyForMerge.id))
        assertTrue(controller.moveGroupUp(emptyForMerge.id))
        assertTrue(controller.mergeGroupIntoPrevious(emptyForMerge.id))
        assertFalse(controller.getState().groups.any { it.id == emptyForMerge.id })
        assertTrue(controller.getState().groups.first { it.id == "g1" }.filePaths.contains("a.kt"))

        assertTrue(controller.setFileSelected("g2", "c.kt", false))
        val singleReport = controller.commitSingleGroup("g2")
        assertEquals(CommitExecutionOutcome.COMPLETED, singleReport.outcome)
        assertEquals(0, fakeVcs.updateCalls.size)
        assertEquals(1, fakeVcs.commitCalls.size)
        assertEquals(listOf("b.kt"), fakeVcs.commitCalls.single().paths)
        assertEquals("fix: edited message\n\nbody details", fakeVcs.commitCalls.single().message)

        assertFalse(controller.moveFileToGroup("a.kt", "g1", "g2"), "Cannot move files into a committed SUCCESS group")
        assertFalse(controller.mergeGroupIntoPrevious("g2"), "Cannot merge an already committed SUCCESS group")
    }

    @Test
    fun `ConflictResolveController skips BINARY and TREE AI calls, enforces double safety gates, and exposes 5 user decisions`() {
        val fakeVcs = FakeVcsService()
        val refreshed = mutableListOf<String>()
        val fakeAi = FakeConflictAiResolver()

        fakeVcs.conflicts = listOf(
            VcsConflictFile("/repo", "assets/logo.png", "/repo/assets/logo.png", VcsConflictType.BINARY, "二进制冲突"),
            VcsConflictFile("/repo", "docs/deleted.md", "/repo/docs/deleted.md", VcsConflictType.TREE, "树冲突"),
            VcsConflictFile("/repo", "src/MarkerFail.kt", "/repo/src/MarkerFail.kt", VcsConflictType.TEXT),
            VcsConflictFile("/repo", "src/SyntaxFail.kt", "/repo/src/SyntaxFail.kt", VcsConflictType.TEXT),
            VcsConflictFile("/repo", "src/CleanMerge.kt", "/repo/src/CleanMerge.kt", VcsConflictType.TEXT)
        )
        fakeVcs.threeWayMap["src/MarkerFail.kt"] = ThreeWayContent("src/MarkerFail.kt", "base", "ours", "theirs", "working")
        fakeVcs.threeWayMap["src/SyntaxFail.kt"] = ThreeWayContent("src/SyntaxFail.kt", "base", "ours", "theirs", "working")
        fakeVcs.threeWayMap["src/CleanMerge.kt"] = ThreeWayContent("src/CleanMerge.kt", "base", "ours", "theirs", "working")

        fakeAi.responses["src/MarkerFail.kt"] = AiConflictResult(
            relativePath = "src/MarkerFail.kt",
            status = ConflictResolutionStatus.RESOLVED,
            reason = "merged",
            confidence = 0.9,
            mergedContent = "fun x() {\n<<<<<<< ours\n}\n"
        )
        fakeAi.responses["src/SyntaxFail.kt"] = AiConflictResult(
            relativePath = "src/SyntaxFail.kt",
            status = ConflictResolutionStatus.RESOLVED,
            reason = "merged syntax broken",
            confidence = 0.95,
            mergedContent = "fun broken( {"
        )
        fakeAi.responses["src/CleanMerge.kt"] = AiConflictResult(
            relativePath = "src/CleanMerge.kt",
            status = ConflictResolutionStatus.RESOLVED,
            reason = "clean semantic merge",
            confidence = 0.98,
            mergedContent = "fun clean() = 42"
        )

        val syntaxChecker = ConflictSyntaxChecker { path, merged, _ ->
            if (path == "src/SyntaxFail.kt" && merged.contains("broken")) {
                SyntaxCheckResult(passed = false, errorSummary = "第1行: 缺少右括号", newErrorCount = 1)
            } else {
                SyntaxCheckResult(passed = true)
            }
        }

        val controller = ConflictResolveController(
            vcsService = fakeVcs,
            conflictAiResolver = fakeAi,
            syntaxChecker = syntaxChecker,
            onAfterResolved = { refreshed.add(it) }
        )

        val profile = DefaultSettingsRepository.createTemplateProfile(AiProfileTemplate.OLLAMA, id = "ollama-test")
        controller.scanConflicts("/repo", listOf("/repo"))
        controller.analyzeAll(profile, apiKey = null)

        assertEquals(
            setOf("src/MarkerFail.kt", "src/SyntaxFail.kt", "src/CleanMerge.kt"),
            fakeAi.invokedPaths.toSet(),
            "BINARY and TREE conflicts must skip AI calls completely"
        )
        assertEquals(0, fakeVcs.appliedChoices.size, "Must not write or markResolved before user confirms")

        val itemsByPath = controller.getSnapshot().items.associateBy { it.conflictFile.relativePath }

        val binaryItem = itemsByPath.getValue("assets/logo.png")
        assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, binaryItem.aiResult?.status)
        assertEquals(ConflictItemResolutionState.NEEDS_DECISION, binaryItem.state)
        assertTrue(binaryItem.availableActions.containsAll(ConflictUserAction.entries))

        val treeItem = itemsByPath.getValue("docs/deleted.md")
        assertEquals(ConflictResolutionStatus.CANNOT_RESOLVE, treeItem.aiResult?.status)
        assertEquals(ConflictItemResolutionState.NEEDS_DECISION, treeItem.state)
        assertTrue(treeItem.availableActions.containsAll(ConflictUserAction.entries))

        val markerFailItem = itemsByPath.getValue("src/MarkerFail.kt")
        assertEquals(ConflictResolutionStatus.UNCERTAIN, markerFailItem.aiResult?.status)
        assertEquals(false, markerFailItem.markerGatePassed)
        assertEquals(ConflictItemResolutionState.NEEDS_DECISION, markerFailItem.state)
        assertTrue(markerFailItem.availableActions.containsAll(ConflictUserAction.entries))

        val syntaxFailItem = itemsByPath.getValue("src/SyntaxFail.kt")
        assertEquals(ConflictResolutionStatus.UNCERTAIN, syntaxFailItem.aiResult?.status)
        assertEquals(true, syntaxFailItem.markerGatePassed)
        assertEquals(false, syntaxFailItem.syntaxGatePassed)
        assertTrue(syntaxFailItem.statusReason.contains("第1行"))
        assertEquals(ConflictItemResolutionState.NEEDS_DECISION, syntaxFailItem.state)
        assertTrue(syntaxFailItem.availableActions.containsAll(ConflictUserAction.entries))

        val cleanItem = itemsByPath.getValue("src/CleanMerge.kt")
        assertEquals(ConflictResolutionStatus.RESOLVED, cleanItem.aiResult?.status)
        assertEquals(true, cleanItem.markerGatePassed)
        assertEquals(true, cleanItem.syntaxGatePassed)
        assertEquals(ConflictItemResolutionState.READY_TO_APPLY, cleanItem.state)

        // Apply all ready items -> only CleanMerge.kt applied
        assertEquals(1, controller.applyAllResolved())
        assertEquals(1, fakeVcs.appliedChoices.size)
        assertEquals(ConflictChoice.CUSTOM_CONTENT, fakeVcs.appliedChoices[0].choice)
        assertEquals("fun clean() = 42", fakeVcs.appliedChoices[0].customContent)

        // Retry SyntaxFail.kt with userHint -> passes syntax gate -> confirm apply
        fakeAi.responses["src/SyntaxFail.kt"] = AiConflictResult(
            relativePath = "src/SyntaxFail.kt",
            status = ConflictResolutionStatus.RESOLVED,
            reason = "fixed with hint",
            confidence = 0.99,
            mergedContent = "fun fixed() = 1"
        )
        val retried = controller.analyzeItem("src/SyntaxFail.kt", "保留参数并修复语法", profile, null)
        assertNotNull(retried)
        assertEquals("保留参数并修复语法", fakeAi.lastHintByPath["src/SyntaxFail.kt"])
        assertEquals(ConflictItemResolutionState.READY_TO_APPLY, retried?.state)
        assertTrue(controller.confirmApplyResolved("src/SyntaxFail.kt"))

        // Keep Ours / Keep Theirs / External Merge / Skip
        assertTrue(controller.applyKeepOurs("assets/logo.png"))
        assertTrue(controller.applyKeepTheirs("docs/deleted.md"))
        assertFalse(controller.applyExternalMergeResult("src/MarkerFail.kt", "<<<<<<< bad"))
        assertTrue(controller.applyExternalMergeResult("src/MarkerFail.kt", "fun ok() {}"))

        assertEquals(5, fakeVcs.appliedChoices.size)
        assertEquals(5, refreshed.size)
        assertNull(controller.getSnapshot().items.firstOrNull { it.state == ConflictItemResolutionState.NEEDS_DECISION })

        assertTrue(controller.markSkipped("src/CleanMerge.kt"))
        assertEquals(
            ConflictItemResolutionState.SKIPPED,
            controller.getSnapshot().items.first { it.conflictFile.relativePath == "src/CleanMerge.kt" }.state
        )
    }

    @Test
    fun `IdeaProjectSupport write-intent helpers and SplitCommitPanelFormatting work safely`() {
        var executed = false
        IdeaProjectSupport.runWithWriteIntent { executed = true }
        assertTrue(executed)
        IdeaProjectSupport.saveAllDocumentsSafely()

        val state = SplitCommitSessionState(
            rootPath = "C:/workspace/demo-mono-repo",
            vcsType = VcsType.SVN,
            environment = VcsEnvironmentInfo(
                vcsType = VcsType.SVN,
                rootPath = "C:/workspace/demo-mono-repo",
                repositoryUrl = "svn://svn.example.test/repo/trunk/demo-mono-repo/modules/task-share",
                branchOrRevision = "r13787 (^/trunk/example-platform/demo-mono-repo/modules/task-share)",
                clientPath = "svn",
                clientVersion = "1.14.3",
                clientAvailable = true
            ),
            scopePaths = listOf("C:/workspace/demo-mono-repo/modules/task-share"),
            warnings = listOf("第一条告警", "第二条告警")
        )

        val compact = SplitCommitPanelFormatting.formatCompactEnvironmentSummary(state)
        assertEquals("[SVN] task-share | r13787", compact)

        val tooltip = SplitCommitPanelFormatting.formatEnvironmentTooltipHtml(state)!!
        assertTrue(tooltip.contains("r13787 (^/trunk/example-platform"))
        assertTrue(tooltip.contains("svn://svn.example.test/repo"))

        val warningsText = SplitCommitPanelFormatting.formatWarningsText(state.warnings)
        assertEquals("• 第一条告警\n• 第二条告警", warningsText)
        val warningsTooltip = SplitCommitPanelFormatting.formatWarningsTooltipHtml(state.warnings)!!
        assertTrue(warningsTooltip.contains("• 第一条告警<br/>• 第二条告警"))
    }

    @Test
    fun `UnversionedExtensionGrouper and UnversionedTableModel group and toggle selection by extension`() {
        assertEquals(".java", UnversionedExtensionGrouper.extractExtensionKey("src/main/java/Foo.JAVA"))
        assertEquals(".yml", UnversionedExtensionGrouper.extractExtensionKey("conf\\application-prod.yml"))
        assertEquals(
            UnversionedExtensionGrouper.NO_EXTENSION_LABEL,
            UnversionedExtensionGrouper.extractExtensionKey("docker/Dockerfile")
        )
        assertEquals(
            UnversionedExtensionGrouper.NO_EXTENSION_LABEL,
            UnversionedExtensionGrouper.extractExtensionKey(".gitignore")
        )
        assertEquals(
            UnversionedExtensionGrouper.NO_EXTENSION_LABEL,
            UnversionedExtensionGrouper.extractExtensionKey("weird.")
        )

        val files = listOf(
            VcsUnversionedFile("/repo", "src/A.java", "/repo/src/A.java", 100),
            VcsUnversionedFile("/repo", "src/B.JAVA", "/repo/src/B.JAVA", 200),
            VcsUnversionedFile("/repo", "src/C.java", "/repo/src/C.java", 300),
            VcsUnversionedFile("/repo", "logs/app.log", "/repo/logs/app.log", 400),
            VcsUnversionedFile("/repo", "logs/err.log", "/repo/logs/err.log", 500),
            VcsUnversionedFile("/repo", "pom.xml", "/repo/pom.xml", 600),
            VcsUnversionedFile("/repo", "Dockerfile", "/repo/Dockerfile", 700),
            VcsUnversionedFile("/repo", ".gitignore", "/repo/.gitignore", 80)
        )

        val model = PreCheckDialog.UnversionedTableModel()
        model.setFiles(files)
        assertEquals(files.size, model.selectedPaths().size)

        val initialSummaries = model.getExtensionSummaries()
        assertEquals(
            listOf(
                ExtensionGroupSummary(".java", 3, 3),
                ExtensionGroupSummary(".log", 2, 2),
                ExtensionGroupSummary(".xml", 1, 1),
                ExtensionGroupSummary(UnversionedExtensionGrouper.NO_EXTENSION_LABEL, 2, 2)
            ),
            initialSummaries
        )
        assertEquals(".java (3)", UnversionedExtensionGrouper.formatCheckBoxText(initialSummaries[0]))

        // 取消勾选 .log，仅影响 .log 文件
        model.setSelectedByExtension(".log", false)
        assertEquals(
            setOf("src/A.java", "src/B.JAVA", "src/C.java", "pom.xml", "Dockerfile", ".gitignore"),
            model.selectedPaths().toSet()
        )
        val afterUncheckLog = model.getExtensionSummaries().first { it.extensionKey == ".log" }
        assertEquals(ExtensionGroupSummary(".log", 2, 0), afterUncheckLog)
        assertEquals(".log (2)", UnversionedExtensionGrouper.formatCheckBoxText(afterUncheckLog))

        // 手动取消单个 .java 文件，汇总应展示部分选中计数 (2/3)
        model.setValueAt(false, 0, 0)
        val partialJava = model.getExtensionSummaries().first { it.extensionKey == ".java" }
        assertEquals(ExtensionGroupSummary(".java", 3, 2), partialJava)
        assertEquals(".java (2/3)", UnversionedExtensionGrouper.formatCheckBoxText(partialJava))

        // 重新按 .java 勾选，恢复全选 3/3
        model.setSelectedByExtension(".java", true)
        val restoredJava = model.getExtensionSummaries().first { it.extensionKey == ".java" }
        assertEquals(ExtensionGroupSummary(".java", 3, 3), restoredJava)
        assertEquals(".java (3)", UnversionedExtensionGrouper.formatCheckBoxText(restoredJava))
    }

    @Test
    fun `PreCheckDialog formats last modified time and unselects test directory files cleanly`() {
        assertTrue(UnversionedExtensionGrouper.isInTestDirectory("src/test/java/FooTest.java"))
        assertTrue(UnversionedExtensionGrouper.isInTestDirectory("mod-a/src/test/resources/a.yml"))
        assertTrue(UnversionedExtensionGrouper.isInTestDirectory("test/Helper.kt"))
        assertTrue(UnversionedExtensionGrouper.isInTestDirectory("tests/Spec.kt"))
        assertTrue(UnversionedExtensionGrouper.isInTestDirectory("pkg\\Test\\Demo.java"))
        assertFalse(UnversionedExtensionGrouper.isInTestDirectory("src/main/java/TestService.java"))
        assertFalse(UnversionedExtensionGrouper.isInTestDirectory("src/main/java/contest/Foo.java"))
        assertFalse(UnversionedExtensionGrouper.isInTestDirectory("test.txt"))

        assertEquals("-", UnversionedExtensionGrouper.formatLastModified(0L))
        val sampleEpoch = Instant.parse("2026-11-24T09:15:30Z").toEpochMilli()
        assertEquals(
            "2026-11-24 09:15:30",
            UnversionedExtensionGrouper.formatLastModified(sampleEpoch, ZoneId.of("UTC"))
        )

        val files = listOf(
            VcsUnversionedFile("/repo", "src/main/java/App.java", "/nonexistent/App.java", 2048, sampleEpoch),
            VcsUnversionedFile("/repo", "src/test/java/AppTest.java", "/nonexistent/AppTest.java", 512, sampleEpoch),
            VcsUnversionedFile("/repo", "mod-a/src/tests/Spec.kt", "/nonexistent/Spec.kt", 1024, 0L)
        )
        val model = PreCheckDialog.UnversionedTableModel()
        model.setFiles(files)

        assertEquals(5, model.columnCount)
        assertEquals("加入", model.getColumnName(0))
        assertEquals("文件名", model.getColumnName(1))
        assertEquals("完整相对路径", model.getColumnName(2))
        assertEquals("末次更新时间", model.getColumnName(3))
        assertEquals("文件大小", model.getColumnName(4))

        assertEquals(
            UnversionedExtensionGrouper.formatLastModified(sampleEpoch),
            model.getValueAt(0, 3)
        )
        assertEquals("-", model.getValueAt(2, 3))
        assertEquals("2.0 KB", model.getValueAt(0, 4))

        assertEquals(2, model.countTotalTestDirectoryFiles())
        assertEquals(2, model.countSelectedTestDirectoryFiles())

        val uncheckedCount = model.unselectTestDirectoryFiles()
        assertEquals(2, uncheckedCount)
        assertEquals(0, model.countSelectedTestDirectoryFiles())
        assertEquals(listOf("src/main/java/App.java"), model.selectedPaths())
        val javaSummary = model.getExtensionSummaries().first { it.extensionKey == ".java" }
        assertEquals(ExtensionGroupSummary(".java", 2, 1), javaSummary)
    }

    @Test
    fun `IdeaCommitChangesExtractor maps change types, relativizes paths, and builds unversioned and fallback diffs`(
        @TempDir tempDir: Path
    ) {
        assertEquals(VcsFileStatus.ADDED, IdeaCommitChangesExtractor.mapChangeType(Change.Type.NEW, isRenamed = false))
        assertEquals(VcsFileStatus.DELETED, IdeaCommitChangesExtractor.mapChangeType(Change.Type.DELETED, isRenamed = false))
        assertEquals(VcsFileStatus.MODIFIED, IdeaCommitChangesExtractor.mapChangeType(Change.Type.MODIFICATION, isRenamed = false))
        assertEquals(VcsFileStatus.RENAMED, IdeaCommitChangesExtractor.mapChangeType(Change.Type.MOVED, isRenamed = true))
        assertEquals(VcsFileStatus.MOVED, IdeaCommitChangesExtractor.mapChangeType(Change.Type.MOVED, isRenamed = false))

        val subFile = tempDir.resolve("src/main/kotlin/Demo.kt")
        assertEquals("src/main/kotlin/Demo.kt", IdeaCommitChangesExtractor.relativizePath(tempDir, subFile))

        Files.createDirectories(subFile.parent)
        Files.writeString(subFile, "package demo\n\nfun hello() = \"world\"\n", StandardCharsets.UTF_8)
        val unversionedDiff = IdeaCommitChangesExtractor.buildAddedFileDiffPreview("src/main/kotlin/Demo.kt", subFile)
        assertTrue(unversionedDiff.contains("+++ b/src/main/kotlin/Demo.kt"))
        assertTrue(unversionedDiff.contains("+fun hello() = \"world\""))

        val cappedFile = tempDir.resolve("large.txt")
        Files.writeString(cappedFile, (1..10).joinToString("\n") { "line-$it" }, StandardCharsets.UTF_8)
        val cappedDiff = IdeaCommitChangesExtractor.buildAddedFileDiffPreview("large.txt", cappedFile, maxLines = 3)
        assertTrue(cappedDiff.contains("+line-1"))
        assertFalse(cappedDiff.contains("+line-5"))
        assertTrue(cappedDiff.contains("preview truncated"))

        val modFallback = IdeaCommitChangesExtractor.buildFallbackTextDiff(
            relativePath = "src/A.kt",
            status = VcsFileStatus.MODIFIED,
            beforeContent = "val a = 1\n",
            afterContent = "val a = 2\n"
        )
        assertTrue(modFallback.contains("-val a = 1"))
        assertTrue(modFallback.contains("+val a = 2"))

        val delFallback = IdeaCommitChangesExtractor.buildFallbackTextDiff(
            relativePath = "src/Old.kt",
            status = VcsFileStatus.DELETED,
            beforeContent = "class Old\n",
            afterContent = null
        )
        assertTrue(delFallback.contains("+++ /dev/null"))
        assertTrue(delFallback.contains("-class Old"))
    }

    private fun parseXmlResource(cl: ClassLoader, path: String): Document {
        val stream = cl.getResourceAsStream(path) ?: error("Missing resource: $path")
        return stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
    }

    private fun firstTagText(doc: Document, tag: String): String =
        doc.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()

    private fun elementsByTag(doc: Document, tag: String): List<Element> {
        val nodes = doc.getElementsByTagName(tag)
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private fun sampleEnv(type: VcsType = VcsType.GIT): VcsEnvironmentInfo = VcsEnvironmentInfo(
        vcsType = type,
        rootPath = "/repo",
        repositoryUrl = "https://example.local/repo",
        branchOrRevision = if (type == VcsType.GIT) "main" else "r100",
        clientPath = if (type == VcsType.GIT) "git" else "svn",
        clientVersion = "2.48.1",
        clientAvailable = true
    )

    private class FakeGatewayClient : AiGatewayClient {
        override fun chatCompletion(
            profile: AiProfile,
            apiKey: String?,
            systemPrompt: String,
            userPrompt: String,
            cancellation: CancellationHandle
        ): String = "{}"

        override fun testConnection(
            profile: AiProfile,
            apiKey: String?,
            cancellation: CancellationHandle
        ): ConnectionTestResult = ConnectionTestResult(true, 12L, "OK")
    }

    private class FakeConflictAiResolver : ConflictAiResolver {
        val invokedPaths = mutableListOf<String>()
        val lastHintByPath = mutableMapOf<String, String?>()
        val responses = mutableMapOf<String, AiConflictResult>()

        override fun resolve(
            conflictFile: VcsConflictFile,
            threeWay: ThreeWayContent,
            userHint: String?,
            profile: AiProfile,
            apiKey: String?,
            cancellation: CancellationHandle
        ): AiConflictResult {
            invokedPaths.add(conflictFile.relativePath)
            lastHintByPath[conflictFile.relativePath] = userHint
            return responses[conflictFile.relativePath]
                ?: AiConflictResult(
                    relativePath = conflictFile.relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = "No mock response"
                )
        }
    }

    private class FakeVcsService : VcsService {
        data class CommitCall(val rootPath: String, val paths: List<String>, val message: String)
        data class AppliedChoice(
            val relativePath: String,
            val choice: ConflictChoice,
            val customContent: String?
        )

        val updateCalls = mutableListOf<String>()
        val commitCalls = mutableListOf<CommitCall>()
        val failingMessages = mutableSetOf<String>()
        var nextUpdateResult = VcsUpdateResult(true, false, "up-to-date")

        var conflicts: List<VcsConflictFile> = emptyList()
        val threeWayMap = mutableMapOf<String, ThreeWayContent>()
        val appliedChoices = mutableListOf<AppliedChoice>()

        override fun detectRootPaths(scopePaths: List<String>): Map<String, VcsType> =
            mapOf("/repo" to VcsType.GIT)

        override fun getEnvironmentInfo(scopePath: String): VcsEnvironmentInfo =
            VcsEnvironmentInfo(VcsType.GIT, "/repo", "url", "main", "git", "2.48.1", true)

        override fun listUnversionedFiles(rootPath: String, scopePaths: List<String>): List<VcsUnversionedFile> =
            emptyList()

        override fun addUnversionedFiles(rootPath: String, relativePaths: List<String>): Int = relativePaths.size

        override fun listChangedFiles(rootPath: String, scopePaths: List<String>): List<VcsChangedFile> =
            emptyList()

        override fun updateBeforeCommit(rootPath: String): VcsUpdateResult {
            updateCalls.add(rootPath)
            return nextUpdateResult
        }

        override fun commitFiles(rootPath: String, relativePaths: List<String>, commitMessage: String): VcsCommitResult {
            commitCalls.add(CommitCall(rootPath, relativePaths.toList(), commitMessage))
            return if (commitMessage in failingMessages) {
                VcsCommitResult(success = false, errorMessage = "Simulated failure for: $commitMessage")
            } else {
                VcsCommitResult(success = true, revisionOrHash = "rev-${commitCalls.size}", summary = "ok")
            }
        }

        override fun listConflicts(rootPath: String, scopePaths: List<String>): List<VcsConflictFile> = conflicts

        override fun loadThreeWayContent(rootPath: String, conflictFile: VcsConflictFile): ThreeWayContent =
            threeWayMap[conflictFile.relativePath]
                ?: ThreeWayContent(conflictFile.relativePath, "base", "ours", "theirs", "working")

        override fun applyConflictChoice(
            rootPath: String,
            conflictFile: VcsConflictFile,
            choice: ConflictChoice,
            customContent: String?
        ) {
            appliedChoices.add(AppliedChoice(conflictFile.relativePath, choice, customContent))
        }
    }
}
