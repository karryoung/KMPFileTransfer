package com.kmp.filetransfer.perception

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SQLDelight 内容索引单测（Desktop JVM + 内存/临时 SQLite，不触碰用户真实数据）：
 * 字段与标签顺序回读、更新去重、删除/清空、跨连接持久化、旧 JSON 迁移和检索集成。
 */
class SqlContentIndexTest {

    private fun database(): ContentDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        ContentDatabase.Schema.create(driver)
        return ContentDatabase(driver)
    }

    private val photo = IndexedItem(
        path = "/tmp/storage/beach.jpg",
        name = "beach.jpg",
        size = 100,
        mtime = 1000,
        kind = ContentKinds.PHOTO,
        labels = listOf("beach", "sea", "sky"),
        ocrText = "hello",
        embedding = listOf(0.25f, -1.5f, 3.0f),
    )

    private val doc = IndexedItem(
        path = "/tmp/storage/contract.pdf",
        name = "contract.pdf",
        size = 200,
        mtime = 2000,
        kind = ContentKinds.DOCUMENT,
        docText = "房屋租赁合同",
    )

    @Test
    fun upsertLoadsItemsLabelsOrderAndEmbedding() = runTest {
        val index = SqlContentIndex(database())
        index.upsert(listOf(photo, doc))

        val loaded = index.load()
        assertEquals(listOf(doc, photo), loaded) // mtime DESC
        assertEquals(listOf("beach", "sea", "sky"), loaded.first { it.path == photo.path }.labels)
        assertEquals(listOf(0.25f, -1.5f, 3.0f), loaded.first { it.path == photo.path }.embedding)
        assertEquals("房屋租赁合同", loaded.first { it.path == doc.path }.docText)
    }

    @Test
    fun reUpsertReplacesOldLabelsAndText() = runTest {
        val index = SqlContentIndex(database())
        index.upsert(listOf(photo))
        val updated = photo.copy(
            labels = listOf("sea", "beach"),
            ocrText = "changed",
            name = "renamed.jpg",
        )
        index.upsert(listOf(updated))

        val loaded = index.load()
        assertEquals(1, loaded.size)
        assertEquals(updated, loaded.single())
    }

    @Test
    fun removeAndClearDeleteItemsAndLabels() = runTest {
        val index = SqlContentIndex(database())
        index.upsert(listOf(photo, doc))
        index.remove(setOf(photo.path))
        assertEquals(listOf(doc), index.load())

        index.clear()
        assertTrue(index.load().isEmpty())
        index.load() // 空库读取不抛异常
    }

    @Test
    fun persistsAcrossNewConnection() = runTest {
        val dir = Files.createTempDirectory("sql-content-index-test").toFile()
        val dbFile = File(dir, "content_index.db")
        try {
            val firstDriver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
            ContentDatabase.Schema.create(firstDriver)
            SqlContentIndex(ContentDatabase(firstDriver)).upsert(listOf(photo))
            firstDriver.close()

            val secondDriver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
            val loaded = SqlContentIndex(ContentDatabase(secondDriver)).load()
            secondDriver.close()
            assertEquals(listOf(photo), loaded)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyJsonIsMigratedOnceAndArchived() = runTest {
        val database = database()
        val delegate = SqlContentIndex(database)
        val legacyJson = Json.encodeToString(listOf(photo, doc))
        var reads = 0
        var archived = 0
        val index = LegacyJsonMigratingContentIndex(
            delegate = delegate,
            legacyPath = "/legacy/content_index.json",
            readLegacyText = { path ->
                reads++
                if (path == "/legacy/content_index.json") legacyJson else null
            },
            markMigrated = { archived++ },
        )

        val loaded = index.load()
        assertEquals(listOf(doc, photo), loaded)
        assertEquals(1, reads)
        assertEquals(1, archived)
        assertEquals(loaded, index.load()) // 已迁移后不再读取旧文件
        assertEquals(1, reads)
        assertEquals(1, archived)
        assertEquals(loaded, SqlContentIndex(database).load())
    }

    @Test
    fun legacyMigrationDoesNotOverrideNonEmptyDatabase() = runTest {
        val database = database()
        val delegate = SqlContentIndex(database)
        delegate.upsert(listOf(doc))
        val legacyJson = Json.encodeToString(listOf(photo))
        var archived = 0
        val index = LegacyJsonMigratingContentIndex(
            delegate = delegate,
            legacyPath = "/legacy/content_index.json",
            readLegacyText = { legacyJson },
            markMigrated = { archived++ },
        )

        assertEquals(listOf(doc), index.load())
        assertEquals(0, archived)
    }

    @Test
    fun corruptLegacyJsonFallsBackToEmptyDatabase() = runTest {
        val delegate = SqlContentIndex(database())
        var archived = 0
        val index = LegacyJsonMigratingContentIndex(
            delegate = delegate,
            legacyPath = "/legacy/content_index.json",
            readLegacyText = { "{not valid json" },
            markMigrated = { archived++ },
        )

        assertTrue(index.load().isEmpty())
        assertEquals(0, archived)
        // 迁移失败后数据库仍可正常写入
        index.upsert(listOf(photo))
        assertEquals(listOf(photo), index.load())
    }

    @Test
    fun indexerAndSearcherWorkWithSqliteIndex() = runTest {
        val index = SqlContentIndex(database())
        val analyzer = object : ContentAnalyzer {
            val analyzed = mutableListOf<String>()
            override val capabilities = AnalyzerCapabilities(labels = true, ocr = true, docText = true)
            override suspend fun analyzeImage(path: String): ImageAnalysis {
                analyzed += path
                return if (path.endsWith("blossom.jpg")) {
                    ImageAnalysis(labels = listOf("flower", "petal", "plant"), ocrText = "")
                } else {
                    ImageAnalysis(labels = listOf("beach", "sea"), ocrText = "发票 100元")
                }
            }
            override suspend fun extractDocText(path: String): String? = null
        }
        val files = listOf(
            TransferFile("blossom.jpg", "/tmp/storage/blossom.jpg", 100, 1000),
            TransferFile("invoice.png", "/tmp/storage/invoice.png", 100, 2000),
        )
        val first = ContentIndexer(analyzer, index).run(files)
        assertEquals(2, first.indexed)
        assertEquals(2, analyzer.analyzed.size)

        val second = ContentIndexer(analyzer, index).run(files)
        assertEquals(0, second.indexed)
        assertEquals(2, second.skippedFresh)
        assertEquals(2, analyzer.analyzed.size)

        val springHits = ContentSearcher(index).search("春天")
        assertEquals("blossom.jpg", springHits.first().item.name)
        val invoiceHits = ContentSearcher(index).search("发票")
        assertEquals("invoice.png", invoiceHits.first().item.name)
    }
}
