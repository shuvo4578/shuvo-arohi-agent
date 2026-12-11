package dev.arohi.agent.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.Plugin
import dev.arohi.agent.agent.PluginException
import dev.arohi.agent.agent.PluginManifest
import dev.arohi.agent.agent.PluginToolSpec
import dev.arohi.agent.agent.pluginSecretKey
import dev.arohi.agent.agent.secretNames
import dev.arohi.agent.agent.pluginSummary
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.ConfirmDialog
import dev.arohi.agent.ui.components.EmptyHint
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.components.HudLabel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudSwitchRow
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch
import java.io.IOException

private const val TAG = "Plugins"

/** Lists the plugins: switch them on or off, see their tools, save their secrets, remove them, install new ones. */
@Composable
fun PluginsScreen(app: ArohiApp, onBack: () -> Unit) {
    val version by app.plugins.changes.collectAsStateWithLifecycle()
    var plugins by remember { mutableStateOf<List<Plugin>?>(null) }
    var viewing by remember { mutableStateOf<Plugin?>(null) }
    var removing by remember { mutableStateOf<Plugin?>(null) }
    var installing by remember { mutableStateOf(false) }

    LaunchedEffect(version) { plugins = app.plugins.workspacePlugins() }

    HudScreen(
        title = tr("Plugins", "প্লাগইন"),
        onBack = onBack,
        actions = {
            HudIconButton(Icons.Rounded.Download, tr("Install a plugin", "প্লাগইন ইনস্টল করুন"), { installing = true }, size = 40.dp)
        },
    ) {
        val shown = plugins
        when {
            shown == null -> Unit
            shown.isEmpty() -> EmptyHint(tr("No plugins.", "কোনো প্লাগইন নেই।"))
            else -> LazyColumn(
                Modifier.weight(1f).navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(shown, key = { it.name }) { plugin ->
                    PluginCard(
                        plugin = plugin,
                        onActive = { active -> app.change { app.plugins.setActive(plugin.name, active) } },
                        onView = { viewing = plugin },
                        onRemove = { removing = plugin },
                    )
                }
            }
        }
    }

    viewing?.let { plugin -> PluginDialog(app, plugin, onDismiss = { viewing = null }) }
    removing?.let { plugin ->
        ConfirmDialog(
            title = tr("Remove this plugin?", "এই প্লাগইন মুছবেন?"),
            message = "${plugin.name}\n\n${plugin.description}",
            confirmText = tr("Remove", "মুছুন"),
            onConfirm = {
                app.change {
                    app.plugins.remove(plugin.name)
                    app.pluginRunner.forgetSecrets(plugin)
                }
            },
            onDismiss = { removing = null },
        )
    }
    if (installing) InstallPluginDialog(app, onDismiss = { installing = false })
}

/** Runs a change to the plugins and logs it when it fails. */
private fun ArohiApp.change(block: suspend () -> Unit) {
    scope.launch {
        try {
            block()
        } catch (e: IOException) {
            log.error(TAG, "Could not change a plugin", e)
        } catch (e: PluginException) {
            log.error(TAG, "Could not change a plugin", e)
        }
    }
}

@Composable
private fun PluginCard(plugin: Plugin, onActive: (Boolean) -> Unit, onView: () -> Unit, onRemove: () -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().glass(ChipShape, strength = 0.7f).padding(start = 14.dp, top = 12.dp, bottom = 6.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HudSwitchRow(plugin.name, plugin.active, onActive, description = plugin.description.ifEmpty { null })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                buildString {
                    append(if (plugin.builtIn) tr("Built in", "বিল্ট-ইন") else "v${plugin.manifest.version}")
                    append("  ·  ").append(plugin.manifest.tools.size).append(tr(" tools", " টুল"))
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
            HudIconButton(Icons.Rounded.Visibility, tr("View", "দেখুন"), onView, size = 36.dp)
            if (!plugin.builtIn) {
                HudIconButton(Icons.Rounded.Delete, tr("Remove", "মুছুন"), onRemove, size = 36.dp, tint = palette.danger)
            }
        }
    }
}

@Composable
private fun PluginDialog(app: ArohiApp, plugin: Plugin, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val secrets = remember(plugin) { plugin.manifest.secretNames() }
    HudDialog(
        title = plugin.name,
        onDismiss = onDismiss,
        buttons = { HudButton(tr("Close", "বন্ধ"), onDismiss, primary = true) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (plugin.description.isNotEmpty()) {
                Text(plugin.description, style = MaterialTheme.typography.bodySmall, color = palette.onSurface)
            }
            HudLabel(tr("Tools", "টুল"))
            plugin.manifest.tools.forEach { tool -> ToolLines(tool) }
            if (!plugin.builtIn) {
                HudLabel(tr("What it does", "এটি যা করে"))
                Text(
                    pluginSummary(plugin.manifest),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = palette.secondary,
                )
            }
            if (secrets.isNotEmpty()) {
                HudLabel(tr("Secrets", "গোপন কী"))
                secrets.forEach { name -> SecretRow(app, plugin.name, name) }
            }
        }
    }
}

@Composable
private fun ToolLines(tool: PluginToolSpec) {
    val palette = LocalPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(tool.name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = palette.primary)
        if (tool.description.isNotEmpty()) {
            Text(tool.description, style = MaterialTheme.typography.bodySmall, color = palette.onSurface)
        }
        tool.arguments.forEach { (name, meaning) ->
            Text("$name: $meaning", style = MaterialTheme.typography.bodySmall, color = palette.muted)
        }
    }
}

/** One secret of a plugin. The saved value is never shown again, only replaced. */
@Composable
private fun SecretRow(app: ArohiApp, plugin: String, name: String) {
    val palette = LocalPalette.current
    val key = pluginSecretKey(plugin, name)
    var value by remember(key) { mutableStateOf("") }
    var saved by remember(key) { mutableStateOf(app.vault.has(key)) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                name,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = palette.onSurface,
            )
            Text(
                if (saved) tr("Saved", "সেভ আছে") else tr("Missing", "নেই"),
                style = MaterialTheme.typography.labelSmall,
                color = if (saved) palette.primary else palette.danger,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HudTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier.weight(1f),
                placeholder = if (saved) tr("Type a new value", "নতুন মান লিখুন") else tr("Type the value", "মান লিখুন"),
                secret = true,
            )
            HudButton(
                text = tr("Save", "সেভ"),
                onClick = {
                    app.vault.putAsync(app.scope, key, value.trim())
                    value = ""
                    saved = true
                },
                primary = true,
                enabled = value.isNotBlank(),
            )
        }
    }
}

@Composable
private fun InstallPluginDialog(app: ArohiApp, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var fetched by remember { mutableStateOf<PluginManifest?>(null) }

    fun attempt(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: PluginException) {
                error = e.message
            } catch (e: IOException) {
                error = tr("Network or storage problem: ", "নেটওয়ার্ক বা স্টোরেজ সমস্যা: ") + e.message
            } finally {
                busy = false
            }
        }
    }

    HudDialog(
        title = tr("Install a plugin", "প্লাগইন ইনস্টল করুন"),
        onDismiss = onDismiss,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            val ready = fetched
            if (ready == null) {
                HudButton(
                    text = if (busy) tr("Checking…", "দেখা হচ্ছে…") else tr("Check", "যাচাই"),
                    onClick = { attempt { fetched = app.pluginInstaller.fetch(source) } },
                    primary = true,
                    enabled = !busy && source.isNotBlank(),
                )
            } else {
                HudButton(
                    text = if (busy) tr("Installing…", "ইনস্টল হচ্ছে…") else tr("Install", "ইনস্টল"),
                    onClick = {
                        attempt {
                            app.plugins.save(ready)
                            onDismiss()
                        }
                    },
                    primary = true,
                    enabled = !busy,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val ready = fetched
            if (ready == null) {
                Text(
                    tr(
                        "Paste a GitHub link, a link to a plugin.json file, or a path on this phone. " +
                            "You will see what the plugin does before it is installed.",
                        "GitHub লিংক, plugin.json ফাইলের লিংক, অথবা ফোনের কোনো পাথ দিন। " +
                            "ইনস্টলের আগে প্লাগইন কী করে তা দেখানো হবে।",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                HudTextField(
                    value = source,
                    onValueChange = { source = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "https://github.com/…",
                    monospace = true,
                )
            } else {
                Text(ready.name, style = MaterialTheme.typography.bodyMedium, color = palette.primary)
                Text(
                    pluginSummary(ready),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = palette.onSurface,
                )
                Text(
                    tr(
                        "Install only plugins you trust: they can send data to the links above or run commands above in Termux or the Linux sandbox.",
                        "শুধু বিশ্বস্ত প্লাগইন ইনস্টল করুন: এরা উপরের লিংকে তথ্য পাঠাতে বা Termux/Linux sandbox-এ কমান্ড চালাতে পারে।",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
            }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = palette.danger) }
        }
    }
}
