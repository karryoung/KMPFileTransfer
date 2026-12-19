package com.kmp.filetransfer.agent

/**
 * 平台专属工具。
 *
 * Desktop 提供 USB 设备相关工具；Android/iOS 目前返回空列表。
 * 通过 expect/actual 让 commonMain 的编排层无需感知平台差异。
 */
expect fun platformTools(ctx: ToolContext): List<AgentTool>
