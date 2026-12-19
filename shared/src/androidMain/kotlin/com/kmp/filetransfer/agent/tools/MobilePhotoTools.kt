package com.kmp.filetransfer.agent.tools

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.requireAndroidAppContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * （仅 Android）列出本机相册照片（MediaStore，只读）。
 *
 * 返回路径指向应用缓存中的导出副本——MediaStore 的 content:// 无法直接用于文件发送，
 * 因此查询时按需拷贝到 `cacheDir/agent_photos`，使 path 可直接传给 send_files_to_peer。
 * 需要 READ_MEDIA_IMAGES（API 33+）或 READ_EXTERNAL_STORAGE（≤32）。
 */
class ListDevicePhotosTool : AgentTool {
    override val name = "list_device_photos"
    override val description =
        "（Android）列出本机相册中的照片，按拍摄时间降序；会自动把匹配照片的原图导出为应用缓存副本，" +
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
        val appCtx = requireAndroidAppContext()

        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (appCtx.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult.error(
                "没有相册访问权限，无法读取照片。请在 系统设置 → 应用 → 权限 → 照片 中允许访问后重试。"
            )
        }

        return withContext(Dispatchers.IO) {
            try {
                val photos = queryAndExport(appCtx, since, limit)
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

    private fun queryAndExport(ctx: Context, since: Long?, limit: Int): List<TransferFile> {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
        )
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        val cacheDir = File(ctx.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

        val result = mutableListOf<TransferFile>()
        ctx.contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)

            while (cursor.moveToNext() && result.size < limit) {
                val takenMs = if (cursor.isNull(takenCol)) 0L else cursor.getLong(takenCol)
                val addedMs = cursor.getLong(addedCol) * 1000L
                val createdAt = if (takenMs > 0) takenMs else addedMs
                if (since != null && createdAt < since) continue

                val id = cursor.getLong(idCol)
                val displayName = cursor.getString(nameCol) ?: "photo_$id.jpg"
                val expectedSize = cursor.getLong(sizeCol)
                val target = File(cacheDir, "${id}_${sanitizeFileName(displayName)}")

                val copied = if (target.isFile && target.length() > 0 && target.length() == expectedSize) {
                    true
                } else {
                    runCatching {
                        val uri = ContentUris.withAppendedId(collection, id)
                        ctx.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        } != null
                    }.getOrDefault(false)
                }
                if (!copied) continue

                result += TransferFile(
                    name = displayName,
                    path = target.absolutePath,
                    size = target.length(),
                    createdAt = createdAt,
                )
            }
        }
        return result
    }

    private fun sanitizeFileName(name: String): String =
        name.map { if (it.isLetterOrDigit() || it in "._-") it else '_' }.joinToString("")

    private companion object {
        const val CACHE_DIR_NAME = "agent_photos"
    }
}