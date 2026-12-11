package dev.arohi.agent.agent

import kotlinx.serialization.json.put

const val RECOVERY_TOOLS_OWNER = "recovery"

/**
 * Records the user's decision about work that cannot be resumed automatically. Keeping is a real
 * choice: it stops the app from asking about the same finished record again.
 */
fun recoveryTools(onHandled: (String) -> Unit): List<AgentTool> = listOf(
    AgentTool(
        name = "recovery_keep",
        description = "Record that the user chose to leave a failed or interrupted run exactly as it is. " +
            "Call this only after the user clearly says to keep it, and never for a run they want restarted.",
        parameters = schema("id" to str("Run ID from the recovery facts"), required = listOf("id")),
        owner = RECOVERY_TOOLS_OWNER,
    ) { args ->
        val id = args.need("id")
        onHandled("run:$id")
        ok {
            put("id", id)
            put("kept", true)
        }
    },
)
