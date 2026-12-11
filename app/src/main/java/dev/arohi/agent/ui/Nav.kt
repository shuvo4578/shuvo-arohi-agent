package dev.arohi.agent.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.graphics.vector.ImageVector

/** The sections of the drawer, in the order they are listed. */
enum class Section(val icon: ImageVector, private val en: String, private val bn: String) {
    TERMINAL(Icons.Rounded.Terminal, "Terminal", "টার্মিনাল"),
    SETTINGS(Icons.Rounded.Tune, "Settings", "সেটিংস"),
    PLUGINS(Icons.Rounded.Extension, "Plugins", "প্লাগইন"),
    SKILLS(Icons.Rounded.AutoAwesome, "Skills", "স্কিল"),
    MEMORY(Icons.Rounded.Psychology, "Memory & Instructions", "মেমোরি ও নির্দেশনা"),
    SESSIONS(Icons.Rounded.History, "Sessions", "সেশন"),
    CRON(Icons.Rounded.Schedule, "Cron Jobs", "ক্রন জব"),
    WORKERS(Icons.Rounded.Groups, "Workers", "ওয়ার্কার"),
    MONITOR(Icons.Rounded.Insights, "Monitor & Logs", "মনিটর ও লগ"),
    PERMISSIONS(Icons.Rounded.Shield, "Permissions", "পারমিশন"),
    MODELS(Icons.Rounded.Hub, "AI Models", "এআই মডেল");

    val title: String get() = tr(en, bn)
}
