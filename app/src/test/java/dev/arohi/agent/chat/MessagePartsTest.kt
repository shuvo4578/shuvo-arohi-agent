package dev.arohi.agent.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class MessagePartsTest {
    @Test
    fun separatesTextAndFencedCodeAndKeepsLanguageAndLineCount() {
        val parts = splitArtifacts("Before\n```kotlin\nfun answer() = 42\n```\nAfter")

        assertEquals(
            listOf(
                MessagePart.Text("Before"),
                MessagePart.Code("kotlin", "fun answer() = 42"),
                MessagePart.Text("After"),
            ),
            parts,
        )
        assertEquals(1, (parts[1] as MessagePart.Code).lines)
    }

    @Test
    fun leavesUnclosedFenceAsTextAndHandlesNoFence() {
        assertEquals(listOf(MessagePart.Text("plain reply")), splitArtifacts("plain reply"))
        assertEquals(listOf(MessagePart.Text("```kotlin\nval value = 1")), splitArtifacts("```kotlin\nval value = 1"))
    }

    @Test
    fun splitsMultipleArtifacts() {
        val parts = splitArtifacts("```js\nconst a = 1\n```\ntext\n```\nprint(2)\n```")

        assertEquals(3, parts.size)
        assertEquals(MessagePart.Code("js", "const a = 1"), parts[0])
        assertEquals(MessagePart.Text("text"), parts[1])
        assertEquals(MessagePart.Code("", "print(2)"), parts[2])
    }
}
