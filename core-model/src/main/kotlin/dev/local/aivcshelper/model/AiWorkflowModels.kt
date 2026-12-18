package dev.local.aivcshelper.model

enum class GroupCommitStatus { PENDING, RUNNING, SUCCESS, FAILED }

data class SplitCommitGroup(
    val id: String,
    val orderIndex: Int,
    val title: String,
    val commitMessage: String,
    val rationale: String = "",
    val filePaths: List<String>,
    val selectedFilePaths: Set<String> = filePaths.toSet(),
    val status: GroupCommitStatus = GroupCommitStatus.PENDING,
    val lastError: String? = null,
    val revisionOrHash: String? = null
) {
    init {
        require(orderIndex >= 0) { "orderIndex must be >= 0" }
    }
}

data class SplitCommitPlan(
    val rootPath: String,
    val vcsType: VcsType,
    val groups: List<SplitCommitGroup>,
    val warnings: List<String> = emptyList()
)

enum class ConflictResolutionStatus { RESOLVED, UNCERTAIN, CANNOT_RESOLVE }

data class AiConflictResult(
    val relativePath: String,
    val status: ConflictResolutionStatus,
    val reason: String,
    val confidence: Double = 0.0,
    val mergedContent: String? = null,
    val suggestedOptions: List<String> = emptyList()
) {
    init {
        require(confidence in 0.0..1.0) { "confidence must be in 0.0..1.0" }
    }
}

data class ConnectionTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String
) {
    init {
        require(latencyMs >= 0L) { "latencyMs must be >= 0" }
    }
}
