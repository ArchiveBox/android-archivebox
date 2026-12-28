package io.archivebox.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ArchiveRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("archivebox", Context.MODE_PRIVATE)
    val api = ArchiveApi()
    companion object { private val writeLock = Mutex() }
    private val _registry = MutableStateFlow(readRegistry())
    val registry = _registry.asStateFlow()
    private val preferencesChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "server_registry") _registry.value = readRegistry()
    }
    init { prefs.registerOnSharedPreferenceChangeListener(preferencesChanged) }
    private val _setupDismissed = MutableStateFlow(prefs.getBoolean("setupDismissed", false))
    val setupDismissed = _setupDismissed.asStateFlow()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("archivebox.connection", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("archivebox.connection", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun readRegistry(): ServerRegistry {
        val value = prefs.getString("server_registry", null) ?: return ServerRegistry()
        val data = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        val json = JSONObject(String(cipher.doFinal(data.copyOfRange(12, data.size)), Charsets.UTF_8))
        return ServerRegistry.fromJson(json)
    }

    private fun persistRegistry(registry: ServerRegistry) {
        val json = registry.toJson()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = Base64.encodeToString(cipher.iv + cipher.doFinal(json.toString().toByteArray()), Base64.NO_WRAP)
        check(prefs.edit().putString("server_registry", encrypted).commit()) { "Could not save server settings." }
        _registry.value = registry
    }

    // A QR code describes one destination. Keep it available offline and
    // never add unreviewed addresses to an existing set of credentials.
    suspend fun rememberServer(addresses: List<String>): ServerConfiguration = withContext(Dispatchers.IO) {
        val urls = addresses.map(::normalizeServer).distinct()
        require(urls.isNotEmpty()) { "Scan an ArchiveBox server QR code." }
        val previous = readRegistry().servers.firstOrNull { item -> item.endpoints.any { it in urls } }
        val additions = urls - previous?.endpoints.orEmpty().toSet()
        if (previous != null && additions.isEmpty() && (previous.token.isEmpty() || previous.collectionId?.length == 32)) {
            return@withContext previous
        }
        // Check new aliases outside the write lock. A QR code alone cannot
        // establish that a new address should receive a saved credential.
        var identity = previous?.collectionId?.takeIf { it.length == 32 }
        if (previous != null && previous.token.isNotEmpty()) {
            identity = identity ?: api.collectionId(previous.server)
            require(identity != null && additions.all { api.collectionId(it) == identity }) {
                "Could not confirm that the new addresses belong to this archive."
            }
        }
        writeLock.withLock {
            val registry = readRegistry()
            val existing = registry.servers.filter { item -> item.endpoints.any { it in urls } }
            require(existing.size <= 1 && existing.firstOrNull() == previous) { "These addresses match different saved servers." }
            val item = previous?.copy(collectionId = identity) ?: ServerConfiguration(name = urls.first(), server = urls.first(), token = "")
            val saved = item.copy(addresses = (item.endpoints + urls).distinct() - item.server)
            persistRegistry(registry.upsert(saved))
            dismissSetup()
            saved
        }
    }

    suspend fun saveConnection(connection: ServerConfiguration, select: Boolean = true) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val normalized = connection.copy(server = normalizeServer(connection.server), token = connection.token.trim())
            require(normalized.token.isNotEmpty()) { "Enter your API key." }
            val updated = readRegistry().upsert(normalized)
            persistRegistry(if (select) updated.copy(active_server_id = normalized.id, default_server_ids = listOf(normalized.id)) else updated)
            dismissSetup()
        }
    }

    suspend fun verifySavedConnection(saved: ServerConfiguration) {
        // A server update can add collection identity support. Check the
        // original address with the existing key before trusting aliases.
        if (saved.collectionId?.length == 32 || saved.endpoints.size == 1) return api.testToken(saved)
        val identity = api.collectionId(saved.server)
        api.testToken(saved)
        if (identity == null) return
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                val registry = readRegistry()
                if (saved in registry.servers) persistRegistry(registry.upsert(saved.copy(collectionId = identity)))
            }
        }
    }

    suspend fun replaceRejectedKey(expected: ServerConfiguration, token: String) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val current = readRegistry()
            check(current.active_server == expected) { "Your connection changed. Sign in to the selected server again." }
            require(token.isNotBlank()) { "Server did not return an API key." }
            // Preserve server selection, default destinations, and all unrelated settings.
            persistRegistry(current.upsert(expected.copy(token = token)))
        }
    }

    suspend fun selectConnection(id: String) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val current = readRegistry()
            val selected = requireNotNull(current.servers.firstOrNull { it.id == id }) { "This connection is no longer saved." }
            require(selected.token.isNotBlank()) { "Enter your API key." }
            persistRegistry(current.copy(active_server_id = id))
        }
    }

    suspend fun selectDefaultServer(server: ServerConfiguration) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            // A share changes the next share destination, not the server being browsed.
            val current = readRegistry()
            check(server in current.servers && server.token.isNotBlank()) { "The saved connection changed. Choose a server again." }
            persistRegistry(current.copy(default_server_ids = listOf(server.id)))
        }
    }

    suspend fun removeConnection(id: String) = withContext(Dispatchers.IO) {
        writeLock.withLock {
            persistRegistry(readRegistry().remove(id))
            prefs.edit().remove("tags.$id").apply()
        }
    }

    fun dismissSetup() {
        prefs.edit().putBoolean("setupDismissed", true).apply()
        _setupDismissed.value = true
    }

    suspend fun clearConnection() = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val current = readRegistry()
            current.active_server_id?.let { persistRegistry(current.remove(it)) }
        }
    }

    fun recentTags(server_id: String): List<String> {
        val json = JSONArray(prefs.getString("tags.$server_id", "[]"))
        return (0 until json.length()).map(json::getString)
    }

    fun rememberTags(server_id: String, tags: List<String>) {
        val recent = normalizeTags(tags.asReversed() + recentTags(server_id)).take(8)
        prefs.edit().putString("tags.$server_id", JSONArray(recent).toString()).apply()
    }
}
