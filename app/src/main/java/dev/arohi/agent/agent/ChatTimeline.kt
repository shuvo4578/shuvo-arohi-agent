package dev.arohi.agent.agent

import dev.arohi.agent.chat.ChatMessage

/** One row of the chat feed: a message, or the measured work that happened at that point. */
sealed interface TimelineEntry {
    data class Message(val message: ChatMessage) : TimelineEntry
    data class Work(val run: ProjectedRun) : TimelineEntry
}

/**
 * Places each measured run next to the messages that surround it in time.
 *
 * A run opens right after the user message that started it and before the reply that follows the
 * work, so the work log moves up with the conversation instead of piling up at the bottom. Runs
 * that started before the first visible message stay at the top, where they belong in time.
 */
fun buildTimeline(messages: List<ChatMessage>, runs: List<ProjectedRun>): List<TimelineEntry> {
    val pending = runs.sortedBy { it.created }.toMutableList()
    val entries = ArrayList<TimelineEntry>(messages.size + runs.size)
    messages.forEach { message ->
        // On equal millisecond timestamps, keep the message first so its work follows it.
        while (pending.isNotEmpty() && pending.first().created < message.timeMillis) {
            entries += TimelineEntry.Work(pending.removeAt(0))
        }
        entries += TimelineEntry.Message(message)
    }
    pending.forEach { entries += TimelineEntry.Work(it) }
    return entries
}
