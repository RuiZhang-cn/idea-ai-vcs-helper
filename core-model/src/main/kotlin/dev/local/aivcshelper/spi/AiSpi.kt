package dev.local.aivcshelper.spi

import dev.local.aivcshelper.model.AiConflictResult
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.ConnectionTestResult
import dev.local.aivcshelper.model.SplitCommitPlan
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsType

interface CancellationHandle {
    fun isCancelled(): Boolean
    fun checkCancelled()
}

object NoopCancellationHandle : CancellationHandle {
    override fun isCancelled(): Boolean = false
    override fun checkCancelled() {}
}

interface IdeProxyResolver {
    fun resolveProxyForUrl(targetUrl: String): java.net.Proxy?
}

interface AiGatewayClient {
    fun chatCompletion(
        profile: AiProfile,
        apiKey: String?,
        systemPrompt: String,
        userPrompt: String,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): String

    fun testConnection(
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): ConnectionTestResult
}

interface SplitCommitPlanner {
    fun plan(
        rootPath: String,
        vcsType: VcsType,
        changes: List<VcsChangedFile>,
        convention: CommitConventionSettings,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): SplitCommitPlan
}

interface CommitMessageGenerator {
    fun generate(
        vcsType: VcsType,
        changes: List<VcsChangedFile>,
        convention: CommitConventionSettings,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): String
}

interface ConflictAiResolver {
    fun resolve(
        conflictFile: VcsConflictFile,
        threeWay: ThreeWayContent,
        userHint: String? = null,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle = NoopCancellationHandle
    ): AiConflictResult
}
