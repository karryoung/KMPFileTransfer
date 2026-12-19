package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.tools.ListDevicePhotosTool

/** iOS 端专属工具：本机相册照片（Photos 框架） */
actual fun platformTools(ctx: ToolContext): List<AgentTool> = listOf(
    ListDevicePhotosTool(),
)