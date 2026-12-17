package homer.app.infra

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.JsonObject

/**
 * Runs one MCP tool call of `McpAgentTools`, `McpRunTools`, `QuestionsMcpToolFactory` or
 * `QuestionsMcpGroupTool`. Domain failures become isError tool results (so the LLM can read and
 * self-correct), never JSON-RPC protocol errors; CancellationException is coroutine machinery.
 */
internal inline fun runTool(block: () -> CallToolResult): CallToolResult =
    coRunCatching { block() }.getOrElse { e ->
        toolError("${e::class.simpleName}: ${e.message}")
    }

/** A successful tool result: [text] for the LLM, [structured] as its structured content. */
internal fun toolResult(
    text: String,
    structured: JsonObject,
): CallToolResult =
    CallToolResult(
        content = listOf(TextContent(text)),
        structuredContent = structured,
    )

/** An isError tool result carrying [message]. */
internal fun toolError(message: String?): CallToolResult =
    CallToolResult(
        content = listOf(TextContent(message ?: "Unknown error")),
        isError = true,
    )
