package dev.arohi.agent.chat

import kotlinx.serialization.Serializable

@Serializable
enum class Role { USER, AGENT, SYSTEM }

/** One chat bubble. Spoken and typed messages are stored the same way, always as text. */
@Serializable
data class ChatMessage(
    val id: Long,
    val role: Role,
    val text: String,
    val timeMillis: Long,
    /** True when the text came from speech transcription rather than typing. */
    val spoken: Boolean = false,
    /** True while the text is still streaming in. */
    val partial: Boolean = false,
)

/** Connection state shown next to the orb. */
enum class LinkState { OFFLINE, CONNECTING, CONNECTED, RECONNECTING }

/** Why the agent cannot work as asked, until the user starts or stops it again. */
enum class AgentProblem { API_KEY_MISSING, MIC_BLOCKED, FAILED }

/** What the agent is doing right now. Drives the orb and the floating icon. */
enum class AgentState { OFFLINE, IDLE, CONNECTING, LISTENING, THINKING, SPEAKING }
