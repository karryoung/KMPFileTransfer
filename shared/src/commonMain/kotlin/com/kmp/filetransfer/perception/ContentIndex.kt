package com.kmp.filetransfer.perception

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 本地内容索引中的一条记录。
 *
 * @property path 文件绝对路径（索引主键）
 * @property mtime 文件时间戳（毫秒）：增量判定与 since 过滤使用；来源于 TransferFile.createdAt
 * @property kind "photo" | "document"
 * @property labels 图片标签（英文小写）；文档为空
 * @property ocrText 图内 OCR 文字（截断）
 * @property docText 文档正文（截断）
 * @property embedding 预留给 P-C 跨模态向量；P-B 恒为 null
 */
@Serializable
data class IndexedItem(
    val path: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val kind: String,
    val labels: List<String> = emptyList(),
    val ocrText: String = "",
    val docText: String = "",
    val embedding: List<Float>? = null,
)

/** 检索命中：带命中原因，便于模型向用户解释 */
data class SearchHit(
    val item: IndexedItem,
    val score: Int,
    val reasons: List<String>,
)

/** 本地内容索引存储抽象（索引只存在本机应用私有数据区，不上传） */
interface ContentIndex {
    suspend fun load(): List<IndexedItem>
    suspend fun upsert(items: List<IndexedItem>)
    suspend fun remove(paths: Set<String>)
    suspend fun clear()
}

/** 平台索引文件路径（Android: filesDir / iOS: Application Support / Desktop: ~/.kmp-filetransfer） */
expect fun perceptionIndexPath(): String

/** 平台 SQLite 索引文件路径（Android: databases / iOS: Application Support / Desktop: ~/.kmp-filetransfer） */
expect fun contentIndexDbPath(): String

/** 平台默认索引：指向 [contentIndexDbPath] 的 SQLite 索引（首次启动自动迁移旧 JSON 索引） */
expect fun createContentIndex(): ContentIndex

/** 内存索引：单测与预览使用，不触碰磁盘 */
class InMemoryContentIndex : ContentIndex {
    private val mutex = Mutex()
    private val map = linkedMapOf<String, IndexedItem>()

    override suspend fun load(): List<IndexedItem> = mutex.withLock { map.values.toList() }

    override suspend fun upsert(items: List<IndexedItem>) = mutex.withLock {
        items.forEach { map[it.path] = it }
    }

    override suspend fun remove(paths: Set<String>) = mutex.withLock {
        paths.forEach { map.remove(it) }
    }

    override suspend fun clear() = mutex.withLock { map.clear() }
}

/**
 * JSON 文件索引：单文件持久化 + 内存缓存。
 *
 * MVP 选型（避免引入 SQLDelight 插件与三端 driver）：OCR/正文截断到 2000 字符后
 * 单条约 2~4KB，万级文件仍在可控范围；接口已隔离，规模变大后可替换为 SQLDelight/向量实现。
 * 文件损坏时按空索引处理（不阻塞 Agent），下次写入会覆盖。
 */
class JsonFileContentIndex(
    private val path: String,
    private val readText: suspend (String) -> String?,
    private val writeText: suspend (String, String) -> Unit,
    private val maxItems: Int = 20_000,
) : ContentIndex {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    private var cache: MutableMap<String, IndexedItem>? = null

    private suspend fun loadedMap(): MutableMap<String, IndexedItem> {
        cache?.let { return it }
        val items = runCatching {
            readText(path)?.takeIf { it.isNotBlank() }?.let { raw ->
                json.decodeFromString<List<IndexedItem>>(raw)
            }
        }.getOrNull().orEmpty()
        val map = LinkedHashMap<String, IndexedItem>(items.size)
        items.forEach { map[it.path] = it }
        cache = map
        return map
    }

    private suspend fun persist(map: Map<String, IndexedItem>) {
        runCatching { writeText(path, json.encodeToString(map.values.toList())) }
    }

    override suspend fun load(): List<IndexedItem> = mutex.withLock {
        loadedMap().values.toList()
    }

    override suspend fun upsert(items: List<IndexedItem>) = mutex.withLock {
        val map = loadedMap()
        val changed = items.filter { map[it.path] != it }
        if (changed.isEmpty()) return@withLock
        changed.forEach { map[it.path] = it }
        if (map.size > maxItems) {
            val overflow = map.size - maxItems
            map.values.sortedByDescending { it.mtime }.dropLast(overflow)
                .forEach { map.remove(it.path) }
        }
        persist(map)
    }

    override suspend fun remove(paths: Set<String>) = mutex.withLock {
        val map = loadedMap()
        var changed = false
        paths.forEach { if (map.remove(it) != null) changed = true }
        if (changed) persist(map)
    }

    override suspend fun clear() = mutex.withLock {
        cache = linkedMapOf()
        persist(cache!!)
    }
}
