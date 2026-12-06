package com.newoether.agora.tool

import com.newoether.agora.api.OnionBridge
import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.sandbox.SandboxManager
import com.newoether.agora.sandbox.SandboxManagerFactory
import com.newoether.agora.util.Constants
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Tor tools: `onion_search` (Ahmia) and `onion_web_fetch`.
 *
 * Both go through the user's own Tor SOCKS proxy (default `localhost:9050`, e.g. Orbot), not
 * through an embedded Tor client. They are deliberately separate from the clearnet
 * `web_search`/`web_fetch` tools: a model that wants dark-web results must ask for them
 * explicitly, and the proxy address is a user setting, not a model-controlled argument.
 */
class OnionToolProvider(
    private val sandboxFactory: SandboxManagerFactory? = null,
) : ToolProvider {

    private val sandbox: SandboxManager? by lazy {
        runCatching { sandboxFactory?.create() }.getOrNull()
    }

    private val available: Boolean by lazy {
        runCatching { sandboxFactory?.isAvailable() == true }.getOrDefault(false)
    }

    override fun definitions(ctx: GenerationContext): List<ToolDefinition> {
        if (!available) return emptyList()
        return buildList {
            if (ctx.onionSearchEnabled) add(searchDefinition())
            if (ctx.onionFetchEnabled) add(fetchDefinition())
        }
    }

    private fun searchDefinition() = ToolDefinition(function = ToolFunction(
        name = "onion_search",
        description = "Search the Tor network (Ahmia, with fallbacks) through the user's Tor proxy. " +
            "Use this for onion/hidden-service queries, not for clearnet web search.",
        parameters = ToolParameters(
            properties = mapOf(
                "query" to ToolProperty("string", "Search query."),
                "num_results" to ToolProperty("integer", "Number of results to return (1-10, default 5)."),
            ),
            required = listOf("query"),
        ),
    ))

    private fun fetchDefinition() = ToolDefinition(function = ToolFunction(
        name = "onion_web_fetch",
        description = "Fetch a page (including .onion addresses) through the user's Tor proxy and return readable text.",
        parameters = ToolParameters(
            properties = mapOf(
                "url" to ToolProperty("string", "The URL to fetch, clearnet or .onion."),
                "maxChars" to ToolProperty("integer", "Maximum characters of text (default 8000, max 100000)."),
            ),
            required = listOf("url"),
        ),
    ))

    override fun handles(name: String): Boolean = name in setOf("onion_search", "onion_web_fetch")

    override suspend fun execute(
        name: String,
        arguments: String,
        ctx: GenerationContext,
    ): String = withContext(Dispatchers.IO) {
        if (!available) return@withContext errorJson("sandbox_unavailable", "Local Sandbox is not available in this build.")
        val manager = sandbox ?: return@withContext errorJson("sandbox_unavailable", "Local Sandbox is not available.")
        val args = runCatching {
            Json.parseToJsonElement(arguments.ifBlank { "{}" }).jsonObject
        }.getOrNull() ?: return@withContext errorJson("bad_arguments", "Arguments must be a JSON object.")
        val proxy = ctx.onionProxy.ifBlank { "localhost:9050" }
        return@withContext try {
            when (name) {
                "onion_search" -> executeSearch(args, proxy, manager, ctx)
                "onion_web_fetch" -> executeFetch(args, proxy, manager)
                else -> errorJson("unknown_tool", name)
            }
        } catch (e: Exception) {
            errorJson("onion_error", e.message ?: e::class.simpleName.orEmpty())
        }
    }

    private suspend fun executeSearch(
        args: JsonObject,
        proxy: String,
        manager: SandboxManager,
        ctx: GenerationContext,
    ): String {
        val query = (args["query"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: return errorJson("no_query", "The query parameter is required.")
        val limit = ((args["num_results"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 5).coerceIn(1, 10)
        return OnionBridge(manager).search(query, limit, proxy).json
    }

    private suspend fun executeFetch(
        args: JsonObject,
        proxy: String,
        manager: SandboxManager,
    ): String {
        val url = (args["url"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: return errorJson("no_url", "The url parameter is required.")
        val maxChars = ((args["maxChars"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 8000)
            .coerceIn(1, 100_000)
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return errorJson("unsupported_scheme", "Only http:// and https:// URLs are supported.")
        }
        return OnionBridge(manager).fetch(url, maxChars, proxy).json
    }

    private fun errorJson(code: String, message: String): String = buildJsonObject {
        put("type", "onion")
        put("error", code)
        put("message", message)
    }.toString()
}
