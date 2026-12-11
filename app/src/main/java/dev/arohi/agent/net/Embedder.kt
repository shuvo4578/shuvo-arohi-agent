package dev.arohi.agent.net

import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.EmbeddingProvider
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.SettingsStore

/** A text turned into a vector, with the id of the model that made it. */
class Embedding(val model: String, val vector: FloatArray)

/** Turns text into vectors with the embedding model chosen in AI Models. */
class Embedder(
    private val settings: SettingsStore,
    private val vault: SecretVault,
    private val api: ModelApi,
) {
    /** Identifies the model in use. Vectors made by different models cannot be compared. */
    suspend fun modelId(): String = modelId(settings.current())

    /**
     * @throws ApiException when the model is not set up or rejects the request.
     * @throws java.io.IOException when the network fails.
     */
    suspend fun embed(text: String): Embedding {
        val config = settings.current()
        val vector = if (config.embeddingProvider == EmbeddingProvider.CUSTOM) {
            val endpoint = config.embeddingCustom
            api.embedOpenAi(endpoint.url, vault.read(endpoint.keyName).orEmpty(), endpoint.model, text)
        } else {
            val key = vault.read(SecretVault.GEMINI_API_KEY).orEmpty()
            if (key.isBlank()) throw ApiException("The Gemini API key is not set")
            api.embedGemini(config.voice.baseUrl, config.voice.apiVersion, key, config.embeddingGeminiModel, text)
        }
        return Embedding(modelId(config), vector)
    }

    private fun modelId(config: AppSettings): String =
        if (config.embeddingProvider == EmbeddingProvider.CUSTOM) {
            "custom:${config.embeddingCustom.url}:${config.embeddingCustom.model}"
        } else {
            "gemini:${config.embeddingGeminiModel}"
        }
}
