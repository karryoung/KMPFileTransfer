@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import com.kmp.filetransfer.model.TransferFile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.*
import platform.Photos.*
import kotlin.coroutines.resume

/**
 * （仅 iOS）列出本机相册照片（Photos 框架，只读）。
 *
 * PHAsset 没有文件路径，因此按需把原图数据导出到应用 caches 目录（agent_photos），
 * 使返回的 path 可直接传给 send_files_to_peer。需要在 Info.plist 中声明
 * NSPhotoLibraryUsageDescription，首次调用会触发系统授权弹窗。
 */
class ListDevicePhotosTool : AgentTool {
    override val name = "list_device_photos"
    override val description =
        "（iOS）列出本机相册中的照片，按拍摄时间降序；会自动把匹配照片的原图导出为应用缓存副本，" +
            "返回的 path 可直接用于 send_files_to_peer。"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("since", buildJsonObject {
                put("type", "number")
                put("description", "仅返回拍摄时间不早于该毫秒时间戳的照片")
            })
            put("limit", buildJsonObject {
                put("type", "number")
                put("description", "最多返回条数，默认 20，上限 50")
            })
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val since = args.longArg("since")
        val limit = (args.longArg("limit") ?: 20L).toInt().coerceIn(1, 50)

        val status = ensurePhotoAccess()
        val allowed = status == PHAuthorizationStatusAuthorized ||
            status == PHAuthorizationStatusLimited
        if (!allowed) {
            return ToolResult.error(
                "没有相册访问权限，无法读取照片。请在 系统设置 → 隐私与安全性 → 照片 中允许本应用访问后重试。"
            )
        }

        return withContext(Dispatchers.Default) {
            try {
                val photos = exportPhotos(since, limit)
                if (photos.isEmpty()) {
                    ToolResult.success("本机相册中没有符合条件的照片。")
                } else {
                    val lines = photos.joinToString("\n") {
                        "- ${it.name} (${it.formattedSize}) 拍摄时间戳=${it.createdAt} 路径=${it.path}"
                    }
                    ToolResult.success("找到 ${photos.size} 张照片（已导出缓存副本）：\n$lines")
                }
            } catch (e: Exception) {
                ToolResult.error("读取相册失败：${e.message}")
            }
        }
    }

    private suspend fun ensurePhotoAccess(): PHAuthorizationStatus {
        val current = PHPhotoLibrary.authorizationStatus()
        if (current != PHAuthorizationStatusNotDetermined) return current
        return suspendCancellableCoroutine { cont ->
            PHPhotoLibrary.requestAuthorization { status ->
                if (cont.isActive) cont.resume(status)
            }
        }
    }

    private suspend fun exportPhotos(since: Long?, limit: Int): List<TransferFile> {
        val cacheDir = cacheDirectory()
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = cacheDir,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )

        val fetchOptions = PHFetchOptions().apply {
            sortDescriptors = listOf(
                NSSortDescriptor.sortDescriptorWithKey("creationDate", ascending = false)
            )
        }
        val assets = PHAsset.fetchAssetsWithMediaType(PHAssetMediaTypeImage, fetchOptions)

        val result = mutableListOf<TransferFile>()
        val total = assets.count.toInt()
        var index = 0
        while (index < total && result.size < limit) {
            val asset = assets.objectAtIndex(index.toULong()) as? PHAsset
            index++
            if (asset == null) continue

            val createdAt = ((asset.creationDate?.timeIntervalSince1970) ?: 0.0)
                .times(1000).toLong()
            if (since != null && createdAt < since) continue

            val exported = exportAsset(asset, cacheDir, index, createdAt) ?: continue
            result += exported
        }
        return result
    }

    private suspend fun exportAsset(
        asset: PHAsset,
        cacheDir: String,
        index: Int,
        createdAt: Long,
    ): TransferFile? {
        val payload = requestImageData(asset) ?: return null
        val (data, uti) = payload
        if (data.length == 0UL) return null

        val fileName = "photo_${createdAt}_$index.${extensionFromUti(uti)}"
        val path = "$cacheDir/$fileName"
        if (!data.writeToFile(path, atomically = true)) return null

        return TransferFile(
            name = fileName,
            path = path,
            size = data.length.toLong(),
            createdAt = createdAt,
        )
    }

    /** 拉取原图数据与 UTI（用于确定扩展名）；失败或用户取消返回 null */
    private suspend fun requestImageData(asset: PHAsset): Pair<NSData, String?>? =
        suspendCancellableCoroutine { cont ->
            val options = PHImageRequestOptions().apply {
                version = PHImageRequestOptionsVersionCurrent
                deliveryMode = PHImageRequestOptionsDeliveryModeHighQualityFormat
                networkAccessAllowed = true
            }
            PHImageManager.defaultManager().requestImageDataAndOrientationForAsset(
                asset = asset,
                options = options,
            ) { data, uti, _, _ ->
                if (!cont.isActive) return@requestImageDataAndOrientationForAsset
                cont.resume(if (data != null) data to uti else null)
            }
        }

    private fun cacheDirectory(): String {
        val base = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: "/tmp"
        return "$base/agent_photos"
    }

    private fun extensionFromUti(uti: String?): String = when (uti) {
        "public.jpeg", "public.jpeg-2000" -> "jpg"
        "public.heic", "public.heif" -> "heic"
        "public.png" -> "png"
        "com.compuserve.gif" -> "gif"
        "public.tiff" -> "tiff"
        else -> "jpg"
    }
}