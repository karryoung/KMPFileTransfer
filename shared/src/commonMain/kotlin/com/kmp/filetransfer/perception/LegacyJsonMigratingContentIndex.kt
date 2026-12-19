package com.kmp.filetransfer.perception

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * 旧 JSON 索引 → SQLite 索引的一次性迁移包装器。
 *
 * 第一次访问时：若目标数据库为空且旧 `content_index.json` 存在，则反序列化旧记录并批量写入，
 * 成功后通过 [markMigrated] 将旧文件归档（重命名 `.bak`）。旧记录里的标签/OCR/正文原样迁移，
 * 不会触发重新识别。数据库已有数据或旧文件损坏时不阻塞 Agent，保持数据库可用。
 */
class LegacyJsonMigratingContentIndex(
    private val delegate: ContentIndex,
    private val legacyPath: String,
    private val readLegacyText: suspend (String) -> String?,
    private val markMigrated: suspend (String) -> Unit,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : ContentIndex {

    private val mutex = Mutex()
    private var migrated = false

    private suspend fun ensureMigrated() {
        if (migrated) return
        mutex.withLock {
            if (migrated) return@withLock
            try {
                if (delegate.load().isEmpty()) {
                    val raw = readLegacyText(legacyPath)?.takeIf { it.isNotBlank() }
                    if (raw != null) {
                        val legacy = runCatching { json.decodeFromString<List<IndexedItem>>(raw) }.getOrNull()
                        if (legacy != null) {
                            if (legacy.isNotEmpty()) delegate.upsert(legacy)
                            runCatching { markMigrated(legacyPath) }
                        }
                    }
                }
            } finally {
                migrated = true
            }
        }
    }

    override suspend fun load(): List<IndexedItem> {
        ensureMigrated()
        return delegate.load()
    }

    override suspend fun upsert(items: List<IndexedItem>) {
        ensureMigrated()
        delegate.upsert(items)
    }

    override suspend fun remove(paths: Set<String>) {
        ensureMigrated()
        delegate.remove(paths)
    }

    override suspend fun clear() {
        ensureMigrated()
        delegate.clear()
    }
}
