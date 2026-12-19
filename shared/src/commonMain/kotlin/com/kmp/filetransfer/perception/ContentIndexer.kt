package com.kmp.filetransfer.perception

import com.kmp.filetransfer.model.TransferFile
import kotlinx.coroutines.CancellationException

/** 内容类型与支持的扩展名（与 TransferFile.isImage 的 svg 不同：svg 无法被端侧位图识别器解码，不纳入索引） */
object ContentKinds {
    const val PHOTO = "photo"
    const val DOCUMENT = "document"

    val photoExtensions: Set<String> = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp")
    val docExtensions: Set<String> = setOf("pdf", "txt", "md")
    val supportedExtensions: List<String> = (photoExtensions + docExtensions).sorted()

    fun kindOf(path: String): String? {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in photoExtensions -> PHOTO
            in docExtensions -> DOCUMENT
            else -> null
        }
    }
}

/** 一次索引运行的统计结果，用于拼装工具返回给模型的说明 */
data class IndexRunReport(
    val total: Int,
    val indexed: Int,
    val skippedFresh: Int,
    val pruned: Int,
    val failed: Int,
    val failedMessages: List<String>,
    val unsupported: Int,
)

/**
 * 索引管线：增量分析文件并写入 [ContentIndex]。
 *
 * - 增量判定：path 相同且 mtime（TransferFile.createdAt）+ size 未变则跳过（不算全文件 hash，MVP 取成本最低的近似）
 * - 能力降级：Analyzer 缺少 labels/ocr/docText 能力时，不调用对应分析，仍写入仅含文件名的元数据条目
 * - 剪枝：清理 [scopeDir]（或本批文件所在目录）下、本次列表中已不存在的旧条目；
 *   当调用方列表可能被 limit 截断时传 pruneStale=false，避免误删仍然存在但未出现在本批名单里的条目
 * - 单文件失败不中断整批，计入 failedMessages
 */
class ContentIndexer(
    private val analyzer: ContentAnalyzer,
    private val index: ContentIndex,
    private val maxTextChars: Int = 2000,
    private val maxLabels: Int = 12,
) {

    suspend fun run(
        files: List<TransferFile>,
        scopeDir: String? = null,
        force: Boolean = false,
        pruneStale: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): IndexRunReport {
        val previous = index.load().associateBy { it.path }
        val caps = analyzer.capabilities
        var indexed = 0
        var skippedFresh = 0
        var failed = 0
        var unsupported = 0
        val errors = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        val updated = mutableListOf<IndexedItem>()

        files.forEachIndexed { i, file ->
            seen += file.path
            val kind = ContentKinds.kindOf(file.path)
            if (kind == null) {
                onProgress(i + 1, files.size)
                return@forEachIndexed
            }
            val prev = previous[file.path]
            if (!force && prev != null && prev.kind == kind &&
                prev.mtime == file.createdAt && prev.size == file.size
            ) {
                skippedFresh++
                onProgress(i + 1, files.size)
                return@forEachIndexed
            }

            try {
                var labels: List<String> = emptyList()
                var ocrText = ""
                var docText = ""
                when (kind) {
                    ContentKinds.PHOTO -> {
                        if (caps.labels || caps.ocr) {
                            val analysis = analyzer.analyzeImage(file.path)
                            labels = analysis.labels
                                .map { it.trim().lowercase() }
                                .filter { it.isNotEmpty() }
                                .distinct()
                                .take(maxLabels)
                            ocrText = analysis.ocrText.trim().take(maxTextChars)
                        } else {
                            unsupported++
                        }
                    }
                    ContentKinds.DOCUMENT -> {
                        if (caps.docText) {
                            docText = (analyzer.extractDocText(file.path) ?: "").trim().take(maxTextChars)
                        } else {
                            unsupported++
                        }
                    }
                }
                updated += IndexedItem(
                    path = file.path,
                    name = file.name,
                    size = file.size,
                    mtime = file.createdAt,
                    kind = kind,
                    labels = labels,
                    ocrText = ocrText,
                    docText = docText,
                )
                indexed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                errors += "${file.name}: ${e.message ?: e::class.simpleName}"
            }
            onProgress(i + 1, files.size)
        }

        if (updated.isNotEmpty()) index.upsert(updated)

        val dirs = buildSet {
            scopeDir?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { add(it) }
            files.forEach { f ->
                val d = f.path.substringBeforeLast('/', "").trimEnd('/')
                if (d.isNotEmpty()) add(d)
            }
        }
        val stale = if (!pruneStale) emptySet() else previous.keys.filter { p ->
            p !in seen && dirs.any { d -> p.startsWith("$d/") }
        }.toSet()
        if (stale.isNotEmpty()) index.remove(stale)

        return IndexRunReport(
            total = files.size,
            indexed = indexed,
            skippedFresh = skippedFresh,
            pruned = stale.size,
            failed = failed,
            failedMessages = errors,
            unsupported = unsupported,
        )
    }
}
