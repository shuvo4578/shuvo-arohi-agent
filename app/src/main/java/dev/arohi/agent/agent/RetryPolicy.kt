package dev.arohi.agent.agent

import dev.arohi.agent.net.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

/** Only retry model transport or explicitly transient HTTP failures; tool calls are never replayed here. */
fun isTransientModelFailure(error: Throwable): Boolean {
    return when (error) {
        is IOException -> true
        is ApiException -> {
            val status = Regex("\\bHTTP\\s+(\\d{3})\\b", RegexOption.IGNORE_CASE)
                .find(error.message.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
            status == 408 || status == 425 || status == 429 || status?.let { it in 500..599 } == true
        }
        else -> false
    }
}

/** Retry count means extra attempts after the first model request. */
const val MAX_MODEL_RETRIES = 2
const val MODEL_RETRY_BASE_DELAY_MILLIS = 500L

fun modelRetryDelayMillis(retryNumber: Int): Long =
    (MODEL_RETRY_BASE_DELAY_MILLIS shl (retryNumber - 1).coerceIn(0, 3)).coerceAtMost(4_000L)

/**
 * Retries only the model request, never a tool call, so a side effect is never repeated blindly.
 * Each scheduled retry is written as a measured event for the timeline.
 */
suspend fun <T> withModelRetry(run: RunHandle?, block: suspend (Int) -> T): T {
    var attempt = 0
    while (true) {
        try {
            return block(attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            attempt++
            if (attempt > MAX_MODEL_RETRIES || !isTransientModelFailure(e)) throw e
            run?.note(
                RunEventType.RETRY_SCHEDULED,
                detail = "model request retry $attempt: ${e.message.orEmpty().take(200)}",
            )
            delay(modelRetryDelayMillis(attempt))
        }
    }
}
