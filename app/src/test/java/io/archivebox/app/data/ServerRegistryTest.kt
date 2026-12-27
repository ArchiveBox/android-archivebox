package io.archivebox.app.data

import org.junit.Assert.*
import org.junit.Test

class ServerRegistryTest {
    @Test fun addressesSurviveSwitchingNetworksAsOneServer() {
        val wifi = "http://10.0.2.16:5797/"
        val other = "http://[fec0::d1b2:999e:fc84:d3d1]:5797/"
        val saved = ServerConfiguration(name = "ArchiveBox", server = wifi, token = "", addresses = listOf(other))
        val switched = saved.copy(server = other, addresses = listOf(wifi))
        val stored = ServerRegistry().upsert(saved).upsert(switched).toJson()
        val restored = ServerRegistry.fromJson(stored)
        assertEquals(listOf(switched), restored.servers)
        assertEquals(listOf(other, wifi), restored.active_server?.endpoints)
        assertEquals("10.0.2.16:5797", switched.displayName)
        assertEquals(saved.displayName, switched.displayName)
    }

    @Test fun browsingSelectionDoesNotChangeSubmissionDefaults() {
        val home = ServerConfiguration(name = "Home", server = "https://home.example", token = "home-key", persona = "Personal")
        val work = ServerConfiguration(name = "Work", server = "https://work.example", token = "work-key", persona = "Work")
        val registry = ServerRegistry().upsert(home).upsert(work).copy(active_server_id = work.id)
        registry.validate()
        assertEquals(work, registry.active_server)
        assertEquals(listOf(home), registry.default_servers)
        assertEquals(home, registry.remove(work.id).active_server)
        assertEquals(emptyList<ServerConfiguration>(), registry.remove(home.id).default_servers)
    }

    @Test fun updatingCredentialsPreservesIdentityAndOtherProfiles() {
        val home = ServerConfiguration(name = "Home", server = "https://home.example", token = "old", persona = "Personal")
        val work = ServerConfiguration(name = "Work", server = "https://work.example", token = "work", persona = "Work")
        val updated = home.copy(name = "Home", token = "new", persona = "Other")
        val registry = ServerRegistry().upsert(home).upsert(work).upsert(updated)
        assertEquals(2, registry.servers.size)
        assertEquals(listOf(updated), registry.default_servers)
        assertEquals(work, registry.servers.find { it.id == work.id })
        assertThrows(IllegalArgumentException::class.java) { registry.copy(default_server_ids = listOf("missing")).validate() }
        assertThrows(IllegalArgumentException::class.java) { registry.copy(schema_version = 2).validate() }
    }
}
