package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.tools.ListDevicePhotosTool

/** Android 端专属工具：本机相册照片（MediaStore） */
actual fun platformTools(ctx: ToolContext): List<AgentTool> = listOf(
    ListDevicePhotosTool(),
)