package com.kmp.filetransfer.perception

import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopContentAnalyzerTest {

    private fun tempDir(): File = Files.createTempDirectory("kmp-perception-test").toFile()

    @Test
    fun capabilities_desktopOnlyDocText() {
        val caps = createContentAnalyzer().capabilities
        assertFalse(caps.labels)
        assertFalse(caps.ocr)
        assertTrue(caps.docText)
    }

    @Test
    fun extractDocText_txtAndMd() = runTest {
        val dir = tempDir()
        val txt = File(dir, "合同.txt").apply { writeText("房屋租赁合同\n甲方：张三", Charsets.UTF_8) }
        val md = File(dir, "notes.md").apply { writeText("# 会议纪要\n- 讨论发票", Charsets.UTF_8) }
        val analyzer = createContentAnalyzer()

        assertTrue(analyzer.extractDocText(txt.absolutePath)!!.contains("甲方：张三"))
        assertTrue(analyzer.extractDocText(md.absolutePath)!!.contains("发票"))
    }

    @Test
    fun extractDocText_pdf() = runTest {
        val dir = tempDir()
        val pdf = File(dir, "invoice.pdf")
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 12f)
                stream.newLineAtOffset(50f, 700f)
                stream.showText("Invoice total 100")
                stream.endText()
            }
            doc.save(pdf)
        }
        val text = createContentAnalyzer().extractDocText(pdf.absolutePath)
        assertTrue(text != null && text.contains("Invoice total 100"), "extracted=$text")
    }

    @Test
    fun extractDocText_missingOrUnsupported_returnsNull() = runTest {
        val dir = tempDir()
        val analyzer = createContentAnalyzer()
        assertNull(analyzer.extractDocText(File(dir, "missing.pdf").absolutePath))
        assertNull(analyzer.extractDocText(File(dir, "data.bin").apply { writeText("x") }.absolutePath))
    }

    @Test
    fun analyzeImage_unsupported_returnsEmpty() = runTest {
        val result = createContentAnalyzer().analyzeImage("/any/photo.jpg")
        assertTrue(result.labels.isEmpty())
        assertTrue(result.ocrText.isEmpty())
    }

    @Test
    fun perceptionIndexPath_pointsToDedicatedFile() {
        assertTrue(perceptionIndexPath().endsWith("content_index.json"))
        assertTrue(contentIndexDbPath().endsWith("content_index.db"))
    }
}
