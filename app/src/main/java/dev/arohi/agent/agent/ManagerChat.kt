package dev.arohi.agent.agent

import dev.arohi.agent.chat.ChatLog

/** Connects the Manager to the one chat on screen: the same sessions, messages and notes the voice agent uses. */
class ChatLogManagerChat(private val chat: ChatLog) : ManagerChat {
    override fun addUserText(text: String): Long = chat.addTyped(text)

    override fun addAgentText(text: String) = chat.addAgentText(text)

    override fun addNote(text: String) = chat.addNote(text)

    override fun history(maxChars: Int, beforeId: Long): List<Pair<Boolean, String>> = chat.history(maxChars, beforeId)

    override suspend fun rewindTo(messageId: Long): Boolean = chat.rewindFrom(messageId)
}
