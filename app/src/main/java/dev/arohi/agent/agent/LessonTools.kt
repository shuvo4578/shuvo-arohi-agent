package dev.arohi.agent.agent

import dev.arohi.agent.data.LessonStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private const val LESSON_OWNER = "lessons"

fun lessonTools(store: LessonStore, ledger: TaskLedger): List<AgentTool> = listOf(
    AgentTool(
        name = "lesson",
        description = "Search verified lessons, or save one only when evidence exactly matches the latest completed app-measured successful step.",
        parameters = schema(
            "action" to str("search or save a lesson", enum = listOf("search", "save")),
            "query" to str("Task or error to match"),
            "trigger" to str("When this lesson applies"),
            "mistake" to str("What went wrong"),
            "fix" to str("The reusable fix"),
            "evidence" to str("Exact evidence from the latest completed successful app-measured tool result"),
            required = listOf("action"),
        ),
        owner = LESSON_OWNER,
        readOnly = true,
    ) { args ->
        when (args.need("action")) {
            "search" -> {
                val found = store.search(args.string("query").orEmpty())
                found.forEach { store.markUsed(it.id) }
                ok { putJsonArray("lessons") { found.forEach { addJsonObject { describe(it) } } } }
            }
            "save" -> {
                val trigger = args.need("trigger")
                val mistake = args.need("mistake")
                val fix = args.need("fix")
                val evidence = args.need("evidence").trim()
                val proof = ledger.verifiedEvidence(evidence)
                    ?: throw ToolException("Evidence must exactly match a recent app-measured successful tool result")
                val id = store.saveVerified(trigger, mistake, fix, proof)
                val saved = store.list().firstOrNull { it.id == id }
                checked(saved != null && saved.verified && saved.evidence == proof, "read the saved lesson and its evidence back from storage") {
                    put("id", id)
                }
            }
            else -> throw ToolException("Unknown action; use search or save")
        }
    },
)

private fun JsonObjectBuilder.describe(lesson: dev.arohi.agent.data.Lesson) {
    put("id", lesson.id)
    put("trigger", lesson.trigger)
    put("mistake", lesson.mistake)
    put("fix", lesson.fix)
    put("evidence", lesson.evidence)
    put("verified", lesson.verified)
    put("used_count", lesson.usedCount)
}
