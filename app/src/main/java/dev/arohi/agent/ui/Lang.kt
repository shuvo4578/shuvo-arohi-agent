package dev.arohi.agent.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.arohi.agent.data.AppLanguage

/** The app's current language. Kept as snapshot state so every screen updates when it changes. */
object Lang {
    var current by mutableStateOf(AppLanguage.BENGALI)
}

/** Picks the text for the current language. */
fun tr(en: String, bn: String): String = if (Lang.current == AppLanguage.BENGALI) bn else en
