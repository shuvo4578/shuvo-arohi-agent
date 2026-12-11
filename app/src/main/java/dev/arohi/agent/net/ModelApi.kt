package dev.arohi.agent.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** A model API answered with an error or something unreadable. The message is safe to show. */
class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class Completion(val text: String, val inputTokens: Int, val outputTokens: Int)

/** A tool call asked for by a chat model. [arguments] is the JSON text the model wrote. */
data class ToolCall(val id: String, val name: String, val arguments: String)

/** One answer of a chat model that may use tools. [rawCalls] is its `tool_calls` field, to be sent back unchanged. */
class ChatReply(
    val text: String?,
    val calls: List<ToolCall>,
    val rawCalls: JsonArray,
    val inputTokens: Int,
    val outputTokens: Int,
)

/** One chat message for an OpenAI-compatible endpoint. [role] is system, user or assistant. */
data class ChatTurn(val role: String, val text: String)

/** Plain HTTP calls to the Gemini REST API and to OpenAI-compatible endpoints. */
class ModelApi(private val http: OkHttpClient) {

    /**
     * Names of the models this key can use with the Live API, newest names first.
     * @throws ApiException when the key or the server rejects the request.
     * @throws IOException when the network fails.
     */
    suspend fun listLiveModels(baseUrl: String, apiVersion: String, apiKey: String): List<String> {
        val names = ArrayList<String>()
        var pageToken: String? = null
        do {
            val url = "https://$baseUrl/$apiVersion/models?pageSize=200" + (pageToken?.let { "&pageToken=$it" } ?: "")
            val page = request(Request.Builder().url(url).header("x-goog-api-key", apiKey).build())
            (page["models"] as? JsonArray)?.forEach { element ->
                val model = element as? JsonObject ?: return@forEach
                val methods = (model["supportedGenerationMethods"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
                val name = (model["name"] as? JsonPrimitive)?.content?.removePrefix("models/")
                if (name != null && "bidiGenerateContent" in methods) names += name
            }
            pageToken = (page["nextPageToken"] as? JsonPrimitive)?.content
        } while (!pageToken.isNullOrEmpty())
        return names.sortedDescending()
    }

    /**
     * Sends [turns] to an OpenAI-compatible chat endpoint. [baseUrl] may be the API root
     * (".../v1") or the full ".../chat/completions" address.
     * @throws ApiException when the endpoint rejects the request or returns no text.
     * @throws IOException when the network fails.
     */
    suspend fun complete(baseUrl: String, apiKey: String, model: String, turns: List<ChatTurn>): Completion {
        val messages = turns.map { turn ->
            buildJsonObject {
                put("role", turn.role)
                put("content", turn.text)
            }
        }
        val reply = chat(baseUrl, apiKey, model, messages, emptyList())
        return Completion(
            text = reply.text ?: throw ApiException("The endpoint returned no message"),
            inputTokens = reply.inputTokens,
            outputTokens = reply.outputTokens,
        )
    }

    /**
     * Sends ready-made chat [messages] to an OpenAI-compatible endpoint, with the [tools] the
     * model may call. [baseUrl] may be the API root or the full ".../chat/completions" address.
     * @throws ApiException when the endpoint rejects the request or returns no message.
     * @throws IOException when the network fails.
     */
    suspend fun chat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<JsonObject>,
        tools: List<JsonObject>,
    ): ChatReply {
        if (baseUrl.isBlank()) throw ApiException("The endpoint URL is empty")
        if (model.isBlank()) throw ApiException("The model name is empty")
        val trimmed = baseUrl.trim().trimEnd('/')
        val url = if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(messages))
            put("stream", false)
            if (tools.isNotEmpty()) put("tools", JsonArray(tools))
        }
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            throw ApiException("The endpoint URL is not valid")
        }
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        val reply = request(builder.post(body.toString().toRequestBody(JSON)).build())
        val message = ((reply["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
            ?: throw ApiException("The endpoint returned no message")
        val rawCalls = message["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val calls = rawCalls.mapNotNull { element ->
            val call = element as? JsonObject ?: return@mapNotNull null
            val function = call["function"] as? JsonObject ?: return@mapNotNull null
            val id = (call["id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val name = (function["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            ToolCall(id, name, (function["arguments"] as? JsonPrimitive)?.content.orEmpty())
        }
        val usage = reply["usage"] as? JsonObject
        return ChatReply(
            text = (message["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            calls = calls,
            rawCalls = rawCalls,
            inputTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            outputTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
        )
    }

    /**
     * Embeds [text] with the Gemini API.
     * @throws ApiException when the request is rejected or no vector comes back.
     * @throws IOException when the network fails.
     */
    suspend fun embedGemini(baseUrl: String, apiVersion: String, apiKey: String, model: String, text: String): FloatArray {
        if (model.isBlank()) throw ApiException("The embedding model name is empty")
        val body = buildJsonObject {
            put("model", "models/$model")
            put(
                "content",
                buildJsonObject { putJsonArray("parts") { add(buildJsonObject { put("text", text) }) } },
            )
        }
        val reply = request(
            Request.Builder()
                .url("https://$baseUrl/$apiVersion/models/$model:embedContent")
                .header("x-goog-api-key", apiKey)
                .post(body.toString().toRequestBody(JSON))
                .build(),
        )
        return vector((reply["embedding"] as? JsonObject)?.get("values"))
    }

    /**
     * Embeds [text] with an OpenAI-compatible endpoint. [baseUrl] may be the API root or the
     * full ".../embeddings" address.
     * @throws ApiException when the request is rejected or no vector comes back.
     * @throws IOException when the network fails.
     */
    suspend fun embedOpenAi(baseUrl: String, apiKey: String, model: String, text: String): FloatArray {
        if (baseUrl.isBlank()) throw ApiException("The endpoint URL is empty")
        if (model.isBlank()) throw ApiException("The model name is empty")
        val trimmed = baseUrl.trim().trimEnd('/')
        val url = if (trimmed.endsWith("/embeddings")) trimmed else "$trimmed/embeddings"
        val body = buildJsonObject {
            put("model", model)
            put("input", text)
        }
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            throw ApiException("The endpoint URL is not valid")
        }
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        val reply = request(builder.post(body.toString().toRequestBody(JSON)).build())
        return vector(((reply["data"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("embedding"))
    }

    /**
     * Runs a web search query via the Tavily Search API.
     * @throws ApiException when the request is rejected or key is invalid.
     * @throws IOException when network fails.
     */
    suspend fun searchTavily(
        apiKey: String,
        query: String,
        maxResults: Int = 5,
        searchDepth: String = "basic",
        includeAnswer: Boolean = false,
    ): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        val body = buildJsonObject {
            put("query", query)
            put("max_results", maxResults)
            put("search_depth", searchDepth)
            if (includeAnswer) put("include_answer", true)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Reads the clean text content of one or more URLs via the Tavily Extract API.
     * @throws ApiException when the request is rejected or key is invalid.
     * @throws IOException when network fails.
     */
    suspend fun extractTavily(apiKey: String, urls: List<String>, depth: String = "basic"): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        if (urls.isEmpty()) throw ApiException("No URL was given")
        val body = buildJsonObject {
            put("urls", JsonArray(urls.map { JsonPrimitive(it) }))
            put("extract_depth", depth)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/extract")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Maps a website's structure via the Tavily Map API.
     * Returns discovered URLs from the given root URL.
     */
    suspend fun mapTavily(
        apiKey: String,
        url: String,
        maxDepth: Int = 1,
        maxBreadth: Int = 20,
        limit: Int = 50,
        instructions: String? = null,
    ): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        val body = buildJsonObject {
            put("url", url)
            put("max_depth", maxDepth)
            put("max_breadth", maxBreadth)
            put("limit", limit)
            instructions?.let { put("instructions", it) }
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/map")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Crawls a website for content via the Tavily Crawl API.
     * Returns extracted text from pages under the given root URL.
     */
    suspend fun crawlTavily(
        apiKey: String,
        url: String,
        maxDepth: Int = 1,
        maxBreadth: Int = 20,
        limit: Int = 50,
        instructions: String? = null,
        extractDepth: String = "basic",
    ): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        val body = buildJsonObject {
            put("url", url)
            put("max_depth", maxDepth)
            put("max_breadth", maxBreadth)
            put("limit", limit)
            instructions?.let { put("instructions", it) }
            put("extract_depth", extractDepth)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/crawl")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Starts a Tavily Research task. Returns immediately with a request_id.
     * Poll with [researchStatusTavily] until status is "completed" or "failed".
     */
    suspend fun researchTavily(
        apiKey: String,
        input: String,
        model: String = "auto",
    ): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        val body = buildJsonObject {
            put("input", input)
            put("model", model)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/research")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Gets the status and result of a Tavily Research task.
     */
    suspend fun researchStatusTavily(apiKey: String, requestId: String): JsonObject {
        if (apiKey.isBlank()) throw ApiException("Tavily API key is missing")
        val request = Request.Builder()
            .url("https://api.tavily.com/research/$requestId")
            .header("Authorization", "Bearer $apiKey")
            .build()
        return request(request)
    }

    /**
     * Keyless Tavily Search (rate-limited, no API key needed).
     */
    suspend fun searchTavilyKeyless(
        query: String,
        maxResults: Int = 5,
        searchDepth: String = "basic",
        includeAnswer: Boolean = false,
    ): JsonObject {
        val body = buildJsonObject {
            put("query", query)
            put("max_results", maxResults)
            put("search_depth", searchDepth)
            if (includeAnswer) put("include_answer", true)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/search")
            .header("X-Tavily-Access-Mode", "keyless")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    /**
     * Keyless Tavily Extract (rate-limited, no API key needed).
     */
    suspend fun extractTavilyKeyless(urls: List<String>, depth: String = "basic"): JsonObject {
        if (urls.isEmpty()) throw ApiException("No URL was given")
        val body = buildJsonObject {
            put("urls", JsonArray(urls.map { JsonPrimitive(it) }))
            put("extract_depth", depth)
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/extract")
            .header("X-Tavily-Access-Mode", "keyless")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return request(request)
    }

    private fun vector(element: JsonElement?): FloatArray {
        val values = (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toFloatOrNull() }
        if (values.isNullOrEmpty()) throw ApiException("The server returned no embedding")
        return values.toFloatArray()
    }

    private suspend fun request(request: Request): JsonObject = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw ApiException("HTTP ${response.code}: ${errorMessage(text)}")
            try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: SerializationException) {
                throw ApiException("The server sent an unreadable answer")
            } catch (e: IllegalArgumentException) {
                throw ApiException("The server sent an unexpected answer")
            }
        }
    }

    /** Pulls the human-readable message out of a Google or OpenAI style error body. */
    private fun errorMessage(body: String): String {
        val parsed = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (e: SerializationException) {
            null
        }
        val detail = parsed?.get("detail") as? JsonObject
        val error = parsed?.get("error") ?: detail?.get("error")
        val message = when (error) {
            is JsonObject -> (error["message"] as? JsonPrimitive)?.content
            is JsonPrimitive -> error.content
            else -> null
        }
        return (message ?: body).take(MAX_ERROR_CHARS)
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_ERROR_CHARS = 300
    }
}
