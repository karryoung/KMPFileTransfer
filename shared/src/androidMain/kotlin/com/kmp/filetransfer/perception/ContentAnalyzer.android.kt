package com.kmp.filetransfer.perception

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.kmp.filetransfer.requireAndroidAppContext
import com.kmp.filetransfer.perception.db.ContentDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual fun createContentAnalyzer(): ContentAnalyzer = AndroidContentAnalyzer(requireAndroidAppContext())

actual fun perceptionIndexPath(): String =
    File(requireAndroidAppContext().filesDir, "content_index.json").absolutePath

actual fun contentIndexDbPath(): String =
    requireAndroidAppContext().getDatabasePath(CONTENT_DB_NAME).absolutePath

private const val CONTENT_DB_NAME = "content_index.db"

actual fun createContentIndex(): ContentIndex {
    val ctx = requireAndroidAppContext()
    val driver = AndroidSqliteDriver(ContentDatabase.Schema, ctx, CONTENT_DB_NAME)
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

/**
 * Android 端内容识别（全部端侧、离线）：
 * - 图片标签：ML Kit Image Labeling（bundled，不依赖 Google Play 服务下载模型）
 * - 图内文字：ML Kit Text Recognition Chinese（中英混合）
 * - 文档正文：txt/md 直读；PDF 用 PdfRenderer 渲染前几页后交给 OCR（PdfRenderer 只能光栅化，不能抽文字层）
 *
 * 图片先按最大边 2048 采样解码并应用 EXIF 旋转，避免大图 OOM 与旋转导致 OCR 失败。
 */
private class AndroidContentAnalyzer(private val ctx: Context) : ContentAnalyzer {

    override val capabilities = AnalyzerCapabilities(labels = true, ocr = true, docText = true)

    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0f).build())
    }
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    override suspend fun analyzeImage(path: String): ImageAnalysis = withContext(Dispatchers.IO) {
        val bitmap = decodeScaledBitmap(path) ?: return@withContext ImageAnalysis()
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val labels = runCatching {
                labeler.process(image).awaitTask()
                    .sortedByDescending { it.confidence }
                    .filter { it.confidence >= MIN_LABEL_CONFIDENCE }
                    .map { it.text.lowercase() }
                    .distinct()
                    .take(MAX_LABELS)
            }.getOrDefault(emptyList())
            val ocrText = runCatching {
                recognizer.process(image).awaitTask().text.trim()
            }.getOrDefault("")
            ImageAnalysis(labels = labels, ocrText = ocrText)
        } finally {
            bitmap.recycle()
        }
    }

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
                "pdf" -> ocrPdf(file)
                else -> null
            }
        }.getOrNull()
    }

    /** 渲染 PDF 前 [MAX_PDF_PAGES] 页（2x 缩放）后 OCR；扫描件与文字版 PDF 都能处理 */
    private suspend fun ocrPdf(file: File): String {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        descriptor.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val pageCount = minOf(renderer.pageCount, MAX_PDF_PAGES)
                val sb = StringBuilder()
                for (index in 0 until pageCount) {
                    renderer.openPage(index).use { page ->
                        val scale = 2f
                        val width = (page.width * scale).toInt().coerceAtLeast(1)
                        val height = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            val matrix = Matrix().apply { setScale(scale, scale) }
                            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val text = runCatching {
                                recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitTask().text
                            }.getOrDefault("").trim()
                            if (text.isNotEmpty()) {
                                if (sb.isNotEmpty()) sb.append('\n')
                                sb.append(text)
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    if (sb.length >= MAX_TEXT_CHARS) break
                }
                return sb.toString().take(MAX_TEXT_CHARS)
            }
        }
    }

    private fun decodeScaledBitmap(path: String): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_DIM || bounds.outHeight / sample > MAX_IMAGE_DIM) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null

        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return decoded
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { rotated ->
            if (rotated != decoded) decoded.recycle()
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        cont.invokeOnCancellation { /* ML Kit Task 不可取消，回调到达时协程已取消，resume 会被忽略 */ }
    }

    private companion object {
        const val MAX_IMAGE_DIM = 2048
        const val MAX_LABELS = 12
        const val MIN_LABEL_CONFIDENCE = 0.3f
        const val MAX_PDF_PAGES = 3
        const val MAX_TEXT_CHARS = 20_000
    }
}
