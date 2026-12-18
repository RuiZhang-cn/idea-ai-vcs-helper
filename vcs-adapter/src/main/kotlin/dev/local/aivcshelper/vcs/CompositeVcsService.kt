package dev.local.aivcshelper.vcs

import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConflictChoice
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsCommitResult
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsEnvironmentInfo
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.model.VcsUnversionedFile
import dev.local.aivcshelper.model.VcsUpdateResult
import dev.local.aivcshelper.spi.IdeaVcsBridge
import dev.local.aivcshelper.spi.VcsBackend
import dev.local.aivcshelper.spi.VcsCommandExecutor
import dev.local.aivcshelper.spi.VcsService
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

class CompositeVcsService(
    private val backends: List<VcsBackend> = listOf(GitVcsAdapter(), SvnVcsAdapter()),
    private val bridgesProvider: () -> List<IdeaVcsBridge> = { emptyList() }
) : VcsService {

    constructor(
        executor: VcsCommandExecutor,
        bridges: List<IdeaVcsBridge> = emptyList()
    ) : this(
        backends = listOf(GitVcsAdapter(executor), SvnVcsAdapter(executor)),
        bridgesProvider = { bridges }
    )

    private val clientPathCache = ConcurrentHashMap<String, String>()
    private val preferredVcsByRoot = ConcurrentHashMap<String, VcsType>()

    private data class ResolvedBackend(
        val backend: VcsBackend,
        val rootPath: String,
        val scopePath: String,
        val bridge: IdeaVcsBridge?,
        val clientPathOverride: String?,
        val activelyMapped: Boolean
    )

    private data class RankedEnvironment(
        val env: VcsEnvironmentInfo,
        val activelyMapped: Boolean,
        val completeness: Int,
        val insertionOrder: Int
    )

    override fun detectRootPaths(scopePaths: List<String>): Map<String, VcsType> {
        val detected = LinkedHashMap<String, VcsType>()
        for (env in detectEnvironments(scopePaths)) {
            detected.putIfAbsent(env.rootPath, env.vcsType)
        }
        return detected
    }

    override fun detectEnvironments(scopePaths: List<String>): List<VcsEnvironmentInfo> {
        val rawCandidates = ArrayList<ResolvedBackend>()
        for (scopePath in scopePaths) {
            if (scopePath.isBlank()) continue
            val direct = collectCandidatesForPath(scopePath)
            rawCandidates.addAll(direct)

            val dir = runCatching { Paths.get(scopePath.trim()).toAbsolutePath().normalize() }.getOrNull()
            if (dir != null && Files.isDirectory(dir)) {
                val onlyDedicatedSubRepos = direct.isNotEmpty()
                runCatching {
                    Files.list(dir).use { children ->
                        children.forEach { child ->
                            val childName = child.fileName?.toString().orEmpty()
                            if (Files.isDirectory(child) &&
                                childName != ".git" &&
                                childName != ".svn" &&
                                !VcsPathUtils.isIgnoredDirectoryName(childName)
                            ) {
                                val hasDirectMarker = Files.exists(child.resolve(".git")) ||
                                    Files.isDirectory(child.resolve(".svn"))
                                if (!onlyDedicatedSubRepos || hasDirectMarker) {
                                    rawCandidates.addAll(collectCandidatesForPath(child.toString()))
                                }
                            }
                        }
                    }
                }
            }
        }

        val uniqueCandidates = LinkedHashMap<Pair<String, VcsType>, ResolvedBackend>()
        for (candidate in rawCandidates) {
            uniqueCandidates.putIfAbsent(candidate.rootPath to candidate.backend.vcsType, candidate)
        }

        val evaluated = LinkedHashMap<Pair<String, VcsType>, RankedEnvironment>()
        var orderCounter = 0
        for (candidate in uniqueCandidates.values) {
            val rawEnv = candidate.backend.getEnvironmentInfo(candidate.scopePath, candidate.bridge)
            if (rawEnv.vcsType == VcsType.UNKNOWN) continue

            val envRoot = rawEnv.rootPath.takeIf { it.isNotBlank() }
                ?.let { runCatching { VcsPathUtils.normalizeAbsolutePath(it) }.getOrNull() }
                ?: candidate.rootPath
            val env = if (envRoot != rawEnv.rootPath) rawEnv.copy(rootPath = envRoot) else rawEnv

            if (env.clientPath.isNotBlank()) {
                clientPathCache[cacheKey(envRoot, env.vcsType)] = env.clientPath
            }
            val activelyMapped = candidate.activelyMapped || (
                candidate.bridge?.let {
                    runCatching { it.isActivelyMapped(envRoot, candidate.scopePath) }.getOrDefault(false)
                } ?: false
                )
            evaluated.putIfAbsent(
                envRoot to env.vcsType,
                RankedEnvironment(
                    env = env,
                    activelyMapped = activelyMapped,
                    completeness = completenessScore(env),
                    insertionOrder = orderCounter++
                )
            )
        }

        val groupedByRoot = evaluated.values.groupBy { it.env.rootPath }
        val sortedGroups = groupedByRoot.entries.sortedWith(
            compareByDescending<Map.Entry<String, List<RankedEnvironment>>> { entry ->
                entry.value.any { it.activelyMapped }
            }.thenByDescending { entry ->
                entry.key.length
            }.thenByDescending { entry ->
                entry.value.maxOf { it.completeness }
            }.thenBy { entry ->
                entry.value.minOf { it.insertionOrder }
            }
        )

        val ordered = ArrayList<VcsEnvironmentInfo>(evaluated.size)
        for ((rootKey, items) in sortedGroups) {
            val preferredType = preferredVcsByRoot[rootKey]
            val sortedItems = items.sortedWith(
                compareByDescending<RankedEnvironment> { item ->
                    preferredType != null && item.env.vcsType == preferredType
                }.thenByDescending { item ->
                    item.activelyMapped
                }.thenByDescending { item ->
                    item.completeness
                }.thenBy { item ->
                    item.insertionOrder
                }
            )
            sortedItems.forEach { ordered.add(it.env) }
        }
        return ordered
    }

    override fun selectPreferredVcsType(rootPath: String, vcsType: VcsType) {
        if (rootPath.isBlank()) return
        val normRoot = runCatching { VcsPathUtils.normalizeAbsolutePath(rootPath) }.getOrNull() ?: return
        if (vcsType == VcsType.UNKNOWN) {
            preferredVcsByRoot.remove(normRoot)
        } else {
            preferredVcsByRoot[normRoot] = vcsType
        }
    }

    override fun getPreferredVcsType(rootPath: String): VcsType? {
        if (rootPath.isBlank()) return null
        val normRoot = runCatching { VcsPathUtils.normalizeAbsolutePath(rootPath) }.getOrNull() ?: return null
        return preferredVcsByRoot[normRoot]
    }

    override fun getEnvironmentInfo(scopePath: String): VcsEnvironmentInfo {
        val resolved = resolveBackendForPath(scopePath)
            ?: return VcsEnvironmentInfo(
                vcsType = VcsType.UNKNOWN,
                rootPath = runCatching { VcsPathUtils.normalizeAbsolutePath(scopePath) }.getOrDefault(scopePath),
                repositoryUrl = "",
                branchOrRevision = "",
                clientPath = "",
                clientVersion = "",
                clientAvailable = false,
                errorMessage = "路径未处于任何 Git 或 SVN 版本控制下: $scopePath"
            )
        val env = resolved.backend.getEnvironmentInfo(scopePath, resolved.bridge)
        if (env.clientPath.isNotBlank()) {
            clientPathCache[cacheKey(env.rootPath, env.vcsType)] = env.clientPath
        }
        return env
    }

    override fun listUnversionedFiles(rootPath: String, scopePaths: List<String>): List<VcsUnversionedFile> =
        delegateListUnversionedFiles(requireBackend(rootPath), scopePaths)

    override fun listUnversionedFiles(
        rootPath: String,
        scopePaths: List<String>,
        vcsType: VcsType
    ): List<VcsUnversionedFile> {
        val resolved = requireBackend(rootPath, explicitVcsType = vcsType)
        return delegateListUnversionedFiles(resolved, scopePaths)
    }

    override fun addUnversionedFiles(rootPath: String, relativePaths: List<String>): Int {
        val resolved = requireBackend(rootPath)
        return resolved.backend.addUnversionedFiles(resolved.rootPath, relativePaths, resolved.clientPathOverride)
    }

    override fun addUnversionedFiles(
        rootPath: String,
        relativePaths: List<String>,
        vcsType: VcsType
    ): Int {
        val resolved = requireBackend(rootPath, explicitVcsType = vcsType)
        return resolved.backend.addUnversionedFiles(resolved.rootPath, relativePaths, resolved.clientPathOverride)
    }

    override fun listChangedFiles(rootPath: String, scopePaths: List<String>): List<VcsChangedFile> {
        val resolved = requireBackend(rootPath)
        return resolved.backend.listChangedFiles(resolved.rootPath, scopePaths, resolved.clientPathOverride)
    }

    override fun updateBeforeCommit(rootPath: String): VcsUpdateResult {
        val resolved = requireBackend(rootPath)
        return resolved.backend.updateBeforeCommit(resolved.rootPath, resolved.clientPathOverride)
    }

    override fun commitFiles(
        rootPath: String,
        relativePaths: List<String>,
        commitMessage: String
    ): VcsCommitResult {
        val resolved = requireBackend(rootPath)
        return resolved.backend.commitFiles(
            resolved.rootPath,
            relativePaths,
            commitMessage,
            resolved.clientPathOverride
        )
    }

    override fun listConflicts(rootPath: String, scopePaths: List<String>): List<VcsConflictFile> {
        val resolved = requireBackend(rootPath)
        return resolved.backend.listConflicts(resolved.rootPath, scopePaths, resolved.clientPathOverride)
    }

    override fun loadThreeWayContent(rootPath: String, conflictFile: VcsConflictFile): ThreeWayContent {
        val resolved = requireBackend(rootPath)
        return resolved.backend.loadThreeWayContent(
            resolved.rootPath,
            conflictFile,
            resolved.bridge,
            resolved.clientPathOverride
        )
    }

    override fun applyConflictChoice(
        rootPath: String,
        conflictFile: VcsConflictFile,
        choice: ConflictChoice,
        customContent: String?
    ) {
        val resolved = requireBackend(rootPath)
        resolved.backend.applyConflictChoice(
            resolved.rootPath,
            conflictFile,
            choice,
            customContent,
            resolved.bridge,
            resolved.clientPathOverride
        )
    }

    private fun delegateListUnversionedFiles(
        resolved: ResolvedBackend,
        scopePaths: List<String>
    ): List<VcsUnversionedFile> {
        val override = resolved.clientPathOverride
        return when (val backend = resolved.backend) {
            is GitVcsAdapter -> backend.listUnversionedFiles(resolved.rootPath, scopePaths, override)
            is SvnVcsAdapter -> backend.listUnversionedFiles(resolved.rootPath, scopePaths, override)
            else -> backend.listUnversionedFiles(resolved.rootPath, scopePaths)
        }
    }

    private fun requireBackend(rootPath: String, explicitVcsType: VcsType? = null): ResolvedBackend =
        resolveBackendForPath(rootPath, explicitVcsType)
            ?: throw AiVcsException(AiVcsErrorCode.VCS_NOT_FOUND, "未找到对应的 VCS 适配器: $rootPath")

    private fun resolveBackendForPath(path: String, explicitVcsType: VcsType? = null): ResolvedBackend? {
        val candidates = collectCandidatesForPath(path)
        if (candidates.isEmpty()) {
            return null
        }

        if (explicitVcsType != null && explicitVcsType != VcsType.UNKNOWN) {
            return candidates
                .filter { it.backend.vcsType == explicitVcsType }
                .sortedWith(
                    compareByDescending<ResolvedBackend> { it.activelyMapped }
                        .thenByDescending { it.rootPath.length }
                )
                .firstOrNull()
        }

        if (candidates.size == 1) {
            return candidates.first()
        }

        val groupedByRoot = candidates.groupBy { it.rootPath }
        if (groupedByRoot.size == 1) {
            val singleRoot = groupedByRoot.keys.first()
            val preferredType = preferredVcsByRoot[singleRoot]
            if (preferredType != null) {
                val preferredCandidate = candidates.firstOrNull { it.backend.vcsType == preferredType }
                if (preferredCandidate != null) {
                    return preferredCandidate
                }
            }
        }

        data class ScoredCandidate(
            val candidate: ResolvedBackend,
            val preferredMatch: Boolean,
            val completeness: Int
        )

        val scoredByGroup = groupedByRoot.mapValues { (rootKey, groupCandidates) ->
            val preferredType = preferredVcsByRoot[rootKey]
            groupCandidates.map { candidate ->
                val score = if (preferredType != null && candidate.backend.vcsType == preferredType) {
                    Int.MAX_VALUE
                } else {
                    val env = candidate.backend.getEnvironmentInfo(candidate.scopePath, candidate.bridge)
                    if (env.clientPath.isNotBlank()) {
                        clientPathCache[cacheKey(rootKey, candidate.backend.vcsType)] = env.clientPath
                    }
                    completenessScore(env)
                }
                ScoredCandidate(
                    candidate = candidate,
                    preferredMatch = preferredType != null && candidate.backend.vcsType == preferredType,
                    completeness = score
                )
            }.sortedWith(
                compareByDescending<ScoredCandidate> { it.preferredMatch }
                    .thenByDescending { it.candidate.activelyMapped }
                    .thenByDescending { it.completeness }
            )
        }

        val bestGroup = scoredByGroup.entries.sortedWith(
            compareByDescending<Map.Entry<String, List<ScoredCandidate>>> { entry ->
                entry.value.any { it.preferredMatch }
            }.thenByDescending { entry ->
                entry.value.any { it.candidate.activelyMapped }
            }.thenByDescending { entry ->
                entry.key.length
            }.thenByDescending { entry ->
                entry.value.maxOf { it.completeness }
            }
        ).firstOrNull()

        return bestGroup?.value?.firstOrNull()?.candidate
    }

    private fun collectCandidatesForPath(path: String): List<ResolvedBackend> {
        val bridges = runCatching { bridgesProvider() }.getOrDefault(emptyList())
        val normPath = runCatching { VcsPathUtils.normalizeAbsolutePath(path) }.getOrNull() ?: return emptyList()

        val candidates = ArrayList<ResolvedBackend>()
        for (backend in backends) {
            if (!backend.supportsRoot(path)) {
                continue
            }
            val bridge = bridges.firstOrNull { it.supportedVcsType == backend.vcsType }
            val detectedRoot = when (backend) {
                is GitVcsAdapter -> backend.findRootPath(path)
                is SvnVcsAdapter -> backend.findRootPath(path)
                else -> null
            } ?: normPath
            val bridgeEnv = if (bridge != null) {
                runCatching { bridge.detectEnvironment(detectedRoot, path) }.getOrNull()
            } else {
                null
            }
            val finalRoot = bridgeEnv?.rootPath?.takeIf { it.isNotBlank() }
                ?.let { runCatching { VcsPathUtils.normalizeAbsolutePath(it) }.getOrNull() }
                ?: detectedRoot
            val key = cacheKey(finalRoot, backend.vcsType)
            val cachedOverride = bridgeEnv?.clientPath?.takeIf { it.isNotBlank() }
                ?.also { clientPathCache[key] = it }
                ?: clientPathCache[key]
            val activelyMapped = if (bridge != null) {
                runCatching { bridge.isActivelyMapped(finalRoot, path) }.getOrDefault(false)
            } else {
                false
            }
            candidates.add(
                ResolvedBackend(
                    backend = backend,
                    rootPath = finalRoot,
                    scopePath = normPath,
                    bridge = bridge,
                    clientPathOverride = cachedOverride,
                    activelyMapped = activelyMapped
                )
            )
        }

        if (candidates.isNotEmpty()) {
            return candidates
        }

        for (bridge in bridges) {
            val backend = backends.firstOrNull { it.vcsType == bridge.supportedVcsType } ?: continue
            val bridgeEnv = runCatching { bridge.detectEnvironment(normPath, path) }.getOrNull() ?: continue
            val finalRoot = bridgeEnv.rootPath.takeIf { it.isNotBlank() }
                ?.let { runCatching { VcsPathUtils.normalizeAbsolutePath(it) }.getOrNull() }
                ?: normPath
            val key = cacheKey(finalRoot, backend.vcsType)
            val override = bridgeEnv.clientPath.takeIf { it.isNotBlank() }
                ?.also { clientPathCache[key] = it }
                ?: clientPathCache[key]
            val activelyMapped = runCatching { bridge.isActivelyMapped(finalRoot, path) }.getOrDefault(false)
            candidates.add(
                ResolvedBackend(
                    backend = backend,
                    rootPath = finalRoot,
                    scopePath = normPath,
                    bridge = bridge,
                    clientPathOverride = override,
                    activelyMapped = activelyMapped
                )
            )
        }
        return candidates
    }

    private fun completenessScore(env: VcsEnvironmentInfo): Int =
        (if (env.clientAvailable) 4 else 0) +
            (if (env.repositoryUrl.isNotBlank()) 3 else 0) +
            (if (env.branchOrRevision.isNotBlank()) 2 else 0)

    private fun cacheKey(rootPath: String, vcsType: VcsType): String =
        "$rootPath::${vcsType.name}"
}
