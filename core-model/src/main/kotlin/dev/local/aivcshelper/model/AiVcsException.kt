package dev.local.aivcshelper.model

enum class AiVcsErrorCode {
    VCS_NOT_FOUND,
    VCS_COMMAND_FAILED,
    VCS_UPDATE_CONFLICT,
    VCS_COMMIT_FAILED,
    AI_CONFIG_MISSING,
    AI_NETWORK_ERROR,
    AI_AUTH_ERROR,
    AI_RATE_LIMITED,
    AI_BAD_RESPONSE,
    VALIDATION_ERROR,
    CANCELLED
}

class AiVcsException(
    val code: AiVcsErrorCode,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
