package com.kmp.filetransfer.agent

import kotlinx.serialization.Serializable

/** 单组已保存的模型参数（apiKey 仅存于平台安全存储，UI 只展示脱敏后四位） */
@Serializable
data class ProviderProfile(
    val id: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    /** 最近一次验证通过的时间；仅「验证未通过但用户坚持保存」时为 0（或保留旧的验证时间） */
    val lastValidatedAt: Long = 0L,
    val lastUsedAt: Long = 0L,
)

/** 同一模型的分组键：baseUrl 去尾斜杠 + model。只有同组才会出现多组参数列表 */
fun profileGroupKey(baseUrl: String, model: String): String =
    "${baseUrl.trim().trimEnd('/')}|${model.trim()}"

/** 展示用脱敏：只保留末 4 位 */
fun maskApiKey(apiKey: String): String {
    val k = apiKey.trim()
    return if (k.length <= 4) "••••" else "••••${k.takeLast(4)}"
}

/**
 * 生成列表展示名：直接使用 model；同一批内 model 重复时依次追加 " (2)"、" (3)"…
 * 返回 id → 展示名。
 */
fun profileDisplayNames(profiles: List<ProviderProfile>): Map<String, String> {
    val counts = mutableMapOf<String, Int>()
    return profiles.associate { p ->
        val base = p.model.trim().ifEmpty { p.baseUrl.trim() }
        val n = (counts[base] ?: 0) + 1
        counts[base] = n
        p.id to if (n == 1) base else "$base ($n)"
    }
}

private const val MAX_PROVIDER_PROFILES = 20

/**
 * 将一组参数并入已保存列表：
 * - 同分组（baseUrl+model）且同 apiKey 视为同一条，更新 lastUsedAt /（通过验证时）lastValidatedAt，不新增重复项
 * - 同分组但不同 apiKey 作为新条目保留（同模型多组参数）
 * - 按 lastUsedAt 倒序，最多保留 [MAX_PROVIDER_PROFILES] 条
 */
fun upsertProfile(
    existing: List<ProviderProfile>,
    baseUrl: String,
    model: String,
    apiKey: String,
    validated: Boolean,
    now: Long,
    newId: String,
): List<ProviderProfile> {
    val b = baseUrl.trim()
    val m = model.trim()
    val k = apiKey.trim()
    val group = profileGroupKey(b, m)
    val index = existing.indexOfFirst { profileGroupKey(it.baseUrl, it.model) == group && it.apiKey == k }
    val merged = existing.toMutableList()
    val item = if (index >= 0) {
        val old = merged[index]
        old.copy(
            baseUrl = b,
            model = m,
            lastValidatedAt = when {
                validated -> now
                old.lastValidatedAt > 0L -> old.lastValidatedAt
                else -> 0L
            },
            lastUsedAt = now,
        )
    } else {
        ProviderProfile(
            id = newId,
            baseUrl = b,
            model = m,
            apiKey = k,
            lastValidatedAt = if (validated) now else 0L,
            lastUsedAt = now,
        )
    }
    if (index >= 0) merged[index] = item else merged += item
    return merged.sortedByDescending { it.lastUsedAt }.take(MAX_PROVIDER_PROFILES)
}

/**
 * 打开模型设置弹窗时用于回填的 profile：
 * - 当前生效配置对应的 profile 已通过验证 → 沿用当前生效配置；
 * - 否则优先回填「上次验证通过」的 profile（按 lastValidatedAt 倒序，其次 lastUsedAt）；
 * - 没有任何验证通过的记录时返回 null，由调用方回退到当前配置（兼容验证失败后仍要保存的场景）。
 */
fun pickInitialProfile(
    config: AgentConfig,
    profiles: List<ProviderProfile>,
): ProviderProfile? {
    val activeGroup = profileGroupKey(config.baseUrl, config.model)
    val active = profiles.firstOrNull {
        profileGroupKey(it.baseUrl, it.model) == activeGroup && it.apiKey == config.apiKey
    }
    if (active != null && active.lastValidatedAt > 0L) return active
    return profiles
        .filter { it.lastValidatedAt > 0L }
        .sortedWith(compareByDescending<ProviderProfile> { it.lastValidatedAt }.thenByDescending { it.lastUsedAt })
        .firstOrNull()
}
