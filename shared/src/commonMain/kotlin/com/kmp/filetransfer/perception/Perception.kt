package com.kmp.filetransfer.perception

/**
 * 感知层持有器：把平台 Analyzer 与本地索引打包注入 ToolContext。
 *
 * 生产环境由 AgentViewModel 构造一次（默认平台实现）；测试注入 Fake/内存实现，避免触碰真实磁盘。
 */
class Perception(
    val analyzer: ContentAnalyzer = createContentAnalyzer(),
    val index: ContentIndex = createContentIndex(),
)
