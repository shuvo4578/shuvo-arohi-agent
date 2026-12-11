package dev.arohi.agent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.PREBUILT_VOICES
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.TavilyAccount
import dev.arohi.agent.data.VoiceConfig
import dev.arohi.agent.data.VoiceModel
import dev.arohi.agent.net.ApiException
import dev.arohi.agent.ui.components.BoundTextField
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudSwitchRow
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
fun ModelsScreen(app: ArohiApp, settings: AppSettings, onBack: () -> Unit) {
    // Settings writes use the app scope, not the screen scope: leaving this screen must not cancel a save.
    val update: ((AppSettings) -> AppSettings) -> Unit = { change ->
        app.scope.launch { app.settings.update(change) }
    }
    val updateVoice: ((VoiceConfig) -> VoiceConfig) -> Unit = { change -> update { it.copy(voice = change(it.voice)) } }

    HudScreen(tr("AI Models", "এআই মডেল"), onBack) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            GeminiKeyPanel(app, settings.voice)
            VoiceChainPanel(app, settings.voice, updateVoice)
            VoiceOptionsPanel(settings.voice, updateVoice)
            EndpointPanel(
                app = app,
                title = tr("Worker model", "ওয়ার্কার মডেল"),
                hint = tr("OpenAI-compatible endpoint used by workers", "ওয়ার্কারদের জন্য OpenAI-compatible endpoint"),
                endpoint = settings.worker,
                onChange = { change -> update { it.copy(worker = change(it.worker)) } },
            )
            EndpointPanel(
                app = app,
                title = tr("Memory LLM", "মেমোরি LLM"),
                hint = tr("OpenAI-compatible endpoint used to organise memory", "মেমোরি গোছানোর জন্য OpenAI-compatible endpoint"),
                endpoint = settings.memoryLlm,
                onChange = { change -> update { it.copy(memoryLlm = change(it.memoryLlm)) } },
            )
            EmbeddingPanel(app, settings, update)
            TavilyAccountsPanel(app, settings.tavilyAccounts, update)
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** A secret text field backed by the vault: loads once, saves every change in the background. */
@Composable
internal fun VaultField(app: ArohiApp, keyName: String, label: String, onLoaded: (String) -> Unit = {}, onEdit: (String) -> Unit = {}) {
    var value by remember(keyName) { mutableStateOf("") }
    LaunchedEffect(keyName) {
        value = app.vault.read(keyName).orEmpty()
        onLoaded(value)
    }
    HudTextField(
        value = value,
        onValueChange = {
            value = it.trim()
            app.vault.putAsync(app.scope, keyName, value)
            onEdit(value)
        },
        label = label,
        placeholder = tr("Paste the key here", "এখানে key পেস্ট করুন"),
        secret = true,
        monospace = true,
    )
}

/** Shows the outcome of a "Test connection" tap. */
@Composable
internal fun TestStatus(status: String, ok: Boolean) {
    if (status.isEmpty()) return
    val palette = LocalPalette.current
    Text(status, style = MaterialTheme.typography.bodySmall, color = if (ok) palette.primary else palette.danger)
}

@Composable
private fun GeminiKeyPanel(app: ArohiApp, voice: VoiceConfig) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var ok by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }

    HudPanel(tr("Main agent · Gemini", "মূল এজেন্ট · Gemini")) {
        VaultField(app, SecretVault.GEMINI_API_KEY, tr("Gemini API key", "Gemini API key"), onEdit = { status = "" })
        HudButton(
            tr("Test connection", "সংযোগ পরীক্ষা"),
            onClick = {
                busy = true
                scope.launch {
                    val key = app.vault.read(SecretVault.GEMINI_API_KEY).orEmpty()
                    try {
                        val models = app.api.listLiveModels(voice.baseUrl, voice.apiVersion, key)
                        ok = true
                        status = tr("Key works. Live models available: ", "Key ঠিক আছে। Live মডেল পাওয়া গেছে: ") + models.size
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
}

/** The fallback chain: the agent tries the enabled models from top to bottom. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceChainPanel(app: ArohiApp, voice: VoiceConfig, updateVoice: ((VoiceConfig) -> VoiceConfig) -> Unit) {
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    // Bumped on every add, remove or move so the name fields reload from the saved list.
    var revision by remember { mutableIntStateOf(0) }
    var available by remember { mutableStateOf<List<String>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var ok by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }

    fun change(transform: (List<VoiceModel>) -> List<VoiceModel>) {
        updateVoice { it.copy(models = transform(it.models)) }
        revision++
    }

    HudPanel(tr("Voice models · fallback order", "ভয়েস মডেল · ফলব্যাক ক্রম")) {
        Text(
            tr(
                "The first enabled model is used. If it fails, the next one takes over.",
                "প্রথম চালু মডেল ব্যবহার হয়। সেটি ব্যর্থ হলে পরেরটি চালু হয়।",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )
        voice.models.forEachIndexed { index, model ->
            key(revision, index) {
                Column(
                    Modifier.fillMaxWidth().glass(strength = if (model.enabled) 0.7f else 0.25f).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "%02d".format(index + 1),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (model.enabled) palette.primary else palette.muted,
                        )
                        BoundTextField(
                            initial = model.name,
                            onChange = { name ->
                                updateVoice { v ->
                                    v.copy(models = v.models.mapIndexed { i, m -> if (i == index) m.copy(name = name.trim()) else m })
                                }
                            },
                            modifier = Modifier.weight(1f),
                            placeholder = tr("Model name", "মডেলের নাম"),
                            monospace = true,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HudSwitchRow(
                            title = if (model.enabled) tr("Enabled", "চালু") else tr("Disabled", "বন্ধ"),
                            checked = model.enabled,
                            onCheckedChange = { on ->
                                updateVoice { v ->
                                    v.copy(models = v.models.mapIndexed { i, m -> if (i == index) m.copy(enabled = on) else m })
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        HudIconButton(
                            Icons.Rounded.KeyboardArrowUp, tr("Move up", "উপরে নিন"),
                            onClick = { if (index > 0) change { it.swapped(index, index - 1) } },
                            size = 36.dp,
                        )
                        HudIconButton(
                            Icons.Rounded.KeyboardArrowDown, tr("Move down", "নিচে নিন"),
                            onClick = { if (index < voice.models.lastIndex) change { it.swapped(index, index + 1) } },
                            size = 36.dp,
                        )
                        HudIconButton(
                            Icons.Rounded.Close, tr("Remove", "সরান"),
                            onClick = { change { list -> list.filterIndexed { i, _ -> i != index } } },
                            size = 36.dp,
                            tint = palette.danger,
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HudButton(tr("Add model", "মডেল যোগ"), { change { it + VoiceModel("") } }, icon = Icons.Rounded.Add)
            HudButton(
                tr("Load from Google", "Google থেকে আনুন"),
                onClick = {
                    busy = true
                    scope.launch {
                        val apiKey = app.vault.read(SecretVault.GEMINI_API_KEY).orEmpty()
                        try {
                            available = app.api.listLiveModels(voice.baseUrl, voice.apiVersion, apiKey)
                            ok = true
                            status = tr("Tap a model to add it to the chain.", "চেইনে যোগ করতে মডেলে চাপ দিন।")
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
                icon = Icons.Rounded.CloudSync,
                enabled = !busy,
            )
        }
        TestStatus(status, ok)
        val inChain = voice.models.map { it.name }.toSet()
        val addable = available.filterNot { it in inChain }
        if (addable.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                addable.forEach { name -> HudChip(name, selected = false, onClick = { change { it + VoiceModel(name) } }) }
            }
        }
    }
}

private fun <T> List<T>.swapped(a: Int, b: Int): List<T> = toMutableList().also {
    val item = it[a]
    it[a] = it[b]
    it[b] = item
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceOptionsPanel(voice: VoiceConfig, updateVoice: ((VoiceConfig) -> VoiceConfig) -> Unit) {
    val palette = LocalPalette.current
    HudPanel(tr("Voice", "কণ্ঠ")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PREBUILT_VOICES.forEach { name ->
                HudChip(name, selected = voice.voiceName == name, onClick = { updateVoice { it.copy(voiceName = name) } })
            }
        }
    }

    HudPanel(tr("Thinking & behaviour", "চিন্তা ও আচরণ")) {
        Text(tr("THINKING LEVEL · 3.8 EXTENDED", "চিন্তার মাত্রা · 3.8 EXTENDED"), style = MaterialTheme.typography.labelSmall, color = palette.muted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("low" to tr("Low", "কম"), "medium" to tr("Medium", "মাঝারি"), "high" to tr("High", "বেশি")).forEach { (id, label) ->
                HudChip(label, selected = voice.thinkingLevel == id, onClick = { updateVoice { it.copy(thinkingLevel = id) } })
            }
        }
        Text(tr("THINKING BUDGET · 2.5", "চিন্তার বাজেট · 2.5"), style = MaterialTheme.typography.labelSmall, color = palette.muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(-1 to tr("Auto", "অটো"), 0 to tr("Off", "বন্ধ"), 1024 to "1024", 4096 to "4096", 8192 to "8192").forEach { (budget, label) ->
                HudChip(label, selected = voice.thinkingBudget == budget, onClick = { updateVoice { it.copy(thinkingBudget = budget) } })
            }
        }
        HudSwitchRow(
            title = tr("Google Search", "Google Search"),
            description = tr("Lets the agent look things up on the web", "এজেন্ট ওয়েবে খুঁজে দেখতে পারবে"),
            checked = voice.googleSearch,
            onCheckedChange = { on -> updateVoice { it.copy(googleSearch = on) } },
        )
        HudSwitchRow(
            title = tr("Affective dialog", "আবেগ বোঝা কথোপকথন"),
            description = tr("2.5 models only: adapts tone to your voice", "শুধু 2.5 মডেল: আপনার কণ্ঠ অনুযায়ী সুর বদলায়"),
            checked = voice.affectiveDialog,
            onCheckedChange = { on -> updateVoice { it.copy(affectiveDialog = on) } },
        )
        HudSwitchRow(
            title = tr("Proactive audio", "প্রোঅ্যাক্টিভ অডিও"),
            description = tr("2.5 models only (always on for 3.8): ignores speech not meant for it", "শুধু 2.5 মডেল (3.8-এ সবসময় চালু): অপ্রাসঙ্গিক কথা উপেক্ষা করে"),
            checked = voice.proactiveAudio,
            onCheckedChange = { on -> updateVoice { it.copy(proactiveAudio = on) } },
        )
        HudSwitchRow(
            title = tr("Mute mic while speaking", "বলার সময় মাইক বন্ধ"),
            description = tr("Turn on if the agent hears itself from the speaker", "এজেন্ট স্পিকার থেকে নিজের কথা শুনলে চালু করুন"),
            checked = voice.halfDuplex,
            onCheckedChange = { on -> updateVoice { it.copy(halfDuplex = on) } },
        )
    }

    HudPanel(tr("Connection", "সংযোগ")) {
        key(voice.baseUrl.isEmpty(), voice.apiVersion.isEmpty()) {
            BoundTextField(
                initial = voice.baseUrl,
                onChange = { host -> updateVoice { it.copy(baseUrl = host.trim()) } },
                label = tr("API host", "API হোস্ট"),
                monospace = true,
            )
            BoundTextField(
                initial = voice.apiVersion,
                onChange = { version -> updateVoice { it.copy(apiVersion = version.trim()) } },
                label = tr("API version", "API ভার্সন"),
                monospace = true,
            )
        }
    }
}

@Composable
private fun TavilyAccountsPanel(
    app: ArohiApp,
    accounts: List<TavilyAccount>,
    update: ((AppSettings) -> AppSettings) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = LocalPalette.current

    // A key can be saved in the vault while its account record never reached settings (an older single
    // key, or a save that was cancelled by leaving this screen). Show those keys again instead of letting
    // the user believe the key is gone.
    LaunchedEffect(accounts) {
        val known = accounts.map { it.keyName }.toSet()
        val orphan = app.vault.names()
            .filter { it.startsWith(TavilyAccount.KEY_PREFIX) && it !in known }
            .sorted()
            .firstOrNull() ?: return@LaunchedEffect
        update { s ->
            s.copy(
                tavilyAccounts = s.tavilyAccounts + TavilyAccount(
                    id = orphan.removePrefix(TavilyAccount.KEY_PREFIX),
                    name = "Recovered key",
                    keyName = orphan,
                    enabled = true,
                ),
            )
        }
    }

    HudPanel(tr("Tavily Search · Multi-Account & Rotation", "Tavily সার্চ · একাধিক অ্যাকাউন্ট ও রোটেশন")) {
        Text(
            tr(
                "Rotates among enabled accounts and falls back automatically if an account hits rate limit.",
                "সক্রিয় অ্যাকাউন্টগুলোর মধ্যে রাউন্ড-রবিন রোটেশন ও লিমিট শেষ হলে অটো-ফলব্যাক হয়।",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )

        accounts.forEachIndexed { _, account ->
            key(account.id) {
                var status by remember { mutableStateOf("") }
                var ok by remember { mutableStateOf(true) }
                var busy by remember { mutableStateOf(false) }
                // The key as typed, so Test does not race the background vault write.
                var typedKey by remember { mutableStateOf("") }

                Column(
                    Modifier.fillMaxWidth()
                        .glass(strength = 0.5f)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BoundTextField(
                            initial = account.name,
                            onChange = { newName ->
                                update { s ->
                                    s.copy(tavilyAccounts = s.tavilyAccounts.map {
                                        if (it.id == account.id) it.copy(name = newName.trim()) else it
                                    })
                                }
                            },
                            label = tr("Account Name", "অ্যাকাউন্টের নাম"),
                            modifier = Modifier.weight(1f),
                        )
                        HudIconButton(
                            icon = Icons.Rounded.Delete,
                            description = tr("Delete account", "অ্যাকাউন্ট মুছুন"),
                            onClick = {
                                app.vault.remove(account.keyName)
                                update { s -> s.copy(tavilyAccounts = s.tavilyAccounts.filterNot { it.id == account.id }) }
                            },
                        )
                    }

                    VaultField(
                        app = app,
                        keyName = account.keyName,
                        label = tr("API Key", "API Key"),
                        onEdit = {
                            typedKey = it
                            status = ""
                        },
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        HudButton(
                            tr("Test", "পরীক্ষা"),
                            onClick = {
                                busy = true
                                scope.launch {
                                    // Prefer the key as typed; only fall back to the vault when nothing was typed,
                                    // so Test never checks an older saved key than the one on screen.
                                    val key = typedKey.trim().ifBlank { app.vault.read(account.keyName).orEmpty() }
                                    if (key.isBlank()) {
                                        ok = false
                                        status = tr("Enter API key", "API key দিন")
                                        busy = false
                                        return@launch
                                    }
                                    try {
                                        app.api.searchTavily(key, "test", maxResults = 1)
                                        ok = true
                                        status = tr("Works", "ঠিক আছে")
                                    } catch (e: Exception) {
                                        ok = false
                                        status = e.message.orEmpty()
                                    }
                                    busy = false
                                }
                            },
                            icon = Icons.Rounded.NetworkCheck,
                            enabled = !busy,
                        )

                        HudChip(
                            text = if (account.enabled) tr("Active", "সক্রিয়") else tr("Disabled", "বন্ধ"),
                            selected = account.enabled,
                            onClick = {
                                update { s ->
                                    s.copy(tavilyAccounts = s.tavilyAccounts.map {
                                        if (it.id == account.id) it.copy(enabled = !it.enabled) else it
                                    })
                                }
                            },
                        )
                    }
                    TestStatus(status, ok)
                }
            }
        }

        HudButton(
            tr("+ Add Tavily Account", "+ নতুন Tavily অ্যাকাউন্ট যোগ"),
            onClick = {
                val newId = System.currentTimeMillis().toString()
                val newName = "Account ${accounts.size + 1}"
                val newKeyName = "tavily_key_$newId"
                update { s ->
                    s.copy(tavilyAccounts = s.tavilyAccounts + TavilyAccount(newId, newName, newKeyName, enabled = true))
                }
            },
            icon = Icons.Rounded.Add,
        )
    }
}
