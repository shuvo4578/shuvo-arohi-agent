package dev.arohi.agent.ui.screens

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.device.AccessKind
import dev.arohi.agent.device.AdbException
import dev.arohi.agent.device.DeviceAccess
import dev.arohi.agent.device.DeviceAccesses
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudScreen
import dev.arohi.agent.ui.components.HudTextField
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch

/**
 * Every Android permission the app can use, with its real state read from Android each time the
 * screen comes to the front. Nothing here is needed for the app to run; a missing one only
 * closes the feature that uses it.
 */
@Composable
fun PermissionsScreen(app: ArohiApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val accesses = remember { DeviceAccesses.all.filter { it.applies } }
    var granted by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    var asked by remember { mutableStateOf<DeviceAccess?>(null) }
    var noPage by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var adbBusy by remember { mutableStateOf(false) }
    var adbNote by remember { mutableStateOf<AdbNote?>(null) }

    fun refresh() {
        granted = accesses.associate { it.id to it.granted(context) }
    }

    fun openSettings(access: DeviceAccess) {
        if (!access.openSettings(context)) noPage = true
    }

    /** Runs one ADB job and shows what really came of it; [job] returns the text for a good end. */
    fun adbJob(job: suspend () -> AdbNote) {
        adbBusy = true
        adbNote = null
        scope.launch {
            adbNote = try {
                job()
            } catch (e: AdbException) {
                AdbNote(false, e.message.orEmpty())
            }
            refresh()
            adbBusy = false
        }
    }

    fun giveByAdb(access: DeviceAccess) = adbJob {
        val result = app.adb.grant(access.permissions.first())
        // Only Android's own answer counts, not what the command printed.
        if (access.granted(context)) {
            AdbNote(true, tr("Given", "দেওয়া হয়েছে") + ": " + tr(access.titleEn, access.titleBn))
        } else {
            AdbNote(false, tr("Android did not give it.", "Android এটা দেয়নি।") + " " + result.output)
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
        val access = asked
        asked = null
        // Android shows no dialog once the user has refused for good; the app's settings page is then the only way.
        val refusedForGood = access != null && granted[access.id] == false &&
            access.permissions.none { (context as? Activity)?.shouldShowRequestPermissionRationale(it) == true }
        if (access != null && refusedForGood) openSettings(access)
    }

    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    HudScreen(tr("Permissions", "পারমিশন"), onBack) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    tr(
                        "The app works without any of these. A missing one only closes the feature that needs it.",
                        "এগুলোর কোনোটা ছাড়াও অ্যাপ চলে। যেটা দেওয়া নেই, শুধু তার ফিচারটা বন্ধ থাকে।",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
            }
            items(DeviceAccesses.GROUPS, key = { it }) { group ->
                HudPanel(groupLabel(group)) {
                    if (group == DeviceAccesses.ADB) {
                        Text(
                            tr(
                                "Android gives these only through wireless debugging (ADB). Pair once:\n" +
                                    "1. Connect Wi-Fi. In Settings, Developer options, switch on Wireless debugging.\n" +
                                    "2. Open this app and Settings side by side (split screen).\n" +
                                    "3. In Wireless debugging tap 'Pair device with pairing code'. Keep that window open.\n" +
                                    "4. Type the 6-digit code here and tap Pair.",
                                "এগুলো Android শুধু ওয়্যারলেস ডিবাগিং (ADB) দিয়ে দেয়। একবার পেয়ার করুন:\n" +
                                    "১. Wi-Fi চালু রাখুন। Settings-এর Developer options-এ Wireless debugging চালু করুন।\n" +
                                    "২. এই অ্যাপ আর Settings পাশাপাশি খুলুন (স্প্লিট স্ক্রিন)।\n" +
                                    "৩. Wireless debugging-এ 'Pair device with pairing code' চাপুন। ওই জানালা খোলা রাখুন।\n" +
                                    "৪. ৬ সংখ্যার কোডটা এখানে লিখে পেয়ার চাপুন।",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                        HudTextField(
                            code,
                            { typed -> code = typed.filter(Char::isDigit).take(PAIRING_CODE_DIGITS) },
                            Modifier.fillMaxWidth(),
                            label = tr("Pairing code", "পেয়ারিং কোড"),
                            monospace = true,
                            keyboardType = KeyboardType.Number,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            HudButton(
                                tr("Pair", "পেয়ার"),
                                onClick = {
                                    val typed = code
                                    adbJob {
                                        app.adb.pair(typed)
                                        code = ""
                                        app.adb.connect()
                                        AdbNote(true, tr("Paired and connected.", "পেয়ার হয়েছে, সংযোগও হয়েছে।"))
                                    }
                                },
                                primary = true,
                                enabled = !adbBusy && code.length == PAIRING_CODE_DIGITS,
                            )
                            HudButton(
                                tr("Test connection", "সংযোগ পরীক্ষা"),
                                onClick = {
                                    adbJob {
                                        app.adb.connect()
                                        AdbNote(true, tr("Connected.", "সংযোগ আছে।"))
                                    }
                                },
                                enabled = !adbBusy,
                            )
                        }
                        if (adbBusy) {
                            Text(tr("Working...", "কাজ চলছে..."), style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                        adbNote?.let { note ->
                            Text(
                                note.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (note.ok) palette.secondary else palette.danger,
                            )
                        }
                    }
                    accesses.filter { it.group == group }.forEach { access ->
                        AccessRow(
                            access = access,
                            granted = granted[access.id],
                            enabled = access.kind != AccessKind.ADB || !adbBusy,
                            onGive = {
                                when (access.kind) {
                                    AccessKind.DIALOG -> {
                                        asked = access
                                        launcher.launch(access.permissions.toTypedArray())
                                    }
                                    AccessKind.SETTINGS_PAGE -> openSettings(access)
                                    AccessKind.ADB -> giveByAdb(access)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (noPage) {
        HudDialog(
            title = tr("This phone has no such settings page", "এই ফোনে ওই সেটিংস পাতা নেই"),
            onDismiss = { noPage = false },
            buttons = { HudButton(tr("Close", "বন্ধ"), { noPage = false }) },
            accent = palette.danger,
        ) {
            Text(
                tr("Look for it in the phone's Settings under Apps.", "ফোনের Settings-এ Apps-এর ভেতরে খুঁজে দেখুন।"),
                style = MaterialTheme.typography.bodyMedium,
                color = palette.onSurface,
            )
        }
    }
}

@Composable
private fun AccessRow(access: DeviceAccess, granted: Boolean?, enabled: Boolean, onGive: () -> Unit) {
    val palette = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(tr(access.titleEn, access.titleBn), style = MaterialTheme.typography.bodyLarge, color = palette.onSurface)
            Text(tr(access.useEn, access.useBn), style = MaterialTheme.typography.bodySmall, color = palette.muted)
        }
        when {
            granted == null -> Unit
            granted -> Text(tr("Given", "দেওয়া আছে"), style = MaterialTheme.typography.labelLarge, color = palette.secondary)
            else -> HudButton(tr("Give", "দিন"), onGive, enabled = enabled)
        }
    }
}

private const val PAIRING_CODE_DIGITS = 6

/** The real end of the last ADB job, shown under the pairing buttons. */
private class AdbNote(val ok: Boolean, val text: String)

private fun groupLabel(group: String): String = when (group) {
    DeviceAccesses.VOICE -> tr("Voice and sight", "কথা ও দেখা")
    DeviceAccesses.PEOPLE -> tr("Calls and messages", "কল ও মেসেজ")
    DeviceAccesses.DATA -> tr("Your data", "আপনার ডেটা")
    DeviceAccesses.PLACE -> tr("Location", "লোকেশন")
    DeviceAccesses.NEARBY -> tr("Nearby devices", "কাছের ডিভাইস")
    DeviceAccesses.SPECIAL -> tr("Special access", "বিশেষ অনুমতি")
    DeviceAccesses.ADB -> tr("Given through ADB", "ADB দিয়ে দেওয়া হয়")
    else -> group
}
