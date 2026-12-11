package dev.arohi.agent.agent

/** A bounded unified diff measured by the file tools. Counts cover the whole change, not the cut text. */
data class FileDiff(
    val path: String,
    val text: String,
    val added: Int,
    val removed: Int,
    val truncated: Boolean,
)

/**
 * Builds a unified diff with three lines of context. It finds the common prefix and suffix and
 * shows the changed middle as removed then added lines. That is exact for the user, cheap on a
 * phone, and never claims a smaller change than really happened.
 */
fun lineDiff(path: String, before: String, after: String, maxChars: Int = MAX_DIFF_CHARS): FileDiff? {
    if (before == after) return null
    val old = diffLines(before)
    val new = diffLines(after)
    var prefix = 0
    while (prefix < old.size && prefix < new.size && old[prefix] == new[prefix]) prefix++
    var suffix = 0
    while (
        suffix < old.size - prefix &&
        suffix < new.size - prefix &&
        old[old.size - 1 - suffix] == new[new.size - 1 - suffix]
    ) suffix++

    val removed = old.subList(prefix, old.size - suffix)
    val added = new.subList(prefix, new.size - suffix)
    if (removed.isEmpty() && added.isEmpty()) return null

    val contextStart = (prefix - CONTEXT_LINES).coerceAtLeast(0)
    val suffixStart = (old.size - suffix).coerceAtMost(old.size)
    val suffixEnd = (suffixStart + CONTEXT_LINES).coerceAtMost(old.size)
    val oldCount = (prefix - contextStart) + removed.size + (suffixEnd - suffixStart)
    val newCount = (prefix - contextStart) + added.size + (suffixEnd - suffixStart)

    val text = buildString {
        append("--- a/").append(path).append('\n')
        append("+++ b/").append(path).append('\n')
        val firstOld = if (oldCount == 0) 0 else contextStart + 1
        val firstNew = if (newCount == 0) 0 else contextStart + 1
        append("@@ -").append(firstOld).append(',').append(oldCount)
        append(" +").append(firstNew).append(',').append(newCount).append(" @@\n")
        for (i in contextStart until prefix) append(' ').append(capLine(old[i])).append('\n')
        removed.forEach { append('-').append(capLine(it)).append('\n') }
        added.forEach { append('+').append(capLine(it)).append('\n') }
        for (i in suffixStart until suffixEnd) append(' ').append(capLine(old[i])).append('\n')
    }
    val bounded = text.length > maxChars
    return FileDiff(
        path = path,
        text = if (bounded) text.take(maxChars).substringBeforeLast('\n', text.take(maxChars)) + "\n… diff truncated" else text,
        added = added.size,
        removed = removed.size,
        truncated = bounded,
    )
}

/** Splits text into lines without counting the final newline as an extra empty line. */
private fun diffLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val normalized = text.replace("\r\n", "\n").removeSuffix("\n")
    return normalized.split('\n')
}

const val MAX_DIFF_CHARS = 8_000
private const val CONTEXT_LINES = 3
private const val MAX_LINE_CHARS = 500

private fun capLine(line: String): String =
    if (line.length <= MAX_LINE_CHARS) line else line.take(MAX_LINE_CHARS) + "…"
