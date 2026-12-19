package com.kmp.filetransfer.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image
import java.io.File

actual fun decodeLocalImage(path: String, maxDim: Int): ImageBitmap? = runCatching {
    val file = File(path)
    if (!file.isFile) return null
    val bytes = file.readBytes()
    if (bytes.isEmpty()) return null
    Image.makeFromEncoded(bytes).toComposeImageBitmap()
}.getOrNull()
