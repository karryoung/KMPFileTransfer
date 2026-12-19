package com.kmp.filetransfer.perception

import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * SQLDelight 持久化内容索引（Android / Desktop / iOS 共用同一套 SQL 与映射逻辑）。
 *
 * 表结构见 `Content.sq`：`contentItem` 保存文件元数据与 OCR/正文，`contentLabel` 保存图片标签
 * （独立建索引，保持原始置信度顺序通过 `position` 字段）。
 *
 * 每次写入只更新对应行与标签，不再整文件重写；所有数据库操作串行化并切到后台调度器。
 */
class SqlContentIndex(
    private val database: ContentDatabase,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ContentIndex {

    private val queries = database.contentQueries
    private val mutex = Mutex()

    override suspend fun load(): List<IndexedItem> = mutex.withLock {
        withContext(dispatcher) {
            val labelsByPath = queries.selectAllLabels().executeAsList()
                .groupBy({ it.itemPath }, { it.label })
            queries.selectAll().executeAsList().map { row ->
                IndexedItem(
                    path = row.path,
                    name = row.name,
                    size = row.size,
                    mtime = row.mtime,
                    kind = row.kind,
                    labels = labelsByPath[row.path].orEmpty(),
                    ocrText = row.ocrText,
                    docText = row.docText,
                    embedding = row.embedding?.toFloats(),
                )
            }
        }
    }

    override suspend fun upsert(items: List<IndexedItem>) {
        if (items.isEmpty()) return
        mutex.withLock {
            withContext(dispatcher) {
                database.transaction {
                    items.forEach { item ->
                        queries.upsertItem(
                            path = item.path,
                            name = item.name,
                            size = item.size,
                            mtime = item.mtime,
                            kind = item.kind,
                            ocrText = item.ocrText,
                            docText = item.docText,
                            embedding = item.embedding?.toBlob(),
                            updatedAt = item.mtime,
                        )
                        queries.deleteLabelsForItem(item.path)
                        item.labels.forEachIndexed { index, label ->
                            queries.insertLabel(item.path, label, index.toLong())
                        }
                    }
                }
            }
        }
    }

    override suspend fun remove(paths: Set<String>) {
        if (paths.isEmpty()) return
        mutex.withLock {
            withContext(dispatcher) {
                database.transaction {
                    paths.forEach { path ->
                        queries.deleteLabelsForItem(path)
                        queries.deleteItem(path)
                    }
                }
            }
        }
    }

    override suspend fun clear() {
        mutex.withLock {
            withContext(dispatcher) {
                database.transaction {
                    queries.deleteAllLabels()
                    queries.deleteAllItems()
                }
            }
        }
    }
}

private fun List<Float>.toBlob(): ByteArray {
    val out = ByteArray(size * 4)
    forEachIndexed { index, value ->
        val bits = value.toRawBits()
        val offset = index * 4
        out[offset] = (bits ushr 24).toByte()
        out[offset + 1] = (bits ushr 16).toByte()
        out[offset + 2] = (bits ushr 8).toByte()
        out[offset + 3] = bits.toByte()
    }
    return out
}

private fun ByteArray.toFloats(): List<Float> {
    if (size % 4 != 0) return emptyList()
    return List(size / 4) { index ->
        val offset = index * 4
        val bits = ((this[offset].toInt() and 0xFF) shl 24) or
            ((this[offset + 1].toInt() and 0xFF) shl 16) or
            ((this[offset + 2].toInt() and 0xFF) shl 8) or
            (this[offset + 3].toInt() and 0xFF)
        Float.fromBits(bits)
    }
}
