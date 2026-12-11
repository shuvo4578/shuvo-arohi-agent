package dev.arohi.agent.agent

import dev.arohi.agent.data.FileLimits
import dev.arohi.agent.data.WorkerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerKindRulesTest {
    @Test
    fun codingAndResearchHaveTheirOwnRulesFileAndGeneralHasNone() {
        assertNull(WorkerKind.GENERAL.rulesFile())
        assertEquals(InstructionFile.CODING_WORKER, WorkerKind.CODING.rulesFile())
        assertEquals(InstructionFile.RESEARCH_WORKER, WorkerKind.RESEARCH.rulesFile())
    }

    @Test
    fun appManagedFilesHaveNamesAndDefaults() {
        assertEquals(7, InstructionFile.entries.size)
        assertTrue(InstructionFile.entries.all { it.fileName.endsWith(".md") && it.defaultText.isNotBlank() })
    }

    @Test
    fun managerPromptHasOwnFileShortNameAndLimit() {
        assertEquals("manager_prompt.md", InstructionFile.MANAGER_PROMPT.fileName)
        assertEquals(InstructionFile.MANAGER_PROMPT, InstructionFile.byName("manager_prompt"))
        assertEquals(4000, InstructionFile.MANAGER_PROMPT.limit(FileLimits()))
        val limits = FileLimits(managerPromptChars = 1234)
        assertEquals(1234, InstructionFile.MANAGER_PROMPT.limit(limits))
        val changed = InstructionFile.MANAGER_PROMPT.withLimit(limits, 4321)
        assertEquals(4321, InstructionFile.MANAGER_PROMPT.limit(changed))
        assertEquals(limits.soulChars, changed.soulChars)
        assertEquals(limits.codingWorkerChars, changed.codingWorkerChars)
    }

    @Test
    fun eachSpecialistPromptHasItsOwnLimit() {
        val limits = FileLimits(codingWorkerChars = 1111, researchWorkerChars = 2222)
        assertEquals(1111, InstructionFile.CODING_WORKER.limit(limits))
        assertEquals(2222, InstructionFile.RESEARCH_WORKER.limit(limits))

        val changed = InstructionFile.RESEARCH_WORKER.withLimit(limits, 3333)
        assertEquals(1111, InstructionFile.CODING_WORKER.limit(changed))
        assertEquals(3333, InstructionFile.RESEARCH_WORKER.limit(changed))
        assertEquals(limits.soulChars, changed.soulChars)
    }

    @Test
    fun defaultLimitsKeepBothSpecialistPromptsBigEnough() {
        val limits = FileLimits()
        assertEquals(6000, InstructionFile.CODING_WORKER.limit(limits))
        assertEquals(6000, InstructionFile.RESEARCH_WORKER.limit(limits))
        assertEquals(true, InstructionFile.LIMIT_RANGE.contains(InstructionFile.CODING_WORKER.limit(limits)))
    }
}
