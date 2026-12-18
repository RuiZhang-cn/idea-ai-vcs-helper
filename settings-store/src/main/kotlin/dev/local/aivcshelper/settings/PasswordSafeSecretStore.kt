package dev.local.aivcshelper.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import dev.local.aivcshelper.spi.SecretStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe in-memory [SecretStore] for unit tests running without an IntelliJ Application container.
 */
class InMemorySecretStore : SecretStore {
    private val secrets = ConcurrentHashMap<String, String>()

    override fun getApiKey(profileId: String): String? {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return null
        return secrets[normalizedId]
    }

    override fun saveApiKey(profileId: String, apiKey: String?) {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return
        val normalizedKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedKey == null) {
            secrets.remove(normalizedId)
        } else {
            secrets[normalizedId] = normalizedKey
        }
    }

    override fun deleteApiKey(profileId: String) {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return
        secrets.remove(normalizedId)
    }

    fun clear() {
        secrets.clear()
    }

    fun size(): Int = secrets.size
}

/**
 * Stores per-profile API keys using IDEA's native [PasswordSafe] under service name [SERVICE_NAME].
 * When running outside an IDEA container, delegates to [fallback] if provided.
 */
class PasswordSafeSecretStore(
    private val fallback: SecretStore? = InMemorySecretStore(),
    private val passwordSafeProvider: () -> PasswordSafe? = { resolveIdeaPasswordSafe() }
) : SecretStore {

    override fun getApiKey(profileId: String): String? {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return null
        val ps = passwordSafeProvider()
        if (ps != null) {
            return ps.getPassword(createCredentialAttributes(normalizedId))?.takeIf { it.isNotBlank() }
        }
        val fb = fallback ?: throw IllegalStateException("IDEA PasswordSafe is unavailable outside IntelliJ Platform")
        return fb.getApiKey(normalizedId)
    }

    override fun saveApiKey(profileId: String, apiKey: String?) {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return
        val ps = passwordSafeProvider()
        if (ps != null) {
            val attrs = createCredentialAttributes(normalizedId)
            val normalizedKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
            if (normalizedKey == null) {
                ps.set(attrs, null)
            } else {
                ps.set(attrs, Credentials(normalizedId, normalizedKey))
            }
            return
        }
        val fb = fallback ?: throw IllegalStateException("IDEA PasswordSafe is unavailable outside IntelliJ Platform")
        fb.saveApiKey(normalizedId, apiKey)
    }

    override fun deleteApiKey(profileId: String) {
        val normalizedId = profileId.trim()
        if (normalizedId.isEmpty()) return
        val ps = passwordSafeProvider()
        if (ps != null) {
            ps.set(createCredentialAttributes(normalizedId), null)
            return
        }
        val fb = fallback ?: throw IllegalStateException("IDEA PasswordSafe is unavailable outside IntelliJ Platform")
        fb.deleteApiKey(normalizedId)
    }

    companion object {
        const val SERVICE_NAME: String = "dev.local.aivcshelper.apikey"

        fun createCredentialAttributes(profileId: String): CredentialAttributes {
            val normalizedId = profileId.trim()
            require(normalizedId.isNotEmpty()) { "profileId must not be blank" }
            // Include profileId in serviceName via generateServiceName so OS keychains keep profiles isolated.
            return CredentialAttributes(
                serviceName = generateServiceName(SERVICE_NAME, normalizedId),
                userName = normalizedId
            )
        }

        private fun resolveIdeaPasswordSafe(): PasswordSafe? {
            ApplicationManager.getApplication() ?: return null
            return PasswordSafe.instance
        }
    }
}
