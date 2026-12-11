package dev.arohi.agent.agent

import dev.arohi.agent.sandbox.LinuxSandbox
import dev.arohi.agent.sandbox.SandboxResult

/**
 * Why a shell command is too dangerous to run inside the sandbox without asking first.
 * This is a guardrail for a small set of destructive commands, not an isolation boundary:
 * the Linux sandbox stays the real boundary, and unknown commands still run inside it.
 */
data class SandboxRisk(val label: String)

private val POWER_TOOLS = Regex("""(^|[;&|]\s*)(sudo\s+)?(mkfs(\.[a-z0-9]+)?|wipefs|fdisk|parted|mkswap)\b""")

private val DEVICE_WRITE = Regex("""\bdd\b[^;|&\n]*\bof=\s*/dev/""")

private val REMOTE_TO_SHELL = Regex("""\b(curl|wget)\b[^|;\n]*\|\s*(sudo\s+)?(sh|bash|zsh|dash)\b""")

private val FORK_BOMB = Regex(""":\s*\(\s*\)\s*\{.*\|.*&.*\}""")

private val NO_PRESERVE_ROOT = Regex("""--no-preserve-root""")

private val DANGEROUS_TARGETS = listOf(
    "/",
    "/*",
    "~",
    "~/*",
    "/sdcard",
    "/sdcard/*",
    "/storage",
    "/storage/*",
    "/data",
    "/system",
    "/root",
    "/workspace",
    "/workspace/*",
)

/**
 * Returns the risk when [command] would delete large parts of the phone or its storage,
 * overwrite a device, install a remote script straight into a shell, or similar. Ordinary
 * commands, including `rm -rf` inside a project folder, run without a prompt unless the command
 * explicitly targets the shared `/workspace` tree.
 */
fun sandboxRisk(command: String): SandboxRisk? {
    val text = command.lowercase().replace(Regex("""\s+"""), " ").trim()
    if (text.isEmpty()) return null
    if (FORK_BOMB.containsMatchIn(text)) return SandboxRisk("looks like a fork bomb")
    if (POWER_TOOLS.containsMatchIn(text)) return SandboxRisk("changes disks or partitions")
    if (DEVICE_WRITE.containsMatchIn(text)) return SandboxRisk("writes straight to a device")
    if (REMOTE_TO_SHELL.containsMatchIn(text)) return SandboxRisk("pipes a download straight into a shell")
    if (chmodsRootPath(text)) return SandboxRisk("opens the whole file system to everyone")
    if (NO_PRESERVE_ROOT.containsMatchIn(text)) return SandboxRisk("removes files without the root safety check")
    if (deletesRootTree(text)) return SandboxRisk("recursively deletes a whole phone or home folder")
    if (changesRootPermissions(text)) return SandboxRisk("opens the whole file system to everyone")
    return null
}

/** The user refused a risky sandbox command, so it never ran. */
class SandboxDeniedException(message: String) : Exception(message)

/**
 * Runs [command] in the sandbox after asking the user when [sandboxRisk] flags it.
 * Ordinary commands run straight through.
 * @throws SandboxDeniedException when the user denies a risky command.
 */
suspend fun LinuxSandbox.execWithRiskApproval(
    command: String,
    permissions: PermissionBroker,
    timeoutSeconds: Int,
    workingDir: String = "/workspace",
    environment: Map<String, String> = emptyMap(),
    maxOutputChars: Int = 12_000,
    onOutputChunk: ((String) -> Unit)? = null,
): SandboxResult {
    val risk = sandboxRisk(command)
    if (risk != null) {
        val detail = "${risk.label}\n\n${command.take(RISK_PREVIEW_CHARS)}"
        if (permissions.askSandbox(command, detail) == SandboxDecision.DENY) {
            throw SandboxDeniedException("The user denied this command because it ${risk.label}")
        }
    }
    return exec(
        command,
        workingDir = workingDir,
        timeoutSeconds = timeoutSeconds,
        environment = environment,
        maxOutputChars = maxOutputChars,
        onOutputChunk = onOutputChunk,
    )
}

private const val RISK_PREVIEW_CHARS = 400

private fun chmodsRootPath(text: String): Boolean = text.split(Regex("""[;&|\n]""")).any { segment ->
    val tokens = segment.trim().split(' ').filter { it.isNotEmpty() }
    val chmod = tokens.indexOfFirst { it == "chmod" || it.endsWith("/chmod") }
    if (chmod < 0) return@any false
    val args = tokens.drop(chmod + 1)
    val broad = args.any { it == "777" || it == "a+rwx" || it.matches(Regex("""[ugoa]*[+=-]rwx""")) }
    if (!broad) return@any false
    args.filterNot { it.startsWith("-") || it.startsWith("+") || it.all(Char::isDigit) }.any { target ->
        val path = target.trim('"', '\'').trimEnd('/').ifEmpty { "/" }
        path in DANGEROUS_TARGETS || path == "\$home" || path == "\${home}"
    }
}

/** True when a recursive broad permission change targets root storage rather than a project file. */
private fun changesRootPermissions(text: String): Boolean = text.split(Regex("""[;&|\n]""")).any { segment ->
    val tokens = segment.trim().split(' ').filter { it.isNotEmpty() }
    val chmod = tokens.indexOfFirst { it == "chmod" || it.endsWith("/chmod") }
    if (chmod < 0) return@any false
    val args = tokens.drop(chmod + 1)
    val recursive = args.any { it == "-R" || it == "-r" || it.startsWith("-") && it.drop(1).any { flag -> flag == 'r' || flag == 'R' } }
    val broad = args.any { it == "777" || it == "a+rwx" || it.matches(Regex("""[ugoa]*[+=-]rwx""")) }
    if (!recursive || !broad) return@any false
    args.filterNot { it.startsWith("-") || it.startsWith("+") || it.all(Char::isDigit) }.any { target ->
        val path = target.trim('"', '\'').trimEnd('/').ifEmpty { "/" }
        path in DANGEROUS_TARGETS || path.startsWith("/sdcard/") || path.startsWith("/storage/") || path.startsWith("/data/") ||
            path.startsWith("/workspace/") || path.startsWith("/system/") || path == "\$home" || path == "\${home}" ||
            path.startsWith("\$prefix") || path.startsWith("\${prefix}")
    }
}

/** True when any `rm -r` segment targets root, shared phone storage, the sandbox home or shared workspace. */
private fun deletesRootTree(text: String): Boolean = text.split(Regex("""[;&|\n]""")).any { segment ->
    val tokens = segment.trim().split(' ').filter { it.isNotEmpty() }
    val rm = tokens.indexOfFirst { it == "rm" || it.endsWith("/rm") }
    if (rm < 0) return@any false
    val args = tokens.drop(rm + 1)
    val recursive = args.any { arg ->
        (arg.startsWith("-") && !arg.startsWith("--") && (arg.contains('r') || arg.contains('R')) && arg.length > 1) ||
            arg == "--recursive"
    }
    if (!recursive) return@any false
    args.filterNot { it.startsWith("-") }.any { target ->
        val path = target.trim('"', '\'').trimEnd('/').ifEmpty { "/" }
        path in DANGEROUS_TARGETS ||
            path.startsWith("/sdcard/") ||
            path.startsWith("/storage/") ||
            path.startsWith("/data/data/") ||
            path.startsWith("/system/") ||
            path == "\$home" ||
            path == "\${home}" ||
            path.startsWith("\$prefix") ||
            path.startsWith("\${prefix}")
    }
}
