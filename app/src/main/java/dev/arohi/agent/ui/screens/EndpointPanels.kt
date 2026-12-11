package dev.arohi.agent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.EmbeddingProvider
import dev.arohi.agent.data.Endpoint
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.net.ApiException
import dev.arohi.agent.net.ChatTurn
import dev.arohi.agent.ui.components.BoundTextField
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException

/** A "Test connection" button that runs [test] and shows the text it returns, or the error. */
@Composable
private fun TestButton(test: suspend () -> String) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var ok by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }

    HudButton(
        tr("Test connection", "সংযোগ পরীক্ষা"),
        onClick = {
            busy = true
            scope.launch {
                try {
                    status = test()
                    ok = true
                } catch (e: ApiException) {
                    ok = false
                    status = e.message.orEmpty()
                } catch (e: IOException) {
                    ok = false
                    status = tr("Network problem: ", "নেটওয়ার্ক সমস্যা: ") + e.message
                }
                busy = false
            }
        },
        icon = Icons.Rounded.NetworkCheck,
        enabled = !busy,
    )
    TestStatus(status, ok)
}

/** URL and model name of an OpenAI-compatible endpoint, plus its key from the vault. */
@Composable
private fun EndpointFields(app: ArohiApp, endpoint: Endpoint, onChange: ((Endpoint) -> Endpoint) -> Unit) {
    BoundTextField(
        initial = endpoint.url,
        onChange = { url -> onChange { it.copy(url = url.trim()) } },
        label = tr("Endpoint URL", "Endpoint URL"),
        placeholder = "https://api.example.com/v1",
        monospace = true,
    )
    BoundTextField(
        initial = endpoint.model,
        onChange = { model -> onChange { it.copy(model = model.trim()) } },
        label = tr("Model name", "মডেলের নাম"),
        monospace = true,
    )
    VaultField(app, endpoint.keyName, tr("API key", "API key"))
}

/** Settings for one OpenAI-compatible chat endpoint. */
@Composable
internal fun EndpointPanel(
    app: ArohiApp,
    title: String,
    hint: String,
    endpoint: Endpoint,
    onChange: ((Endpoint) -> Endpoint) -> Unit,
) {
    HudPanel(title) {
        Text(hint, style = MaterialTheme.typography.bodySmall, color = LocalPalette.current.muted)
        EndpointFields(app, endpoint, onChange)
        TestButton {
            val key = app.vault.read(endpoint.keyName).orEmpty()
            val reply = app.api.complete(endpoint.url, key, endpoint.model, listOf(ChatTurn("user", "Reply with the single word OK.")))
            tr("Works. Reply: ", "কাজ করছে। উত্তর: ") + reply.text.trim().take(60)
        }
    }
}

/** Chooses where memory embeddings come from: Gemini or a custom endpoint. */
@Composable
internal fun EmbeddingPanel(app: ArohiApp, settings: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit) {
    val custom = settings.embeddingProvider == EmbeddingProvider.CUSTOM

    HudPanel(tr("Embedding model", "এমবেডিং মডেল")) {
        Text(
            tr("Turns memories into vectors so they can be searched", "মেমোরি খোঁজার জন্য সেগুলোকে ভেক্টরে বদলায়"),
            style = MaterialTheme.typography.bodySmall,
            color = LocalPalette.current.muted,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HudChip("Gemini", selected = !custom, onClick = { update { it.copy(embeddingProvider = EmbeddingProvider.GEMINI) } })
            HudChip(
                tr("Custom endpoint", "নিজস্ব endpoint"),
                selected = custom,
                onClick = { update { it.copy(embeddingProvider = EmbeddingProvider.CUSTOM) } },
            )
        }
        if (custom) {
            EndpointFields(app, settings.embeddingCustom) { change -> update { it.copy(embeddingCustom = change(it.embeddingCustom)) } }
        } else {
            BoundTextField(
                initial = settings.embeddingGeminiModel,
                onChange = { model -> update { it.copy(embeddingGeminiModel = model.trim()) } },
                label = tr("Model name · uses the Gemini key", "মডেলের নাম · Gemini key ব্যবহার হয়"),
                monospace = true,
            )
        }
        TestButton {
            val vector = if (custom) {
                val endpoint = settings.embeddingCustom
                app.api.embedOpenAi(endpoint.url, app.vault.read(endpoint.keyName).orEmpty(), endpoint.model, "test")
            } else {
                val key = app.vault.read(SecretVault.GEMINI_API_KEY).orEmpty()
                app.api.embedGemini(settings.voice.baseUrl, settings.voice.apiVersion, key, settings.embeddingGeminiModel, "test")
            }
            tr("Works. Vector size: ", "কাজ করছে। ভেক্টরের আকার: ") + vector.size
        }
    }
}
