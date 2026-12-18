package dev.local.aivcshelper.model

enum class ProxyMode { DIRECT, FOLLOW_IDE, CUSTOM_HTTP }

enum class CommitStyle { CONVENTIONAL_COMMITS, SIMPLE_CHINESE, CUSTOM }

enum class CommitLanguage { ZH_CN, EN_US }

data class AiProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
    val customHeaders: Map<String, String> = emptyMap(),
    val timeoutSeconds: Int = 60,
    val proxyMode: ProxyMode = ProxyMode.DIRECT,
    val customProxyHost: String = "",
    val customProxyPort: Int = 8080,
    val allowSelfSignedSsl: Boolean = false
) {
    init {
        require(timeoutSeconds > 0) { "timeoutSeconds must be > 0" }
        require(customProxyPort in 0..65535) { "customProxyPort must be in 0..65535" }
    }
}

data class AiRoutingSettings(
    val splitCommitProfileId: String = "",
    val conflictResolveProfileId: String = ""
)

data class CommitConventionSettings(
    val style: CommitStyle = CommitStyle.CONVENTIONAL_COMMITS,
    val language: CommitLanguage = CommitLanguage.ZH_CN,
    val ticketPrefixTemplate: String = "",
    val customPrompt: String = ""
)

data class PluginSettingsSnapshot(
    val profiles: List<AiProfile> = emptyList(),
    val routing: AiRoutingSettings = AiRoutingSettings(),
    val convention: CommitConventionSettings = CommitConventionSettings(),
    val enableSensitiveScan: Boolean = true,
    val defaultUpdateBeforeCommit: Boolean = true
)

data class SensitiveFinding(
    val filePath: String,
    val ruleName: String,
    val maskedSnippet: String,
    val lineNumber: Int
) {
    init {
        require(lineNumber >= 0) { "lineNumber must be >= 0" }
    }
}
