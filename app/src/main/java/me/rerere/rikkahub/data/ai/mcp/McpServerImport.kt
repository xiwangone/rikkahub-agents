package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard

/**
 * MCP Server JSON 导入解析结果。
 * @property configs 通过校验、可导入的配置。
 * @property rejectedCount 被跳过的条目数（名称为空、缺 URL 或 URL 不合法），
 *   调用方必须把该计数提示给用户，不能静默吞掉。
 */
data class McpImportParseResult(
    val configs: List<McpServerConfig>,
    val rejectedCount: Int,
)

/**
 * 解析标准 `mcpServers` JSON 配置。URL 与保存校验同口径过 [McpUrlGuard]
 * （UI 导入为交互场景，headless=false，本机 loopback 地址保持可用）；
 * 不合法条目过滤并计数，由调用方给可见反馈。
 */
fun parseMcpServersFromJson(json: String): McpImportParseResult {
    val root = Json.parseToJsonElement(json).jsonObject
    val mcpServers = root["mcpServers"]?.jsonObject
        ?: return McpImportParseResult(emptyList(), rejectedCount = 0)
    var rejected = 0
    val configs = mcpServers.entries.mapNotNull { (name, element) ->
        val obj = element.jsonObject
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "streamable_http"
        val url = obj["url"]?.jsonPrimitive?.contentOrNull
        if (name.isBlank() || url == null ||
            McpUrlGuard.check(url, headless = false) is McpUrlGuard.Result.Reject
        ) {
            rejected++
            return@mapNotNull null
        }
        val headers =
            obj["headers"]?.jsonObject?.entries?.map { (k, v) ->
                k to (v.jsonPrimitive.contentOrNull ?: "")
            } ?: emptyList()
        val commonOptions = McpCommonOptions(name = name, headers = headers)
        when (type) {
            "sse" -> McpServerConfig.SseTransportServer(commonOptions = commonOptions, url = url)
            else -> McpServerConfig.StreamableHTTPServer(commonOptions = commonOptions, url = url)
        }
    }
    return McpImportParseResult(configs, rejected)
}
