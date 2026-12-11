package dev.arohi.agent.agent

import dev.arohi.agent.net.TavilyManager
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

const val WEB_TOOLS_OWNER = "web"
private const val DEFAULT_RESULTS = 5
private const val MAX_RESULTS = 15

/** How much of an extracted page is kept, so one big page cannot flood the model. */
private const val MAX_EXTRACT_CHARS = 20_000

/** How much of a crawled page is kept per page. */
private const val MAX_CRAWL_CHARS = 15_000

/**
 * Tools that let the agent and workers search the live web, read pages, map/crawl sites and run
 * research. Tavily is used with round-robin rotation and fallback across all enabled API accounts.
 * When no API key is configured, search and extract fall back to keyless (rate-limited) mode.
 */
fun webTools(tavily: TavilyManager): List<AgentTool> = listOf(
    AgentTool(
        name = "web_search",
        description = "Search the live web. Use it for current facts, library documentation, errors and release notes. " +
            "With include_answer the search engine also returns a short written answer built from the sources. " +
            "Works even without an API key (keyless, rate-limited).",
        parameters = schema(
            "query" to str("What to search for"),
            "max_results" to int("How many results, 1 to $MAX_RESULTS, default $DEFAULT_RESULTS"),
            "deep" to bool("True for a slower, more precise search, useful for hard coding problems"),
            "include_answer" to bool("True to also get a short answer written from the sources"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val query = args.need("query").trim()
        val limit = (args.integer("max_results") ?: DEFAULT_RESULTS).coerceIn(1, MAX_RESULTS)
        val deep = args.boolean("deep") == true
        val answer = args.boolean("include_answer") == true
        val reply = try {
            tavily.search(query, limit, if (deep) "advanced" else "basic", answer)
        } catch (_: ToolException) {
            // Fallback to keyless when no key is configured
            tavily.searchKeyless(query, limit, if (deep) "advanced" else "basic", answer)
        }
        ok {
            put("query", query)
            (reply["answer"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { put("answer", it) }
            putJsonArray("results") {
                (reply["results"] as? JsonArray)?.forEach { element ->
                    val result = element as? JsonObject ?: return@forEach
                    addJsonObject {
                        put("title", (result["title"] as? JsonPrimitive)?.content.orEmpty())
                        put("url", (result["url"] as? JsonPrimitive)?.content.orEmpty())
                        put("content", (result["content"] as? JsonPrimitive)?.content.orEmpty())
                    }
                }
            }
        }
    },
    AgentTool(
        name = "web_read",
        description = "Read the clean text of one or more web pages, for example a documentation page or an issue found " +
            "with web_search. Use it instead of guessing what a page says. Works even without an API key (keyless, rate-limited).",
        parameters = schema(
            "urls" to strList("Full addresses of the pages to read"),
            "deep" to bool("True for harder pages that need more work to read"),
            required = listOf("urls"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val urls = args.strings("urls").map { it.trim() }.filter { it.isNotEmpty() }
        if (urls.isEmpty()) throw ToolException("Give at least one address")
        val deep = args.boolean("deep") == true
        val reply = try {
            tavily.extract(urls, if (deep) "advanced" else "basic")
        } catch (_: ToolException) {
            tavily.extractKeyless(urls, if (deep) "advanced" else "basic")
        }
        ok {
            putJsonArray("pages") {
                (reply["results"] as? JsonArray)?.forEach { element ->
                    val page = element as? JsonObject ?: return@forEach
                    addJsonObject {
                        put("url", (page["url"] as? JsonPrimitive)?.content.orEmpty())
                        put("text", (page["raw_content"] as? JsonPrimitive)?.content.orEmpty().take(MAX_EXTRACT_CHARS))
                    }
                }
                (reply["failed_results"] as? JsonArray)?.forEach { element ->
                    val page = element as? JsonObject ?: return@forEach
                    addJsonObject {
                        put("url", (page["url"] as? JsonPrimitive)?.content.orEmpty())
                        put("error", (page["error"] as? JsonPrimitive)?.content.orEmpty())
                    }
                }
            }
        }
    },
    AgentTool(
        name = "web_map",
        description = "Discover all URLs on a website. Use it before web_crawl to understand a site's structure, " +
            "or to find specific pages. Requires an API key.",
        parameters = schema(
            "url" to str("Root URL of the site to map"),
            "max_depth" to int("How many link levels deep to explore, 1–5, default 1"),
            "limit" to int("Max total URLs to discover, default 50"),
            "instructions" to str("Optional: natural language focus, e.g. 'Find API documentation pages'"),
            required = listOf("url"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val url = args.need("url").trim()
        val maxDepth = (args.integer("max_depth") ?: 1).coerceIn(1, 5)
        val limit = (args.integer("limit") ?: 50).coerceIn(1, 500)
        val instructions = args.string("instructions")?.trim()?.takeIf { it.isNotEmpty() }
        val reply = tavily.map(url, maxDepth = maxDepth, limit = limit, instructions = instructions)
        ok {
            put("base_url", (reply["base_url"] as? JsonPrimitive)?.content.orEmpty())
            putJsonArray("urls") {
                (reply["results"] as? JsonArray)?.forEach { element ->
                    val u = (element as? JsonPrimitive)?.content
                    if (u != null) add(JsonPrimitive(u))
                }
            }
        }
    },
    AgentTool(
        name = "web_crawl",
        description = "Crawl a website and extract clean text from many pages. Use it after web_map, or when " +
            "you need content from an entire site section. Requires an API key.",
        parameters = schema(
            "url" to str("Root URL to begin crawling"),
            "max_depth" to int("How many link levels deep, 1–5, default 1"),
            "limit" to int("Max total pages to crawl, default 50"),
            "instructions" to str("Optional: natural language focus, e.g. 'Find Python SDK pages'"),
            "deep" to bool("True for advanced extraction (tables, embedded content)"),
            required = listOf("url"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val url = args.need("url").trim()
        val maxDepth = (args.integer("max_depth") ?: 1).coerceIn(1, 5)
        val limit = (args.integer("limit") ?: 50).coerceIn(1, 500)
        val instructions = args.string("instructions")?.trim()?.takeIf { it.isNotEmpty() }
        val deep = args.boolean("deep") == true
        val reply = tavily.crawl(url, maxDepth = maxDepth, limit = limit, instructions = instructions,
            extractDepth = if (deep) "advanced" else "basic")
        ok {
            put("base_url", (reply["base_url"] as? JsonPrimitive)?.content.orEmpty())
            putJsonArray("pages") {
                (reply["results"] as? JsonArray)?.forEach { element ->
                    val page = element as? JsonObject ?: return@forEach
                    addJsonObject {
                        put("url", (page["url"] as? JsonPrimitive)?.content.orEmpty())
                        put("text", (page["raw_content"] as? JsonPrimitive)?.content.orEmpty().take(MAX_CRAWL_CHARS))
                    }
                }
            }
        }
    },
    AgentTool(
        name = "web_research",
        description = "Start a comprehensive research task: searches multiple sources, analyses them and writes " +
            "a cited report. Returns a request_id; check progress with web_research_status. Requires an API key.",
        parameters = schema(
            "topic" to str("The research question or topic to investigate"),
            "model" to str("Research depth: mini (fast, narrow), pro (thorough, multi-angle), or auto", enum = listOf("mini", "pro", "auto")),
            required = listOf("topic"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val topic = args.need("topic").trim()
        val model = args.string("model")?.trim()?.takeIf { it in listOf("mini", "pro", "auto") } ?: "auto"
        val reply = tavily.research(topic, model)
        ok {
            put("request_id", (reply["request_id"] as? JsonPrimitive)?.content.orEmpty())
            put("status", (reply["status"] as? JsonPrimitive)?.content.orEmpty())
        }
    },
    AgentTool(
        name = "web_research_status",
        description = "Check the status and result of a research task started with web_research. " +
            "Call it until status is 'completed' or 'failed'.",
        parameters = schema(
            "request_id" to str("The request_id returned by web_research"),
            required = listOf("request_id"),
        ),
        owner = WEB_TOOLS_OWNER,
        readOnly = true,
    ) { args ->
        val requestId = args.need("request_id").trim()
        val reply = tavily.researchStatus(requestId)
        ok {
            put("status", (reply["status"] as? JsonPrimitive)?.content.orEmpty())
            (reply["content"] as? JsonPrimitive)?.content?.let { put("report", it.take(MAX_EXTRACT_CHARS)) }
            (reply["sources"] as? JsonArray)?.let { sources ->
                putJsonArray("sources") {
                    sources.forEach { element ->
                        val src = element as? JsonObject ?: return@forEach
                        addJsonObject {
                            put("url", (src["url"] as? JsonPrimitive)?.content.orEmpty())
                            put("title", (src["title"] as? JsonPrimitive)?.content.orEmpty())
                        }
                    }
                }
            }
        }
    },
)
