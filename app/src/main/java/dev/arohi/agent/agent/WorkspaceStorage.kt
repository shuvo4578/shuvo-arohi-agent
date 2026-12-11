package dev.arohi.agent.agent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Canonical project files shared by file tools, Linux, plugins and skills. */
class WorkspaceStorage internal constructor(
    val root: File,
    private val legacyWorkspace: File,
    private val legacyPlugins: File,
    private val legacySkills: File,
    private val migrationMarker: File,
    internal val builtInSkills: Map<String, String>,
    private val builderHashes: Map<String, String>,
    internal val builtInPlugins: Map<String, String> = emptyMap(),
) {
    constructor(context: Context) : this(
        root = File(context.filesDir, "sandbox/workspace"),
        legacyWorkspace = File(context.filesDir, "workspace"),
        legacyPlugins = File(context.filesDir, "plugins"),
        legacySkills = File(context.filesDir, "skills"),
        migrationMarker = File(context.filesDir, "sandbox/.workspace-migrated-v1"),
        builtInSkills = loadBuiltInSkills(context),
        builderHashes = BUILDER_HASHES,
        builtInPlugins = loadBuiltInPluginFiles(context),
    )

    val plugins = File(root, "plugins")
    val skills = File(root, "skills")

    /** Moves legacy content into the shared workspace after its destination has been verified. */
    suspend fun ensureReady() = withContext(Dispatchers.IO) {
        synchronized(this@WorkspaceStorage) { migrateLegacyFiles() }
    }

    @Synchronized
    @Throws(IOException::class)
    internal fun migrateLegacyFiles() {
        val migrated = migrationMarker.isFile && migrationMarker.readText().trim() == "complete"
        val legacyPaths = listOf(legacyWorkspace, legacyPlugins, legacySkills)
        val canonicalRoot = root.canonicalFile.toPath()
        val normalizedLegacyPaths = legacyPaths.map { it.canonicalFile.toPath() }
        val overlapsWorkspace = normalizedLegacyPaths.any { legacy ->
            legacy.startsWith(canonicalRoot) || canonicalRoot.startsWith(legacy)
        } || normalizedLegacyPaths.indices.any { left ->
            (left + 1 until normalizedLegacyPaths.size).any { right ->
                val first = normalizedLegacyPaths[left]
                val second = normalizedLegacyPaths[right]
                first.startsWith(second) || second.startsWith(first)
            }
        }
        if (overlapsWorkspace) throw IOException("Legacy workspace paths must not overlap the canonical workspace")
        if (java.nio.file.Files.isSymbolicLink(legacyWorkspace.toPath()) ||
            java.nio.file.Files.isSymbolicLink(legacyPlugins.toPath()) ||
            java.nio.file.Files.isSymbolicLink(legacySkills.toPath())
        ) {
            throw IOException("Workspace migration does not move symbolic-link roots")
        }
        ensureDirectory(root)
        copyChildren(legacyWorkspace, root)
        copyChildren(legacyPlugins, plugins)
        copyChildren(legacySkills, skills)
        verifyLegacyCopy(legacyWorkspace, root)
        verifyLegacyCopy(legacyPlugins, plugins)
        verifyLegacyCopy(legacySkills, skills)
        upgradeUnmodifiedBuilders()
        seedBuiltInPlugins()
        seedSkills(restore = false)
        verifyLegacyCopy(legacyWorkspace, root)
        verifyLegacyCopy(legacyPlugins, plugins)
        verifyLegacyCopy(legacySkills, skills)
        removeLegacyTree(legacyWorkspace)
        removeLegacyTree(legacyPlugins)
        removeLegacyTree(legacySkills)
        if (!migrated) {
            val parent = migrationMarker.parentFile ?: throw IOException("No folder for ${migrationMarker.path}")
            ensureDirectory(parent)
            migrationMarker.writeText("complete\n")
        }
    }

    @Synchronized
    @Throws(IOException::class)
    private fun seedBuiltInPlugins() {
        builtInPlugins.forEach { (name, text) ->
            val manifest = File(File(plugins, name), PluginStore.MANIFEST_FILE)
            if (name in BUILT_IN_PLUGIN_NAMES) {
                ensureDirectory(manifest.parentFile ?: throw IOException("No folder for ${manifest.path}"))
                if (!manifest.exists()) {
                    val staged = File(manifest.parentFile, ".${manifest.name}.seed-tmp")
                    if (staged.exists() && !staged.delete()) throw IOException("Cannot replace ${staged.path}")
                    staged.writeText(text)
                    if (!staged.renameTo(manifest)) {
                        staged.delete()
                        throw IOException("Cannot install built-in plugin manifest ${manifest.path}")
                    }
                }
            }
        }
    }

    @Synchronized
    @Throws(IOException::class)
    internal fun seedSkills(restore: Boolean) {
        ensureDirectory(skills)
        val marker = File(skills, ".seeded")
        val known = marker.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
        var changed = !marker.isFile || marker.length() == 0L
        val legacyEmptyMarker = marker.isFile && marker.length() == 0L
        val previousSeedNames = if (legacyEmptyMarker) LEGACY_SEED_HASHES.keys else emptySet()
        builtInSkills.forEach { (name, text) ->
            val file = File(File(skills, name), SkillStore.SKILL_FILE)
            val unchangedSeed = file.isFile && (
                builderHashes[name]?.let { sha256(file.readBytes()) == it } == true ||
                    LEGACY_SEED_HASHES[name]?.let { sha256(file.readBytes()) == it } == true
                )
            val seed = restore ||
                name !in known && name !in previousSeedNames && !file.exists() ||
                name in previousSeedNames && unchangedSeed
            if ((!marker.isFile || legacyEmptyMarker) && (seed || file.isFile)) known += name
            if (seed) {
                if (!file.exists()) {
                    ensureDirectory(file.parentFile ?: throw IOException("No folder for ${file.path}"))
                    val staged = File(file.parentFile, ".${file.name}.seed-tmp")
                    if (staged.exists() && !staged.delete()) throw IOException("Cannot replace ${staged.path}")
                    staged.writeText(text)
                    if (!staged.renameTo(file)) {
                        staged.delete()
                        throw IOException("Cannot install built-in skill ${file.path}")
                    }
                } else if (seed && unchangedSeed) {
                    val staged = File(file.parentFile, ".${file.name}.seed-tmp")
                    if (staged.exists() && !staged.delete()) throw IOException("Cannot replace ${staged.path}")
                    staged.writeText(text)
                    if (!staged.renameTo(file)) {
                        staged.delete()
                        throw IOException("Cannot update built-in skill ${file.path}")
                    }
                }
                known += name
                changed = true
            }
        }
        if (changed) marker.writeText(known.sorted().joinToString("\n", postfix = "\n"))
    }

    private fun copyChildren(source: File, destination: File) {
        if (!source.isDirectory) return
        ensureDirectory(destination)
        source.listFiles()?.sortedBy { it.name }?.forEach { child ->
            copyWithoutOverwrite(child, File(destination, child.name))
        } ?: throw IOException("Cannot list ${source.path}")
    }

    private fun copyWithoutOverwrite(source: File, destination: File) {
        if (java.nio.file.Files.isSymbolicLink(source.toPath())) {
            throw IOException("Workspace migration does not move symbolic links: ${source.path}")
        }
        if (source.isDirectory) {
            if (destination.exists() && !destination.isDirectory) {
                throw IOException("Workspace migration conflict: ${destination.path} is not a folder")
            }
            ensureDirectory(destination)
            source.listFiles()?.sortedBy { it.name }?.forEach { child ->
                copyWithoutOverwrite(child, File(destination, child.name))
            } ?: throw IOException("Cannot list ${source.path}")
        } else if (source.isFile) {
            if (destination.exists()) {
                if (!destination.isFile) {
                    throw IOException("Workspace migration conflict: ${destination.path} is not a file")
                }
                if (!source.readBytes().contentEquals(destination.readBytes())) {
                    throw IOException("Workspace migration conflict: both ${source.path} and ${destination.path} exist with different contents")
                }
                return
            }
            val parent = destination.parentFile ?: throw IOException("No folder for ${destination.path}")
            ensureDirectory(parent)
            source.copyTo(destination, overwrite = false)
        } else {
            throw IOException("Workspace migration cannot move unsupported file type: ${source.path}")
        }
    }

    private fun verifyLegacyCopy(source: File, destination: File) {
        if (!source.exists()) return
        if (java.nio.file.Files.isSymbolicLink(source.toPath())) {
            throw IOException("Workspace migration does not move symbolic links: ${source.path}")
        }
        if (source.isDirectory) {
            if (!destination.isDirectory) throw IOException("Workspace migration verification failed: ${destination.path} is missing")
            val children = source.listFiles() ?: throw IOException("Cannot list ${source.path}")
            children.forEach { child -> verifyLegacyCopy(child, File(destination, child.name)) }
        } else if (source.isFile) {
            if (!destination.isFile) throw IOException("Workspace migration verification failed: ${destination.path} is missing")
            if (!source.readBytes().contentEquals(destination.readBytes())) {
                throw IOException("Workspace migration verification failed: contents differ for ${source.path}")
            }
        }
    }

    private fun removeLegacyTree(source: File) {
        if (!source.exists()) return
        if (java.nio.file.Files.isSymbolicLink(source.toPath())) {
            throw IOException("Workspace migration will not remove symbolic links: ${source.path}")
        }
        if (source.isDirectory) {
            source.listFiles()?.forEach(::removeLegacyTree) ?: throw IOException("Cannot list ${source.path}")
            if (!source.delete()) throw IOException("Cannot remove legacy folder ${source.path}")
        } else if (source.isFile) {
            if (!source.delete()) throw IOException("Cannot remove legacy file ${source.path}")
        } else {
            throw IOException("Workspace migration cannot remove unsupported file type: ${source.path}")
        }
    }

    private fun upgradeUnmodifiedBuilders() {
        builderHashes.forEach { (name, hash) ->
            val targetFile = File(File(skills, name), SkillStore.SKILL_FILE)
            if (targetFile.isFile && sha256(targetFile.readBytes()) == hash) {
                builtInSkills[name]?.let { targetFile.writeText(it) }
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create ${directory.path}")
    }

    companion object {
        internal val BUILT_IN_PLUGIN_NAMES = setOf("files", "sandbox", "termux", "web", "device")
        internal val BUILDER_HASHES = mapOf(
            "skill-builder" to "8ac4f8beb105ada0c09e49c9ab70851e54fbd5d94c56f0d967226afed0da5baf",
            "plugin-builder" to "74ccd59253ed69665e18710aa71540d40299dd6d5830d1f0226e8801b18e807f",
        )

        internal val LEGACY_SEED_HASHES = mapOf(
            "skill-builder" to "2397837d7b9d108bca51c0cd129cf89ecbb3bcebf98e044717e42bfd1022cc85",
            "plugin-builder" to "45d7381bb2eb40473bcf41b96127ff03c10301b9d39767147c7d3558b754d59a",
            "coding" to "d6e9165ba618c0d5e3f2eb9952eb84aff6476bf51e38ce01cc08593b1f66e7d8",
            "file-management" to "c268ee9b3b4490889accee70205f7996ae967b46a36f3054d42255036c9c08af",
            "tavily-research" to "33566d95bec5d30d83cbce8de8c998215245e15edd7bea2783b6bfc549d3ddd7",
        )
    }
}
