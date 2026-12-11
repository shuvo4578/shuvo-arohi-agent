package dev.arohi.agent.agent

import dev.arohi.agent.data.CronJob
import dev.arohi.agent.data.CronStore
import dev.arohi.agent.data.ScriptTask
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val OWNER = "cron"
private const val MAX_NAME_CHARS = 60

private val ACTIONS = listOf("enable", "disable", "run_now", "remove")
private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** Tools that let the agent list, add, change, switch, run and remove cron jobs. */
fun cronTools(
    cron: CronStore,
    scheduler: CronScheduler,
): List<AgentTool> = listOf(
    AgentTool(
        name = "cron_list",
        description = "List the cron jobs (tasks that run by themselves on a schedule) with their ID, schedule, " +
            "what they do, next run and last result.",
        owner = OWNER,
        readOnly = true,
    ) {
        val jobs = cron.list()
        ok { putJsonArray("jobs") { jobs.forEach { job -> addJsonObject { describe(job) } } } }
    },
    AgentTool(
        name = "cron_save",
        description = "Add a cron job, or change one when its ID is given. The schedule has 5 fields: minute, hour, " +
            "day of month, month, day of week (0 or 7 is Sunday), in the phone's time zone; for example '0 7 * * *' is " +
            "every day at 07:00. Kind 'agent' sends the prompt to you at that time as if the user had typed it. " +
            "Kind 'script' runs a script of an active skill. Kind 'worker' starts a background worker with the prompt as " +
            "its whole task; the job's result then only says the worker started.",
        parameters = schema(
            "id" to str("ID of the job to change. Leave out to add a new job"),
            "name" to str("Short name of the job"),
            "schedule" to str("5-field cron schedule"),
            "kind" to str("What the job does", enum = CronJob.KINDS),
            "prompt" to str("For kind 'agent': what to tell the agent at each run. For kind 'worker': the worker's whole task"),
            "skill" to str("For kind 'script': name of the skill"),
            "script" to str("For kind 'script': script file of the skill"),
            "args" to strList("For kind 'script': arguments for the script"),
            "enabled" to bool("Whether the job is switched on, default true"),
            required = listOf("name", "schedule", "kind"),
        ),
        owner = OWNER,
    ) { args ->
        val id = args.string("id")
        val old = id?.let { cron.get(it) ?: throw ToolException("No cron job has the ID '$it'. Call cron_list to see the IDs") }
        val name = args.need("name").trim().take(MAX_NAME_CHARS)
        if (name.isEmpty()) throw ToolException("The name is empty")
        val schedule = args.need("schedule").trim()
        val kind = args.need("kind")
        val job = CronJob(
            id = old?.id ?: CronStore.newId(),
            name = name,
            schedule = schedule,
            kind = kind,
            payload = payload(kind, args),
            enabled = args.boolean("enabled") ?: old?.enabled ?: true,
            nextRun = null,
            lastRun = old?.lastRun,
            lastOk = old?.lastOk,
            lastResult = old?.lastResult,
        )
        try {
            CronSchedule.parse(schedule)
        } catch (e: CronFormatException) {
            throw ToolException("Bad schedule: ${e.message}")
        }
        val saved = scheduler.save(job)
        val stored = cron.get(saved.id)
        val same = stored != null && stored.name == name && stored.schedule == schedule &&
            stored.payload == job.payload && stored.enabled == job.enabled
        checked(same, "read the job back from the database") { describe(saved) }
    },
    AgentTool(
        name = "cron_manage",
        description = "Switch a cron job on or off, run it once right now, or remove it for good.",
        parameters = schema(
            "id" to str("ID of the job"),
            "action" to str("What to do", enum = ACTIONS),
            required = listOf("id", "action"),
        ),
        owner = OWNER,
    ) { args ->
        val id = args.need("id")
        val job = cron.get(id) ?: throw ToolException("No cron job has the ID '$id'. Call cron_list to see the IDs")
        val action = args.need("action")
        when (action) {
            "enable", "disable" -> try {
                scheduler.setEnabled(id, action == "enable")
            } catch (e: CronFormatException) {
                throw ToolException("The job's schedule is bad, save it again with a correct one: ${e.message}")
            }
            "run_now" -> scheduler.runNow(id)
            "remove" -> scheduler.remove(id)
            else -> throw ToolException("Unknown action '$action'. Use one of: ${ACTIONS.joinToString()}")
        }
        val now = cron.get(id)
        if (action == "run_now" && now?.lastOk == false) {
            throw ToolException("The job ran and failed: ${now.lastResult.orEmpty()}")
        }
        val seen = when (action) {
            "enable" -> now?.enabled == true
            "disable" -> now?.enabled == false
            "run_now" -> now != null && now.lastRun != job.lastRun
            else -> now == null
        }
        checked(seen, "read the job back from the database") { if (now != null) describe(now) }
    },
)

private fun payload(kind: String, args: JsonObject): String = when (kind) {
    CronJob.AGENT, CronJob.WORKER -> args.string("prompt")?.trim()?.ifEmpty { null }
        ?: throw ToolException("Kind '$kind' needs a prompt")
    CronJob.SCRIPT -> ScriptTask(
        skill = args.string("skill")?.trim()?.ifEmpty { null } ?: throw ToolException("Kind 'script' needs a skill"),
        script = args.string("script")?.trim()?.ifEmpty { null } ?: throw ToolException("Kind 'script' needs a script"),
        args = args.strings("args"),
    ).encode()
    else -> throw ToolException("Unknown kind '$kind'. Use one of: ${CronJob.KINDS.joinToString()}")
}

/** One line that says what the job does. */
fun cronSummary(job: CronJob): String = when (job.kind) {
    CronJob.SCRIPT -> ScriptTask.decode(job.payload)
        ?.let { (listOf("${it.skill}/${it.script}") + it.args).joinToString(" ") }
        ?: job.payload
    else -> job.payload
}

private fun JsonObjectBuilder.describe(job: CronJob) {
    put("id", job.id)
    put("name", job.name)
    put("schedule", job.schedule)
    put("kind", job.kind)
    put("does", cronSummary(job))
    put("enabled", job.enabled)
    job.nextRun?.let { put("next_run", time(it)) }
    job.lastRun?.let { put("last_run", time(it)) }
    job.lastOk?.let { put("last_ok", it) }
    job.lastResult?.let { put("last_result", it) }
}

private fun time(millis: Long): String = TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
