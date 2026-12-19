package com.kmp.filetransfer.perception

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JsonFileContentIndexTest {

    private class BackingFile {
        var content: String? = null
        var writeCount = 0
    }

    private fun indexOf(backing: BackingFile) = JsonFileContentIndex(
        path = "/tmp/index.json",
        readText = { backing.content },
        writeText = { _, text ->
            backing.content = text
            backing.writeCount++
        },
    )

    private val item = IndexedItem(
        path = "/tmp/storage/beach.jpg",
        name = "beach.jpg",
        size = 100,
        mtime = 1000,
        kind = ContentKinds.PHOTO,
        labels = listOf("beach", "sea"),
        ocrText = "hello",
    )

    @Test
    fun upsertPersistsAndReloadsInNewInstance() = runTest {
        val backing = BackingFile()
        indexOf(backing).upsert(listOf(item))
        assertNotNull(backing.content)
        assertTrue(backing.content!!.contains("beach.jpg"))

        val reloaded = indexOf(backing).load()
        assertEquals(listOf(item), reloaded)
    }

    @Test
    fun corruptFileFallsBackToEmptyAndCanBeOverwritten() = runTest {
        val backing = BackingFile().apply { content = "{not valid json" }
        val index = indexOf(backing)
        assertTrue(index.load().isEmpty())
        index.upsert(listOf(item))
        assertEquals(listOf(item), indexOf(backing).load())
    }

    @Test
    fun removeAndClearPersistChanges() = runTest {
        val backing = BackingFile()
        val index = indexOf(backing)
        index.upsert(listOf(item, item.copy(path = "/tmp/storage/two.jpg", name = "two.jpg")))
        index.remove(setOf("/tmp/storage/beach.jpg"))
        assertEquals(listOf("/tmp/storage/two.jpg"), indexOf(backing).load().map { it.path })

        index.clear()
        assertTrue(indexOf(backing).load().isEmpty())
        index.load() // 空索引读取不抛异常
    }

    @Test
    fun upsertIdenticalItem_doesNotRewriteBackingFile() = runTest {
        val backing = BackingFile()
        val index = indexOf(backing)
        index.upsert(listOf(item))
        assertEquals(1, backing.writeCount)
        index.upsert(listOf(item))
        assertEquals(1, backing.writeCount, "内容未变化不应重复整文件落盘")
        index.upsert(listOf(item.copy(ocrText = "changed")))
        assertEquals(2, backing.writeCount)
        assertEquals("changed", indexOf(backing).load().single().ocrText)
    }
}
