package com.streamx.lite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogManagerTest {

    @Test
    fun redactsPasswordsFromQueryAndPathUrls() {
        val raw = "Failed GET http://tv.example.com/player_api.php?username=john&password=secret123&action=get_live_streams " +
            "and http://tv.example.com/live/john/secret123/42.ts"
        val clean = CrashLogManager.redactSensitiveUrls(raw)
        assertFalse(clean.contains("secret123"))
        assertTrue(clean.contains("password=***"))
        assertTrue(clean.contains("/live/john/***/42.ts"))
    }

    @Test
    fun formatsCrashReportWithMetadataAndStacktrace() {
        val ex = IllegalStateException("Boom on http://srv/movie/user/myPass/99.mp4")
        val report = CrashLogManager.formatCrashReport(
            timestampMs = 1700000000000L,
            versionName = "5.8.0",
            versionCode = 580,
            deviceModel = "Xiaomi MiBox",
            sdkInt = 30,
            abis = "arm64-v8a,armeabi-v7a",
            threadName = "main",
            throwable = ex
        )
        assertTrue(report.contains("Version: v5.8.0 (580)"))
        assertTrue(report.contains("Xiaomi MiBox"))
        assertTrue(report.contains("IllegalStateException"))
        assertFalse(report.contains("myPass"))
        assertEquals("streamx_lite.db", IptvDatabase.dbNameForProfile(PrefsManager.DEFAULT_PROFILE_ID))
        assertEquals("streamx_profile_kids_1.db", IptvDatabase.dbNameForProfile("kids_1"))
    }
}
