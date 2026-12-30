package com.streamx.lite.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialsTest {

    @Test
    fun `apiUrl encodes special characters in username and password`() {
        val creds = Credentials(
            serverUrl = "http://tv.example.com:8080/",
            username = "user+1@test",
            password = "p@ss&w=rd#1/2"
        )
        val url = creds.apiUrl("get_live_streams")
        assertTrue(url.startsWith("http://tv.example.com:8080/player_api.php?"))
        assertTrue(url.contains("username=user%2B1%40test"))
        assertTrue(url.contains("password=p%40ss%26w%3Drd%231%2F2"))
        assertTrue(url.endsWith("&action=get_live_streams"))
    }

    @Test
    fun `buildStreamUrl encodes path segments and chooses ts vs m3u8`() {
        val creds = Credentials("https://iptv.local///", "u/1", "p#2?x")
        val live = StreamItem("123", "Globo", StreamType.LIVE, "1", "", "ts")

        val tsUrl = creds.buildStreamUrl(live, preferHls = false)
        assertEquals("https://iptv.local/live/u%2F1/p%232%3Fx/123.ts", tsUrl)

        val hlsUrl = creds.buildStreamUrl(live, preferHls = true)
        assertEquals("https://iptv.local/live/u%2F1/p%232%3Fx/123.m3u8", hlsUrl)
    }

    @Test
    fun `buildVodUrl and buildEpisodeUrl use container extension cleanly`() {
        val creds = Credentials("http://host:80", "john", "secret 123")
        val vod = StreamItem("555", "Matrix", StreamType.VOD, "2", "", ".mkv")

        assertEquals("http://host:80/movie/john/secret%20123/555.mkv", creds.buildStreamUrl(vod))
        assertEquals("http://host:80/movie/john/secret%20123/555.mkv", creds.buildVodUrl("555", ".mkv"))
        assertEquals("http://host:80/series/john/secret%20123/777.mp4", creds.buildEpisodeUrl("777", ".mp4"))
        assertEquals("http://host:80/movie/john/secret%20123/999.mp4", creds.buildVodUrl("999", ""))
    }

    @Test
    fun `m3u credentials preserve direct url and flag isM3u`() {
        val m3u = Credentials.forM3u("http://example.com/list.m3u?token=abc")
        assertTrue(m3u.isM3u)
        assertFalse(Credentials("http://a.com", "user", "pass").isM3u)

        val item = StreamItem("http://cdn.local/ch1.m3u8", "Canal", StreamType.LIVE, "1", "", "m3u8")
        assertEquals("http://cdn.local/ch1.m3u8", m3u.buildStreamUrl(item))
        assertEquals("http://cdn.local/movie.mp4", m3u.buildVodUrl("http://cdn.local/movie.mp4", "mp4"))
    }

    @Test
    fun `buildTimeshiftUrl and fallback encode credentials and duration`() {
        val creds = Credentials("http://iptv.local:8080/", "user 1", "p#2")
        val cal = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 30, 14, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val startMs = cal.timeInMillis
        val endMs = startMs + 45 * 60_000L

        val tsUrl = creds.buildTimeshiftUrl("901", startMs, endMs, preferHls = false)
        assertEquals("http://iptv.local:8080/timeshift/user%201/p%232/45/2026-12-30:14-30/901.ts", tsUrl)

        val hlsUrl = creds.buildTimeshiftUrl("901", startMs, endMs, preferHls = true)
        assertEquals("http://iptv.local:8080/timeshift/user%201/p%232/45/2026-12-30:14-30/901.m3u8", hlsUrl)

        val fallback = creds.buildTimeshiftFallbackUrl("901", startMs, endMs)
        assertEquals(
            "http://iptv.local:8080/streaming/timeshift.php?username=user+1&password=p%232&stream=901&start=2026-12-30%3A14-30&duration=45",
            fallback
        )

        // Direct HTTP URLs are returned verbatim (and fallback is empty)
        assertEquals("http://cdn/live.m3u8", creds.buildTimeshiftUrl("http://cdn/live.m3u8", startMs, endMs))
        assertEquals("", creds.buildTimeshiftFallbackUrl("http://cdn/live.m3u8", startMs, endMs))
    }
}

