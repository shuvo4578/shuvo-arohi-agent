package dev.arohi.agent.agent

import dev.arohi.agent.net.ApiException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class RetryPolicyTest {
    @Test
    fun aNetworkFailureIsTransient() {
        assertTrue(isTransientModelFailure(IOException("timeout")))
    }

    @Test
    fun serverRateLimitAndTimeoutStatusesAreTransient() {
        listOf(408, 425, 429, 500, 503, 599).forEach { code ->
            assertTrue("HTTP $code", isTransientModelFailure(ApiException("HTTP $code: busy")))
        }
    }

    @Test
    fun badRequestsAndUnreadableAnswersAreNotRetried() {
        listOf(400, 401, 403, 404, 422).forEach { code ->
            assertFalse("HTTP $code", isTransientModelFailure(ApiException("HTTP $code: no")))
        }
        assertFalse(isTransientModelFailure(ApiException("The endpoint returned no message")))
        assertFalse(isTransientModelFailure(IllegalStateException("bug")))
    }

    @Test
    fun delayGrowsAndStaysBounded() {
        assertEquals(500L, modelRetryDelayMillis(1))
        assertEquals(1_000L, modelRetryDelayMillis(2))
        assertEquals(2_000L, modelRetryDelayMillis(3))
        assertEquals(4_000L, modelRetryDelayMillis(10))
    }

    @Test
    fun aTransientFailureIsRetriedUntilItSucceeds() = runBlocking {
        var calls = 0
        val value = withModelRetry(null) {
            calls++
            if (calls < 2) throw IOException("down")
            "recovered"
        }

        assertEquals("recovered", value)
        assertEquals(2, calls)
    }

    @Test
    fun retriesStopAfterTheBoundedNumberOfAttempts() = runBlocking {
        var calls = 0
        try {
            withModelRetry(null) {
                calls++
                throw IOException("down")
            }
            fail("The failure should reach the caller after the last retry")
        } catch (e: IOException) {
            assertEquals("down", e.message)
        }

        assertEquals(1 + MAX_MODEL_RETRIES, calls)
    }

    @Test
    fun aPermanentFailureIsNotRetried() = runBlocking {
        var calls = 0
        try {
            withModelRetry(null) {
                calls++
                throw ApiException("HTTP 401: bad key")
            }
            fail("A rejected request should reach the caller at once")
        } catch (e: ApiException) {
            assertTrue(e.message.orEmpty().contains("401"))
        }

        assertEquals(1, calls)
    }
}
