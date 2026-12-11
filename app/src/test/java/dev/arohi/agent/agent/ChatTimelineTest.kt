package dev.arohi.agent.agent

import dev.arohi.agent.chat.ChatMessage
import dev.arohi.agent.chat.Role
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatTimelineTest {
    private fun message(id: Long, role: Role, time: Long, text: String = "m$id") =
        ChatMessage(id, role, text, time)

    private fun run(id: String, title: String, created: Long) = ProjectedRun(
        id = id,
        kind = RunKind.MANAGER,
        title = title,
        state = RunState.COMPLETED,
        created = created,
        updated = created + 10,
        steps = emptyList(),
        diffs = emptyList(),
        detail = null,
    )

    @Test
    fun workAppearsAfterItsPromptAndBeforeTheFollowingReply() {
        val timeline = buildTimeline(
            messages = listOf(
                message(1, Role.USER, 100),
                message(2, Role.AGENT, 300),
                message(3, Role.USER, 400),
            ),
            runs = listOf(run("r1", "command", 200)),
        )

        assertEquals(
            listOf("message:1", "work:r1", "message:2", "message:3"),
            timeline.map {
                when (it) {
                    is TimelineEntry.Message -> "message:${it.message.id}"
                    is TimelineEntry.Work -> "work:${it.run.id}"
                }
            },
        )
    }

    @Test
    fun workStartingBeforeVisibleHistoryComesBeforeTheFirstVisibleMessage() {
        val timeline = buildTimeline(
            messages = listOf(message(1, Role.USER, 200)),
            runs = listOf(run("old", "older run", 100)),
        )

        assertEquals(TimelineEntry.Work::class, timeline.first()::class)
        assertEquals(TimelineEntry.Message::class, timeline.last()::class)
    }

    @Test
    fun aRunStartedInTheSameMillisecondAsItsPromptStillFollowsThatPrompt() {
        val timeline = buildTimeline(
            messages = listOf(message(1, Role.USER, 100), message(2, Role.AGENT, 300)),
            runs = listOf(run("r1", "command", 100)),
        )

        assertEquals(
            listOf("message:1", "work:r1", "message:2"),
            timeline.map {
                when (it) {
                    is TimelineEntry.Message -> "message:${it.message.id}"
                    is TimelineEntry.Work -> "work:${it.run.id}"
                }
            },
        )
    }

    @Test
    fun workRowsAreOrderedByTheirMeasuredStartTime() {
        val timeline = buildTimeline(
            messages = listOf(message(1, Role.USER, 100), message(2, Role.AGENT, 400)),
            runs = listOf(run("late", "later", 300), run("early", "earlier", 200)),
        )

        assertEquals(listOf("early", "late"), timeline.filterIsInstance<TimelineEntry.Work>().map { it.run.id })
    }
}
