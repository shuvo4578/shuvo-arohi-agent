package dev.arohi.agent.agent

import dev.arohi.agent.data.StepCounts
import dev.arohi.agent.data.Worker
import dev.arohi.agent.data.WorkerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerResumeConsentTest {
    private fun worker(id: String, status: String = Worker.INTERRUPTED) = Worker(
        id = id,
        name = "Worker $id",
        prompt = "Harmless task",
        status = status,
        result = "",
        activity = "",
        counts = StepCounts(),
        created = 1L,
        finished = null,
        kind = WorkerKind.GENERAL,
    )

    @Test
    fun unresolvedInterruptedWorkerCanBeAskedAgainAfterRestart() {
        var saved = WorkerResumeConsentState()
        // The stored copy drops the in-run question state; a decline or a used approval is kept.
        val persistence = WorkerResumeConsentPersistence {
            saved = it.copy(prompted = emptySet(), approved = emptySet(), pendingId = null)
        }
        val original = WorkerResumeConsentController(persist = persistence)
        assertEquals("a", original.claimPrompt(listOf(worker("a")))?.id)

        val restarted = WorkerResumeConsentController(saved, persistence)
        assertEquals("a", restarted.claimPrompt(listOf(worker("a")))?.id)
    }

    @Test
    fun claimsEachInterruptedWorkerOnceAndDoesNotRepeatQuestion() {
        val consent = WorkerResumeConsentController()

        assertEquals("a", consent.claimPrompt(listOf(worker("a")))?.id)
        assertNull(consent.claimPrompt(listOf(worker("a"))))
        assertEquals(WorkerResumeConsentController.Reply.APPROVED, consent.acceptReply("হ্যাঁ"))
        assertEquals("b", consent.claimPrompt(listOf(worker("a"), worker("b")))?.id)
    }

    @Test
    fun oneUseApprovalCanResumeOnlyTheWorkerTheAppAskedAbout() {
        val consent = WorkerResumeConsentController()
        consent.claimPrompt(listOf(worker("a")))

        assertEquals(WorkerResumeConsentController.Reply.NONE, consent.acceptReply("পরের কাজটা কী?"))
        assertFalse(consent.canResume("a"))
        assertEquals(WorkerResumeConsentController.Reply.APPROVED, consent.acceptReply("হ্যাঁ, চালু করে দাও"))
        assertTrue(consent.canResume("a"))
        assertFalse(consent.canResume("another-worker"))
        consent.consumeApproval("a")
        assertFalse(consent.canResume("a"))
    }

    @Test
    fun naturalCommandsApproveButRefusalsAndQuestionsDoNot() {
        val approvedReplies = listOf(
            "হ্যাঁ", "হ্যা", "কর", "করো", "করে দাও", "তুমি করে দাও", "চালু কর", "চালিয়ে যাও",
            "yes", "ok", "do it", "please continue",
        )
        approvedReplies.forEachIndexed { index, reply ->
            val consent = WorkerResumeConsentController()
            val id = "yes-$index"
            consent.claimPrompt(listOf(worker(id)))
            assertEquals("approved reply: $reply", WorkerResumeConsentController.Reply.APPROVED, consent.acceptReply(reply))
            assertTrue("approval not recorded for: $reply", consent.canResume(id))
        }

        val refusedReplies = listOf("না", "করো না", "এখন না", "পরে", "বাদ দাও", "no", "not now", "হ্যাঁ না")
        refusedReplies.forEachIndexed { index, reply ->
            val consent = WorkerResumeConsentController()
            val id = "no-$index"
            consent.claimPrompt(listOf(worker(id)))
            assertEquals("refusal: $reply", WorkerResumeConsentController.Reply.DECLINED, consent.acceptReply(reply))
            assertFalse("refusal approved: $reply", consent.canResume(id))
        }

        val question = WorkerResumeConsentController()
        question.claimPrompt(listOf(worker("question")))
        assertEquals(WorkerResumeConsentController.Reply.NONE, question.acceptReply("এটা করে দিতে পারো?"))
        assertFalse(question.canResume("question"))
    }

    @Test
    fun declinePersistsAndIsNeverAskedAgain() {
        val consent = WorkerResumeConsentController()
        consent.claimPrompt(listOf(worker("a")))
        assertEquals(WorkerResumeConsentController.Reply.DECLINED, consent.acceptReply("না, এখন চালিও না"))
        assertFalse(consent.canResume("a"))
        assertNull(consent.claimPrompt(listOf(worker("a"))))

        var saved = WorkerResumeConsentState()
        val persistence = WorkerResumeConsentPersistence { saved = it }
        val first = WorkerResumeConsentController(persist = persistence)
        first.claimPrompt(listOf(worker("b")))
        assertEquals(WorkerResumeConsentController.Reply.DECLINED, first.acceptReply("no"))
        val restarted = WorkerResumeConsentController(
            saved.copy(prompted = emptySet(), approved = emptySet(), pendingId = null),
            persistence,
        )
        assertNull(restarted.claimPrompt(listOf(worker("b"))))
    }

    @Test
    fun unrelatedWorkerKeepsTheOldConversationalResumeFlow() {
        assertTrue(WorkerResumeConsentController().canResume("not-asked-this-run"))
    }

    @Test
    fun explicitKeepIsRememberedAcrossRestarts() {
        var saved = WorkerResumeConsentState()
        val persistence = WorkerResumeConsentPersistence { saved = it }
        val first = WorkerResumeConsentController(persist = persistence)
        first.markHandled("worker:a")
        first.markDeclined("b")

        val restarted = WorkerResumeConsentController(
            saved.copy(prompted = emptySet(), approved = emptySet(), informed = emptySet(), pendingId = null),
            persistence,
        )
        assertEquals(setOf("worker:a"), restarted.snapshot().handled)
        assertFalse(restarted.canResume("b"))
    }

    @Test
    fun informedWorkIsDeduplicatedWithinOneAppRun() {
        val consent = WorkerResumeConsentController()
        consent.markInformed(setOf("worker:a", "run:r1"))
        consent.markInformed(setOf("worker:a", "run:r2"))

        assertEquals(setOf("worker:a", "run:r1", "run:r2"), consent.snapshot().informed)
    }
}
