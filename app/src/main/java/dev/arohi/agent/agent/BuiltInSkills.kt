package dev.arohi.agent.agent

import android.content.Context
import java.io.IOException

/** Reads first-run skill templates from APK assets; active skill content lives in the workspace. */
internal fun loadBuiltInSkills(context: Context): Map<String, String> {
    val assetRoot = "workspace/skills"
    return context.assets.list(assetRoot).orEmpty().sorted().mapNotNull { name ->
        val folder = "$assetRoot/$name"
        if ("SKILL.md" !in context.assets.list(folder).orEmpty()) return@mapNotNull null
        val text = try {
            context.assets.open("$folder/SKILL.md").bufferedReader().use { it.readText() }
        } catch (error: IOException) {
            throw IOException("Could not load built-in skill '$name' from APK assets", error)
        }
        name to text
    }.toMap()
}
