package dev.arohi.agent.live

import dev.arohi.agent.data.VoiceConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Live models accept different setup fields; sending one a model does not know is an error.
 * The family is derived from the model name so user-added names still get a valid setup.
 */
enum class ModelFamily {
    /** gemini-3.8-live-extended-thinking: thinkingLevel low/medium/high, async tools only. */
    EXTENDED_THINKING,

    /** gemini-3.8-live: no thinkingLevel, proactive audio always on. */
    LIVE_3_8,

    /** gemini-3.1-flash-live: thinkingLevel, blocking tools only. */
    LIVE_3_1,

    /** gemini-2.5 native audio: thinkingBudget, affective dialog and proactive audio optional. */
    NATIVE_AUDIO_2_5,

    /** Unknown name: send only fields every Live model accepts. */
    GENERIC;

    companion object {
        fun of(model: String): ModelFamily {
            val name = model.lowercase()
            return when {
                "extended-thinking" in name -> EXTENDED_THINKING
                "3.8-live" in name -> LIVE_3_8
                "3.1" in name && "live" in name -> LIVE_3_1
                "2.5" in name && ("native-audio" in name || "live" in name) -> NATIVE_AUDIO_2_5
                else -> GENERIC
            }
        }
    }
}

/** A function the model may call, in Gemini function-declaration form. */
data class ToolDeclaration(
    val name: String,
    val description: String,
    /** JSON schema of the arguments (type OBJECT), or null when the tool takes none. */
    val parameters: JsonObject?,
)

object LiveSetup {
    const val INPUT_SAMPLE_RATE = 16_000
    const val OUTPUT_SAMPLE_RATE = 24_000
    const val INPUT_MIME = "audio/pcm;rate=$INPUT_SAMPLE_RATE"

    /**
     * Builds the first message of a Live session for [model]. With [seedHistory] the server waits
     * for earlier chat turns (sent as clientContent) before the realtime conversation starts.
     */
    fun build(
        model: String,
        config: VoiceConfig,
        systemInstruction: String,
        tools: List<ToolDeclaration>,
        resumeHandle: String?,
        seedHistory: Boolean,
    ): JsonObject {
        val family = ModelFamily.of(model)
        return buildJsonObject {
            putJsonObject("setup") {
                put("model", "models/$model")
                put("generationConfig", generationConfig(family, config))
                if (systemInstruction.isNotBlank()) {
                    putJsonObject("systemInstruction") {
                        putJsonArray("parts") { add(buildJsonObject { put("text", systemInstruction) }) }
                    }
                }
                val toolList = toolList(family, config, tools)
                if (toolList.isNotEmpty()) put("tools", toolList)
                if (family == ModelFamily.NATIVE_AUDIO_2_5 && config.proactiveAudio) {
                    putJsonObject("proactivity") { put("proactiveAudio", true) }
                }
                if (seedHistory && family.needsHistoryFlag) {
                    putJsonObject("historyConfig") { put("initialHistoryInClientContent", true) }
                }
                putJsonObject("inputAudioTranscription") {}
                putJsonObject("outputAudioTranscription") {}
                putJsonObject("sessionResumption") {
                    if (!resumeHandle.isNullOrEmpty()) put("handle", resumeHandle)
                }
                // Lets a session outlive the 15 minute audio limit by dropping the oldest turns.
                putJsonObject("contextWindowCompression") { putJsonObject("slidingWindow") {} }
            }
        }
    }

    private fun generationConfig(family: ModelFamily, config: VoiceConfig) = buildJsonObject {
        putJsonArray("responseModalities") { add("AUDIO") }
        putJsonObject("speechConfig") {
            putJsonObject("voiceConfig") {
                putJsonObject("prebuiltVoiceConfig") { put("voiceName", config.voiceName) }
            }
        }
        when (family) {
            ModelFamily.EXTENDED_THINKING -> putJsonObject("thinkingConfig") {
                // "minimal" is rejected by this model.
                val level = config.thinkingLevel.lowercase().takeIf { it in EXTENDED_LEVELS } ?: "medium"
                put("thinkingLevel", level.uppercase())
            }
            ModelFamily.LIVE_3_1 -> putJsonObject("thinkingConfig") {
                put("thinkingLevel", config.thinkingLevel.uppercase())
            }
            ModelFamily.NATIVE_AUDIO_2_5 -> {
                if (config.thinkingBudget >= 0) {
                    putJsonObject("thinkingConfig") { put("thinkingBudget", config.thinkingBudget) }
                }
                if (config.affectiveDialog) put("enableAffectiveDialog", true)
            }
            ModelFamily.LIVE_3_8, ModelFamily.GENERIC -> Unit
        }
    }

    private fun toolList(family: ModelFamily, config: VoiceConfig, tools: List<ToolDeclaration>): JsonArray =
        buildJsonArray {
            if (tools.isNotEmpty()) {
                add(
                    buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            tools.forEach { tool ->
                                add(
                                    buildJsonObject {
                                        put("name", tool.name)
                                        put("description", tool.description)
                                        tool.parameters?.let { put("parameters", it) }
                                        if (family.asyncTools) put("behavior", "NON_BLOCKING")
                                    },
                                )
                            }
                        }
                    },
                )
            }
            if (config.googleSearch) add(buildJsonObject { putJsonObject("googleSearch") {} })
        }

    private val EXTENDED_LEVELS = setOf("low", "medium", "high")
}

/** True when the model runs tools in the background while it keeps talking. */
val ModelFamily.asyncTools: Boolean
    get() = this == ModelFamily.EXTENDED_THINKING || this == ModelFamily.LIVE_3_8

/** True when seeding history through clientContent must be announced in the setup message. */
val ModelFamily.needsHistoryFlag: Boolean
    get() = this == ModelFamily.EXTENDED_THINKING || this == ModelFamily.LIVE_3_8 || this == ModelFamily.LIVE_3_1
