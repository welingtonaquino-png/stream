package com.streamx.lite.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test
    fun backoffIncreasesMonotonicallyAndCaps() {
        val d1 = ReconnectPolicy.computeBackoffMs(1, isLive = true)
        val d2 = ReconnectPolicy.computeBackoffMs(2, isLive = true)
        val d4 = ReconnectPolicy.computeBackoffMs(4, isLive = true)
        val d10 = ReconnectPolicy.computeBackoffMs(10, isLive = true)
        assertTrue(d1 < d2)
        assertTrue(d2 < d4)
        assertTrue(d4 <= d10)
        assertEquals(25_000L, d10)
    }

    @Test
    fun protocolAlternatesWhenFallbackExists() {
        assertTrue(ReconnectPolicy.shouldUseFallbackForAttempt(1, hasFallbackUrl = true, currentlyUsingFallback = false))
        assertFalse(ReconnectPolicy.shouldUseFallbackForAttempt(2, hasFallbackUrl = true, currentlyUsingFallback = true))
        assertFalse(ReconnectPolicy.shouldUseFallbackForAttempt(1, hasFallbackUrl = false, currentlyUsingFallback = false))
    }

    @Test
    fun freezeDetectorTriggersAfterTimeoutOnlyWhenPlaying() {
        assertFalse(
            ReconnectPolicy.isStreamFrozen(
                isExpectedPlaying = false,
                lastProgressAtMs = 1_000L,
                bufferingSinceMs = 1_000L,
                nowMs = 30_000L
            )
        )
        assertFalse(
            ReconnectPolicy.isStreamFrozen(
                isExpectedPlaying = true,
                lastProgressAtMs = 10_000L,
                bufferingSinceMs = 0L,
                nowMs = 20_000L
            )
        )
        assertTrue(
            ReconnectPolicy.isStreamFrozen(
                isExpectedPlaying = true,
                lastProgressAtMs = 10_000L,
                bufferingSinceMs = 0L,
                nowMs = 25_000L
            )
        )
        assertTrue(
            ReconnectPolicy.isStreamFrozen(
                isExpectedPlaying = true,
                lastProgressAtMs = 24_000L,
                bufferingSinceMs = 5_000L,
                nowMs = 20_000L
            )
        )
    }
}
