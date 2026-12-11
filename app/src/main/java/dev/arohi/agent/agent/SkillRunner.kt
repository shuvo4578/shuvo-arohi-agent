package dev.arohi.agent.agent

import dev.arohi.agent.sandbox.LinuxSandbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What a skill script printed and how it ended. [exitCode] is null when it was stopped for running too long. */
class ScriptResult(val exitCode: Int?, val output: String)

/**
 * Runs Python and shell scripts in the embedded Linux sandbox.
 * `.env` supplies environment variables; shell scripts source `pre.sh` first.
 */
class SkillRunner(
    private val skills: SkillStore,
    private val sandbox: LinuxSandbox? = null,
    private val permissions: PermissionBroker? = null,
) {

    /**
     * @throws SkillException when the skill or the script does not exist.
     * @throws IOException when script or workspace access fails.
     */
    suspend fun run(skill: String, script: String, args: List<String>, timeoutSeconds: Int): ScriptResult {
        val folder = skills.folderOf(skill) ?: throw SkillException("No skill is called '$skill'")
        return withContext(Dispatchers.IO) {
            val file = File(folder, script).canonicalFile
            if (!file.isFile || !file.path.startsWith(folder.canonicalPath + File.separator)) {
                throw SkillException("Skill '$skill' has no script '$script'")
            }
            if (file.extension.equals("py", ignoreCase = true)) {
                val linux = sandbox ?: throw SkillException("Python skill scripts need the Linux sandbox")
                val root = skills.workspaceRoot.canonicalFile
                if (!folder.canonicalFile.path.startsWith(root.path + File.separator)) {
                    throw SkillException("Skill folder is outside the shared project workspace")
                }
                val guestScript = "/workspace/skills/${folder.name}/${file.relativeTo(folder).invariantSeparatorsPath}"
                val argsText = args.joinToString(" ") { shellQuote(it) }
                val broker = permissions ?: throw SkillException("Sandbox command approval is not available")
                val environment = readEnv(File(folder, ENV_FILE)).toMutableMap().apply {
                    put("SKILL_DIR", "/workspace/skills/${folder.name}")
                }
                val result = try {
                    linux.execWithRiskApproval(
                        "python3 ${shellQuote(guestScript)}${if (argsText.isEmpty()) "" else " $argsText"}",
                        broker,
                        workingDir = "/workspace/skills/${folder.name}",
                        timeoutSeconds = timeoutSeconds,
                        environment = environment,
                        maxOutputChars = MAX_OUTPUT,
                    )
                } catch (error: SandboxDeniedException) {
                    throw SkillException(error.message.orEmpty())
                }
                ScriptResult(result.exitCode.takeIf { !result.timedOut }, result.output.take(MAX_OUTPUT))
            } else {
                val linux = sandbox ?: throw SkillException("Shell skill scripts need the Linux sandbox")
                val root = skills.workspaceRoot.canonicalFile
                if (!folder.canonicalFile.path.startsWith(root.path + File.separator)) {
                    throw SkillException("Skill folder is outside the shared project workspace")
                }
                val guestScript = "/workspace/skills/${folder.name}/${file.relativeTo(folder).invariantSeparatorsPath}"
                val argsText = args.joinToString(" ") { shellQuote(it) }
                val broker = permissions ?: throw SkillException("Sandbox command approval is not available")
                val environment = readEnv(File(folder, ENV_FILE)).toMutableMap().apply {
                    put("SKILL_DIR", "/workspace/skills/${folder.name}")
                }
                val result = try {
                    linux.execWithRiskApproval(
                        "sh -c ${shellQuote(LAUNCHER)} ${shellQuote(guestScript)}${if (argsText.isEmpty()) "" else " $argsText"}",
                        broker,
                        workingDir = "/workspace/skills/${folder.name}",
                        timeoutSeconds = timeoutSeconds,
                        environment = environment,
                        maxOutputChars = MAX_OUTPUT,
                    )
                } catch (error: SandboxDeniedException) {
                    throw SkillException(error.message.orEmpty())
                }
                ScriptResult(result.exitCode.takeIf { !result.timedOut }, result.output.take(MAX_OUTPUT))
            }
        }
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun readEnv(file: File): Map<String, String> {
        if (!file.isFile) return emptyMap()
        return file.readLines()
            .map { it.trim().removePrefix("export ") }
            .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
            .associate { line ->
                line.substringBefore('=').trim() to
                    line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
            }
    }

    companion object {
        const val PRE_SCRIPT = "pre.sh"
        const val ENV_FILE = ".env"
        const val MAX_OUTPUT = 6000

        /** `$0` is the script; its arguments stay in `$@` because the script is sourced. */
        private const val LAUNCHER = "if [ -f ./$PRE_SCRIPT ]; then . ./$PRE_SCRIPT || exit \$?; fi; . \"\$0\""
    }
}
