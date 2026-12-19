package com.kmp.filetransfer.agent

import com.kmp.filetransfer.SecretStore
import com.kmp.filetransfer.currentTimeMillis
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 将 provider 配置序列化为 JSON 持久化到 [SecretStore]。
 *
 * - 当前生效配置：key `agent.provider.config`（load/save/clear，保持旧行为）
 * - 已保存的多组参数：key `agent.provider.configs.v1`（loadProfiles/saveProfiles）；
 *   首次读取时若只有旧配置，会自动迁移为第一条 profile
 *
 * 读写失败均静默降级（返回 null / false / 空列表），不让存储问题阻塞对话主流程。
 */
class AgentConfigStorage(private val store: SecretStore) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 读取上次保存的配置；无记录或数据损坏返回 null */
    fun load(): AgentConfig? {
        val raw = runCatching { store.read(KEY) }.getOrNull() ?: return null
        return runCatching {
            val p = json.decodeFromString(PersistedConfig.serializer(), raw)
            AgentConfig(baseUrl = p.baseUrl, model = p.model, apiKey = p.apiKey)
        }.getOrNull()
    }

    /** @return 是否成功写入 */
    fun save(config: AgentConfig): Boolean = runCatching {
        val payload = PersistedConfig(
            baseUrl = config.baseUrl,
            model = config.model,
            apiKey = config.apiKey,
        )
        store.write(KEY, json.encodeToString(PersistedConfig.serializer(), payload))
    }.isSuccess

    /** 读取已保存的多组参数（旧版单配置自动迁移为第一条）；损坏/无记录返回空列表 */
    fun loadProfiles(): List<ProviderProfile> {
        val raw = runCatching { store.read(PROFILE_KEY) }.getOrNull()
        if (raw != null) {
            val decoded = runCatching {
                json.decodeFromString(PersistedProfiles.serializer(), raw)
            }.getOrNull()
            if (decoded != null) return decoded.profiles
        }
        // 旧版单配置迁移（无记录或新 key 损坏时回退尝试；无旧配置则返回空）
        val legacy = load() ?: return emptyList()
        if (legacy.baseUrl.isBlank() && legacy.model.isBlank() && legacy.apiKey.isBlank()) return emptyList()
        val now = currentTimeMillis()
        val migrated = listOf(
            ProviderProfile(
                id = "legacy-$now",
                baseUrl = legacy.baseUrl,
                model = legacy.model,
                apiKey = legacy.apiKey,
                lastValidatedAt = 0L,
                lastUsedAt = now,
            )
        )
        saveProfiles(migrated)
        return migrated
    }

    /** @return 是否成功写入 */
    fun saveProfiles(profiles: List<ProviderProfile>): Boolean = runCatching {
        val payload = PersistedProfiles(version = PROFILES_VERSION, profiles = profiles)
        store.write(PROFILE_KEY, json.encodeToString(PersistedProfiles.serializer(), payload))
    }.isSuccess

    /** @return 是否成功清除（当前配置与已保存参数一并清除） */
    fun clear(): Boolean {
        val a = runCatching { store.clear(KEY) }.isSuccess
        val b = runCatching { store.clear(PROFILE_KEY) }.isSuccess
        return a && b
    }

    private companion object {
        const val KEY = "agent.provider.config"
        const val PROFILE_KEY = "agent.provider.configs.v1"
        const val PROFILES_VERSION = 1
    }
}

@Serializable
private data class PersistedConfig(
    val baseUrl: String,
    val model: String,
    val apiKey: String,
)

@Serializable
private data class PersistedProfiles(
    val version: Int = 1,
    val profiles: List<ProviderProfile> = emptyList(),
)
