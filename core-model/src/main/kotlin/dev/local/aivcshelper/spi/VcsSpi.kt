package dev.local.aivcshelper.spi

import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsCommitResult
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.model.VcsUnversionedFile
import dev.local.aivcshelper.model.VcsUpdateResult

data class CommandOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

interface VcsCommandExecutor {
    fun execute(
        workingDir: String,
        command: List<String>,
        timeoutSeconds: Int = 60,
        envOverrides: Map<String, String> = emptyMap()
    ): CommandOutput
}

interface IdeaVcsBridge {
    val supportedVcsType: VcsType
    fun detectEnvironment(projectBasePath: String, targetPath: String): VcsEnvironmentInfo?
    fun loadThreeWayContent(projectBasePath: String, conflictAbsolutePath: String): ThreeWayContent?
    fun markResolved(projectBasePath: String, resolvedAbsolutePath: String): Boolean
    fun isActivelyMapped(projectBasePath: String, targetPath: String): Boolean = false
}

interface VcsBackend {
    val vcsType: VcsType
    fun supportsRoot(path: String): Boolean
    fun getEnvironmentInfo(scopePath: String, bridge: IdeaVcsBridge? = null): VcsEnvironmentInfo
    fun listUnversionedFiles(rootPath: String, scopePaths: List<String>): List<VcsUnversionedFile>
    fun addUnversionedFiles(rootPath: String, relativePaths: List<String>, clientPathOverride: String? = null): Int
    fun listChangedFiles(rootPath: String, scopePaths: List<String>, clientPathOverride: String? = null): List<VcsChangedFile>
    fun updateBeforeCommit(rootPath: String, clientPathOverride: String? = null): VcsUpdateResult
    fun commitFiles(
        rootPath: String,
        relativePaths: List<String>,
        commitMessage: String,
        clientPathOverride: String? = null
    ): VcsCommitResult
    fun listConflicts(rootPath: String, scopePaths: List<String>, clientPathOverride: String? = null): List<VcsConflictFile>
    fun loadThreeWayContent(
        rootPath: String,
        conflictFile: VcsConflictFile,
        bridge: IdeaVcsBridge? = null,
        clientPathOverride: String? = null
    ): ThreeWayContent
    fun applyConflictChoice(
        rootPath: String,
        conflictFile: VcsConflictFile,
        choice: ConflictChoice,
        customContent: String? = null,
        bridge: IdeaVcsBridge? = null,
        clientPathOverride: String? = null
    )
}

interface VcsService {
    fun detectRootPaths(scopePaths: List<String>): Map<String, VcsType>
    fun detectEnvironments(scopePaths: List<String>): List<VcsEnvironmentInfo> {
        val seen = LinkedHashSet<Pair<String, VcsType>>()
        val environments = ArrayList<VcsEnvironmentInfo>()
        val roots = detectRootPaths(scopePaths)
        val candidates = if (roots.isNotEmpty()) roots.keys.toList() else scopePaths
        for (candidate in candidates) {
            if (candidate.isBlank()) continue
            val env = getEnvironmentInfo(candidate)
            if (env.vcsType == VcsType.UNKNOWN) continue
            val key = env.rootPath.trimEnd('/') to env.vcsType
            if (seen.add(key)) {
                environments.add(env)
            }
        }
        return environments
    }

    fun selectPreferredVcsType(rootPath: String, vcsType: VcsType) {}
    fun getPreferredVcsType(rootPath: String): VcsType? = null
    fun getEnvironmentInfo(scopePath: String): VcsEnvironmentInfo
    fun listUnversionedFiles(rootPath: String, scopePaths: List<String>): List<VcsUnversionedFile>
    fun listUnversionedFiles(
        rootPath: String,
        scopePaths: List<String>,
        vcsType: VcsType
    ): List<VcsUnversionedFile> {
        selectPreferredVcsType(rootPath, vcsType)
        return listUnversionedFiles(rootPath, scopePaths)
    }

    fun addUnversionedFiles(rootPath: String, relativePaths: List<String>): Int
    fun addUnversionedFiles(
        rootPath: String,
        relativePaths: List<String>,
        vcsType: VcsType
    ): Int {
        selectPreferredVcsType(rootPath, vcsType)
        return addUnversionedFiles(rootPath, relativePaths)
    }

    fun listChangedFiles(rootPath: String, scopePaths: List<String>): List<VcsChangedFile>
    fun updateBeforeCommit(rootPath: String): VcsUpdateResult
    fun commitFiles(rootPath: String, relativePaths: List<String>, commitMessage: String): VcsCommitResult
    fun listConflicts(rootPath: String, scopePaths: List<String>): List<VcsConflictFile>
    fun loadThreeWayContent(rootPath: String, conflictFile: VcsConflictFile): ThreeWayContent
    fun applyConflictChoice(
        rootPath: String,
        conflictFile: VcsConflictFile,
        choice: ConflictChoice,
        customContent: String? = null
    )
}
