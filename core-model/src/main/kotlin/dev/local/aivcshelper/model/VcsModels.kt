package dev.local.aivcshelper.model

enum class VcsType { GIT, SVN, UNKNOWN }

enum class VcsFileStatus { ADDED, MODIFIED, DELETED, RENAMED, MOVED, UNVERSIONED, CONFLICTED }

enum class VcsConflictType { TEXT, BINARY, TREE }

enum class ConflictChoice { USE_OURS, USE_THEIRS, CUSTOM_CONTENT }

data class VcsEnvironmentInfo(
    val vcsType: VcsType,
    val rootPath: String,
    val repositoryUrl: String,
    val branchOrRevision: String,
    val clientPath: String,
    val clientVersion: String,
    val clientAvailable: Boolean,
    val errorMessage: String? = null
)

data class VcsChangedFile(
    val rootPath: String,
    val relativePath: String,
    val absolutePath: String,
    val status: VcsFileStatus,
    val oldRelativePath: String? = null,
    val diffText: String = "",
    val isBinary: Boolean = false
)

data class VcsUnversionedFile(
    val rootPath: String,
    val relativePath: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val lastModifiedEpochMillis: Long = 0L
) {
    init {
        require(sizeBytes >= 0L) { "sizeBytes must be >= 0" }
        require(lastModifiedEpochMillis >= 0L) { "lastModifiedEpochMillis must be >= 0" }
    }
}

data class VcsConflictFile(
    val rootPath: String,
    val relativePath: String,
    val absolutePath: String,
    val conflictType: VcsConflictType,
    val description: String = ""
)

data class ThreeWayContent(
    val relativePath: String,
    val baseContent: String?,
    val oursContent: String?,
    val theirsContent: String?,
    val workingContent: String?,
    val charsetName: String = "UTF-8"
) {
    init {
        require(charsetName.isNotBlank()) { "charsetName must not be blank" }
    }
}

data class VcsUpdateResult(
    val success: Boolean,
    val updated: Boolean,
    val summary: String,
    val hasConflicts: Boolean = false,
    val conflictedFiles: List<String> = emptyList(),
    val errorMessage: String? = null
)

data class VcsCommitResult(
    val success: Boolean,
    val revisionOrHash: String? = null,
    val summary: String = "",
    val errorMessage: String? = null
)
