package com.kmp.filetransfer.perception

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kmp.filetransfer.initAndroidPlatform
import com.kmp.filetransfer.model.TransferFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 真机端到端验证端侧感知链路（真实 ML Kit bundled 模型，不 Mock）：
 * - 图片标签（Image Labeling）+ 中文 OCR（Text Recognition Chinese）
 * - txt/md 直读、PDF → PdfRenderer 光栅化 → OCR
 * - ContentIndexer 增量索引 → JsonFileContentIndex 持久化 → ContentSearcher 检索
 *
 * 注意：ML Kit Task 回调默认投递到主线程；测试方法本身运行在主线程，
 * 因此协程主体用 runBlocking(Dispatchers.IO)，避免阻塞主线程导致回调无法执行。
 */
@RunWith(AndroidJUnit4::class)
class AndroidPerceptionTest {

    companion object {
        private const val TAG = "AndroidPerceptionTest"

        @JvmStatic
        @BeforeClass
        fun initPlatform() {
            initAndroidPlatform(ApplicationProvider.getApplicationContext())
        }
    }

    private val appCtx: Context get() = ApplicationProvider.getApplicationContext()

    /** 从测试 APK 的 assets 复制夹具到 app cacheDir，返回目标文件 */
    private fun copyAsset(name: String): File {
        val dir = File(appCtx.cacheDir, "perception_fixtures").apply { mkdirs() }
        val target = File(dir, name)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        assets.open(name).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target
    }

    private fun transferFile(file: File): TransferFile =
        TransferFile(name = file.name, path = file.absolutePath, size = file.length(), createdAt = file.lastModified())

    @Test
    fun capabilities_allEnabled() {
        val caps = createContentAnalyzer().capabilities
        Log.i(TAG, "capabilities=$caps")
        assertTrue(caps.labels)
        assertTrue(caps.ocr)
        assertTrue(caps.docText)
    }

    @Test
    fun analyzeImage_beach_producesLabels() = runBlocking(Dispatchers.IO) {
        val beach = copyAsset("beach.jpg")
        val result = createContentAnalyzer().analyzeImage(beach.absolutePath)
        Log.i(TAG, "beach labels=${result.labels} ocr=「${result.ocrText}」")
        assertTrue(result.labels.isNotEmpty(), "ML Kit Image Labeling 未返回任何标签")
        val plausible = result.labels.any { label ->
            listOf("beach", "sea", "ocean", "sand", "shore", "coast", "sky", "tropical", "palm", "water")
                .any { it in label }
        }
        assertTrue(plausible, "海滩图标签未见预期语义：${result.labels}")
    }

    @Test
    fun analyzeImage_invoice_extractsChineseOcr() = runBlocking(Dispatchers.IO) {
        val invoice = copyAsset("invoice.png")
        val result = createContentAnalyzer().analyzeImage(invoice.absolutePath)
        Log.i(TAG, "invoice labels=${result.labels} ocr=「${result.ocrText}」")
        assertTrue(result.ocrText.isNotBlank(), "发票图 OCR 结果为空")
        assertTrue(result.ocrText.contains("发票"), "OCR 未识别出「发票」：${result.ocrText}")
    }

    @Test
    fun extractDocText_txt_readsUtf8() = runBlocking(Dispatchers.IO) {
        val dir = File(appCtx.cacheDir, "perception_fixtures").apply { mkdirs() }
        val txt = File(dir, "contract.txt").apply { writeText("房屋租赁合同\n甲方：张三", Charsets.UTF_8) }
        val text = createContentAnalyzer().extractDocText(txt.absolutePath)
        Log.i(TAG, "txt docText=「$text」")
        assertNotNull(text)
        assertTrue(text.contains("甲方：张三"))
    }

    @Test
    fun extractDocText_pdf_rendersAndOcrsChinese() = runBlocking(Dispatchers.IO) {
        val dir = File(appCtx.cacheDir, "perception_fixtures").apply { mkdirs() }
        val pdf = File(dir, "invoice.pdf")
        val document = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
        val page = document.startPage(pageInfo)
        page.canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 48f
        }
        page.canvas.drawText("增值税发票", 48f, 120f, paint)
        page.canvas.drawText("金额：100元", 48f, 240f, paint)
        document.finishPage(page)
        pdf.outputStream().use { document.writeTo(it) }
        document.close()

        val text = createContentAnalyzer().extractDocText(pdf.absolutePath)
        Log.i(TAG, "pdf ocrText=「$text」")
        assertNotNull(text)
        assertTrue(text.contains("发票"), "PDF 经 PdfRenderer+OCR 未识别出「发票」：$text")
    }

    @Test
    fun endToEnd_indexSearchAndPersist() = runBlocking(Dispatchers.IO) {
        val beach = copyAsset("beach.jpg")
        val invoice = copyAsset("invoice.png")
        val dir = beach.parentFile!!
        val contract = File(dir, "contract.txt").apply { writeText("房屋租赁合同\n甲方：张三", Charsets.UTF_8) }

        val files = listOf(beach, invoice, contract).map { transferFile(it) }
        val analyzer = createContentAnalyzer()
        val index = createContentIndex()
        index.clear()
        try {
            val report = ContentIndexer(analyzer, index).run(files, scopeDir = dir.absolutePath, force = true)
            Log.i(
                TAG,
                "report=$report items=${index.load().map { "${it.name}:labels=${it.labels},ocr=${it.ocrText.take(40)},doc=${it.docText.take(40)}" }}"
            )
            assertEquals(3, report.indexed)
            assertEquals(0, report.failed, "failed=${report.failedMessages}")
            assertEquals(3, index.load().size)

            // 增量：mtime+size 未变时第二次全部跳过
            val second = ContentIndexer(analyzer, index).run(files, scopeDir = dir.absolutePath)
            assertEquals(3, second.skippedFresh)
            assertEquals(0, second.indexed)

            val searcher = ContentSearcher(index)
            val beachHits = searcher.search("海边")
            Log.i(TAG, "search(海边)=${beachHits.map { "${it.item.name}:${it.score}:${it.reasons}" }}")
            assertTrue(beachHits.any { it.item.name == "beach.jpg" }, "「海边」未命中 beach.jpg：$beachHits")

            val invoiceHits = searcher.search("发票")
            Log.i(TAG, "search(发票)=${invoiceHits.map { "${it.item.name}:${it.score}:${it.reasons}" }}")
            assertTrue(invoiceHits.any { it.item.name == "invoice.png" }, "「发票」未命中 invoice.png：$invoiceHits")

            val contractHits = searcher.search("合同")
            Log.i(TAG, "search(合同)=${contractHits.map { "${it.item.name}:${it.score}:${it.reasons}" }}")
            assertTrue(contractHits.any { it.item.name == "contract.txt" }, "「合同」未命中 contract.txt：$contractHits")

            // 持久化：新建索引实例重新从磁盘加载
            val reloaded = createContentIndex()
            val loaded = reloaded.load()
            assertEquals(3, loaded.size, "索引文件重新加载条数不符：$loaded")
            assertTrue(loaded.any { it.name == "beach.jpg" && it.labels.isNotEmpty() })
            assertTrue(loaded.any { it.name == "invoice.png" && it.ocrText.contains("发票") })
        } finally {
            index.clear()
        }
    }
}
