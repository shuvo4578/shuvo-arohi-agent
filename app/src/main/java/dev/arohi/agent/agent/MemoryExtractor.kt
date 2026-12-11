package dev.arohi.agent.agent

import dev.arohi.agent.data.Endpoint
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.net.ChatTurn
import dev.arohi.agent.net.ModelApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

data class MemoryCandidate(
    val kind: String,
    val key: String,
    val text: String,
    val importance: Int,
    val source: String,
    val userProfile: Boolean = false,
)

data class Extraction(
    val summary: String,
    val memories: List<MemoryCandidate>,
    val rejectedCount: Int = 0,
    val unknownSourceCount: Int = 0,
)

class MemoryExtractor(
    private val api: ModelApi,
    private val settings: SettingsStore,
    private val vault: SecretVault,
    private val files: InstructionFiles,
) {
    suspend fun extract(conversation: String, previousSummary: String): Extraction {
        val config = settings.current().memoryLlm
        val key = vault.read(config.keyName).orEmpty()
        if (config.url.isBlank() || config.model.isBlank()) throw IllegalStateException("Memory LLM endpoint or model is not configured")
        val rules = files.read(InstructionFile.MEMORY_PROMPT)
        val completion = api.complete(config.url, key, config.model, listOf(
            ChatTurn(
                "system",
                "$rules\nReturn only JSON with keys summary and memories. Each memory has kind (fact, preference or episode), " +
                    "key, text, importance (1-5), source, and user_profile (boolean). source MUST be exactly one of: " +
                    "user_said, agent_inferred, web, screen, conversation. Set user_profile=true ONLY for a stable fact " +
                    "about the user themself: their likes/dislikes/preferences or personal details they explicitly shared. " +
                    "For facts about other people, general information, events, and summaries set user_profile=false. " +
                    "Use user_said when the user stated a fact or preference about themselves.",
            ),
            ChatTurn("user", "Previous summary:\n$previousSummary\n\nNew conversation:\n$conversation"),
        ))
        return parse(completion.text)
    }

    companion object {
        private val SECRET_PATTERN = """(?i)(api[_ -]?key|password|passwd|otp|one[- ]time\s+password|card\s+number|cvv)\s*[:=]?\s*\S+""".toRegex()
        private val ALLOWED_KINDS = setOf("fact", "preference", "episode")
        private val SOURCE_ALIASES = mapOf(
            "user_said" to "user_said",
            "user" to "user_said",
            "explicit" to "user_said",
            "direct" to "user_said",
            "user_stated" to "user_said",
            "stated_by_user" to "user_said",
            "user_provided" to "user_said",
            "from_user" to "user_said",
            "conversation" to "conversation",
            "chat" to "conversation",
            "dialogue" to "conversation",
            "from_conversation" to "conversation",
            "agent_inferred" to "agent_inferred",
            "inferred" to "agent_inferred",
            "agent" to "agent_inferred",
            "web" to "web",
            "website" to "web",
            "internet" to "web",
            "screen" to "screen",
            "screenshot" to "screen",
        )
        private val GUESS_SOURCES = setOf(
            "model_guess",
            "guess",
            "guessed",
            "unknown",
            "uncertain",
            "assumption",
            "assumed",
            "speculation",
            "hallucination",
        )

        /**
         * Turns a model-provided source label into an accepted value.
         * Unknown labels keep the memory as a conversation note instead of dropping it silently.
         */
        private fun resolveSource(raw: String?): Pair<String?, Boolean> {
            val value = raw?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[\\s-]+"), "_").orEmpty()
            if (value.isEmpty()) return null to false
            SOURCE_ALIASES[value]?.let { return it to false }
            if (value in GUESS_SOURCES || "guess" in value) return null to false
            return "conversation" to true
        }

        internal fun parse(raw: String): Extraction {
            val jsonText = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val root = try { Json.parseToJsonElement(jsonText).jsonObject } catch (e: Exception) {
                throw IllegalArgumentException("Memory LLM returned invalid JSON", e)
            }
            val rawSummary = (root["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(MAX_SUMMARY_CHARS)
            val summary = rawSummary.takeUnless(SECRET_PATTERN::containsMatchIn).orEmpty()
            var rejected = 0
            var unknownSources = 0
            val items = (root["memories"] as? JsonArray).orEmpty().mapNotNull { element ->
                val item = element as? JsonObject
                if (item == null) {
                    rejected++
                    return@mapNotNull null
                }
                val kind = item["kind"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT)
                val key = item["key"]?.jsonPrimitive?.contentOrNull?.trim()?.take(MAX_KEY_CHARS).orEmpty()
                val text = item["text"]?.jsonPrimitive?.contentOrNull?.trim()?.take(MAX_MEMORY_CHARS).orEmpty()
                val (source, unknownSource) = resolveSource(item["source"]?.jsonPrimitive?.contentOrNull)
                val userProfile = (item["user_profile"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
                val importance = item["importance"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 5) ?: 3
                if (kind == null || kind !in ALLOWED_KINDS || source == null || key.isBlank() || text.isBlank() ||
                    SECRET_PATTERN.containsMatchIn(key) || SECRET_PATTERN.containsMatchIn(text)) {
                    rejected++
                    return@mapNotNull null
                }
                if (unknownSource) unknownSources++
                MemoryCandidate(kind, key, text, importance, source, userProfile)
            }
            return Extraction(summary, items, rejected, unknownSources)
        }

        private const val MAX_SUMMARY_CHARS = 1600
        private const val MAX_KEY_CHARS = 120
        private const val MAX_MEMORY_CHARS = 800
    }
}
