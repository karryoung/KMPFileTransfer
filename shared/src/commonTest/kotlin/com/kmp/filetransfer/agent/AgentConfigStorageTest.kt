package com.kmp.filetransfer.agent

import com.kmp.filetransfer.SecretStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class InMemorySecretStore : SecretStore {
    val data = mutableMapOf<String, String>()
    var failReads = false
    var failWrites = false

    override fun read(key: String): String? {
        if (failReads) error("read boom")
        return data[key]
    }

    override fun write(key: String, value: String) {
        if (failWrites) error("write boom")
        data[key] = value
    }

    override fun clear(key: String) {
        data.remove(key)
    }
}

class AgentConfigStorageTest {

    private fun config(
        baseUrl: String = "https://api.deepseek.com/v1",
        model: String = "deepseek-chat",
        apiKey: String = "sk-test-123",
    ) = AgentConfig(baseUrl, model, apiKey)

    @Test
    fun saveThenLoad_roundTrips() {
        val store = InMemorySecretStore()
        val storage = AgentConfigStorage(store)
        val cfg = config()

        assertTrue(storage.save(cfg))
        assertEquals(cfg, storage.load())
    }

    @Test
    fun save_overwritesPrevious() {
        val storage = AgentConfigStorage(InMemorySecretStore())
        storage.save(config(apiKey = "old"))
        val updated = config(model = "qwen-plus", apiKey = "new")
        storage.save(updated)

        assertEquals(updated, storage.load())
    }

    @Test
    fun load_whenEmpty_returnsNull() {
        assertNull(AgentConfigStorage(InMemorySecretStore()).load())
    }

    @Test
    fun load_whenCorruptData_returnsNull() {
        val store = InMemorySecretStore()
        val storage = AgentConfigStorage(store)
        storage.save(config())
        store.data.keys.forEach { store.data[it] = "{not-json" }

        assertNull(storage.load())
    }

    @Test
    fun save_whenStoreThrows_returnsFalse() {
        val store = InMemorySecretStore().apply { failWrites = true }
        assertFalse(AgentConfigStorage(store).save(config()))
    }

    @Test
    fun load_whenStoreThrows_returnsNull() {
        val store = InMemorySecretStore().apply { failReads = true }
        assertNull(AgentConfigStorage(store).load())
    }

    @Test
    fun clear_removesPersistedConfig() {
        val storage = AgentConfigStorage(InMemorySecretStore())
        storage.save(config())
        assertTrue(storage.clear())
        assertNull(storage.load())
    }

    @Test
    fun profiles_roundTripAndClear() {
        val store = InMemorySecretStore()
        val storage = AgentConfigStorage(store)
        val profiles = listOf(
            ProviderProfile("p1", "https://a.test/v1", "m1", "key-1", lastValidatedAt = 10, lastUsedAt = 20),
            ProviderProfile("p2", "https://a.test/v1", "m1", "key-2", lastValidatedAt = 30, lastUsedAt = 40),
        )
        assertTrue(storage.saveProfiles(profiles))
        assertEquals(profiles, AgentConfigStorage(store).loadProfiles())

        storage.save(config())
        assertTrue(storage.clear())
        assertTrue(storage.loadProfiles().isEmpty())
    }

    @Test
    fun loadProfiles_migratesLegacySingleConfig() {
        val store = InMemorySecretStore()
        val storage = AgentConfigStorage(store)
        storage.save(config(model = "legacy-model", apiKey = "legacy-key"))

        val profiles = storage.loadProfiles()
        assertEquals(1, profiles.size)
        assertEquals("legacy-model", profiles[0].model)
        assertEquals("legacy-key", profiles[0].apiKey)
        assertEquals(config().baseUrl, profiles[0].baseUrl)
        // 迁移结果已落盘：新实例直接读新 key，不再重复迁移
        assertEquals(profiles, AgentConfigStorage(store).loadProfiles())
    }

    @Test
    fun loadProfiles_whenEmptyOrCorrupt_returnsEmptyOrMigratesLegacy() {
        val empty = AgentConfigStorage(InMemorySecretStore())
        assertTrue(empty.loadProfiles().isEmpty())

        val store = InMemorySecretStore()
        val storage = AgentConfigStorage(store)
        storage.save(config())
        store.data["agent.provider.configs.v1"] = "{broken"
        // 新 key 损坏时回退旧配置迁移
        val migrated = storage.loadProfiles()
        assertEquals(1, migrated.size)
        assertEquals("deepseek-chat", migrated[0].model)

        val store2 = InMemorySecretStore().apply { data["agent.provider.configs.v1"] = "{broken" }
        assertTrue(AgentConfigStorage(store2).loadProfiles().isEmpty())
    }

    @Test
    fun saveProfiles_whenStoreThrows_returnsFalse() {
        val store = InMemorySecretStore().apply { failWrites = true }
        assertFalse(AgentConfigStorage(store).saveProfiles(emptyList()))
    }
}