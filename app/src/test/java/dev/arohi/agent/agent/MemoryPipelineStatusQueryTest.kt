package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryPipelineStatusQueryTest {
    @Test
    fun statusQueryAggregatesJobStatsFromMemoryJobs() {
        val query = MemoryPipeline.STATUS_QUERY.replace(Regex("\\s+"), " ").trim()

        assertEquals(
            "SELECT MAX(CASE WHEN status = 'done' THEN created END), " +
                "COUNT(CASE WHEN status = 'done' THEN 1 END), " +
                "COUNT(CASE WHEN status = 'retry' THEN 1 END), " +
                "(SELECT last_error FROM memory_jobs WHERE status = 'retry' ORDER BY created DESC LIMIT 1) " +
                "FROM memory_jobs",
            query,
        )
    }
}
