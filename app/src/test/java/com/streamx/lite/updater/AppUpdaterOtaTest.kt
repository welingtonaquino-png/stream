package com.streamx.lite.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterOtaTest {

    private val sampleVersionJson = """
        {
          "version": "5.8.0",
          "versionCode": 580,
          "minRequiredVersionCode": 575,
          "rolloutPercent": 25,
          "url": "https://github.com/user/repo/releases/download/v5.8.0/StreamX-Lite-TV.apk",
          "sha256": "aaa111",
          "abis": {
            "arm64-v8a": {
              "url": "https://github.com/user/repo/releases/download/v5.8.0/StreamX-Lite-TV-arm64-v8a.apk",
              "sha256": "bbb222"
            },
            "armeabi-v7a": {
              "url": "https://github.com/user/repo/releases/download/v5.8.0/StreamX-Lite-TV-armeabi-v7a.apk",
              "sha256": "ccc333"
            }
          },
          "notes": "Release 5.8.0"
        }
    """.trimIndent()

    @Test
    fun parseVersionJson_selectsArm64WhenPrimarySupported() {
        val info = AppUpdater.parseVersionJson(
            rawJson = sampleVersionJson,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            installedVersionCode = 570
        )
        assertNotNull(info)
        assertEquals("5.8.0", info!!.versionName)
        assertEquals(580, info.versionCode)
        assertEquals("arm64-v8a", info.selectedAbi)
        assertTrue(info.downloadUrl.endsWith("arm64-v8a.apk"))
        assertEquals("bbb222", info.sha256)
        assertEquals(25, info.rolloutPercent)
        assertTrue(info.isMandatory)
    }

    @Test
    fun parseVersionJson_selectsArmv7On32BitTvBox() {
        val info = AppUpdater.parseVersionJson(
            rawJson = sampleVersionJson,
            supportedAbis = listOf("armeabi-v7a", "armeabi"),
            installedVersionCode = 576
        )
        assertNotNull(info)
        assertEquals("armeabi-v7a", info!!.selectedAbi)
        assertTrue(info.downloadUrl.endsWith("armeabi-v7a.apk"))
        assertEquals("ccc333", info.sha256)
        assertFalse(info.isMandatory)
    }

    @Test
    fun parseVersionJson_fallsBackToUniversalForUnknownAbi() {
        val info = AppUpdater.parseVersionJson(
            rawJson = sampleVersionJson,
            supportedAbis = listOf("x86_64"),
            installedVersionCode = 576
        )
        assertNotNull(info)
        assertEquals("", info!!.selectedAbi)
        assertTrue(info.downloadUrl.endsWith("StreamX-Lite-TV.apk"))
        assertEquals("aaa111", info.sha256)
    }

    @Test
    fun rolloutEligibility_respectsBucketManualAndMandatory() {
        assertTrue(AppUpdater.isEligibleForRollout(20, deviceBucket = 0, isManualCheck = false, isMandatory = false))
        assertTrue(AppUpdater.isEligibleForRollout(20, deviceBucket = 19, isManualCheck = false, isMandatory = false))
        assertFalse(AppUpdater.isEligibleForRollout(20, deviceBucket = 20, isManualCheck = false, isMandatory = false))
        assertTrue(AppUpdater.isEligibleForRollout(20, deviceBucket = 95, isManualCheck = true, isMandatory = false))
        assertTrue(AppUpdater.isEligibleForRollout(20, deviceBucket = 95, isManualCheck = false, isMandatory = true))
        assertFalse(AppUpdater.isEligibleForRollout(0, deviceBucket = 0, isManualCheck = false, isMandatory = false))
    }

    @Test
    fun selectApkFromReleaseAssets_prefersMatchingAbiOverUniversal() {
        val assets = linkedMapOf(
            "StreamX-Lite-TV.apk" to "https://dl/uni.apk",
            "StreamX-Lite-TV-arm64-v8a.apk" to "https://dl/64.apk",
            "StreamX-Lite-TV-armeabi-v7a.apk" to "https://dl/32.apk"
        )
        assertEquals("armeabi-v7a" to "https://dl/32.apk", AppUpdater.selectApkFromReleaseAssets(listOf("armeabi-v7a"), assets))
        assertEquals("arm64-v8a" to "https://dl/64.apk", AppUpdater.selectApkFromReleaseAssets(listOf("arm64-v8a", "armeabi-v7a"), assets))
        assertEquals("" to "https://dl/uni.apk", AppUpdater.selectApkFromReleaseAssets(listOf("x86"), assets))
    }
}
