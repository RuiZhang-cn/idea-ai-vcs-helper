package dev.local.aivcshelper.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiRoutingSettings
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.ProxyMode

/**
 * Persists non-sensitive AI VCS Helper settings in `ai-vcs-helper.xml`.
 * API keys are intentionally excluded from this state and stored in [PasswordSafeSecretStore].
 */
@Service(Service.Level.APP)
@State(
    name = "AiVcsHelperSettings",
    storages = [Storage("ai-vcs-helper.xml")]
)
class AiVcsSettingsState : PersistentStateComponent<AiVcsSettingsState.State> {

    data class ProfileState(
        var id: String = "",
        var name: String = "",
        var baseUrl: String = "",
        var model: String = "",
        var customHeaders: MutableMap<String, String> = linkedMapOf(),
        var timeoutSeconds: Int = 60,
        var proxyMode: String = ProxyMode.DIRECT.name,
        var customProxyHost: String = "",
        var customProxyPort: Int = 8080,
        var allowSelfSignedSsl: Boolean = false
    ) {
        fun deepCopy(): ProfileState = copy(
            customHeaders = LinkedHashMap(customHeaders)
        )
    }

    data class RoutingState(
        var splitCommitProfileId: String = "",
        var conflictResolveProfileId: String = ""
    ) {
        fun deepCopy(): RoutingState = copy()
    }

    data class ConventionState(
        var style: String = CommitStyle.CONVENTIONAL_COMMITS.name,
        var language: String = CommitLanguage.ZH_CN.name,
        var ticketPrefixTemplate: String = "",
        var customPrompt: String = ""
    ) {
        fun deepCopy(): ConventionState = copy()
    }

    data class State(
        var profiles: MutableList<ProfileState> = mutableListOf(),
        var routing: RoutingState = RoutingState(),
        var convention: ConventionState = ConventionState(),
        var enableSensitiveScan: Boolean = true,
        var defaultUpdateBeforeCommit: Boolean = true
    ) {
        fun deepCopy(): State = State(
            profiles = profiles.mapTo(mutableListOf()) { it.deepCopy() },
            routing = routing.deepCopy(),
            convention = convention.deepCopy(),
            enableSensitiveScan = enableSensitiveScan,
            defaultUpdateBeforeCommit = defaultUpdateBeforeCommit
        )
    }

    private var currentState: State = State()

    @Synchronized
    override fun getState(): State = currentState

    @Synchronized
    override fun loadState(state: State) {
        XmlSerializerUtil.copyBean(state.deepCopy(), currentState)
    }

    @Synchronized
    fun toSnapshot(): PluginSettingsSnapshot {
        val snapshotProfiles = currentState.profiles.map { profile ->
            AiProfile(
                id = profile.id,
                name = profile.name,
                baseUrl = profile.baseUrl,
                model = profile.model,
                customHeaders = LinkedHashMap(profile.customHeaders),
                timeoutSeconds = if (profile.timeoutSeconds > 0) profile.timeoutSeconds else 60,
                proxyMode = ProxyMode.entries.firstOrNull { it.name == profile.proxyMode } ?: ProxyMode.DIRECT,
                customProxyHost = profile.customProxyHost,
                customProxyPort = if (profile.customProxyPort in 0..65535) profile.customProxyPort else 8080,
                allowSelfSignedSsl = profile.allowSelfSignedSsl
            )
        }
        val snapshotRouting = AiRoutingSettings(
            splitCommitProfileId = currentState.routing.splitCommitProfileId,
            conflictResolveProfileId = currentState.routing.conflictResolveProfileId
        )
        val snapshotConvention = CommitConventionSettings(
            style = CommitStyle.entries.firstOrNull { it.name == currentState.convention.style }
                ?: CommitStyle.CONVENTIONAL_COMMITS,
            language = CommitLanguage.entries.firstOrNull { it.name == currentState.convention.language }
                ?: CommitLanguage.ZH_CN,
            ticketPrefixTemplate = currentState.convention.ticketPrefixTemplate,
            customPrompt = currentState.convention.customPrompt
        )
        return PluginSettingsSnapshot(
            profiles = snapshotProfiles,
            routing = snapshotRouting,
            convention = snapshotConvention,
            enableSensitiveScan = currentState.enableSensitiveScan,
            defaultUpdateBeforeCommit = currentState.defaultUpdateBeforeCommit
        )
    }

    @Synchronized
    fun applySnapshot(snapshot: PluginSettingsSnapshot) {
        val nextState = State(
            profiles = snapshot.profiles.mapTo(mutableListOf()) { profile ->
                ProfileState(
                    id = profile.id,
                    name = profile.name,
                    baseUrl = profile.baseUrl,
                    model = profile.model,
                    customHeaders = LinkedHashMap(profile.customHeaders),
                    timeoutSeconds = profile.timeoutSeconds,
                    proxyMode = profile.proxyMode.name,
                    customProxyHost = profile.customProxyHost,
                    customProxyPort = profile.customProxyPort,
                    allowSelfSignedSsl = profile.allowSelfSignedSsl
                )
            },
            routing = RoutingState(
                splitCommitProfileId = snapshot.routing.splitCommitProfileId,
                conflictResolveProfileId = snapshot.routing.conflictResolveProfileId
            ),
            convention = ConventionState(
                style = snapshot.convention.style.name,
                language = snapshot.convention.language.name,
                ticketPrefixTemplate = snapshot.convention.ticketPrefixTemplate,
                customPrompt = snapshot.convention.customPrompt
            ),
            enableSensitiveScan = snapshot.enableSensitiveScan,
            defaultUpdateBeforeCommit = snapshot.defaultUpdateBeforeCommit
        )
        loadState(nextState)
    }

    companion object {
        fun getInstance(): AiVcsSettingsState {
            val app = ApplicationManager.getApplication()
            return app?.getService(AiVcsSettingsState::class.java) ?: AiVcsSettingsState()
        }
    }
}
