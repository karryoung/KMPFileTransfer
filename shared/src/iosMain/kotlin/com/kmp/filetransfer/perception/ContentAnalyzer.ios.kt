@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.perception

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.refTo
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
// NSData.dataWithContentsOfFile / dataWithBytes / writeToFile 等类方法与 block 映射为
// Foundation 包级扩展函数，必须通配导入才能解析（与 PlatformActual.ios.kt 保持一致）
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.*
import platform.ImageIO.kCGImagePropertyOrientationDown
import platform.ImageIO.kCGImagePropertyOrientationDownMirrored
import platform.ImageIO.kCGImagePropertyOrientationLeft
import platform.ImageIO.kCGImagePropertyOrientationLeftMirrored
import platform.ImageIO.kCGImagePropertyOrientationRight
import platform.ImageIO.kCGImagePropertyOrientationRightMirrored
import platform.ImageIO.kCGImagePropertyOrientationUp
import platform.ImageIO.kCGImagePropertyOrientationUpMirrored
import platform.PDFKit.PDFDocument
import platform.PDFKit.PDFPage
import platform.PDFKit.kPDFDisplayBoxMediaBox
import platform.UIKit.UIImage
import platform.UIKit.UIImageOrientation
import platform.Vision.VNClassifyImageRequest
import platform.Vision.VNClassificationObservation
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRequestTextRecognitionLevelAccurate
import platform.posix.memcpy

actual fun createContentAnalyzer(): ContentAnalyzer = IosContentAnalyzer()

actual fun perceptionIndexPath(): String {
    val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: NSTemporaryDirectory()
    return "$base/KMPFileTransfer/content_index.json"
}

actual fun contentIndexDbPath(): String {
    val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: NSTemporaryDirectory()
    return "$base/databases/content_index.db"
}

actual fun createContentIndex(): ContentIndex {
    val driver = NativeSqliteDriver(ContentDatabase.Schema, "content_index.db")
    return LegacyJsonMigratingContentIndex(
        delegate = SqlContentIndex(ContentDatabase(driver)),
        legacyPath = perceptionIndexPath(),
        readLegacyText = { p ->
            withContext(Dispatchers.Default) {
                runCatching {
                    val data = NSData.dataWithContentsOfFile(p) ?: return@runCatching null
                    val size = data.length.toInt()
                    if (size <= 0) return@runCatching ""
                    val bytes = ByteArray(size)
                    memcpy(bytes.refTo(0), data.bytes, data.length)
                    bytes.decodeToString()
                }.getOrNull()
            }
        },
        markMigrated = { p ->
            withContext(Dispatchers.Default) {
                runCatching {
                    val fm = NSFileManager.defaultManager
                    if (fm.fileExistsAtPath(p)) {
                        val bak = "$p.bak"
                        if (fm.fileExistsAtPath(bak)) fm.removeItemAtPath(bak, error = null)
                        fm.moveItemAtPath(p, toPath = bak, error = null)
                    }
                }
                Unit
            }
        },
    )
}

/**
 * iOS 端内容识别（系统框架自带，安装包 ≈ 0 增量）：
 * - 图片标签：Vision `VNClassifyImageRequest`
 * - 图内文字：Vision `VNRecognizeTextRequest`（zh-Hans + en-US，accurate）
 * - 文档正文：txt/md 直读；PDF 用 PDFKit `PDFDocument.string` 取文本层
 *
 * 注意：`VNImageRequestHandler.performRequests` 为同步阻塞调用，放到 Dispatchers.Default；
 * 回调/结果在同一线程收敛后才 resume。
 */
private class IosContentAnalyzer : ContentAnalyzer {

    override val capabilities = AnalyzerCapabilities(labels = true, ocr = true, docText = true)

    override suspend fun analyzeImage(path: String): ImageAnalysis = withContext(Dispatchers.Default) {
        if (path.isBlank()) return@withContext ImageAnalysis()
        runCatching {
            val data = NSData.dataWithContentsOfFile(path) ?: return@runCatching ImageAnalysis()
            if (data.length == 0UL) return@runCatching ImageAnalysis()
            val classify = VNClassifyImageRequest()
            val ocr = newOcrRequest()
            // 传入 EXIF 方向，避免竖拍照片原始像素横躺导致 OCR/分类失败（对齐 Android 旋转处理）
            val orientation = imageOrientation(data)
            val handler = VNImageRequestHandler(data, orientation, emptyMap<Any?, Any>())
            val performed = handler.performRequests(listOf(classify, ocr), null)
            if (!performed) return@runCatching ImageAnalysis()

            val labels = classify.results
                .orEmpty()
                .filterIsInstance<VNClassificationObservation>()
                .filter { it.confidence >= MIN_LABEL_CONFIDENCE }
                .sortedByDescending { it.confidence }
                .map { it.identifier.lowercase() }
                .distinct()
                .take(MAX_LABELS)

            ImageAnalysis(labels = labels, ocrText = extractOcrText(ocr))
        }.getOrDefault(ImageAnalysis())
    }

    override suspend fun extractDocText(path: String): String? = withContext(Dispatchers.Default) {
        if (path.isBlank()) return@withContext null
        val ext = path.substringAfterLast('.', "").lowercase()
        runCatching {
            when (ext) {
                "txt", "md" -> {
                    val data = NSData.dataWithContentsOfFile(path) ?: return@runCatching null
                    val size = data.length.toInt()
                    if (size <= 0) return@runCatching ""
                    val bytes = ByteArray(size)
                    memcpy(bytes.refTo(0), data.bytes, data.length)
                    bytes.decodeToString()
                }
                // 与 Android 对齐：先取 PDF 文字层；扫描件/无文字层时渲染页面后走 Vision OCR
                "pdf" -> PDFDocument(NSURL.fileURLWithPath(path))?.let { extractPdfText(it) }
                else -> null
            }
        }.getOrNull()?.take(MAX_TEXT_CHARS)
    }

    private fun newOcrRequest(): VNRecognizeTextRequest = VNRecognizeTextRequest().apply {
        recognitionLevel = VNRequestTextRecognitionLevelAccurate
        recognitionLanguages = listOf("zh-Hans", "en-US")
        usesLanguageCorrection = true
    }

    private fun extractOcrText(ocr: VNRecognizeTextRequest): String = buildString {
        ocr.results
            .orEmpty()
            .filterIsInstance<VNRecognizedTextObservation>()
            .forEach { observation ->
                val line = (observation.topCandidates(1u).firstOrNull() as? VNRecognizedText)
                    ?.string?.trim()
                if (!line.isNullOrEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(line)
                }
            }
    }

    private fun imageOrientation(data: NSData): UInt {
        val image = UIImage.imageWithData(data) ?: return kCGImagePropertyOrientationUp
        return when (image.imageOrientation) {
            UIImageOrientation.UIImageOrientationDown -> kCGImagePropertyOrientationDown
            UIImageOrientation.UIImageOrientationLeft -> kCGImagePropertyOrientationLeft
            UIImageOrientation.UIImageOrientationRight -> kCGImagePropertyOrientationRight
            UIImageOrientation.UIImageOrientationUpMirrored -> kCGImagePropertyOrientationUpMirrored
            UIImageOrientation.UIImageOrientationDownMirrored -> kCGImagePropertyOrientationDownMirrored
            UIImageOrientation.UIImageOrientationLeftMirrored -> kCGImagePropertyOrientationLeftMirrored
            UIImageOrientation.UIImageOrientationRightMirrored -> kCGImagePropertyOrientationRightMirrored
            else -> kCGImagePropertyOrientationUp
        }
    }

    private fun extractPdfText(document: PDFDocument): String {
        val pageCount = minOf(document.pageCount.toInt(), MAX_PDF_PAGES)
        val sb = StringBuilder()
        for (index in 0 until pageCount) {
            val page = document.pageAtIndex(index.toULong()) ?: continue
            val textLayer = page.string?.trim().orEmpty()
            val text = if (textLayer.isNotEmpty()) textLayer else ocrPdfPage(page)
            if (text.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(text)
            }
            if (sb.length >= MAX_TEXT_CHARS) break
        }
        return sb.toString().take(MAX_TEXT_CHARS)
    }

    private fun ocrPdfPage(page: PDFPage): String {
        val bounds = page.boundsForBox(kPDFDisplayBoxMediaBox)
        val width = bounds.useContents { size.width }
        val height = bounds.useContents { size.height }
        if (width <= 0.0 || height <= 0.0) return ""
        val maxSide = maxOf(width, height)
        val scale = minOf(2.0, MAX_PDF_RENDER_DIM / maxSide)
        val thumbnail = page.thumbnailOfSize(
            CGSizeMake(width * scale, height * scale),
            forBox = kPDFDisplayBoxMediaBox,
        )
        val cgImage = thumbnail.CGImage ?: return ""
        val ocr = newOcrRequest()
        val handler = VNImageRequestHandler(cgImage, kCGImagePropertyOrientationUp, emptyMap<Any?, Any>())
        if (!handler.performRequests(listOf(ocr), null)) return ""
        return extractOcrText(ocr)
    }

    private companion object {
        const val MAX_LABELS = 12
        const val MIN_LABEL_CONFIDENCE = 0.25f
        const val MAX_TEXT_CHARS = 20_000
        const val MAX_PDF_PAGES = 3
        const val MAX_PDF_RENDER_DIM = 2048.0
    }
}
