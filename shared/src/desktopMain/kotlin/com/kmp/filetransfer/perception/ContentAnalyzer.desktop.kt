package com.kmp.filetransfer.perception

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import java.io.File

actual fun createContentAnalyzer(): ContentAnalyzer = DesktopContentAnalyzer()

actual fun perceptionIndexPath(): String =
    File(System.getProperty("user.home"), ".kmp-filetransfer/content_index.json").absolutePath

actual fun contentIndexDbPath(): String =
    File(System.getProperty("user.home"), ".kmp-filetransfer/content_index.db").absolutePath

actual fun createContentIndex(): ContentIndex {
    val dbFile = File(contentIndexDbPath())
    val existedWithData = dbFile.isFile && dbFile.length() > 0
    val driver = runCatching {
        dbFile.parentFile?.mkdirs()
        JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
    }.getOrNull() ?: return legacyJsonContentIndex()
    try {
        if (!existedWithData) ContentDatabase.Schema.create(driver)
    } catch (e: Exception) {
        runCatching { driver.close() }
        return legacyJsonContentIndex()
    }
    return LegacyJsonMigratingContentIndex(
        delegate = SqlContentIndex(ContentDatabase(driver)),
        legacyPath = perceptionIndexPath(),
        readLegacyText = { p ->
            withContext(Dispatchers.IO) {
                runCatching { File(p).takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
            }
        },
        markMigrated = { p ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val src = File(p)
                    if (src.isFile) {
                        val bak = File("$p.bak")
                        if (bak.exists()) bak.delete()
                        src.renameTo(bak)
                    }
                }
                Unit
            }
        },
    )
}

/** 数据库不可用时的降级实现：继续使用旧 JSON 索引，不阻塞 Agent */
private fun legacyJsonContentIndex(): ContentIndex = JsonFileContentIndex(
    path = perceptionIndexPath(),
    readText = { p ->
        withContext(Dispatchers.IO) {
            runCatching { File(p).takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
        }
    },
    writeText = { p, text ->
        withContext(Dispatchers.IO) {
            runCatching {
                File(p).parentFile?.mkdirs()
                File(p).writeText(text, Charsets.UTF_8)
            }
        }
    },
)

/**
 * Desktop(JVM) 端内容识别：
 * - 文档正文：txt/md 直读；PDF 用 PDFBox（纯 Java，无 native 依赖）
 * - 图片标签/OCR：不支持（能力位 false），索引器会降级为仅索引文件名；
 *   桌面端图片理解可走按需理解（P-A），不影响移动端离线检索
 */
private class DesktopContentAnalyzer : ContentAnalyzer {
    override val capabilities = AnalyzerCapabilities(labels = false, ocr = false, docText = true)

    override suspend fun analyzeImage(path: String): ImageAnalysis = ImageAnalysis()

    override suspend fun extractDocText(path: String): String? = withContext(Dispatchers.IO) {
        val file = File(path)
        if (!file.isFile) return@withContext null
        runCatching {
            when (file.extension.lowercase()) {
                "txt", "md" -> file.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(MAX_TEXT_CHARS)
                    val n = reader.read(buf)
                    if (n <= 0) "" else String(buf, 0, n)
                }
                "pdf" -> PDDocument.load(file).use { PDFTextStripper().getText(it) }
                else -> null
            }
        }.getOrNull()?.take(MAX_TEXT_CHARS)
    }

    private companion object {
        const val MAX_TEXT_CHARS = 20_000
    }
}
