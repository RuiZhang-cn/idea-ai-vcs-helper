package dev.local.aivcshelper.vcs

import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsFileStatus
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.CommandOutput
import dev.local.aivcshelper.spi.IdeaVcsBridge
import dev.local.aivcshelper.spi.VcsCommandExecutor
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class GitAndSvnAdapterIntegrationTest {

    private val executor = ProcessVcsCommandExecutor()
    private val gitAdapter = GitVcsAdapter(executor)
    private val svnAdapter = SvnVcsAdapter(executor)

    @Test
    fun `ProcessVcsCommandExecutor supports UTF-8 env overrides and timeout`(@TempDir tempDir: Path) {
        val gitExe = VcsPathUtils.findExecutable(listOf("git.exe", "git"))
        val out = executor.execute(
            workingDir = tempDir.toString(),
            command = listOf(gitExe, "--version"),
            timeoutSeconds = 15,
            envOverrides = mapOf("CUSTOM_TEST_VAR" to "中文_value")
        )
        assertEquals(0, out.exitCode)
        assertTrue(out.stdout.contains("git version"))

        // 验证注入环境变量生效与 UTF-8 输出
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val envCmd = if (isWin) {
            listOf("cmd", "/c", "echo %GIT_TERMINAL_PROMPT%,%LC_ALL%,%CUSTOM_FLAG%")
        } else {
            listOf("sh", "-c", "printf '%s,%s,%s' \"\$GIT_TERMINAL_PROMPT\" \"\$LC_ALL\" \"\$CUSTOM_FLAG\"")
        }
        val envOut = executor.execute(
            workingDir = tempDir.toString(),
            command = envCmd,
            timeoutSeconds = 15,
            envOverrides = mapOf("CUSTOM_FLAG" to "ok_42")
        )
        assertEquals(0, envOut.exitCode)
        assertEquals("0,C.UTF-8,ok_42", envOut.stdout.trim())

        // 验证超时控制
        val sleepCmd = if (isWin) {
            listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 5")
        } else {
            listOf("sh", "-c", "sleep 5")
        }
        val timeoutEx = assertThrows(AiVcsException::class.java) {
            executor.execute(tempDir.toString(), sleepCmd, timeoutSeconds = 1)
        }
        assertEquals(AiVcsErrorCode.VCS_COMMAND_FAILED, timeoutEx.code)
        assertTrue(timeoutEx.message.contains("超时"))

        // 验证无效可执行程序
        val missingEx = assertThrows(AiVcsException::class.java) {
            executor.execute(tempDir.toString(), listOf("definitely_missing_vcs_binary_xyz_123"))
        }
        assertEquals(AiVcsErrorCode.VCS_COMMAND_FAILED, missingEx.code)
    }

    @Test
    fun `GitVcsAdapter handles environment, filtering, file-level split commit, and updateBeforeCommit`(@TempDir tempDir: Path) {
        val bareRepo = tempDir.resolve("remote.git")
        val clone1 = tempDir.resolve("clone1")
        val clone2 = tempDir.resolve("clone2")
        initBareGitRepo(bareRepo)

        runGitRaw(tempDir, "clone", bareRepo.toString(), clone1.toString())
        configureLocalGitRepo(clone1)
        Files.writeString(clone1.resolve(".gitignore"), "*.ignored\nignored_dir/\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod1.txt"), "base-1\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod2.txt"), "base-2\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("rename_old.txt"), "rename content\n", StandardCharsets.UTF_8)
        runGitRaw(clone1, "add", ".")
        runGitRaw(clone1, "commit", "-m", "chore: initial baseline")
        val branchName = runGitRaw(clone1, "symbolic-ref", "--short", "HEAD").stdout.trim()
        runGitRaw(clone1, "push", "-u", "origin", branchName)

        // 准备第二克隆用于后续推送远端提交
        runGitRaw(tempDir, "clone", bareRepo.toString(), clone2.toString())
        configureLocalGitRepo(clone2)

        // 1. 环境检测（含中文子目录探测 & Bridge clientPath 优先）
        val subDir = Files.createDirectories(clone1.resolve("src/模块A"))
        val envInfo = gitAdapter.getEnvironmentInfo(subDir.toString())
        assertEquals(VcsType.GIT, envInfo.vcsType)
        assertEquals(VcsPathUtils.normalizeAbsolutePath(clone1.toString()), envInfo.rootPath)
        assertEquals(branchName, envInfo.branchOrRevision)
        assertTrue(envInfo.repositoryUrl.contains("remote.git"))
        assertTrue(envInfo.clientAvailable)
        assertTrue(envInfo.clientVersion.isNotBlank())

        val realGitPath = envInfo.clientPath
        val bridgeEnv = gitAdapter.getEnvironmentInfo(
            clone1.toString(),
            object : IdeaVcsBridge {
                override val supportedVcsType: VcsType = VcsType.GIT
                override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo =
                    VcsEnvironmentInfo(VcsType.GIT, projectBasePath, "bridge://repo", "bridge-branch", realGitPath, "0.0", true)
                override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent? = null
                override fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean = false
            }
        )
        assertEquals(realGitPath, bridgeEnv.clientPath)
        assertEquals(branchName, bridgeEnv.branchOrRevision)

        // 2. 未纳管文件列出与构建产物/.gitignore 过滤
        Files.writeString(clone1.resolve("secret.ignored"), "ignored", StandardCharsets.UTF_8)
        Files.createDirectories(clone1.resolve("target"))
        Files.writeString(clone1.resolve("target/App.class"), "bytecode", StandardCharsets.UTF_8)
        Files.createDirectories(clone1.resolve("build"))
        Files.writeString(clone1.resolve("build/out.txt"), "build output", StandardCharsets.UTF_8)
        Files.createDirectories(clone1.resolve("node_modules/pkg"))
        Files.writeString(clone1.resolve("node_modules/pkg/index.js"), "js", StandardCharsets.UTF_8)

        Files.writeString(clone1.resolve("added1.txt"), "group1 new file\n", StandardCharsets.UTF_8)
        Files.writeString(subDir.resolve("新增中文.txt"), "group2 chinese file\n", StandardCharsets.UTF_8)

        val unversioned = gitAdapter.listUnversionedFiles(clone1.toString(), emptyList())
        assertEquals(
            listOf("added1.txt", "src/模块A/新增中文.txt"),
            unversioned.map { it.relativePath }
        )
        assertTrue(unversioned.all { it.lastModifiedEpochMillis > 0L }, "Git unversioned files must report mtime")

        // 路径穿越拦截
        val traversalEx = assertThrows(AiVcsException::class.java) {
            gitAdapter.addUnversionedFiles(clone1.toString(), listOf("../outside.txt"))
        }
        assertEquals(AiVcsErrorCode.VALIDATION_ERROR, traversalEx.code)

        // 3. 加入未纳管文件并制造工作区修改与重命名
        val addedCount = gitAdapter.addUnversionedFiles(
            clone1.toString(),
            listOf("added1.txt", "src/模块A/新增中文.txt")
        )
        assertEquals(2, addedCount)
        assertTrue(gitAdapter.listUnversionedFiles(clone1.toString(), emptyList()).isEmpty())

        Files.writeString(clone1.resolve("mod1.txt"), "base-1\nupdated-1\n", StandardCharsets.UTF_8)
        Files.writeString(clone1.resolve("mod2.txt"), "base-2\nupdated-2\n", StandardCharsets.UTF_8)
        // 故意先将不属于第 1 组的 mod2.txt 也提前暂存，用于严格验证 git commit --only 不会顺带提交暂存区其他组文件
        runGitRaw(clone1, "add", "mod2.txt")
        runGitRaw(clone1, "mv", "rename_old.txt", "rename_new.txt")

        val changed = gitAdapter.listChangedFiles(clone1.toString(), emptyList())
        val byPath = changed.associateBy { it.relativePath }
        assertEquals(VcsFileStatus.ADDED, byPath["added1.txt"]?.status)
        assertEquals(VcsFileStatus.ADDED, byPath["src/模块A/新增中文.txt"]?.status)
        assertEquals(VcsFileStatus.MODIFIED, byPath["mod1.txt"]?.status)
        assertEquals(VcsFileStatus.MODIFIED, byPath["mod2.txt"]?.status)
        assertEquals(VcsFileStatus.RENAMED, byPath["rename_new.txt"]?.status)
        assertEquals("rename_old.txt", byPath["rename_new.txt"]?.oldRelativePath)
        assertTrue(byPath["added1.txt"]!!.diffText.contains("+group1 new file"))
        assertTrue(byPath["mod1.txt"]!!.diffText.contains("+updated-1"))

        // 4. 严格文件级拆分提交：第 1 组提交 [mod1.txt, added1.txt]
        val group1Res = gitAdapter.commitFiles(
            clone1.toString(),
            listOf("mod1.txt", "added1.txt"),
            "feat: commit group 1"
        )
        assertTrue(group1Res.success, group1Res.errorMessage ?: "")
        assertNotNull(group1Res.revisionOrHash)

        val headFiles1 = runGitRaw(clone1, "-c", "core.quotepath=false", "show", "--name-only", "--pretty=format:", "HEAD")
            .stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        assertEquals(setOf("mod1.txt", "added1.txt"), headFiles1)

        // 关键断言：第 2 组已暂存的新增文件、已暂存修改文件及重命名均未受影响
        val remainingAfterG1 = gitAdapter.listChangedFiles(clone1.toString(), emptyList()).map { it.relativePath }.toSet()
        assertEquals(setOf("mod2.txt", "rename_new.txt", "src/模块A/新增中文.txt"), remainingAfterG1)

        // 提交第 2 组
        val group2Res = gitAdapter.commitFiles(
            clone1.toString(),
            listOf("mod2.txt", "src/模块A/新增中文.txt", "rename_new.txt"),
            "feat: commit group 2 with 中文描述"
        )
        assertTrue(group2Res.success, group2Res.errorMessage ?: "")
        assertTrue(gitAdapter.listChangedFiles(clone1.toString(), emptyList()).isEmpty())

        // 5. 提交前更新（远端有新提交且本地有未提交改动 -> --rebase --autostash）
        Files.writeString(clone2.resolve("remote_new.txt"), "from remote\n", StandardCharsets.UTF_8)
        runGitRaw(clone2, "add", "remote_new.txt")
        runGitRaw(clone2, "commit", "-m", "feat: remote update")
        runGitRaw(clone2, "push", "origin", branchName)

        Files.writeString(clone1.resolve("mod1.txt"), "base-1\nupdated-1\nlocal-pending-change\n", StandardCharsets.UTF_8)
        val updateRes = gitAdapter.updateBeforeCommit(clone1.toString())
        assertTrue(updateRes.success, updateRes.errorMessage ?: "")
        assertTrue(updateRes.updated)
        assertFalse(updateRes.hasConflicts)
        assertTrue(Files.exists(clone1.resolve("remote_new.txt")))
        assertTrue(Files.readString(clone1.resolve("mod1.txt"), StandardCharsets.UTF_8).contains("local-pending-change"))

        // 6. 无上游分支时友好返回
        runGitRaw(clone1, "checkout", "-b", "feature/no-upstream")
        val noUpstreamRes = gitAdapter.updateBeforeCommit(clone1.toString())
        assertTrue(noUpstreamRes.success)
        assertFalse(noUpstreamRes.updated)
        assertFalse(noUpstreamRes.hasConflicts)
    }

    @Test
    fun `GitVcsAdapter detects TEXT, BINARY, and TREE conflicts and supports 3-way resolution`(@TempDir tempDir: Path) {
        val bareRepo = tempDir.resolve("remote.git")
        val clone1 = tempDir.resolve("clone1")
        val clone2 = tempDir.resolve("clone2")
        initBareGitRepo(bareRepo)

        runGitRaw(tempDir, "clone", bareRepo.toString(), clone1.toString())
        configureLocalGitRepo(clone1)
        Files.writeString(clone1.resolve("shared.txt"), "line1\nbase\nline3\n", StandardCharsets.UTF_8)
        Files.write(clone1.resolve("asset.bin"), byteArrayOf(0x01, 0x00, 0x02, 0x03))
        Files.writeString(clone1.resolve("tree_target.txt"), "tree base\n", StandardCharsets.UTF_8)
        runGitRaw(clone1, "add", ".")
        runGitRaw(clone1, "commit", "-m", "base commit")
        val branch = runGitRaw(clone1, "symbolic-ref", "--short", "HEAD").stdout.trim()
        runGitRaw(clone1, "push", "-u", "origin", branch)

        runGitRaw(tempDir, "clone", bareRepo.toString(), clone2.toString())
        configureLocalGitRepo(clone2)

        // 1. 文本冲突：clone2 推送修改，clone1 本地修改同行后 updateBeforeCommit
        Files.writeString(clone2.resolve("shared.txt"), "line1\ntheirs-edit\nline3\n", StandardCharsets.UTF_8)
        runGitRaw(clone2, "commit", "-am", "remote edit shared")
        runGitRaw(clone2, "push", "origin", branch)

        Files.writeString(clone1.resolve("shared.txt"), "line1\nours-edit\nline3\n", StandardCharsets.UTF_8)
        runGitRaw(clone1, "commit", "-am", "local edit shared")

        val updateConflict = gitAdapter.updateBeforeCommit(clone1.toString())
        assertFalse(updateConflict.success)
        assertTrue(updateConflict.hasConflicts)
        assertEquals(listOf("shared.txt"), updateConflict.conflictedFiles)

        val textConflicts = gitAdapter.listConflicts(clone1.toString(), emptyList())
        assertEquals(1, textConflicts.size)
        assertEquals(VcsConflictType.TEXT, textConflicts[0].conflictType)

        // rebase 场景下 :2: 是正在重放的远端基准 vs :3: 是本地提交，验证三方内容非空且包含期望版本
        val threeWay = gitAdapter.loadThreeWayContent(clone1.toString(), textConflicts[0])
        assertEquals("shared.txt", threeWay.relativePath)
        assertTrue(threeWay.baseContent!!.contains("base"))
        assertNotNull(threeWay.oursContent)
        assertNotNull(threeWay.theirsContent)
        assertTrue(
            setOf(threeWay.oursContent!!, threeWay.theirsContent!!).any { it.contains("ours-edit") } &&
                setOf(threeWay.oursContent!!, threeWay.theirsContent!!).any { it.contains("theirs-edit") }
        )
        assertTrue(threeWay.workingContent!!.contains("<<<<<<<"))

        gitAdapter.applyConflictChoice(
            clone1.toString(),
            textConflicts[0],
            ConflictChoice.CUSTOM_CONTENT,
            "line1\nmerged-both\nline3\n"
        )
        assertTrue(gitAdapter.listConflicts(clone1.toString(), emptyList()).isEmpty())
        assertEquals("line1\nmerged-both\nline3\n", Files.readString(clone1.resolve("shared.txt"), StandardCharsets.UTF_8))

        // 清理 rebase 状态，再构造普通双分支 merge 测试 TEXT USE_OURS / BINARY / TREE 及 IdeaVcsBridge 优先
        runGitRaw(clone1, "rebase", "--abort")
        runGitRaw(clone1, "reset", "--hard", "origin/$branch")

        runGitRaw(clone1, "checkout", "-b", "branch-theirs")
        Files.writeString(clone1.resolve("shared.txt"), "line1\nbranch-theirs\nline3\n", StandardCharsets.UTF_8)
        Files.write(clone1.resolve("asset.bin"), byteArrayOf(0x01, 0x00, 0x7F, 0x55))
        runGitRaw(clone1, "rm", "tree_target.txt")
        runGitRaw(clone1, "commit", "-am", "theirs changes")

        runGitRaw(clone1, "checkout", branch)
        Files.writeString(clone1.resolve("shared.txt"), "line1\nbranch-ours\nline3\n", StandardCharsets.UTF_8)
        Files.write(clone1.resolve("asset.bin"), byteArrayOf(0x01, 0x00, 0x11, 0x22))
        Files.writeString(clone1.resolve("tree_target.txt"), "ours modified deleted file\n", StandardCharsets.UTF_8)
        runGitRaw(clone1, "commit", "-am", "ours changes")

        val mergeOut = executor.execute(clone1.toString(), listOf(gitExe(), "merge", "branch-theirs"))
        assertTrue(mergeOut.exitCode != 0)

        val allConflicts = gitAdapter.listConflicts(clone1.toString(), emptyList()).associateBy { it.relativePath }
        assertEquals(VcsConflictType.TEXT, allConflicts["shared.txt"]?.conflictType)
        assertEquals(VcsConflictType.BINARY, allConflicts["asset.bin"]?.conflictType)
        assertEquals(VcsConflictType.TREE, allConflicts["tree_target.txt"]?.conflictType)

        // 验证普通 merge 下 :1:/:2:/:3: 与 Ours/Theirs 精准对应（此时共同祖先为 origin/$branch 上的 theirs-edit）
        val mergeThreeWay = gitAdapter.loadThreeWayContent(clone1.toString(), allConflicts.getValue("shared.txt"))
        assertEquals("line1\ntheirs-edit\nline3\n", mergeThreeWay.baseContent)
        assertEquals("line1\nbranch-ours\nline3\n", mergeThreeWay.oursContent)
        assertEquals("line1\nbranch-theirs\nline3\n", mergeThreeWay.theirsContent)

        // 测试 Binary USE_THEIRS 无损恢复
        gitAdapter.applyConflictChoice(clone1.toString(), allConflicts.getValue("asset.bin"), ConflictChoice.USE_THEIRS)
        assertArrayEquals(
            byteArrayOf(0x01, 0x00, 0x7F, 0x55),
            Files.readAllBytes(clone1.resolve("asset.bin"))
        )

        // 测试 IdeaVcsBridge 优先加载与 markResolved
        var bridgeMarked = false
        val bridge = object : IdeaVcsBridge {
            override val supportedVcsType: VcsType = VcsType.GIT
            override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo? = null
            override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent =
                ThreeWayContent("shared.txt", "b", "from-bridge-ours", "from-bridge-theirs", "w")
            override fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean {
                bridgeMarked = true
                return true
            }
        }
        val bridgedThreeWay = gitAdapter.loadThreeWayContent(clone1.toString(), allConflicts.getValue("shared.txt"), bridge)
        assertEquals("from-bridge-ours", bridgedThreeWay.oursContent)
        gitAdapter.applyConflictChoice(
            clone1.toString(),
            allConflicts.getValue("shared.txt"),
            ConflictChoice.USE_OURS,
            bridge = bridge
        )
        assertTrue(bridgeMarked)
        assertEquals("from-bridge-ours", Files.readString(clone1.resolve("shared.txt"), StandardCharsets.UTF_8))
    }

    @Test
    fun `SvnVcsAdapter handles environment, ignore filtering, targeted commits, conflicts and resolution`(@TempDir tempDir: Path) {
        val svnRepo = tempDir.resolve("svn-repo")
        val wc1 = tempDir.resolve("wc1")
        val wc2 = tempDir.resolve("wc2")

        val svnadminExe = VcsPathUtils.findExecutable(listOf("svnadmin.exe", "svnadmin"))
        val svnadminRes = executor.execute(tempDir.toString(), listOf(svnadminExe, "create", svnRepo.toString()))
        assertEquals(0, svnadminRes.exitCode, svnadminRes.stderr)

        val repoUri = svnRepo.toUri().toASCIIString().trimEnd('/')
        runSvnRaw(tempDir, "checkout", repoUri, wc1.toString())

        // 初始化基线提交 + svn:ignore + 二进制文件 + 树冲突目标文件
        Files.writeString(wc1.resolve("mod1.txt"), "svn base 1\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("mod2.txt"), "svn base 2\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("shared.txt"), "line1\nsvn-base\nline3\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("tree.txt"), "tree initial\n", StandardCharsets.UTF_8)
        Files.write(wc1.resolve("bin.dat"), byteArrayOf(0x00, 0x01, 0x02, 0x03))
        runSvnRaw(wc1, "add", "mod1.txt", "mod2.txt", "shared.txt", "tree.txt", "bin.dat")
        runSvnRaw(wc1, "propset", "svn:mime-type", "application/octet-stream", "bin.dat")
        runSvnRaw(wc1, "propset", "svn:ignore", "*.ignored", ".")
        runSvnRaw(wc1, "commit", "-m", "initial svn commit")
        runSvnRaw(wc1, "update")

        runSvnRaw(tempDir, "checkout", repoUri, wc2.toString())

        // 1. 环境检测
        val envInfo = svnAdapter.getEnvironmentInfo(wc1.toString())
        assertEquals(VcsType.SVN, envInfo.vcsType)
        assertEquals(VcsPathUtils.normalizeAbsolutePath(wc1.toString()), envInfo.rootPath)
        assertEquals(repoUri, envInfo.repositoryUrl.trimEnd('/'))
        assertTrue(envInfo.branchOrRevision.startsWith("r1"))
        assertTrue(envInfo.clientAvailable)
        assertTrue(envInfo.clientVersion.isNotBlank())

        // 2. 未纳管文件列表与过滤（忽略 *.ignored 与构建目录）
        Files.writeString(wc1.resolve("skip.ignored"), "ignored by svn:ignore", StandardCharsets.UTF_8)
        Files.createDirectories(wc1.resolve("build"))
        Files.writeString(wc1.resolve("build/Tmp.class"), "class", StandardCharsets.UTF_8)
        Files.createDirectories(wc1.resolve("sub"))
        Files.writeString(wc1.resolve("sub/group1.txt"), "svn group 1\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("sub/group2.txt"), "svn group 2\n", StandardCharsets.UTF_8)

        val unversioned = svnAdapter.listUnversionedFiles(wc1.toString(), emptyList())
        assertEquals(
            listOf("sub/group1.txt", "sub/group2.txt"),
            unversioned.map { it.relativePath }
        )
        assertTrue(unversioned.all { it.lastModifiedEpochMillis > 0L }, "SVN unversioned files must report mtime")

        // 3. 加入未纳管文件并精准分组提交
        val addedCount = svnAdapter.addUnversionedFiles(wc1.toString(), listOf("sub/group1.txt", "sub/group2.txt"))
        assertEquals(2, addedCount)
        assertTrue(svnAdapter.listUnversionedFiles(wc1.toString(), emptyList()).isEmpty())

        Files.writeString(wc1.resolve("mod1.txt"), "svn base 1\nsvn mod 1\n", StandardCharsets.UTF_8)
        Files.writeString(wc1.resolve("mod2.txt"), "svn base 2\nsvn mod 2\n", StandardCharsets.UTF_8)

        val changes = svnAdapter.listChangedFiles(wc1.toString(), emptyList()).associateBy { it.relativePath }
        assertEquals(VcsFileStatus.ADDED, changes["sub/group1.txt"]?.status)
        assertEquals(VcsFileStatus.ADDED, changes["sub/group2.txt"]?.status)
        assertEquals(VcsFileStatus.MODIFIED, changes["mod1.txt"]?.status)
        assertEquals(VcsFileStatus.MODIFIED, changes["mod2.txt"]?.status)
        assertTrue(changes.getValue("mod1.txt").diffText.contains("+svn mod 1"))

        val commitG1 = svnAdapter.commitFiles(wc1.toString(), listOf("sub/group1.txt", "mod1.txt"), "feat: svn group 1")
        assertTrue(commitG1.success, commitG1.errorMessage ?: "")
        assertEquals("r2", commitG1.revisionOrHash)

        // 验证第 2 组文件仍然在待提交列表中，未被误提交
        val remaining = svnAdapter.listChangedFiles(wc1.toString(), emptyList()).map { it.relativePath }.toSet()
        assertEquals(setOf("mod2.txt", "sub/group2.txt"), remaining)

        val commitG2 = svnAdapter.commitFiles(wc1.toString(), listOf("sub/group2.txt", "mod2.txt"), "feat: svn group 2")
        assertTrue(commitG2.success, commitG2.errorMessage ?: "")
        assertEquals("r3", commitG2.revisionOrHash)
        assertTrue(svnAdapter.listChangedFiles(wc1.toString(), emptyList()).isEmpty())

        // 4. SVN 双端冲突：文本冲突 + 二进制冲突 + 树冲突
        Files.writeString(wc2.resolve("shared.txt"), "line1\nsvn-theirs\nline3\n", StandardCharsets.UTF_8)
        Files.write(wc2.resolve("bin.dat"), byteArrayOf(0x00, 0x0A, 0x0B, 0x0C))
        runSvnRaw(wc2, "delete", "tree.txt")
        runSvnRaw(wc2, "commit", "-m", "wc2 concurrent edits")

        Files.writeString(wc1.resolve("shared.txt"), "line1\nsvn-ours\nline3\n", StandardCharsets.UTF_8)
        Files.write(wc1.resolve("bin.dat"), byteArrayOf(0x00, 0x22, 0x33, 0x44))
        Files.writeString(wc1.resolve("tree.txt"), "tree modified locally\n", StandardCharsets.UTF_8)

        val updateRes = svnAdapter.updateBeforeCommit(wc1.toString())
        assertFalse(updateRes.success)
        assertTrue(updateRes.hasConflicts)
        assertTrue(updateRes.conflictedFiles.containsAll(listOf("bin.dat", "shared.txt", "tree.txt")))

        val conflicts = svnAdapter.listConflicts(wc1.toString(), emptyList()).associateBy { it.relativePath }
        assertEquals(VcsConflictType.TEXT, conflicts["shared.txt"]?.conflictType)
        assertEquals(VcsConflictType.BINARY, conflicts["bin.dat"]?.conflictType)
        assertEquals(VcsConflictType.TREE, conflicts["tree.txt"]?.conflictType)

        // 读取三方内容验证 Base / Ours / Theirs
        val threeWay = svnAdapter.loadThreeWayContent(wc1.toString(), conflicts.getValue("shared.txt"))
        assertTrue(threeWay.baseContent!!.contains("svn-base"))
        assertTrue(threeWay.oursContent!!.contains("svn-ours"))
        assertTrue(threeWay.theirsContent!!.contains("svn-theirs"))
        assertTrue(threeWay.workingContent!!.contains("<<<<<<<"))

        // 解决文本冲突并验证可干净提交
        svnAdapter.applyConflictChoice(
            wc1.toString(),
            conflicts.getValue("shared.txt"),
            ConflictChoice.CUSTOM_CONTENT,
            "line1\nsvn-merged\nline3\n"
        )
        // 解决二进制冲突（保留 Ours）
        svnAdapter.applyConflictChoice(wc1.toString(), conflicts.getValue("bin.dat"), ConflictChoice.USE_OURS)
        assertArrayEquals(
            byteArrayOf(0x00, 0x22, 0x33, 0x44),
            Files.readAllBytes(wc1.resolve("bin.dat"))
        )
        // 解决树冲突标记后校验冲突列表清空且可提交文本改动
        runSvnRaw(wc1, "resolve", "--accept", "working", "--non-interactive", "tree.txt")
        assertTrue(svnAdapter.listConflicts(wc1.toString(), emptyList()).isEmpty())

        val afterResolveCommit = svnAdapter.commitFiles(wc1.toString(), listOf("shared.txt"), "fix: resolve shared conflict")
        assertTrue(afterResolveCommit.success, afterResolveCommit.errorMessage ?: "")
    }

    @Test
    fun `CompositeVcsService routes Git and SVN repositories accurately`(@TempDir tempDir: Path) {
        val gitDir = tempDir.resolve("git-mod")
        val svnRepo = tempDir.resolve("svn-repo")
        val svnDir = tempDir.resolve("svn-mod")
        val unknownDir = tempDir.resolve("plain-dir")
        Files.createDirectories(gitDir)
        Files.createDirectories(unknownDir)

        runGitRaw(gitDir, "init")
        configureLocalGitRepo(gitDir)
        Files.writeString(gitDir.resolve("a.txt"), "git", StandardCharsets.UTF_8)

        val svnadminExe = VcsPathUtils.findExecutable(listOf("svnadmin.exe", "svnadmin"))
        assertEquals(0, executor.execute(tempDir.toString(), listOf(svnadminExe, "create", svnRepo.toString())).exitCode)
        runSvnRaw(tempDir, "checkout", svnRepo.toUri().toASCIIString().trimEnd('/'), svnDir.toString())
        Files.writeString(svnDir.resolve("b.txt"), "svn", StandardCharsets.UTF_8)

        val service = CompositeVcsService(executor)

        // 从父目录和明确路径共同探测
        val roots = service.detectRootPaths(listOf(tempDir.toString(), gitDir.resolve("a.txt").toString()))
        assertEquals(VcsType.GIT, roots[VcsPathUtils.normalizeAbsolutePath(gitDir.toString())])
        assertEquals(VcsType.SVN, roots[VcsPathUtils.normalizeAbsolutePath(svnDir.toString())])

        assertEquals(VcsType.GIT, service.getEnvironmentInfo(gitDir.toString()).vcsType)
        assertEquals(VcsType.SVN, service.getEnvironmentInfo(svnDir.toString()).vcsType)
        assertEquals(VcsType.UNKNOWN, service.getEnvironmentInfo(unknownDir.toString()).vcsType)

        assertEquals(listOf("a.txt"), service.listUnversionedFiles(gitDir.toString(), emptyList()).map { it.relativePath })
        assertEquals(listOf("b.txt"), service.listUnversionedFiles(svnDir.toString(), emptyList()).map { it.relativePath })

        val notFoundEx = assertThrows(AiVcsException::class.java) {
            service.listChangedFiles(unknownDir.toString(), emptyList())
        }
        assertEquals(AiVcsErrorCode.VCS_NOT_FOUND, notFoundEx.code)
    }

    @Test
    fun `CompositeVcsService prioritizes valid SVN over empty local Git in dual-VCS directory and supports switching and IDEA mapping`(
        @TempDir tempDir: Path
    ) {
        val svnRepo = tempDir.resolve("dual-svn-repo")
        val dualDir = tempDir.resolve("dual-wc")
        val svnadminExe = VcsPathUtils.findExecutable(listOf("svnadmin.exe", "svnadmin"))
        assertEquals(0, executor.execute(tempDir.toString(), listOf(svnadminExe, "create", svnRepo.toString())).exitCode)

        val repoUri = svnRepo.toUri().toASCIIString().trimEnd('/')
        runSvnRaw(tempDir, "checkout", repoUri, dualDir.toString())
        Files.writeString(dualDir.resolve("base.txt"), "initial svn line\n", StandardCharsets.UTF_8)
        runSvnRaw(dualDir, "add", "base.txt")
        runSvnRaw(dualDir, "commit", "-m", "chore: initial svn baseline")
        runSvnRaw(dualDir, "update")

        // Initialize an empty local .git inside the same directory (no remote, no commit)
        runGitRaw(dualDir, "init")
        Files.writeString(dualDir.resolve("unversioned_test.txt"), "new file in dual dir\n", StandardCharsets.UTF_8)
        Files.writeString(dualDir.resolve("base.txt"), "initial svn line\nmodified in dual dir\n", StandardCharsets.UTF_8)

        val normDual = VcsPathUtils.normalizeAbsolutePath(dualDir.toString())
        val service = CompositeVcsService(executor)

        // 1. detectEnvironments returns both SVN and GIT, ranking valid SVN first
        val envs = service.detectEnvironments(listOf(dualDir.toString()))
        assertEquals(listOf(VcsType.SVN, VcsType.GIT), envs.map { it.vcsType })
        assertEquals(normDual, envs[0].rootPath)
        assertEquals(repoUri, envs[0].repositoryUrl.trimEnd('/'))
        assertTrue(envs[0].branchOrRevision.startsWith("r1"))
        assertEquals("", envs[1].repositoryUrl)
        assertTrue(envs[1].clientAvailable)
        assertEquals(VcsType.SVN, service.getEnvironmentInfo(dualDir.toString()).vcsType)
        assertEquals(VcsType.SVN, service.detectRootPaths(listOf(dualDir.toString()))[normDual])

        // 2. Default operations route to SVN and commit cleanly to r2
        assertEquals(
            listOf("unversioned_test.txt"),
            service.listUnversionedFiles(dualDir.toString(), emptyList()).map { it.relativePath }
        )
        assertEquals(1, service.addUnversionedFiles(dualDir.toString(), listOf("unversioned_test.txt")))
        assertEquals(
            setOf("base.txt", "unversioned_test.txt"),
            service.listChangedFiles(dualDir.toString(), emptyList()).map { it.relativePath }.toSet()
        )
        val svnCommit = service.commitFiles(
            dualDir.toString(),
            listOf("base.txt", "unversioned_test.txt"),
            "feat: commit via default svn"
        )
        assertTrue(svnCommit.success, svnCommit.errorMessage ?: "")
        assertEquals("r2", svnCommit.revisionOrHash)
        assertTrue(service.listChangedFiles(dualDir.toString(), emptyList()).isEmpty())

        // 3. Explicit vcsType overload does not clobber preference; selectPreferredVcsType switches to GIT
        Files.writeString(dualDir.resolve("extra_for_git.txt"), "git only unversioned\n", StandardCharsets.UTF_8)
        assertEquals(
            listOf("base.txt", "extra_for_git.txt", "unversioned_test.txt"),
            service.listUnversionedFiles(dualDir.toString(), emptyList(), VcsType.GIT).map { it.relativePath }
        )
        assertEquals(null, service.getPreferredVcsType(dualDir.toString()))

        service.selectPreferredVcsType(dualDir.toString(), VcsType.GIT)
        assertEquals(VcsType.GIT, service.getPreferredVcsType(dualDir.toString()))
        assertEquals(VcsType.GIT, service.getEnvironmentInfo(dualDir.toString()).vcsType)
        assertEquals(
            listOf(VcsType.GIT, VcsType.SVN),
            service.detectEnvironments(listOf(dualDir.toString())).map { it.vcsType }
        )
        assertEquals(
            listOf("base.txt", "extra_for_git.txt", "unversioned_test.txt"),
            service.listUnversionedFiles(dualDir.toString(), emptyList()).map { it.relativePath }
        )

        // Verify clientPathCache isolation per (rootPath, vcsType)
        val executedClients = mutableListOf<String>()
        val recordingExecutor = object : VcsCommandExecutor {
            override fun execute(
                workingDir: String,
                command: List<String>,
                timeoutSeconds: Int,
                envOverrides: Map<String, String>
            ): CommandOutput {
                val exe = command.first()
                val actualExe = when (exe) {
                    "marker-git" -> {
                        executedClients.add("marker-git")
                        gitExe()
                    }
                    "marker-svn" -> {
                        executedClients.add("marker-svn")
                        svnExe()
                    }
                    else -> exe
                }
                return executor.execute(workingDir, listOf(actualExe) + command.drop(1), timeoutSeconds, envOverrides)
            }
        }
        var gitMapped = true
        var svnMapped = false
        val gitBridge = object : IdeaVcsBridge {
            override val supportedVcsType: VcsType = VcsType.GIT
            override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo =
                VcsEnvironmentInfo(VcsType.GIT, normDual, "", "", "marker-git", "2.48", true)
            override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent? = null
            override fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean = false
            override fun isActivelyMapped(projectBasePath: String, targetPath: String): Boolean = gitMapped
        }
        val svnBridge = object : IdeaVcsBridge {
            override val supportedVcsType: VcsType = VcsType.SVN
            override fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo =
                VcsEnvironmentInfo(VcsType.SVN, normDual, repoUri, "r2", "marker-svn", "1.14", true)
            override fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent? = null
            override fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean = false
            override fun isActivelyMapped(projectBasePath: String, targetPath: String): Boolean = svnMapped
        }

        // 4. Bridge isActivelyMapped=true takes precedence over completeness score
        val bridgedService = CompositeVcsService(recordingExecutor, bridges = listOf(gitBridge, svnBridge))
        assertEquals(
            listOf(VcsType.GIT, VcsType.SVN),
            bridgedService.detectEnvironments(listOf(dualDir.toString())).map { it.vcsType }
        )

        // Verify both cached client paths remain isolated when querying each VCS explicitly
        executedClients.clear()
        assertEquals(
            listOf("extra_for_git.txt"),
            bridgedService.listUnversionedFiles(dualDir.toString(), emptyList(), VcsType.SVN).map { it.relativePath }
        )
        assertTrue(executedClients.all { it == "marker-svn" })

        executedClients.clear()
        assertEquals(
            listOf("base.txt", "extra_for_git.txt", "unversioned_test.txt"),
            bridgedService.listUnversionedFiles(dualDir.toString(), emptyList(), VcsType.GIT).map { it.relativePath }
        )
        assertTrue(executedClients.all { it == "marker-git" })

        gitMapped = false
        svnMapped = true
        assertEquals(
            listOf(VcsType.SVN, VcsType.GIT),
            bridgedService.detectEnvironments(listOf(dualDir.toString())).map { it.vcsType }
        )
    }

    private fun initBareGitRepo(bareDir: Path) {
        Files.createDirectories(bareDir)
        val out = executor.execute(bareDir.toString(), listOf(gitExe(), "init", "--bare"))
        assertEquals(0, out.exitCode, out.stderr)
    }

    private fun configureLocalGitRepo(repoDir: Path) {
        runGitRaw(repoDir, "config", "user.name", "Test User")
        runGitRaw(repoDir, "config", "user.email", "test@example.com")
        runGitRaw(repoDir, "config", "commit.gpgsign", "false")
        runGitRaw(repoDir, "config", "core.autocrlf", "false")
    }

    private fun runGitRaw(dir: Path, vararg args: String) =
        executor.execute(dir.toString(), listOf(gitExe()) + args.toList()).also {
            assertEquals(0, it.exitCode, "git ${args.joinToString(" ")} failed: ${it.stderr}\n${it.stdout}")
        }

    private fun runSvnRaw(dir: Path, vararg args: String) =
        executor.execute(dir.toString(), listOf(svnExe()) + args.toList()).also {
            assertEquals(0, it.exitCode, "svn ${args.joinToString(" ")} failed: ${it.stderr}\n${it.stdout}")
        }

    private fun gitExe(): String = VcsPathUtils.findExecutable(listOf("git.exe", "git"))
    private fun svnExe(): String = VcsPathUtils.findExecutable(listOf("svn.exe", "svn"))
}
