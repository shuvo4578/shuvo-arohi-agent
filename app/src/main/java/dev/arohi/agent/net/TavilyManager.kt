package dev.arohi.agent.net

import dev.arohi.agent.agent.ToolException
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.data.TavilyAccount
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages Tavily Search API accounts with round-robin rotation and automatic fallback.
 * When multiple API accounts exist, queries rotate among active accounts to balance quotas.
 * If an account hits a rate limit or fails, it automatically falls back to the next account.
 */
class TavilyManager(
    private val api: ModelApi,
    private val vault: SecretVault,
    private val settings: SettingsStore,
    private val log: AppLog? = null,
) {
    private val counter = AtomicInteger(0)

    /**
     * Executes a web search with round-robin rotation and automatic fallback across enabled accounts.
     */
    suspend fun search(
        query: String,
        maxResults: Int = 5,
        searchDepth: String = "basic",
        includeAnswer: Boolean = false,
    ): JsonObject = withRotation("search") { key ->
        api.searchTavily(key, query, maxResults, searchDepth, includeAnswer)
    }

    /**
     * Extracts text from URLs with round-robin rotation and automatic fallback across enabled accounts.
     */
    suspend fun extract(urls: List<String>, depth: String = "basic"): JsonObject =
        withRotation("extract") { key -> api.extractTavily(key, urls, depth) }

    /**
     * Tests a single account connection.
     */
    suspend fun test(account: TavilyAccount): String {
        val key = vault.read(account.keyName).orEmpty()
        if (key.isBlank()) throw ApiException("API key is empty")
        api.searchTavily(key, "test", maxResults = 1)
        return "Connection successful"
    }

    /** Maps a site's URL structure with round-robin rotation. */
    suspend fun map(
        url: String,
        maxDepth: Int = 1,
        maxBreadth: Int = 20,
        limit: Int = 50,
        instructions: String? = null,
    ): JsonObject = withRotation("map") { key ->
        api.mapTavily(key, url, maxDepth, maxBreadth, limit, instructions)
    }

    /** Crawls a site for content with round-robin rotation. */
    suspend fun crawl(
        url: String,
        maxDepth: Int = 1,
        maxBreadth: Int = 20,
        limit: Int = 50,
        instructions: String? = null,
        extractDepth: String = "basic",
    ): JsonObject = withRotation("crawl") { key ->
        api.crawlTavily(key, url, maxDepth, maxBreadth, limit, instructions, extractDepth)
    }

    /** Starts a Tavily Research task with round-robin rotation. Returns request_id. */
    suspend fun research(input: String, model: String = "auto"): JsonObject =
        withRotation("research") { key -> api.researchTavily(key, input, model) }

    /** Gets the status/result of a Tavily Research task. */
    suspend fun researchStatus(requestId: String): JsonObject =
        withRotation("research status") { key -> api.researchStatusTavily(key, requestId) }

    /** Keyless search (no API key, rate-limited). */
    suspend fun searchKeyless(
        query: String,
        maxResults: Int = 5,
        searchDepth: String = "basic",
        includeAnswer: Boolean = false,
    ): JsonObject = api.searchTavilyKeyless(query, maxResults, searchDepth, includeAnswer)

    /** Keyless extract (no API key, rate-limited). */
    suspend fun extractKeyless(urls: List<String>, depth: String = "basic"): JsonObject =
        api.extractTavilyKeyless(urls, depth)

    /**
     * Generic rotation helper: tries each active account; falls back on failure.
     */
    private suspend fun withRotation(label: String, action: suspend (String) -> JsonObject): JsonObject {
        val targets = activeAccounts()
        if (targets.isEmpty()) {
            throw ToolException("No active Tavily API account is set up. Please add one in AI Models.")
        }
        val start = Math.floorMod(counter.getAndIncrement(), targets.size)
        val ordered = (start until start + targets.size).map { targets[it % targets.size] }
        var lastError: Exception? = null
        var skipped = 0
        for (target in ordered) {
            val key = vault.read(target.keyName).orEmpty()
            if (key.isBlank()) {
                skipped++
                continue
            }
            try {
                return action(key)
            } catch (e: Exception) {
                lastError = e
                log?.warn(TAG, "Tavily $label failed on account '${target.name}': ${e.message}. Trying next account...")
            }
        }
        if (lastError == null) {
            throw ToolException(
                if (skipped > 0) "The Tavily account has no API key saved. Open AI Models and enter it again."
                else "No active Tavily API account is set up. Please add one in AI Models.",
            )
        }
        throw ToolException("All Tavily accounts failed. Last error: ${lastError.message}")
    }

    private suspend fun activeAccounts(): List<TavilyAccount> {
        val configured = settings.current().tavilyAccounts
        val accounts = configured.filter { it.enabled }
        val known = configured.map { it.keyName }.toSet()
        // Keys whose account record was lost (for example saved before accounts existed, or a save that
        // was cancelled) are still usable. Disabled accounts are excluded because their key names remain
        // in `known`, even though they are not in the enabled account list.
        val recovered = vault.names()
            .filter { it == SecretVault.TAVILY_API_KEY || it.startsWith(TavilyAccount.KEY_PREFIX) }
            .filterNot { it in known }
            .sorted()
            .map { name -> TavilyAccount(id = "recovered_$name", name = "Saved key", keyName = name) }
        return accounts + recovered
    }

    companion object {
        private const val TAG = "TavilyManager"
    }
}
