package com.kmp.filetransfer.perception

/**
 * 端侧内容识别能力（Tier 1）。
 *
 * 三端通过 [createContentAnalyzer] 各自提供原生实现：
 * - Android：ML Kit Image Labeling + Text Recognition（中文 OCR），PDF 渲染后 OCR
 * - iOS：系统 Vision（VNClassifyImageRequest + VNRecognizeTextRequest）+ PDFKit
 * - Desktop：仅文档正文（txt/md/PDFBox），图片识别能力位为 false
 *
 * 能力位允许单端降级：索引器会按 [capabilities] 跳过不支持的识别步骤，只保留文件名等元数据。
 */
data class AnalyzerCapabilities(
    val labels: Boolean = false,
    val ocr: Boolean = false,
    val docText: Boolean = false,
)

/** 单张图片的分析结果：标签（英文小写）+ 图内 OCR 文字 */
data class ImageAnalysis(
    val labels: List<String> = emptyList(),
    val ocrText: String = "",
)

interface ContentAnalyzer {
    val capabilities: AnalyzerCapabilities

    /** 识别图片标签与图内文字；无能力时应返回空结果而不是抛异常 */
    suspend fun analyzeImage(path: String): ImageAnalysis

    /** 提取文档正文（PDF/txt/md）；不支持的类型或提取失败返回 null */
    suspend fun extractDocText(path: String): String?
}

/** 无任何识别能力的 Analyzer：Desktop/测试/降级场景使用（仍可索引文件名） */
class UnsupportedContentAnalyzer : ContentAnalyzer {
    override val capabilities = AnalyzerCapabilities()
    override suspend fun analyzeImage(path: String): ImageAnalysis = ImageAnalysis()
    override suspend fun extractDocText(path: String): String? = null
}

/** 平台原生 Analyzer 工厂（与 createSpeechToText / createSecretStore 相同的 expect/actual 模式） */
expect fun createContentAnalyzer(): ContentAnalyzer
