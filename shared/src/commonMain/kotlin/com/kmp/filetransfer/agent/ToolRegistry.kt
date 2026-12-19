package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.FunctionSpec
import com.kmp.filetransfer.agent.dto.ToolSpec

/** 工具注册表：按名查找 + 生成提交给模型的 tools schema */
class ToolRegistry(tools: List<AgentTool>) {
    private val byName: Map<String, AgentTool> = tools.associateBy { it.name }
    val all: List<AgentTool> = tools

    operator fun get(name: String): AgentTool? = byName[name]

    fun schemas(): List<ToolSpec> = all.map {
        ToolSpec(
            function = FunctionSpec(
                name = it.name,
                description = it.description,
                parameters = it.parameters,
            )
        )
    }
}
