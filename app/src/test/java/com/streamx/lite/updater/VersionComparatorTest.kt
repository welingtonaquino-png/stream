package com.streamx.lite.updater

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun `isNewerVersion compares semantic version segments numerically`() {
        assertTrue(AppUpdater.isNewerVersion("5.7.0", "5.6.8"))
        assertTrue(AppUpdater.isNewerVersion("v5.10.0", "5.9.9"))
        assertTrue(AppUpdater.isNewerVersion("6.0.0", "5.99.99"))
        assertTrue(AppUpdater.isNewerVersion("5.7.1", "5.7"))

        assertFalse(AppUpdater.isNewerVersion("5.7.0", "5.7.0"))
        assertFalse(AppUpdater.isNewerVersion("v5.7.0", "5.7.0"))
        assertFalse(AppUpdater.isNewerVersion("5.6.9", "5.7.0"))
        assertFalse(AppUpdater.isNewerVersion("4.9.9", "5.0.0"))
    }
}
