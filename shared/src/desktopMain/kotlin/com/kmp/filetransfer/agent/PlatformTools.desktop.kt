package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.tools.DetectUsbDevicesTool
import com.kmp.filetransfer.agent.tools.ImportPhotosTool
import com.kmp.filetransfer.agent.tools.ListDevicePhotosTool

actual fun platformTools(ctx: ToolContext): List<AgentTool> = listOf(
    DetectUsbDevicesTool(),
    ListDevicePhotosTool(),
    ImportPhotosTool(),
)
