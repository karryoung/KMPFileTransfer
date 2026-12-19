package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import com.kmp.filetransfer.perception.ContentIndexer
import com.kmp.filetransfer.perception.ContentKinds
import com.kmp.filetransfer.perception.ContentSearcher
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 为目录下的图片/文档建立本地内容索引（只读用户文件、只写本机私有索引，无需确认门）。
 *
 * 增量优先：本地 JSON 索引持久化保留历史识别结果；同 path 且 kind/mtime/size 未变的条目直接跳过，
 * 只有新增或变更的文件才重新跑端侧识别，并把结果增量写回。不向模型暴露强制全量重建开关，
 * 避免模型在普通图片搜索时反复触发全量打标/OCR。
 * 进度通过 ctx.onProgress 回传（0.0~1.0），由 UI 展示「正在执行 build_content_index 45%」。
 */
class BuildContentIndexTool : AgentTool {
    override val name = "build_content_index"
    override val description =
        "为指定目录下的图片和文档建立/增量更新本机内容索引（端侧识别图片标签、OCR 图内文字、提取文档正文），" +
            "索引只保存在本机、不上传。已索引且未变化的文件会自动跳过，只分析新增/修改的文件，可放心重复调用。" +
            "用户要按内容查找照片/文件而 semantic_search 提示尚未建立索引或刚新增文件时，调用本工具做增量同步即可。"

    override val parameters = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("dir", buildJsonObject {
                put("type", "string")
                put("description", "绝对目录路径；省略时使用应用的接收文件目录")
            })
            put("limit", buildJsonObject {
                put("type", "number")
                put("description", "最多处理的文件数，默认 200，上限 500")
            })
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val perception = ctx.perception ?: return ToolResult.error("当前平台未启用内容索引能力。")
        val dir = args.stringArg("dir")?.takeIf { it.isNotBlank() } ?: ctx.dataSource.storageDirectory
        val limit = (args.longArg("limit") ?: 200L).toInt().coerceIn(1, 500)

        val files = try {
            ctx.dataSource.listLocalFiles(dir, ContentKinds.supportedExtensions, null, limit)
        } catch (e: Exception) {
            return ToolResult.error("读取目录失败：${e.message}")
        }
        if (files.isEmpty()) {
            return ToolResult.success(
                "目录 $dir 下没有找到可索引的图片或文档（支持 ${ContentKinds.supportedExtensions.joinToString("/")}）。"
            )
        }

        val indexer = ContentIndexer(perception.analyzer, perception.index)
        // 返回条数达到 limit 时无法判断目录内是否还有更多文件，跳过剪枝以免误删已有索引
        val mayBeTruncated = files.size >= limit
        val report = indexer.run(files, scopeDir = dir, pruneStale = !mayBeTruncated) { done, total ->
            ctx.onProgress(if (total > 0) done.toFloat() / total else 0f)
        }

        val summary = buildString {
            append("内容索引完成：共扫描 ${report.total} 个文件，索引 ${report.indexed} 个，跳过 ${report.skippedFresh} 个（已是最新，复用本地索引）")
            if (report.pruned > 0) append("，清理 ${report.pruned} 个失效条目")
            if (report.unsupported > 0) {
                append("；其中 ${report.unsupported} 个因当前平台缺少对应识别能力，仅索引了文件名")
            }
            if (report.failed > 0) {
                append("；失败 ${report.failed} 个（${report.failedMessages.take(3).joinToString("；")}）")
            }
            append("。")
        }
        val total = perception.index.load().size
        return ToolResult.success("$summary\n索引现有 $total 条记录，可用 semantic_search 按内容检索。")
    }
}

/**
 * 按内容检索本机已建索引的照片/文档（纯离线、只读，无需确认门）。
 * 命中结果返回真实路径，可直接传给 send_files_to_peer（发送仍会走确认门）。
 */
class SemanticSearchTool : AgentTool {
    override val name = "semantic_search"
    override val description =
        "按内容检索本机已建索引的照片和文档（离线）：匹配图片标签、图内 OCR 文字、文档正文和文件名。" +
            "返回的文件路径可直接传给 send_files_to_peer。若提示尚未建立索引，先调用 build_content_index。"

    override val parameters = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("query", buildJsonObject {
                put("type", "string")
                put("description", "检索关键词，如 海边、发票、合同、身份证（不要带“帮我找”等指令词）")
            })
            put("kind", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray {
                    add(JsonPrimitive(ContentKinds.PHOTO))
                    add(JsonPrimitive(ContentKinds.DOCUMENT))
                })
                put("description", "限定类型：photo=图片，document=文档；省略表示全部")
            })
            put("since", buildJsonObject {
                put("type", "number")
                put("description", "仅返回文件时间不早于该毫秒时间戳的结果")
            })
            put("topK", buildJsonObject {
                put("type", "number")
                put("description", "最多返回条数，默认 10，上限 30")
            })
        })
        put("required", buildJsonArray { add(JsonPrimitive("query")) })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val perception = ctx.perception ?: return ToolResult.error("当前平台未启用内容索引能力。")
        val query = args.stringArg("query")?.trim().orEmpty()
        if (query.isEmpty()) return ToolResult.error("缺少 query 参数，请提供要检索的关键词。")
        val kind = args.stringArg("kind")?.trim()?.takeIf { it == ContentKinds.PHOTO || it == ContentKinds.DOCUMENT }
        val since = args.longArg("since")
        val topK = (args.longArg("topK") ?: 10L).toInt().coerceIn(1, 30)

        val indexSize = perception.index.load().size
        if (indexSize == 0) {
            return ToolResult.success(
                "尚未建立内容索引。请先调用 build_content_index（默认目录 ${ctx.dataSource.storageDirectory}）建立索引，再调用 semantic_search。"
            )
        }

        val hits = ContentSearcher(perception.index).search(query, kind = kind, since = since, topK = topK)
        if (hits.isEmpty()) {
            return ToolResult.success(
                "内容索引（共 $indexSize 条）中没有找到与“$query”匹配的文件" +
                    "（类型=${kind ?: "全部"}${since?.let { "，since=$it" } ?: ""}）。" +
                    "可以换一个更短的关键词；若刚新增了照片/文件，先用 list_device_photos（移动端相册）或直接对目录调用 " +
                    "build_content_index 做增量同步（只分析新增/变更文件，不会重复识别已有索引）。"
            )
        }

        val lines = hits.joinToString("\n") { hit ->
            val item = hit.item
            "- ${item.name}（${item.kind}，${item.size} 字节，时间=${item.mtime}）路径=${item.path} 命中：${hit.reasons.joinToString("、")}"
        }
        val imagePaths = hits
            .filter { it.item.kind == ContentKinds.PHOTO }
            .map { it.item.path }
            .distinct()
        return ToolResult.success(
            "找到 ${hits.size} 个匹配“$query”的文件（索引共 $indexSize 条）：\n$lines\n路径可直接传给 send_files_to_peer。",
            imagePaths = imagePaths,
        )
    }
}
