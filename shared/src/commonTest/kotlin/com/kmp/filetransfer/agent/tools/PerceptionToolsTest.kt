package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentDataSource
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.perception.FakeContentAnalyzer
import com.kmp.filetransfer.perception.InMemoryContentIndex
import com.kmp.filetransfer.perception.Perception
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class PerceptionFakeDataSource(
    override val storageDirectory: String = "/tmp/storage",
    private val listedFiles: List<TransferFile> = emptyList(),
) : AgentDataSource {
    override val discoveredPeers: List<DevicePeer> = emptyList()
    override val receivedFiles: List<TransferFile> = emptyList()

    override fun fileInfo(path: String): TransferFile? = listedFiles.firstOrNull { it.path == path }

    override suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int,
    ): List<TransferFile> {
        val extSet = extensions?.map { it.lowercase() }?.toSet()
        return listedFiles
            .filter { extSet == null || it.name.substringAfterLast('.', "").lowercase() in extSet }
            .take(limit)
    }

    override suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit,
    ): String = "已发送 ${files.size} 个文件"
}

class PerceptionToolsTest {

    private val files = listOf(
        TransferFile(name = "beach.jpg", path = "/tmp/storage/beach.jpg", size = 100, createdAt = 1000),
        TransferFile(name = "invoice.png", path = "/tmp/storage/invoice.png", size = 200, createdAt = 2000),
    )

    private fun perceptionWithData(
        labels: Map<String, List<String>> = mapOf("/tmp/storage/beach.jpg" to listOf("beach", "sea", "sky")),
        ocr: Map<String, String> = mapOf("/tmp/storage/invoice.png" to "增值税发票 金额100元"),
        index: InMemoryContentIndex = InMemoryContentIndex(),
    ) = Triple(
        Perception(FakeContentAnalyzer(labelsByPath = labels, ocrByPath = ocr), index),
        index,
        PerceptionFakeDataSource(listedFiles = files),
    )

    private fun ctx(
        ds: AgentDataSource,
        perception: Perception?,
        onProgress: (Float) -> Unit = {},
    ) = ToolContext(dataSource = ds, onProgress = onProgress, perception = perception)

    private fun args(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject(build)

    @Test
    fun buildIndex_thenSearch_findsFilesByLabelsAndOcr() = runTest {
        val (perception, _, ds) = perceptionWithData()
        val build = BuildContentIndexTool().execute(args { }, ctx(ds, perception))
        assertTrue(build.ok)
        assertTrue(build.content.contains("索引 2 个"))
        assertTrue(build.content.contains("索引现有 2 条记录"))

        val byLabel = SemanticSearchTool().execute(args { put("query", "海边") }, ctx(ds, perception))
        assertTrue(byLabel.ok)
        assertTrue(byLabel.content.contains("beach.jpg"))
        assertTrue(byLabel.content.contains("/tmp/storage/beach.jpg"))
        assertTrue(byLabel.content.contains("标签[beach]"))
        // 命中图片路径随结果返回，供对话 UI 直接渲染缩略图
        assertEquals(listOf("/tmp/storage/beach.jpg"), byLabel.imagePaths)

        val byOcr = SemanticSearchTool().execute(args { put("query", "发票") }, ctx(ds, perception))
        assertTrue(byOcr.content.contains("invoice.png"))
        assertTrue(byOcr.content.contains("文字命中“发票”"))
        assertFalse(byOcr.content.contains("beach.jpg"))
        assertEquals(listOf("/tmp/storage/invoice.png"), byOcr.imagePaths)
    }

    @Test
    fun buildIndex_reportsProgress() = runTest {
        val (perception, _, ds) = perceptionWithData()
        val progress = mutableListOf<Float>()
        BuildContentIndexTool().execute(args { }, ctx(ds, perception) { progress += it })
        assertEquals(listOf(0.5f, 1f), progress)
    }

    @Test
    fun search_withoutIndex_promptsToBuildFirst() = runTest {
        val (perception, _, ds) = perceptionWithData()
        val result = SemanticSearchTool().execute(args { put("query", "海边") }, ctx(ds, perception))
        assertTrue(result.ok)
        assertTrue(result.content.contains("尚未建立内容索引"))
        assertTrue(result.content.contains("build_content_index"))
    }

    @Test
    fun search_kindFilterAndNoMatch() = runTest {
        val (perception, _, ds) = perceptionWithData()
        BuildContentIndexTool().execute(args { }, ctx(ds, perception))

        val photoOnly = SemanticSearchTool().execute(
            args {
                put("query", "海边")
                put("kind", "document")
            },
            ctx(ds, perception),
        )
        assertTrue(photoOnly.content.contains("没有找到"))
        assertTrue(photoOnly.imagePaths.isEmpty())
        assertFalse(photoOnly.content.contains("force=true"), "不应再引导模型强制全量重建索引")
        assertTrue(photoOnly.content.contains("增量"))

        val missingQuery = SemanticSearchTool().execute(args { }, ctx(ds, perception))
        assertFalse(missingQuery.ok)
        assertTrue(missingQuery.content.contains("缺少 query"))
    }

    @Test
    fun buildIndex_emptyDirectory_reportsSupportedExtensions() = runTest {
        val perception = Perception(FakeContentAnalyzer(), InMemoryContentIndex())
        val ds = PerceptionFakeDataSource(listedFiles = emptyList())
        val result = BuildContentIndexTool().execute(args { }, ctx(ds, perception))
        assertTrue(result.ok)
        assertTrue(result.content.contains("没有找到可索引"))
    }

    @Test
    fun tools_withoutPerception_returnError() = runTest {
        val ds = PerceptionFakeDataSource(listedFiles = files)
        val build = BuildContentIndexTool().execute(args { }, ctx(ds, null))
        assertFalse(build.ok)
        assertTrue(build.content.contains("未启用内容索引"))

        val search = SemanticSearchTool().execute(args { put("query", "海边") }, ctx(ds, null))
        assertFalse(search.ok)
        assertTrue(search.content.contains("未启用内容索引"))
    }

    @Test
    fun buildIndex_secondCallIsIncremental_andIgnoresExtraForceArg() = runTest {
        val analyzer = FakeContentAnalyzer(
            labelsByPath = mapOf("/tmp/storage/beach.jpg" to listOf("beach", "sea")),
            ocrByPath = mapOf("/tmp/storage/invoice.png" to "增值税发票"),
        )
        val index = InMemoryContentIndex()
        val perception = Perception(analyzer, index)
        val ds = PerceptionFakeDataSource(listedFiles = files)

        val first = BuildContentIndexTool().execute(args { }, ctx(ds, perception))
        assertTrue(first.content.contains("索引 2 个"))
        assertEquals(2, analyzer.analyzed.size)

        // 即使模型额外传入 force=true，也按增量复用持久化结果，不重复打标/OCR
        val second = BuildContentIndexTool().execute(args { put("force", true) }, ctx(ds, perception))
        assertTrue(second.content.contains("索引 0 个"), second.content)
        assertTrue(second.content.contains("跳过 2 个"), second.content)
        assertTrue(second.content.contains("复用本地索引"), second.content)
        assertEquals(2, analyzer.analyzed.size, "已索引且未变化的图片不应再次分析")
        assertEquals(2, index.load().size)
    }
}
