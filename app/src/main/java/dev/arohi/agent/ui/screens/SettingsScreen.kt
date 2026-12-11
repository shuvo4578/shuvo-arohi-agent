package dev.arohi.agent.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.data.AppLanguage
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.device.DeviceAccesses
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudSwitchRow
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException

@Composable
fun SettingsScreen(app: ArohiApp, settings: AppSettings, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val update: ((AppSettings) -> AppSettings) -> Unit = { change -> scope.launch { app.settings.update(change) } }

    HudScreen(tr("Settings", "সেটিংস"), onBack) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HudPanel(tr("Language", "ভাষা")) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HudChip("বাংলা", settings.language == AppLanguage.BENGALI, { update { it.copy(language = AppLanguage.BENGALI) } })
                    HudChip("English", settings.language == AppLanguage.ENGLISH, { update { it.copy(language = AppLanguage.ENGLISH) } })
                }
            }

            AppearancePanel(settings.appearance) { change -> update { it.copy(appearance = change(it.appearance)) } }

            HudPanel(tr("Safety", "নিরাপত্তা")) {
                Text(
                    tr(
                        "Only a small set of destructive commands inside the Linux sandbox asks for confirmation. Other actions are handled in chat.",
                        "শুধু Linux স্যান্ডবক্সের কিছু ধ্বংসাত্মক কমান্ডে নিশ্চিতকরণ চাওয়া হয়। অন্য কাজের অনুমতি চ্যাটে সামলানো হয়।",
                    ),
                    color = LocalPalette.current.muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
                HudSwitchRow(
                    title = tr("Kill switch", "কিল সুইচ"),
                    description = tr("Stops the agent and blocks it from starting", "এজেন্ট বন্ধ করে এবং চালু হতে দেয় না"),
                    checked = settings.killSwitch,
                    onCheckedChange = { on ->
                        if (on) app.agent.stop()
                        update { it.copy(killSwitch = on) }
                    },
                )
            }

            HudPanel(tr("Background", "ব্যাকগ্রাউন্ড")) {
                HudSwitchRow(
                    title = tr("Keep running", "চালু রাখুন"),
                    description = tr(
                        "Keeps the agent alive with a notification when the app is not on screen",
                        "অ্যাপ সামনে না থাকলেও নোটিফিকেশন দিয়ে এজেন্ট চালু রাখে",
                    ),
                    checked = settings.keepRunning,
                    onCheckedChange = { on -> update { it.copy(keepRunning = on) } },
                )
                HudSwitchRow(
                    title = tr("Floating icon", "ভাসমান আইকন"),
                    description = tr(
                        "A small orb over other apps. Hold it to start or stop, tap it to nudge, double tap to hide. " +
                            "If the access is missing, its settings page opens; switch this on again after allowing it",
                        "অন্য অ্যাপের ওপরে ছোট অর্ব। চেপে ধরলে চালু বা বন্ধ, এক ট্যাপে সাড়া, দুই ট্যাপে লুকায়। " +
                            "অনুমতি না থাকলে সেটিংসের পাতা খুলবে; অনুমতি দিয়ে আবার এটি চালু করুন",
                    ),
                    checked = settings.floatingIcon.enabled,
                    onCheckedChange = { on ->
                        if (on && !Settings.canDrawOverlays(context)) {
                            DeviceAccesses.all.first { it.id == "overlay" }.openSettings(context)
                        } else {
                            update { it.copy(floatingIcon = it.floatingIcon.copy(enabled = on)) }
                        }
                    },
                )
            }

            BackupPanel(app)
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Export all settings to a file, or load them back. API keys are never part of the file. */
@Composable
private fun BackupPanel(app: ArohiApp) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                status = try {
                    writeText(context, uri, app.settings.exportJson())
                    tr("Settings exported.", "সেটিংস এক্সপোর্ট হয়েছে।")
                } catch (e: IOException) {
                    tr("Export failed: ", "এক্সপোর্ট হয়নি: ") + e.message
                }
            }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                status = try {
                    app.settings.importJson(readText(context, uri))
                    tr("Settings imported.", "সেটিংস ইমপোর্ট হয়েছে।")
                } catch (e: IOException) {
                    tr("Import failed: ", "ইমপোর্ট হয়নি: ") + e.message
                } catch (e: SerializationException) {
                    tr("This file is not a valid Arohi settings file.", "এটি সঠিক Arohi সেটিংস ফাইল নয়।")
                }
            }
        }
    }

    HudPanel(tr("Backup", "ব্যাকআপ")) {
        Text(
            tr(
                "Saves every setting to a file. API keys stay in the phone's secure storage and are not exported.",
                "সব সেটিংস একটি ফাইলে সেভ হয়। API key ফোনের সুরক্ষিত স্টোরেজে থাকে, এক্সপোর্ট হয় না।",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HudButton(tr("Export", "এক্সপোর্ট"), { export.launch("arohi-settings.json") }, icon = Icons.Rounded.Upload)
            HudButton(tr("Import", "ইমপোর্ট"), { import.launch(arrayOf("application/json", "text/plain")) }, icon = Icons.Rounded.Download)
        }
        if (status.isNotEmpty()) {
            Text(status, style = MaterialTheme.typography.bodySmall, color = palette.primary)
        }
    }
}

private suspend fun writeText(context: Context, uri: Uri, text: String) = withContext(Dispatchers.IO) {
    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open the file")
    stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
}

private suspend fun readText(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")
    stream.use { String(it.readBytes(), Charsets.UTF_8) }
}
