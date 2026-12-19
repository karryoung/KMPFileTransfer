package com.kmp.filetransfer.perception

import com.kmp.filetransfer.model.TransferFile
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class FakeContentAnalyzer(
    override val capabilities: AnalyzerCapabilities = AnalyzerCapabilities(labels = true, ocr = true, docText = true),
    private val labelsByPath: Map<String, List<String>> = emptyMap(),
    private val ocrByPath: Map<String, String> = emptyMap(),
    private val docByPath: Map<String, String> = emptyMap(),
    private val failingPaths: Set<String> = emptySet(),
) : ContentAnalyzer {
    val analyzed = mutableListOf<String>()
    val extracted = mutableListOf<String>()

    override suspend fun analyzeImage(path: String): ImageAnalysis {
        analyzed += path
        if (path in failingPaths) throw IllegalStateException("decode failed")
        return ImageAnalysis(labelsByPath[path].orEmpty(), ocrByPath[path].orEmpty())
    }

    override suspend fun extractDocText(path: String): String? {
        extracted += path
        if (path in failingPaths) throw IllegalStateException("bad pdf")
        return docByPath[path]
    }
}

private fun file(name: String, dir: String = "/tmp/storage", size: Long = 100, time: Long = 1000) =
    TransferFile(name = name, path = "$dir/$name", size = size, createdAt = time)

class ContentIndexerTest {

    @Test
    fun indexer_indexesAndSecondRunSkipsFresh() = runTest {
        val analyzer = FakeContentAnalyzer(
            labelsByPath = mapOf("/tmp/storage/beach.jpg" to listOf("Beach", "Sea", "sky")),
            ocrByPath = mapOf("/tmp/storage/invoice.png" to "增值税发票 金额100元"),
            docByPath = mapOf("/tmp/storage/contract.pdf" to "房屋租赁合同"),
        )
        val index = InMemoryContentIndex()
        val indexer = ContentIndexer(analyzer, index)
        val files = listOf(file("beach.jpg"), file("invoice.png"), file("contract.pdf"))

        val first = indexer.run(files)
        assertEquals(3, first.total)
        assertEquals(3, first.indexed)
        assertEquals(0, first.skippedFresh)
        assertEquals(0, first.failed)
        assertEquals(2, analyzer.analyzed.size)
        assertEquals(1, analyzer.extracted.size)
        val items = index.load().associateBy { it.name }
        assertEquals(listOf("beach", "sea", "sky"), items.getValue("beach.jpg").labels)
        assertEquals("增值税发票 金额100元", items.getValue("invoice.png").ocrText)
        assertEquals("房屋租赁合同", items.getValue("contract.pdf").docText)
        assertEquals(ContentKinds.DOCUMENT, items.getValue("contract.pdf").kind)

        val second = indexer.run(files)
        assertEquals(0, second.indexed)
        assertEquals(3, second.skippedFresh)
        assertEquals(2, analyzer.analyzed.size) // 增量跳过：未重新分析
        assertEquals(1, analyzer.extracted.size)
    }

    @Test
    fun indexer_reanalyzesWhenMtimeOrSizeChanges() = runTest {
        val analyzer = FakeContentAnalyzer()
        val index = InMemoryContentIndex()
        val indexer = ContentIndexer(analyzer, index)
        indexer.run(listOf(file("a.jpg", time = 1000)))

        val changedTime = indexer.run(listOf(file("a.jpg", time = 2000)))
        assertEquals(1, changedTime.indexed)
        assertEquals(0, changedTime.skippedFresh)

        val changedSize = indexer.run(listOf(file("a.jpg", size = 200, time = 2000)))
        assertEquals(1, changedSize.indexed)

        val unchanged = indexer.run(listOf(file("a.jpg", size = 200, time = 2000)))
        assertEquals(0, unchanged.indexed)
        assertEquals(1, unchanged.skippedFresh)
        assertEquals(3, analyzer.analyzed.size)
    }

    @Test
    fun indexer_forceReanalyzesAll() = runTest {
        val analyzer = FakeContentAnalyzer()
        val index = InMemoryContentIndex()
        val indexer = ContentIndexer(analyzer, index)
        val files = listOf(file("a.jpg"), file("b.jpg"))
        indexer.run(files)
        val forced = indexer.run(files, force = true)
        assertEquals(2, forced.indexed)
        assertEquals(4, analyzer.analyzed.size)
    }

    @Test
    fun indexer_prunesRemovedEntriesOnlyWithinScope() = runTest {
        val analyzer = FakeContentAnalyzer()
        val index = InMemoryContentIndex()
        // 预置：同目录下已不存在的 gone.jpg、其它目录的 keep.jpg
        index.upsert(
            listOf(
                IndexedItem("/tmp/storage/gone.jpg", "gone.jpg", 100, 500, ContentKinds.PHOTO),
                IndexedItem("/other/keep.jpg", "keep.jpg", 100, 500, ContentKinds.PHOTO),
            )
        )
        val indexer = ContentIndexer(analyzer, index)
        val report = indexer.run(listOf(file("a.jpg")), scopeDir = "/tmp/storage")

        assertEquals(1, report.pruned)
        val paths = index.load().map { it.path }.toSet()
        assertTrue("/tmp/storage/a.jpg" in paths)
        assertTrue("/other/keep.jpg" in paths)
        assertFalse("/tmp/storage/gone.jpg" in paths)
    }

    @Test
    fun indexer_unsupportedCapabilities_indexesMetadataOnly() = runTest {
        val analyzer = FakeContentAnalyzer(capabilities = AnalyzerCapabilities())
        val index = InMemoryContentIndex()
        val report = ContentIndexer(analyzer, index).run(listOf(file("a.jpg"), file("doc.pdf")))

        assertEquals(2, report.indexed)
        assertEquals(2, report.unsupported)
        assertTrue(analyzer.analyzed.isEmpty())
        assertTrue(analyzer.extracted.isEmpty())
        val items = index.load().associateBy { it.name }
        assertTrue(items.getValue("a.jpg").labels.isEmpty())
        assertEquals("doc.pdf", items.getValue("doc.pdf").name)
    }

    @Test
    fun indexer_failureDoesNotAbortBatch() = runTest {
        val analyzer = FakeContentAnalyzer(failingPaths = setOf("/tmp/storage/bad.jpg"))
        val index = InMemoryContentIndex()
        val report = ContentIndexer(analyzer, index).run(listOf(file("bad.jpg"), file("ok.jpg")))

        assertEquals(2, report.total)
        assertEquals(1, report.indexed)
        assertEquals(1, report.failed)
        assertTrue(report.failedMessages.single().contains("bad.jpg"))
        assertEquals(listOf("/tmp/storage/ok.jpg"), index.load().map { it.path })
    }

    @Test
    fun indexer_truncatesOcrTextToMaxChars() = runTest {
        val longText = "票".repeat(5000)
        val analyzer = FakeContentAnalyzer(ocrByPath = mapOf("/tmp/storage/long.png" to longText))
        val index = InMemoryContentIndex()
        ContentIndexer(analyzer, index, maxTextChars = 100).run(listOf(file("long.png")))
        assertEquals(100, index.load().single().ocrText.length)
    }

    @Test
    fun indexer_reportsProgress() = runTest {
        val progress = mutableListOf<Pair<Int, Int>>()
        ContentIndexer(FakeContentAnalyzer(), InMemoryContentIndex()).run(
            listOf(file("a.jpg"), file("b.jpg")),
            onProgress = { done, total -> progress += done to total },
        )
        assertEquals(listOf(1 to 2, 2 to 2), progress)
    }

    @Test
    fun indexer_reusesPersistedIndexAcrossInstances_andOnlyAnalyzesChangedFiles() = runTest {
        var stored: String? = null
        var writes = 0
        fun persistedIndex() = JsonFileContentIndex(
            path = "/tmp/index.json",
            readText = { stored },
            writeText = { _, text ->
                stored = text
                writes++
            },
        )
        val files = listOf(file("a.jpg"), file("b.jpg", time = 2000), file("doc.pdf"))
        val firstAnalyzer = FakeContentAnalyzer(
            labelsByPath = mapOf("/tmp/storage/a.jpg" to listOf("beach")),
            docByPath = mapOf("/tmp/storage/doc.pdf" to "合同"),
        )
        val first = ContentIndexer(firstAnalyzer, persistedIndex()).run(files)
        assertEquals(3, first.indexed)
        assertEquals(1, writes)
        assertEquals(2, firstAnalyzer.analyzed.size)
        assertEquals(1, firstAnalyzer.extracted.size)

        // 模拟应用重启：新索引实例从持久化内容加载，分析器全新计数
        val secondAnalyzer = FakeContentAnalyzer()
        val second = ContentIndexer(secondAnalyzer, persistedIndex()).run(files)
        assertEquals(0, second.indexed)
        assertEquals(3, second.skippedFresh)
        assertTrue(secondAnalyzer.analyzed.isEmpty(), "已有索引不应重新识别图片")
        assertTrue(secondAnalyzer.extracted.isEmpty(), "已有索引不应重新抽取文档")
        assertEquals(1, writes, "无新增/变化时不应重写索引文件")

        // 仅一个文件变更：只重分析该文件并增量写回
        val changed = files.map { if (it.name == "a.jpg") it.copy(size = 999) else it }
        val thirdAnalyzer = FakeContentAnalyzer(labelsByPath = mapOf("/tmp/storage/a.jpg" to listOf("sea")))
        val third = ContentIndexer(thirdAnalyzer, persistedIndex()).run(changed)
        assertEquals(1, third.indexed)
        assertEquals(2, third.skippedFresh)
        assertEquals(listOf("/tmp/storage/a.jpg"), thirdAnalyzer.analyzed)
        assertTrue(thirdAnalyzer.extracted.isEmpty())
        assertEquals(2, writes)
        val reloaded = persistedIndex().load().associateBy { it.name }
        assertEquals(listOf("sea"), reloaded.getValue("a.jpg").labels)
        assertEquals("合同", reloaded.getValue("doc.pdf").docText)
    }

    @Test
    fun indexer_pruneStaleFalse_keepsEntriesOutsideTruncatedBatch() = runTest {
        val analyzer = FakeContentAnalyzer()
        val index = InMemoryContentIndex()
        index.upsert(
            listOf(
                IndexedItem("/tmp/storage/old-but-exists.jpg", "old-but-exists.jpg", 100, 500, ContentKinds.PHOTO),
            )
        )
        val report = ContentIndexer(analyzer, index).run(
            listOf(file("new.jpg")),
            scopeDir = "/tmp/storage",
            pruneStale = false,
        )
        assertEquals(0, report.pruned)
        val paths = index.load().map { it.path }.toSet()
        assertTrue("/tmp/storage/old-but-exists.jpg" in paths)
        assertTrue("/tmp/storage/new.jpg" in paths)
    }
}
