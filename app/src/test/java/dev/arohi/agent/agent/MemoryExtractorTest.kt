package dev.arohi.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryExtractorTest {
    @Test
    fun rejectsInvalidJson() {
        try {
            MemoryExtractor.parse("not json")
            throw AssertionError("Invalid JSON should be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test
    fun dropsCandidatesWithMissingSourceOrGuessMarker() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"brief","memories":[
                {"kind":"fact","key":"city","text":"Lives in Dhaka","importance":4},
                {"kind":"fact","key":"job","text":"Works as a teacher","source":"model_guess"}
            ]}""",
        )
        assertTrue(parsed.memories.isEmpty())
        assertEquals(2, parsed.rejectedCount)
    }

    @Test
    fun understandsCommonSourceSynonymsAndSpacing() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"brief","memories":[
                {"kind":"fact","key":"flower","text":"Likes roses","source":"explicit","user_profile":true},
                {"kind":"preference","key":"tea","text":"Prefers tea","source":"stated by user","user_profile":true},
                {"kind":"episode","key":"chat","text":"Talked about flowers","source":"CHAT","user_profile":false}
            ]}""",
        )
        assertEquals(listOf("user_said", "user_said", "conversation"), parsed.memories.map { it.source })
        assertEquals(listOf(true, true, false), parsed.memories.map { it.userProfile })
        assertEquals(0, parsed.unknownSourceCount)
    }

    @Test
    fun profileFlagDefaultsToFalseWhenMissingOrMalformed() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"brief","memories":[
                {"kind":"preference","key":"flower","text":"Likes roses","source":"user_said"},
                {"kind":"fact","key":"city","text":"Lives in Dhaka","source":"user_said","user_profile":"yes"}
            ]}""",
        )

        assertEquals(listOf(false, false), parsed.memories.map { it.userProfile })
    }

    @Test
    fun keepsContentWhenTheModelInventsANewSourceLabel() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"brief","memories":[
                {"kind":"preference","key":"flower","text":"Likes roses","source":"not_a_known_label"}
            ]}""",
        )
        assertEquals(1, parsed.memories.size)
        assertEquals("conversation", parsed.memories.single().source)
        assertEquals(1, parsed.unknownSourceCount)
    }

    @Test
    fun dropsSecretCandidatesAndRedactsSecretSummary() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"API key: secret123","memories":[
                {"kind":"fact","key":"credential","text":"password: secret123","source":"user_said"},
                {"kind":"fact","key":"safe","text":"Lives in Dhaka","source":"user_said"}
            ]}""",
        )
        assertEquals("", parsed.summary)
        assertEquals(listOf("Lives in Dhaka"), parsed.memories.map { it.text })
    }

    @Test
    fun boundsImportanceAndRejectsUnknownKinds() {
        val parsed = MemoryExtractor.parse(
            """{"summary":"ok","memories":[
                {"kind":"preference","key":"language","text":"Prefers Bengali","importance":9,"source":"user_said"},
                {"kind":"guess","key":"x","text":"y","source":"conversation"}
            ]}""",
        )
        assertEquals(1, parsed.memories.size)
        assertEquals(5, parsed.memories.single().importance)
    }
}
