package dev.arohi.agent.chat

/** One piece of a reply: ordinary text, or a fenced code block shown as its own artifact card. */
sealed interface MessagePart {
    data class Text(val text: String) : MessagePart

    /** A fenced code block. Only the model wrote this text; the app adds no language it was not told. */
    data class Code(val language: String, val code: String) : MessagePart {
        val lines: Int get() = if (code.isEmpty()) 0 else code.count { it == '\n' } + 1
    }
}

private val fence = Regex("^\\s*```\\s*([A-Za-z0-9_+#.\\-]*)\\s*$")

/**
 * Splits a reply into text and fenced code blocks so the chat can show code as a collapsible
 * artifact instead of one long bubble. A fence that is never closed stays in the text.
 */
fun splitArtifacts(text: String): List<MessagePart> {
    val normalized = text.replace("\r\n", "\n")
    if (!normalized.contains("```")) return listOf(MessagePart.Text(normalized))
    val lines = normalized.split('\n')
    val parts = ArrayList<MessagePart>()
    val buffer = StringBuilder()
    fun flushText() {
        val kept = buffer.toString().trim('\n')
        if (kept.isNotBlank()) parts += MessagePart.Text(kept)
        buffer.setLength(0)
    }
    var index = 0
    while (index < lines.size) {
        val match = fence.matchEntire(lines[index])
        if (match == null) {
            buffer.append(lines[index]).append('\n')
            index++
            continue
        }
        val close = (index + 1 until lines.size).firstOrNull { lines[it].trim() == "```" }
        if (close == null) {
            // An unfinished fence is not a card: keep every line as ordinary text.
            buffer.append(lines[index]).append('\n')
            index++
            continue
        }
        val code = lines.subList(index + 1, close).joinToString("\n")
        if (code.isBlank()) {
            index = close + 1
            continue
        }
        flushText()
        parts += MessagePart.Code(match.groupValues[1].lowercase(), code)
        index = close + 1
    }
    flushText()
    return if (parts.isEmpty()) listOf(MessagePart.Text(normalized)) else parts
}
