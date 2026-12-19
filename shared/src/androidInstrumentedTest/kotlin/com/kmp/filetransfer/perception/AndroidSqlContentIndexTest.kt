package com.kmp.filetransfer.perception

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.kmp.filetransfer.initAndroidPlatform
import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.coroutines.runBlocking
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Android 真机 SQLDelight 索引与旧 JSON 迁移单测（隔离临时数据库/JSON，不触碰用户真实索引）。
 */
@RunWith(AndroidJUnit4::class)
class AndroidSqlContentIndexTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun initPlatform() {
            initAndroidPlatform(ApplicationProvider.getApplicationContext())
        }
    }

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val dbName = "content_index_android_test_${System.nanoTime()}.db"

    private val photo = IndexedItem(
        path = "/tmp/test/blossom.jpg",
        name = "blossom.jpg",
        size = 100,
        mtime = 1000,
        kind = ContentKinds.PHOTO,
        labels = listOf("flower", "petal", "plant"),
        ocrText = "春天",
        embedding = listOf(0.5f, -1.25f),
    )

    private fun openIndex(): SqlContentIndex {
        val driver = AndroidSqliteDriver(ContentDatabase.Schema, ctx, dbName)
        return SqlContentIndex(ContentDatabase(driver))
    }

    @Test
    fun sqliteIndex_crudAndLabelsWorkOnAndroid() = runBlocking {
        val index = openIndex()
        try {
            index.upsert(listOf(photo))
            assertEquals(listOf(photo), index.load())

            val updated = photo.copy(labels = listOf("plant", "flower"), ocrText = "春天 花开")
            index.upsert(listOf(updated))
            assertEquals(listOf(updated), index.load())

            val hits = ContentSearcher(index).search("春天")
            assertEquals("blossom.jpg", hits.first().item.name)

            index.remove(setOf(photo.path))
            assertTrue(index.load().isEmpty())
            index.upsert(listOf(photo))
            index.clear()
            assertTrue(index.load().isEmpty())
        } finally {
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun legacyJson_migratesIntoSqliteAndArchivesFileOnAndroid() = runBlocking {
        val dir = File(ctx.cacheDir, "legacy_index_test_${System.nanoTime()}").apply { mkdirs() }
        val legacyFile = File(dir, "content_index.json").apply {
            writeText(
                """[{"path":"/tmp/test/blossom.jpg","name":"blossom.jpg","size":100,"mtime":1000,""" +
                    """"kind":"photo","labels":["flower","petal","plant"],"ocrText":"春天","docText":""}]""",
                Charsets.UTF_8,
            )
        }
        val index = LegacyJsonMigratingContentIndex(
            delegate = openIndex(),
            legacyPath = legacyFile.absolutePath,
            readLegacyText = { p -> File(p).takeIf { it.isFile }?.readText(Charsets.UTF_8) },
            markMigrated = { p ->
                val src = File(p)
                if (src.isFile) src.renameTo(File("$p.bak"))
            },
        )
        try {
            val loaded = index.load()
            assertEquals(1, loaded.size)
            assertEquals(listOf("flower", "petal", "plant"), loaded.single().labels)
            assertEquals("春天", loaded.single().ocrText)
            assertTrue(File("${legacyFile.absolutePath}.bak").isFile, "迁移成功后旧 JSON 应归档为 .bak")
            assertEquals("blossom.jpg", ContentSearcher(index).search("春天").first().item.name)
        } finally {
            ctx.deleteDatabase(dbName)
            dir.deleteRecursively()
        }
    }

    @Test
    fun createContentIndex_initializesAndroidAppDatabaseSchema() = runBlocking {
        // 只构造并确认默认工厂可创建驱动；不调用 clear/upsert，避免修改真实数据
        val index = createContentIndex()
        val existing = index.load()
        assertTrue(existing.size >= 0)
    }
}
