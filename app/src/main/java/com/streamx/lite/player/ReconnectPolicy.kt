package com.streamx.lite.player

/**
 * Exponential backoff, protocol alternation (TS <-> HLS), and silent stream-freeze detection
 * for resilient Live TV, Catch-up, and VOD/Series playback on unstable networks.
 */
object ReconnectPolicy {
    const val MAX_LIVE_ATTEMPTS = 8
    const val MAX_VOD_ATTEMPTS = 5
    const val FREEZE_TIMEOUT_MS = 14_000L

    fun freezeTimeoutForCacheMs(cacheMs: Int): Long =
        maxOf(FREEZE_TIMEOUT_MS, cacheMs.toLong() + 8_000L)

    private val LIVE_BACKOFF_MS = longArrayOf(
        2_000L, 3_000L, 5_000L, 8_000L, 12_000L, 16_000L, 20_000L, 25_000L
    )
    private val VOD_BACKOFF_MS = longArrayOf(
        2_000L, 4_000L, 7_000L, 11_000L, 16_000L
    )

    fun maxAttempts(isLive: Boolean): Int =
        if (isLive) MAX_LIVE_ATTEMPTS else MAX_VOD_ATTEMPTS

    fun computeBackoffMs(attemptOneBased: Int, isLive: Boolean): Long {
        val table = if (isLive) LIVE_BACKOFF_MS else VOD_BACKOFF_MS
        val idx = (attemptOneBased - 1).coerceIn(0, table.lastIndex)
        return table[idx]
    }

    /**
     * Alternates between primary and fallback Live URLs every retry so neither .ts nor .m3u8
     * gets stuck permanently when one protocol is throttled or down on the IPTV server.
     */
    fun shouldUseFallbackForAttempt(
        attemptOneBased: Int,
        hasFallbackUrl: Boolean,
        currentlyUsingFallback: Boolean
    ): Boolean {
        if (!hasFallbackUrl) return false
        if (attemptOneBased <= 0) return currentlyUsingFallback
        return !currentlyUsingFallback
    }

    /**
     * Detects silent TCP hangs where LibVLC stops advancing frames or stays stuck in buffering < 99%
     * without emitting EncounteredError.
     */
    fun isStreamFrozen(
        isExpectedPlaying: Boolean,
        lastProgressAtMs: Long,
        bufferingSinceMs: Long,
        nowMs: Long,
        freezeTimeoutMs: Long = FREEZE_TIMEOUT_MS
    ): Boolean {
        if (!isExpectedPlaying || nowMs <= 0L) return false
        if (bufferingSinceMs > 0L && (nowMs - bufferingSinceMs) >= freezeTimeoutMs) {
            return true
        }
        if (lastProgressAtMs > 0L && (nowMs - lastProgressAtMs) >= freezeTimeoutMs) {
            return true
        }
        return false
    }
}
