package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.model.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class RunLimitsTest {
    @Test fun imageRetentionTracksContextWindowWithAndWithoutCustomRetries() {
        val retries = RetryPolicy(4, 150, 900)
        for ((window, expected) in listOf(199_999L to 3, 200_000L to 6, 499_999L to 6, 500_000L to 10, 1_000_000L to 10)) {
            assertEquals(expected, runLimits(window, null).newestImages)
            val limits = runLimits(window, retries)
            assertEquals(expected, limits.newestImages)
            assertEquals(window, limits.contextWindowTokens)
            assertEquals(retries.attempts, limits.modelRetryAttempts)
            assertEquals(retries.initialBackoffMillis, limits.retryInitialBackoffMillis)
            assertEquals(retries.maxBackoffMillis, limits.retryMaxBackoffMillis)
        }
    }
}
