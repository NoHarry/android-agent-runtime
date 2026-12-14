package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.model.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class RunLimitsTest {
    @Test fun imageRetentionTracksContextWindowWithAndWithoutCustomRetries() {
        val retries = RetryPolicy(4, 150, 900)
        val cases = listOf(
            Triple(32_000L, 6, 7),
            Triple(99_999L, 6, 7),
            Triple(100_000L, 12, 12),
            Triple(128_000L, 12, 12),
            Triple(199_999L, 12, 12),
            Triple(200_000L, 24, 24),
            Triple(256_000L, 24, 24),
            Triple(499_999L, 24, 24),
            Triple(500_000L, 32, 32),
            Triple(1_000_000L, 32, 32),
        )
        for ((window, expectedImages, expectedFoldStep) in cases) {
            val defaultRetry = runLimits(window, null)
            assertEquals("window=$window newestImages", expectedImages, defaultRetry.newestImages)
            assertEquals("window=$window imageFoldStep", expectedFoldStep, defaultRetry.imageFoldStep)
            val limits = runLimits(window, retries)
            assertEquals("window=$window newestImages", expectedImages, limits.newestImages)
            assertEquals("window=$window imageFoldStep", expectedFoldStep, limits.imageFoldStep)
            assertEquals(window, limits.contextWindowTokens)
            assertEquals(retries.attempts, limits.modelRetryAttempts)
            assertEquals(retries.initialBackoffMillis, limits.retryInitialBackoffMillis)
            assertEquals(retries.maxBackoffMillis, limits.retryMaxBackoffMillis)
        }
    }
}
