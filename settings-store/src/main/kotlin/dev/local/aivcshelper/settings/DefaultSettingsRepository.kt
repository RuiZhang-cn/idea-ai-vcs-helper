package dev.local.aivcshelper.settings

import com.intellij.serviceContainer.NonInjectable
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiRoutingSettings
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.ProxyMode
import dev.local.aivcshelper.spi.SecretStore
import dev.local.aivcshelper.spi.SettingsRepository
import java.util.UUID

enum class AiProfileTemplate(val idPrefix: String) {
    OPENAI("openai"),
    DEEPSEEK("deepseek"),
    OLLAMA("ollama"),
    CUSTOM_INTRANET("intranet")
}

/**
 * Coordinates [AiVcsSettingsState] XML persistence and [SecretStore] API key storage.
 */
class DefaultSettingsRepository @NonInjectable constructor(
    private val settingsState: AiVcsSettingsState,
    private val secretStore: SecretStore
) : SettingsRepository {

    /**
     * Required by IntelliJ Platform `<applicationService>` registration.
     */
    constructor() : this(
        settingsState = AiVcsSettingsState.getInstance(),
        secretStore = PasswordSafeSecretStore()
    )

    @Synchronized
    override fun getSnapshot(): PluginSettingsSnapshot = settingsState.toSnapshot()

    @Synchronized
    override fun saveSnapshot(snapshot: PluginSettingsSnapshot) {
        val seenIds = HashSet<String>(snapshot.profiles.size)
        for (profile in snapshot.profiles) {
            require(profile.id.isNotBlank()) { "Profile id must not be blank" }
            require(seenIds.add(profile.id)) { "Duplicate profile id: ${profile.id}" }
        }
        val existingIds = settingsState.toSnapshot().profiles.mapTo(HashSet()) { it.id }
        val removedIds = existingIds - seenIds
        settingsState.applySnapshot(snapshot)
        for (removedId in removedIds) {
            secretStore.deleteApiKey(removedId)
        }
    }

    @Synchronized
    override fun getProfile(profileId: String): AiProfile? {
        if (profileId.isBlank()) return null
        return settingsState.toSnapshot().profiles.firstOrNull { it.id == profileId }
    }

    @Synchronized
    fun listProfiles(): List<AiProfile> = settingsState.toSnapshot().profiles

    @Synchronized
    fun saveProfile(profile: AiProfile): AiProfile {
        require(profile.id.isNotBlank()) { "Profile id must not be blank" }
        val snapshot = settingsState.toSnapshot()
        val updatedProfiles = snapshot.profiles.toMutableList()
        val existingIndex = updatedProfiles.indexOfFirst { it.id == profile.id }
        if (existingIndex >= 0) {
            updatedProfiles[existingIndex] = profile
        } else {
            updatedProfiles.add(profile)
        }
        settingsState.applySnapshot(snapshot.copy(profiles = updatedProfiles))
        return profile
    }

    @Synchronized
    fun saveProfile(profile: AiProfile, apiKey: String?): AiProfile {
        val saved = saveProfile(profile)
        secretStore.saveApiKey(saved.id, apiKey)
        return saved
    }

    @Synchronized
    fun addProfileFromTemplate(
        template: AiProfileTemplate,
        id: String = generateProfileId(template)
    ): AiProfile {
        val profile = createTemplateProfile(template, id)
        return saveProfile(profile)
    }

    @Synchronized
    fun updateRouting(routing: AiRoutingSettings) {
        val snapshot = settingsState.toSnapshot()
        settingsState.applySnapshot(snapshot.copy(routing = routing))
    }

    @Synchronized
    fun updateConvention(convention: CommitConventionSettings) {
        val snapshot = settingsState.toSnapshot()
        settingsState.applySnapshot(snapshot.copy(convention = convention))
    }

    @Synchronized
    override fun resolveProfileForSplit(): AiProfile? {
        val snapshot = settingsState.toSnapshot()
        return resolveProfile(snapshot, snapshot.routing.splitCommitProfileId)
    }

    @Synchronized
    override fun resolveProfileForConflict(): AiProfile? {
        val snapshot = settingsState.toSnapshot()
        return resolveProfile(snapshot, snapshot.routing.conflictResolveProfileId)
    }

    override fun getApiKey(profileId: String): String? = secretStore.getApiKey(profileId)

    override fun saveApiKey(profileId: String, apiKey: String?) {
        secretStore.saveApiKey(profileId, apiKey)
    }

    @Synchronized
    override fun deleteProfile(profileId: String) {
        if (profileId.isBlank()) return
        val snapshot = settingsState.toSnapshot()
        val remainingProfiles = snapshot.profiles.filterNot { it.id == profileId }
        val updatedRouting = snapshot.routing.copy(
            splitCommitProfileId = if (snapshot.routing.splitCommitProfileId == profileId) {
                ""
            } else {
                snapshot.routing.splitCommitProfileId
            },
            conflictResolveProfileId = if (snapshot.routing.conflictResolveProfileId == profileId) {
                ""
            } else {
                snapshot.routing.conflictResolveProfileId
            }
        )
        settingsState.applySnapshot(
            snapshot.copy(
                profiles = remainingProfiles,
                routing = updatedRouting
            )
        )
        secretStore.deleteApiKey(profileId)
    }

    private fun resolveProfile(snapshot: PluginSettingsSnapshot, configuredId: String): AiProfile? {
        if (configuredId.isNotBlank()) {
            val matched = snapshot.profiles.firstOrNull { it.id == configuredId && isUsableProfile(it) }
            if (matched != null) {
                return matched
            }
        }
        return snapshot.profiles.firstOrNull { isUsableProfile(it) }
    }

    companion object {
        fun generateProfileId(template: AiProfileTemplate): String =
            "${template.idPrefix}-${UUID.randomUUID().toString().take(8)}"

        fun isUsableProfile(profile: AiProfile): Boolean =
            profile.id.isNotBlank() && profile.baseUrl.isNotBlank() && profile.model.isNotBlank()

        fun createTemplateProfile(
            template: AiProfileTemplate,
            id: String = generateProfileId(template)
        ): AiProfile {
            require(id.isNotBlank()) { "Profile id must not be blank" }
            return when (template) {
                AiProfileTemplate.OPENAI -> AiProfile(
                    id = id,
                    name = "OpenAI",
                    baseUrl = "https://api.openai.com/v1",
                    model = "gpt-4.1-mini",
                    timeoutSeconds = 60,
                    proxyMode = ProxyMode.FOLLOW_IDE,
                    allowSelfSignedSsl = false
                )

                AiProfileTemplate.DEEPSEEK -> AiProfile(
                    id = id,
                    name = "DeepSeek",
                    baseUrl = "https://api.deepseek.com/v1",
                    model = "deepseek-chat",
                    timeoutSeconds = 60,
                    proxyMode = ProxyMode.FOLLOW_IDE,
                    allowSelfSignedSsl = false
                )

                AiProfileTemplate.OLLAMA -> AiProfile(
                    id = id,
                    name = "Ollama Local",
                    baseUrl = "http://127.0.0.1:11434/v1",
                    model = "qwen2.5-coder:14b",
                    timeoutSeconds = 120,
                    proxyMode = ProxyMode.DIRECT,
                    allowSelfSignedSsl = false
                )

                AiProfileTemplate.CUSTOM_INTRANET -> AiProfile(
                    id = id,
                    name = "Custom Intranet Gateway",
                    baseUrl = "http://localhost:8000/v1",
                    model = "default-model",
                    timeoutSeconds = 60,
                    proxyMode = ProxyMode.DIRECT,
                    allowSelfSignedSsl = false
                )
            }
        }

        fun createDefaultTemplates(): List<AiProfile> =
            AiProfileTemplate.entries.map { createTemplateProfile(it) }

        fun duplicateProfile(
            source: AiProfile,
            newId: String = "profile-${UUID.randomUUID().toString().take(8)}"
        ): AiProfile {
            require(newId.isNotBlank()) { "Profile id must not be blank" }
            return source.copy(
                id = newId,
                name = "${source.name} (Copy)",
                customHeaders = LinkedHashMap(source.customHeaders)
            )
        }
    }
}
