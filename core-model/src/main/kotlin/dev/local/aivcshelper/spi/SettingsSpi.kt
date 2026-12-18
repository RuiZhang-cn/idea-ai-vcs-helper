package dev.local.aivcshelper.spi

import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.PluginSettingsSnapshot
import dev.local.aivcshelper.model.SensitiveFinding
import dev.local.aivcshelper.model.VcsChangedFile

interface SecretStore {
    fun getApiKey(profileId: String): String?
    fun saveApiKey(profileId: String, apiKey: String?)
    fun deleteApiKey(profileId: String)
}

interface SettingsRepository {
    fun getSnapshot(): PluginSettingsSnapshot
    fun saveSnapshot(snapshot: PluginSettingsSnapshot)
    fun getProfile(profileId: String): AiProfile?
    fun resolveProfileForSplit(): AiProfile?
    fun resolveProfileForConflict(): AiProfile?
    fun getApiKey(profileId: String): String?
    fun saveApiKey(profileId: String, apiKey: String?)
    fun deleteProfile(profileId: String)
}

data class SensitiveScanResult(
    val findings: List<SensitiveFinding>,
    val redactedFiles: List<VcsChangedFile>
)

interface SensitiveDataScanner {
    fun scanAndRedact(files: List<VcsChangedFile>): SensitiveScanResult
}
